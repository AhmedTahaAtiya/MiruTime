package dev.mirutime.app.features.translation.data

import dev.mirutime.core.log.MiruLog
import dev.mirutime.translator.TranslationEventListener
import dev.mirutime.translator.TranslationLogEvent
import dev.mirutime.translator.TranslationLogOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** One HTTP attempt inside a [TranslationLogEntry] (retry / key rotation). */
@Serializable
data class TranslationLogAttempt(
    val attempt: Int,
    val keyLabel: String? = null,
    val httpStatus: Int? = null,
    val durationMs: Long? = null,
    val outcome: String = TranslationLogOutcome.RUNNING.name,
    val error: String? = null,
)

/**
 * Redacted record of one translation request (chunk, probe, detection, or preflight error).
 * API keys are stored only as partial labels (`#1 sk-a…wxyz`).
 */
@Serializable
data class TranslationLogEntry(
    val requestId: String,
    val sessionId: String,
    val kind: String,
    val timestampMs: Long,
    val provider: String,
    val model: String? = null,
    val keyLabel: String? = null,
    val host: String? = null,
    val units: Int = 0,
    val chars: Int = 0,
    val outcome: String = TranslationLogOutcome.RUNNING.name,
    val httpStatus: Int? = null,
    val durationMs: Long? = null,
    val error: String? = null,
    val attempts: List<TranslationLogAttempt> = emptyList(),
)

/** Explicit async UI state for [TranslationLogStore] (`loading` / `ready` / `error`). */
sealed interface TranslationLogUiState {
    data object Loading : TranslationLogUiState
    data class Ready(val entries: List<TranslationLogEntry>) : TranslationLogUiState
    data class Error(val message: String, val liveEntries: List<TranslationLogEntry>) : TranslationLogUiState
}

/**
 * DI-owned, StrictMode-safe translation log store shared across translation graphs.
 * Events arrive through an unbounded FIFO [Channel] consumed sequentially so fast
 * `RUNNING -> terminal` transitions never reorder, while disk loads, debounced
 * atomic saves, and clears are serialized under one [Mutex] with `clearGeneration`.
 */
class TranslationLogStore(
    private val file: File?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxEntries: Int = MAX_ENTRIES,
    private val saveDebounceMs: Long = SAVE_DEBOUNCE_MS,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val eventChannel = Channel<TranslationLogEvent>(Channel.UNLIMITED)
    private var loaded = false
    private var loadFailed: String? = null
    private var clearGeneration = 0L
    private var currentEntries: List<TranslationLogEntry> = emptyList()
    private val clearedRunningIds = LinkedHashSet<String>()
    private var saveJob: Job? = null

    private val _state = MutableStateFlow<TranslationLogUiState>(
        if (file == null) TranslationLogUiState.Ready(emptyList()) else TranslationLogUiState.Loading,
    )
    val state: StateFlow<TranslationLogUiState> = _state.asStateFlow()

    val listener: TranslationEventListener = TranslationEventListener { event ->
        eventChannel.trySend(event)
    }

    init {
        scope.launch {
            for (event in eventChannel) {
                onEvent(event)
            }
        }
        if (file == null) {
            loaded = true
        } else {
            scope.launch { loadFromDisk() }
        }
    }

    fun retryLoad() {
        if (file == null) return
        MiruLog.d("translation", "event=tr-log-retry-load")
        scope.launch { loadFromDisk() }
    }

    suspend fun loadFromDisk() {
        val target = file ?: return
        val genAtStart = mutex.withLock { clearGeneration }
        val readResult = withContext(Dispatchers.IO) {
            runCatching {
                if (!target.isFile) {
                    emptyList()
                } else {
                    json.decodeFromString<List<TranslationLogEntry>>(target.readText()).map { entry ->
                        if (entry.outcome == TranslationLogOutcome.RUNNING.name) {
                            entry.copy(outcome = TranslationLogOutcome.CANCELLED.name, error = "cancelled")
                        } else {
                            entry
                        }
                    }
                }
            }
        }
        mutex.withLock {
            if (genAtStart != clearGeneration) return@withLock
            loaded = true
            readResult.fold(
                onSuccess = { diskEntries ->
                    loadFailed = null
                    val liveIds = currentEntries.mapTo(HashSet()) { it.requestId }
                    val hasPendingFinal = currentEntries.any {
                        it.outcome != TranslationLogOutcome.RUNNING.name
                    }
                    currentEntries = (currentEntries + diskEntries.filterNot { it.requestId in liveIds })
                        .sortedByDescending { it.timestampMs }
                        .take(maxEntries)
                    publishLocked()
                    if (hasPendingFinal) {
                        scheduleSaveLocked()
                    }
                },
                onFailure = { error ->
                    val name = error::class.simpleName ?: "load failed"
                    loadFailed = name
                    MiruLog.w("translation", "event=tr-log-load-failed error=$name")
                    publishLocked()
                },
            )
        }
    }

    suspend fun onEvent(event: TranslationLogEvent) {
        mutex.withLock {
            if (event.requestId in clearedRunningIds) {
                if (event.isFinal) clearedRunningIds.remove(event.requestId)
                return@withLock
            }
            val existing = currentEntries.firstOrNull { it.requestId == event.requestId }
            // Never let a late non-final RUNNING event regress a settled entry.
            if (existing != null &&
                existing.outcome != TranslationLogOutcome.RUNNING.name &&
                !event.isFinal &&
                event.outcome == TranslationLogOutcome.RUNNING
            ) {
                return@withLock
            }
            val existingAttempt = existing?.attempts?.firstOrNull { it.attempt == event.attempt }
            val keepExistingAttempt = existingAttempt != null &&
                existingAttempt.outcome != TranslationLogOutcome.RUNNING.name &&
                event.outcome == TranslationLogOutcome.RUNNING
            val newAttempt = if (keepExistingAttempt) {
                existingAttempt
            } else {
                TranslationLogAttempt(
                    attempt = event.attempt,
                    keyLabel = event.keyLabel,
                    httpStatus = event.httpStatus,
                    durationMs = event.attemptDurationMs,
                    outcome = event.outcome.name,
                    error = event.error,
                )
            }
            val updatedAttempts = if (existing == null) {
                listOf(newAttempt)
            } else {
                val withoutSame = existing.attempts.filterNot { it.attempt == event.attempt }
                (withoutSame + newAttempt).sortedBy { it.attempt }
            }
            val updated = TranslationLogEntry(
                requestId = event.requestId,
                sessionId = event.sessionId,
                kind = event.kind.name,
                timestampMs = existing?.timestampMs ?: event.timestampMs,
                provider = event.provider.name,
                model = event.model ?: existing?.model,
                keyLabel = event.keyLabel ?: existing?.keyLabel,
                host = event.host ?: existing?.host,
                units = maxOf(event.units, existing?.units ?: 0),
                chars = maxOf(event.chars, existing?.chars ?: 0),
                outcome = event.outcome.name,
                httpStatus = event.httpStatus ?: existing?.httpStatus,
                durationMs = event.totalDurationMs ?: existing?.durationMs,
                error = event.error ?: if (event.outcome == TranslationLogOutcome.SUCCESS) null else existing?.error,
                attempts = updatedAttempts,
            )
            val others = currentEntries.filterNot { it.requestId == event.requestId }
            currentEntries = (listOf(updated) + others)
                .sortedByDescending { it.timestampMs }
                .take(maxEntries)
            publishLocked()
            if (event.isFinal && file != null && loaded) {
                scheduleSaveLocked()
            }
        }
    }

    suspend fun clear() {
        mutex.withLock {
            clearGeneration += 1
            saveJob?.cancel()
            saveJob = null
            for (entry in currentEntries) {
                if (entry.outcome == TranslationLogOutcome.RUNNING.name) {
                    clearedRunningIds.add(entry.requestId)
                }
            }
            while (clearedRunningIds.size > MAX_CLEARED_RUNNING_IDS) {
                val oldest = clearedRunningIds.firstOrNull() ?: break
                clearedRunningIds.remove(oldest)
            }
            val previousCount = currentEntries.size
            currentEntries = emptyList()
            loadFailed = null
            publishLocked()
            val target = file
            if (target != null) {
                withContext(Dispatchers.IO) {
                    runCatching { if (target.exists()) target.delete() }
                        .onFailure { error ->
                            MiruLog.w("translation", "event=tr-log-clear-failed error=${error::class.simpleName ?: "error"}")
                        }
                }
            }
            MiruLog.event("translation", "tr-log-clear", "removed" to previousCount)
        }
    }

    private fun scheduleSaveLocked() {
        val target = file ?: return
        val scheduledGen = clearGeneration
        saveJob?.cancel()
        saveJob = scope.launch {
            if (saveDebounceMs > 0L) delay(saveDebounceMs)
            val snapshot = mutex.withLock {
                if (!loaded || scheduledGen != clearGeneration) return@launch
                currentEntries.filterNot { it.outcome == TranslationLogOutcome.RUNNING.name }
            }
            val writeResult = withContext(Dispatchers.IO) {
                runCatching {
                    target.parentFile?.mkdirs()
                    val tmp = File(target.parentFile, "${target.name}.tmp")
                    tmp.writeText(json.encodeToString(snapshot))
                    if (!tmp.renameTo(target)) {
                        target.writeText(tmp.readText())
                        tmp.delete()
                    }
                }
            }
            writeResult.fold(
                onSuccess = {
                    mutex.withLock {
                        if (scheduledGen == clearGeneration && loadFailed != null) {
                            loadFailed = null
                            publishLocked()
                        }
                    }
                },
                onFailure = { error ->
                    MiruLog.w("translation", "event=tr-log-save-failed error=${error::class.simpleName ?: "error"}")
                },
            )
        }
    }

    private fun publishLocked() {
        _state.value = when {
            !loaded -> TranslationLogUiState.Loading
            loadFailed != null && currentEntries.isEmpty() ->
                TranslationLogUiState.Error(loadFailed.orEmpty(), currentEntries)
            else -> TranslationLogUiState.Ready(currentEntries)
        }
    }

    companion object {
        const val MAX_ENTRIES: Int = 200
        const val MAX_CLEARED_RUNNING_IDS: Int = 256
        const val SAVE_DEBOUNCE_MS: Long = 350L
        const val FILE_NAME: String = "translation-logs.json"
    }
}
