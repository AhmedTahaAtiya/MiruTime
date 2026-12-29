package dev.mirutime.app.features.manga

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import dev.mirutime.app.R
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.log.MiruTrace
import dev.mirutime.manga.MangaPageOutcome
import dev.mirutime.manga.MangaTranslateContext
import dev.mirutime.manga.MangaUnit
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * App-side handle for the isolated engine process. Page translation is a binder call; the
 * engine calls back only with text units, so provider keys and the TranslationManager stay in
 * the app process. A binder death becomes a status + toast instead of taking the reader down.
 */
internal class MangaEngineClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val translate: suspend (
        units: List<MangaUnit>,
        bookUrl: String,
        context: MangaTranslateContext,
    ) -> Map<String, String>,
) {

    private val _status = MutableStateFlow<MangaEngineStatus>(MangaEngineStatus.Connecting)
    val status: StateFlow<MangaEngineStatus> = _status.asStateFlow()

    @Volatile private var remote: IMangaEngine? = null
    @Volatile private var servicePid: Int? = null
    @Volatile private var bound = false
    @Volatile private var reportedDeath = false

    /** The engine answered at least once in this app process; a later death must not spawn a double. */
    @Volatile private var everReady = false

    @Volatile private var pendingPage: CancellableContinuation<MangaPageResult?>? = null

    private val death = IBinder.DeathRecipient {
        onDied("binder")
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) {
                _status.value = MangaEngineStatus.Unavailable
                return
            }
            runCatching { service.linkToDeath(death, 0) }
            val api = IMangaEngine.Stub.asInterface(service)
            remote = api
            servicePid = runCatching { api.ping().toIntOrNull() }.getOrNull()
            // The system rebinds a crashed bound service; a later death must toast again.
            reportedDeath = false
            if (servicePid != null) everReady = true
            _status.value = if (servicePid != null) MangaEngineStatus.Ready else MangaEngineStatus.Unavailable
            MiruLog.event(TAG, "connected", "pid" to (servicePid ?: -1))
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            onDied("disconnected")
        }
    }

    fun bind() {
        if (bound) return
        bound = true
        reportedDeath = false
        val intent = Intent(context, MangaEngineService::class.java)
        val ok = runCatching {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!ok) {
            bound = false
            _status.value = MangaEngineStatus.Unavailable
        }
    }

    /** Rebind after a death; the caller keeps the in-process fallback until the binder answers. */
    fun ensureBound() {
        if (remote == null && !bound) {
            // Died is the state of the *previous* process. Leaving it here made awaitReady()
            // give up instantly and build a second full pipeline in the app process.
            _status.value = MangaEngineStatus.Connecting
            bind()
        }
    }

    /** True once the engine answered; a page after a crash must not build a second pipeline. */
    fun everReady(): Boolean = everReady

    /** Waits for the engine to be usable, but never longer than [timeoutMs]. */
    suspend fun awaitReady(timeoutMs: Long = 5_000): Boolean {
        if (remote != null) return true
        ensureBound()
        // Died means the previous process is gone and the system is rebinding. Waiting the full
        // timeout for every page is worse than failing this one fast.
        if (_status.value is MangaEngineStatus.Died) return false
        val state = withTimeoutOrNull(timeoutMs) {
            status.first {
                it is MangaEngineStatus.Ready || it is MangaEngineStatus.Unavailable
            }
        }
        return state is MangaEngineStatus.Ready
    }

    /**
     * One page through the binder. Returns null when the engine is unavailable or dies mid-page;
     * the caller then decides whether the in-process fallback is safe (not on a 2 GB device).
     */
    suspend fun translatePage(request: MangaPageRequest): MangaPageResult? =
        awaitBinderResult(request.pageUrl) { api, cb -> api.translatePage(request, cb) }

    /** Multi-page batch through the binder; returns outcomes aligned with [requests] or null when unavailable. */
    suspend fun translatePages(requests: List<MangaPageRequest>): List<MangaPageOutcome>? {
        if (requests.isEmpty()) return emptyList()
        val res = awaitBinderResult(requests.first().pageUrl) { api, cb ->
            api.translatePages(requests, cb)
        } ?: return null
        val ordinals = res.outcomes ?: return null
        return requests.indices.map { idx ->
            ordinals.getOrNull(idx)?.let { MangaPageOutcome.entries.getOrNull(it) } ?: MangaPageOutcome.Failed
        }
    }

    private suspend fun awaitBinderResult(
        cancelUrl: String?,
        invoke: (IMangaEngine, IMangaEngineCallback) -> Unit,
    ): MangaPageResult? {
        val api = remote ?: return null
        return suspendCancellableCoroutine { cont ->
            // The service supersedes an in-flight page when a new request arrives, and the
            // superseded job never calls back. A single pending slot therefore has to answer the
            // old caller here, or that coroutine (the page-window worker) waits forever.
            pendingPage?.resumeOnce(null)
            pendingPage = cont
            val callback = object : IMangaEngineCallback.Stub() {
                override fun onTranslate(
                    requestId: String?,
                    units: MutableList<MangaUnitParcel>?,
                    bookUrl: String?,
                    bookTitle: String?,
                    chapterIndex: Int,
                    chapterTitle: String?,
                    pageIndex: Int,
                    pageIndexes: IntArray?,
                ) {
                    val id = requestId ?: return
                    val list = units.orEmpty()
                    scope.launch {
                        val map = try {
                            translate(
                                list.map { MangaUnit(it.id, it.text, it.maxChars) },
                                bookUrl.orEmpty(),
                                MangaTranslateContext(
                                    bookTitle = bookTitle,
                                    chapterIndex = chapterIndex.takeIf { it >= 0 },
                                    chapterTitle = chapterTitle,
                                    pageIndex = pageIndex.takeIf { it >= 0 },
                                    pageIndexes = pageIndexes?.toList().orEmpty(),
                                ),
                            )
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            MiruLog.w(
                                "MangaEngineClient",
                                "event=engine-translate-failed error=${error::class.simpleName ?: "?"}",
                            )
                            emptyMap()
                        }
                        runCatching {
                            api.provideTranslations(id, map.keys.toList(), map.values.toList())
                        }
                    }
                }

                override fun onPageDone(result: MangaPageResult?) {
                    if (pendingPage === cont) pendingPage = null
                    cont.resumeOnce(result)
                }
            }
            cont.invokeOnCancellation {
                if (pendingPage === cont) pendingPage = null
                runCatching { api.cancel(cancelUrl) }
            }
            runCatching { invoke(api, callback) }
                .onFailure {
                    if (pendingPage === cont) pendingPage = null
                    cont.resumeOnce(null)
                }
        }
    }

    /** Signals the isolated engine to release its pipeline after [graceMs] if still idle. */
    fun releaseWhenIdle(graceMs: Long) {
        runCatching { remote?.releaseWhenIdle(graceMs) }
    }

    private fun onDied(reason: String) {
        if (reportedDeath) return
        reportedDeath = true
        // Keep the binding: for BIND_AUTO_CREATE the system recreates the process and calls
        // onServiceConnected again. Clearing `bound` here made ensureBound() rebind while the
        // system was already rebinding, which surfaced as Unavailable and pushed the page into
        // the in-process fallback — a second 1.5 GB pipeline next to the recovering service.
        remote = null
        pendingPage?.resumeOnce(null)
        pendingPage = null
        val pid = servicePid
        val line = pid?.let { MiruTrace.lastLineForPid(it) }
        val stage = line?.substringAfter(" engine ")?.take(120)?.ifBlank { null }
            ?: context.getString(R.string.st_manga_engine_stage_unknown)
        _status.value = MangaEngineStatus.Died(stage)
        MiruLog.event(TAG, "engine-died", "reason" to reason, "stage" to stage)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                context,
                context.getString(R.string.st_manga_engine_stopped, stage),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /**
     * Completion can race: the service callback and a supersede/death path may both try to
     * answer the same request. Losing the race must not throw on a binder thread.
     */
    private fun CancellableContinuation<MangaPageResult?>.resumeOnce(result: MangaPageResult?) {
        runCatching { if (isActive) resume(result) }
    }

    private companion object {
        const val TAG = "MangaEngineClient"
    }
}
