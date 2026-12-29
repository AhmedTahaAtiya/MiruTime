package dev.mirutime.app.features.translation.data

import dev.mirutime.app.features.settings.data.DefaultTranslationLogMaxEntries
import dev.mirutime.app.features.settings.data.MaxTranslationLogMaxEntries
import dev.mirutime.app.features.settings.data.MinTranslationLogMaxEntries
import dev.mirutime.core.log.MiruLog
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationEventListener
import dev.mirutime.translator.TranslationLogEvent
import dev.mirutime.translator.TranslationLogOutcome
import dev.mirutime.translator.sanitizeLogGenres
import dev.mirutime.translator.sanitizeLogTitle
import dev.mirutime.translator.sanitizeLogTitles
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
    val bookTitle: String? = null,
    val bookTitles: List<String> = emptyList(),
    val bookCount: Int? = null,
    val chapterTitle: String? = null,
    val chapterIndex: Int? = null,
    val pageIndex: Int? = null,
    val pageIndexes: List<Int> = emptyList(),
    val translatedBookTitle: String? = null,
    val translatedBookTitles: List<String> = emptyList(),
    val translatedStatus: String? = null,
    val translatedGenres: List<String> = emptyList(),
    val translatedChapterSamples: List<String> = emptyList(),
    val translatedChapterCount: Int? = null,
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
 * `RUNNING -> terminal` transitions never reorder. In-memory state is guarded
 * by [mutex], while disk loads, debounced atomic saves, and clears are
 * serialized under [ioMutex] (always locked before [mutex]) with
 * `clearGeneration` so a cancelled save can never resurrect a cleared file.
 */
class TranslationLogStore(
    private val file: File?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    @Volatile private var maxEntries: Int = MAX_ENTRIES,
    private val saveDebounceMs: Long = SAVE_DEBOUNCE_MS,
    enabledProviders: Set<ProviderId> = DEFAULT_ENABLED_PROVIDERS,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val ioMutex = Mutex()
    private val mutex = Mutex()

    /** Structured fields attached to a METADATA request after its provider answered. */
    data class MetadataLogEnrichment(
        val sessionId: String,
        val translatedBookTitle: String? = null,
        val translatedBookTitles: List<String> = emptyList(),
        val translatedStatus: String? = null,
        val translatedGenres: List<String> = emptyList(),
        val translatedChapterSamples: List<String> = emptyList(),
        val translatedChapterCount: Int? = null,
    )

    private sealed interface QueuedWork {
        val generation: Long

        data class Event(
            val event: TranslationLogEvent,
            val providerEnabled: Boolean,
            override val generation: Long,
        ) : QueuedWork

        data class Enrich(
            val enrichment: MetadataLogEnrichment,
            override val generation: Long,
        ) : QueuedWork
    }

    private val eventChannel = Channel<QueuedWork>(Channel.UNLIMITED)
    @Volatile private var enabledProviderSet: Set<ProviderId> = enabledProviders
    private var loaded = false
    private var loadFailed: String? = null
    @Volatile private var clearGeneration = 0L
    private var currentEntries: List<TranslationLogEntry> = emptyList()
    private val pendingEnrichments = LinkedHashMap<String, MetadataLogEnrichment>()
    private val clearedRunningIds = LinkedHashSet<String>()
    private var saveJob: Job? = null

    private val _state = MutableStateFlow<TranslationLogUiState>(
        if (file == null) TranslationLogUiState.Ready(emptyList()) else TranslationLogUiState.Loading,
    )
    val state: StateFlow<TranslationLogUiState> = _state.asStateFlow()

    val listener: TranslationEventListener = TranslationEventListener { event ->
        // Snapshot the provider switch and clear generation at receipt so events
        // queued before a clear are dropped instead of resurrecting the log.
        eventChannel.trySend(
            QueuedWork.Event(
                event = event,
                providerEnabled = event.provider in enabledProviderSet,
                generation = clearGeneration,
            ),
        )
    }

    /**
     * Attaches translated metadata fields to already-recorded entries of one
     * metadata session without creating a synthetic HTTP row. Queued through
     * the same FIFO so a late provider response cannot reorder before the
     * request's own final event. Ignored when no matching entry exists.
     */
    fun enrichMetadata(enrichment: MetadataLogEnrichment) {
        if (enrichment.sessionId.isBlank()) return
        eventChannel.trySend(QueuedWork.Enrich(enrichment, clearGeneration))
    }

    /** Updates provider switches and/or the max entry limit immediately. */
    fun updateLoggingSettings(
        enabledProviders: Set<ProviderId> = enabledProviderSet,
        maxEntries: Int = this.maxEntries,
    ) {
        val targetLimit = maxEntries.coerceAtLeast(1)
        val targetProviders = enabledProviders.filterTo(linkedSetOf()) { it in ProviderId.entries }
        val providersChanged = targetProviders != enabledProviderSet
        val limitChanged = targetLimit != this.maxEntries
        if (!providersChanged && !limitChanged) return
        this.enabledProviderSet = targetProviders
        this.maxEntries = targetLimit
        MiruLog.event(
            "translation",
            "tr-log-settings",
            "providers" to targetProviders.size,
            "limit" to targetLimit,
        )
        scope.launch {
            ioMutex.withLock {
                mutex.withLock {
                    // Always trim against the latest limit: a rapid sequence
                    // (e.g. 5000 -> 100 -> 5000) must not let an older update
                    // drop entries below the final setting.
                    val currentLimit = this@TranslationLogStore.maxEntries
                    if (currentEntries.size > currentLimit) {
                        val before = currentEntries.size
                        currentEntries = currentEntries
                            .sortedByDescending { it.timestampMs }
                            .take(currentLimit)
                        publishLocked()
                        if (loaded && file != null) {
                            scheduleSaveLocked()
                        }
                        MiruLog.event(
                            "translation",
                            "tr-log-settings-trimmed",
                            "from" to before,
                            "to" to currentEntries.size,
                        )
                    }
                    MiruLog.event(
                        "translation",
                        "tr-log-settings-applied",
                        "entries" to currentEntries.size,
                        "limit" to currentLimit,
                    )
                }
            }
        }
    }

    init {
        scope.launch {
            for (work in eventChannel) {
                when (work) {
                    is QueuedWork.Event ->
                        onEvent(work.event, work.providerEnabled, work.generation)
                    is QueuedWork.Enrich -> onEnrichment(work.enrichment, work.generation)
                }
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
        ioMutex.withLock {
            val readResult = withContext(Dispatchers.IO) {
                runCatching {
                    if (!target.isFile) {
                        emptyList()
                    } else {
                        json.decodeFromString<List<TranslationLogEntry>>(target.readText()).map { entry ->
                            entry.copy(
                                outcome = if (entry.outcome == TranslationLogOutcome.RUNNING.name) {
                                    TranslationLogOutcome.CANCELLED.name
                                } else {
                                    entry.outcome
                                },
                                error = if (entry.outcome == TranslationLogOutcome.RUNNING.name) {
                                    "cancelled"
                                } else {
                                    entry.error
                                },
                                bookTitle = sanitizeLogTitle(entry.bookTitle),
                                bookTitles = sanitizeLogTitles(entry.bookTitles),
                                bookCount = entry.bookCount?.takeIf { it >= 0 },
                                chapterTitle = sanitizeLogTitle(entry.chapterTitle),
                                chapterIndex = entry.chapterIndex?.takeIf { it >= 0 },
                                pageIndex = entry.pageIndex?.takeIf { it >= 0 },
                                pageIndexes = entry.pageIndexes.filter { it >= 0 }.distinct().take(MAX_PAGE_INDEXES),
                                translatedBookTitle = sanitizeLogTitle(entry.translatedBookTitle),
                                translatedBookTitles = sanitizeLogTitles(entry.translatedBookTitles),
                                translatedStatus = sanitizeLogTitle(entry.translatedStatus),
                                translatedGenres = sanitizeLogGenres(entry.translatedGenres),
                                translatedChapterSamples = sanitizeLogTitles(entry.translatedChapterSamples),
                                translatedChapterCount = entry.translatedChapterCount?.takeIf { it >= 0 },
                            )
                        }
                    }
                }
            }
            mutex.withLock {
                loaded = true
                val convertedRunningOnDisk = readResult.getOrNull()?.any {
                    it.outcome == TranslationLogOutcome.CANCELLED.name && it.error == "cancelled"
                } == true
                readResult.fold(
                    onSuccess = { diskEntries ->
                        loadFailed = null
                        val liveIds = currentEntries.mapTo(HashSet()) { it.requestId }
                        val merged = (currentEntries + diskEntries.filterNot { it.requestId in liveIds })
                            .sortedByDescending { it.timestampMs }
                        val trimmed = merged.size > maxEntries
                        val hasPendingFinal = currentEntries.any {
                            it.outcome != TranslationLogOutcome.RUNNING.name
                        }
                        currentEntries = merged.take(maxEntries)
                        val pendingApplied = applyPendingEnrichmentsLocked()
                        publishLocked()
                        if (hasPendingFinal || trimmed || convertedRunningOnDisk || pendingApplied) {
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
    }

    suspend fun onEvent(event: TranslationLogEvent) {
        onEvent(event, providerEnabledAtReceipt = event.provider in enabledProviderSet)
    }

    private suspend fun onEvent(
        event: TranslationLogEvent,
        providerEnabledAtReceipt: Boolean,
        generation: Long? = null,
    ) {
        mutex.withLock {
            if (generation != null && generation != clearGeneration) {
                dropQueuedEventLocked(event)
                return@withLock
            }
            if (event.requestId in clearedRunningIds) {
                if (event.isFinal) clearedRunningIds.remove(event.requestId)
                return@withLock
            }
            val existing = currentEntries.firstOrNull { it.requestId == event.requestId }
            if (!providerEnabledAtReceipt && existing == null) {
                // Allow an already-tracked request to finish its terminal update so
                // the in-memory record never gets stuck RUNNING; skip new requests.
                if (event.isFinal) clearedRunningIds.remove(event.requestId)
                return@withLock
            }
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
                bookTitle = sanitizeLogTitle(event.bookTitle) ?: existing?.bookTitle,
                bookTitles = sanitizeLogTitles(event.bookTitles).takeIf { it.isNotEmpty() } ?: existing?.bookTitles.orEmpty(),
                bookCount = event.bookCount?.takeIf { it >= 0 } ?: existing?.bookCount,
                chapterTitle = sanitizeLogTitle(event.chapterTitle) ?: existing?.chapterTitle,
                chapterIndex = event.chapterIndex?.takeIf { it >= 0 } ?: existing?.chapterIndex,
                pageIndex = event.pageIndex?.takeIf { it >= 0 } ?: existing?.pageIndex,
                pageIndexes = event.pageIndexes
                    .filter { it >= 0 }
                    .distinct()
                    .take(MAX_PAGE_INDEXES)
                    .takeIf { it.isNotEmpty() }
                    ?: existing?.pageIndexes.orEmpty(),
                translatedBookTitle = existing?.translatedBookTitle,
                translatedBookTitles = existing?.translatedBookTitles.orEmpty(),
                translatedStatus = existing?.translatedStatus,
                translatedGenres = existing?.translatedGenres.orEmpty(),
                translatedChapterSamples = existing?.translatedChapterSamples.orEmpty(),
                translatedChapterCount = existing?.translatedChapterCount,
            )
            val others = currentEntries.filterNot { it.requestId == event.requestId }
            currentEntries = (listOf(updated) + others)
                .sortedByDescending { it.timestampMs }
                .take(maxEntries)
            applyPendingEnrichmentsLocked()
            publishLocked()
            if (event.isFinal && file != null && loaded) {
                scheduleSaveLocked()
            }
        }
    }

    private suspend fun onEnrichment(
        enrichment: MetadataLogEnrichment,
        generation: Long? = null,
    ) {
        mutex.withLock {
            if (generation != null && generation != clearGeneration) return@withLock
            if (currentEntries.none { it.sessionId == enrichment.sessionId }) {
                if (!loaded) {
                    pendingEnrichments[enrichment.sessionId] = enrichment
                }
                return@withLock
            }
            if (applyEnrichmentLocked(enrichment)) {
                pendingEnrichments.remove(enrichment.sessionId)
                publishLocked()
                if (file != null && loaded) scheduleSaveLocked()
            }
        }
    }

    /**
     * A queued event from before the latest clear must not create or update a
     * row. Remember its in-flight request so a newer terminal event cannot
     * resurrect it either.
     */
    private fun dropQueuedEventLocked(event: TranslationLogEvent) {
        if (event.requestId in clearedRunningIds) {
            if (event.isFinal) clearedRunningIds.remove(event.requestId)
            return
        }
        if (!event.isFinal) {
            clearedRunningIds.add(event.requestId)
            trimClearedRunningIdsLocked()
        }
    }

    private fun trimClearedRunningIdsLocked() {
        while (clearedRunningIds.size > MAX_CLEARED_RUNNING_IDS) {
            val oldest = clearedRunningIds.firstOrNull() ?: break
            clearedRunningIds.remove(oldest)
        }
    }

    private fun applyPendingEnrichmentsLocked(): Boolean {
        if (pendingEnrichments.isEmpty()) return false
        var applied = false
        val iterator = pendingEnrichments.entries.iterator()
        while (iterator.hasNext()) {
            val enrichment = iterator.next().value
            if (currentEntries.any { it.sessionId == enrichment.sessionId }) {
                if (applyEnrichmentLocked(enrichment)) applied = true
                iterator.remove()
            }
        }
        return applied
    }

    private fun applyEnrichmentLocked(enrichment: MetadataLogEnrichment): Boolean {
        val translatedTitle = sanitizeLogTitle(enrichment.translatedBookTitle)
        val translatedTitles = sanitizeLogTitles(enrichment.translatedBookTitles)
        val translatedStatus = sanitizeLogTitle(enrichment.translatedStatus)
        val translatedGenres = sanitizeLogGenres(enrichment.translatedGenres)
        val translatedChapterSamples = sanitizeLogTitles(enrichment.translatedChapterSamples)
        val translatedChapterCount = enrichment.translatedChapterCount?.takeIf { it >= 0 }
        var changed = false
        val updatedEntries = currentEntries.map { entry ->
            if (entry.sessionId != enrichment.sessionId) return@map entry
            val updated = entry.copy(
                translatedBookTitle = translatedTitle ?: entry.translatedBookTitle,
                translatedBookTitles = translatedTitles
                    .takeIf { it.isNotEmpty() } ?: entry.translatedBookTitles,
                translatedStatus = translatedStatus ?: entry.translatedStatus,
                translatedGenres = translatedGenres
                    .takeIf { it.isNotEmpty() } ?: entry.translatedGenres,
                translatedChapterSamples = translatedChapterSamples
                    .takeIf { it.isNotEmpty() } ?: entry.translatedChapterSamples,
                translatedChapterCount = translatedChapterCount
                    ?: entry.translatedChapterCount,
            )
            if (updated != entry) changed = true
            updated
        }
        if (!changed) return false
        currentEntries = updatedEntries
        return true
    }

    suspend fun clear() {
        ioMutex.withLock {
            val previousCount = mutex.withLock {
                clearGeneration += 1
                saveJob?.cancel()
                saveJob = null
                for (entry in currentEntries) {
                    if (entry.outcome == TranslationLogOutcome.RUNNING.name) {
                        clearedRunningIds.add(entry.requestId)
                    }
                }
                trimClearedRunningIdsLocked()
                pendingEnrichments.clear()
                val count = currentEntries.size
                currentEntries = emptyList()
                loadFailed = null
                publishLocked()
                count
            }
            val target = file
            if (target != null) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val tmp = File(target.parentFile, "${target.name}.tmp")
                        if (tmp.exists()) tmp.delete()
                        if (target.exists()) target.delete()
                    }.onFailure { error ->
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
            val thisJob = coroutineContext[Job]
            ioMutex.withLock {
                val snapshot = mutex.withLock {
                    if (!loaded || scheduledGen != clearGeneration || saveJob != thisJob) {
                        null
                    } else {
                        currentEntries.filterNot { it.outcome == TranslationLogOutcome.RUNNING.name }
                    }
                } ?: return@withLock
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
        const val MAX_ENTRIES: Int = DefaultTranslationLogMaxEntries
        const val MIN_ENTRIES: Int = MinTranslationLogMaxEntries
        const val MAX_LIMIT: Int = MaxTranslationLogMaxEntries
        const val MAX_CLEARED_RUNNING_IDS: Int = 256
        const val MAX_PAGE_INDEXES: Int = 32
        const val SAVE_DEBOUNCE_MS: Long = 350L
        const val FILE_NAME: String = "translation-logs.json"
        val DEFAULT_ENABLED_PROVIDERS: Set<ProviderId> = ProviderId.entries.toSet()
        val MAX_ENTRY_OPTIONS: List<Int> = listOf(100, 500, 1000, 5000)
    }
}
