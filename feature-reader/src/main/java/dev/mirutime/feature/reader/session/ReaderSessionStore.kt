package dev.mirutime.feature.reader.session

import androidx.compose.runtime.Immutable
import dev.mirutime.core.log.MiruLog
import dev.mirutime.feature.reader.api.ReaderContentSource
import dev.mirutime.feature.reader.api.ReaderPositionStore
import dev.mirutime.feature.reader.api.ReaderSessionTracker
import dev.mirutime.feature.reader.SavedReading
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.app.features.reader.document.ReadingAnchor
import dev.mirutime.core.reader.sameBookKey
import dev.mirutime.feature.reader.ChapterLoadStatus
import dev.mirutime.feature.reader.FeedPlan
import dev.mirutime.feature.reader.FeedPlanner
import dev.mirutime.feature.reader.ReaderConfigStore
import dev.mirutime.feature.reader.ReaderLoadFailure
import dev.mirutime.feature.reader.ReaderMode
import dev.mirutime.feature.reader.ReaderOpenResolver
import dev.mirutime.feature.reader.ReaderOpenTarget
import dev.mirutime.feature.tts.TtsChapterDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class RestorePhase { Restoring, Ready, Failed }

@Immutable
data class ReaderSessionState(
    val book: dev.mirutime.app.features.reader.document.ReaderBook? = null,
    val chapters: List<dev.mirutime.app.features.reader.document.ReaderChapter> = emptyList(),
    val documents: Map<Int, ReaderDocument> = emptyMap(),
    val statuses: Map<Int, ChapterLoadStatus> = emptyMap(),
    val anchor: ReadingAnchor? = null,
    val offsetPx: Int = 0,
    val mode: ReaderMode = ReaderMode.Feed,
    val feed: FeedPlan = FeedPlan.Empty,
    val restorePhase: RestorePhase = RestorePhase.Restoring,
    val activeChapterIndex: Int = 0,
    val endOfBook: Boolean = false,
    val scrollToken: Int = 0,
    /**
     * Chapter a prev/next action is loading right now. The page stays visible
     * while it is set; only the arrows report the work. Null means idle.
     */
    val navigatingTo: Int? = null,
    val error: String? = null,
)

class ReaderSessionStore(
    private val content: ReaderContentSource,
    private val positions: ReaderPositionStore,
    private val config: ReaderConfigStore,
    private val readTracker: ReadTracker,
    private val scope: CoroutineScope,
    private val sessionTracker: ReaderSessionTracker? = null,
    /**
     * Publishes cached translation state before the active chapter is rendered.
     * Optional: a miss is a no-op and the normal ensureChapter path remains.
     */
    private val preloadActiveChapter: (suspend (Int, ReaderDocument) -> Unit)? = null,
    /**
     * Requests the whole translation of a prefetched chapter. Optional: without
     * it the reader screen still ensures the chapter it can see.
     */
    private val prefetchTranslation: (suspend (Int, ReaderDocument) -> Unit)? = null,
) {
    private val _state = MutableStateFlow(
        ReaderSessionState(mode = config.config.value.mode),
    )
    val state: StateFlow<ReaderSessionState> = _state.asStateFlow()

    // Read by auto-retry coroutines on the data dispatcher while the UI thread
    // rewrites them in open()/goToChapter().
    @Volatile private var bookUrl: String = ""
    // Last active chapter recorded in reading history; dedupes the frequent
    // debounced position saves within one chapter. Written under historyMutex.
    @Volatile private var recordedHistoryBook: String? = null
    @Volatile private var recordedHistoryChapter: Int? = null
    private val historyMutex = Mutex()
    private var saveJob: Job? = null
    private var prefetchJob: Job? = null
    private var seq: Long = 0
    // Bumped on every open(): a background load, refresh or stale session
    // effect from the previous book must never write into the new session.
    @Volatile private var sessionGen: Long = 0
    /** Monotonic session generation; exposed so TTS hand-offs can detect a book switch. */
    internal val sessionGeneration: Long
        get() = sessionGen
    // Monotonic navigation counter: a slower load that finished after a newer
    // tap must not publish its state or bump the scroll token again.
    @Volatile private var navSeq: Int = 0
    // Monotonic per-load id: a stale load may only clear the Loading state it
    // set itself, never the newer load of the same chapter.
    private var loadSeq: Int = 0
    private val loadOwner = mutableMapOf<Int, Int>()
    // Value is a per-call token so a late cleanup from a cancelled load cannot
    // drop the marker of a newer load for the same chapter.
    private val inFlight = mutableMapOf<Int, Any>()
    private val inFlightMutex = Mutex()
    // Deduplicates overlapping refreshes of an already-loaded chapter (e.g.
    // two failed inline images or auto + manual Retry). Keyed by session
    // generation so a late cleanup from the previous book cannot drop a new
    // refresh of the same chapter index.
    private val inFlightRefreshes = java.util.Collections.synchronizedSet(HashSet<String>())
    // A transient failure retries itself before the gap offers a manual Retry,
    // so reaching the end of a chapter never needs the user's involvement.
    private val autoRetries = mutableMapOf<Int, Int>()
    // Mutated from the UI thread (open/goToChapter/retry) and from the retry
    // coroutines themselves on the data dispatcher: every access takes the lock,
    // and jobs are cancelled outside it because cancellation runs their finally.
    private val autoRetryLock = Any()
    private val autoRetryJobs = mutableMapOf<Int, Job>()

    private fun cancelAutoRetries() {
        val jobs = synchronized(autoRetryLock) {
            autoRetryJobs.values.toList().also { autoRetryJobs.clear() }
        }
        jobs.forEach { it.cancel() }
    }

    private fun cancelAutoRetry(index: Int) {
        synchronized(autoRetryLock) { autoRetryJobs.remove(index) }?.cancel()
    }

    /** Drops [job] from the registry only when it still owns [index]. */
    private fun releaseAutoRetry(index: Int, job: Job?) {
        synchronized(autoRetryLock) {
            if (autoRetryJobs[index] === job) autoRetryJobs.remove(index)
        }
    }

    suspend fun open(
        bookUrl: String,
        requestedChapterIndex: Int?,
        restoreSaved: Boolean,
        reopened: Boolean = false,
    ) {
        // A load left over from the previous book is stale from here on.
        val myNav = ++navSeq
        sessionGen += 1
        prefetchJob?.cancel()
        prefetchJob = null
        saveJob?.cancel()
        saveJob = null
        cancelAutoRetries()
        // The store is app-scoped: markers left by a cancelled load of the
        // previous book must not block the new session's chapters.
        inFlightMutex.withLock { inFlight.clear() }
        inFlightRefreshes.clear()
        loadOwner.clear()
        autoRetries.clear()
        this.bookUrl = bookUrl
        recordedHistoryBook = null
        recordedHistoryChapter = null
        _state.value = ReaderSessionState(
            mode = config.config.value.mode,
            restorePhase = RestorePhase.Restoring,
        )
        sessionTracker?.stop()
        if (isStaleNav(myNav)) return
        val book = content.book(bookUrl)
        // A slower open of the previous book must not overwrite the new session.
        if (isStaleNav(myNav)) return
        if (book == null) {
            _state.update {
                it.copy(restorePhase = RestorePhase.Failed, error = "Book not found")
            }
            return
        }
        val saved = positions.load(bookUrl)
        if (isStaleNav(myNav)) return
        seq = maxOf(seq, saved?.seq ?: 0)
        _state.update { it.copy(book = book, chapters = book.chapters) }
        val target = when {
            requestedChapterIndex == null -> ReaderOpenResolver.forContinue(book, saved)
            // Process-death re-entry: the restored route names the chapter the
            // reader first opened on, so the saved anchor must win instead.
            reopened -> ReaderOpenResolver.forReopened(book, requestedChapterIndex, saved)
            else -> ReaderOpenResolver.forRequested(book, requestedChapterIndex, restoreSaved, saved)
        }
        val source = continueSource(target, requestedChapterIndex, reopened)
        val fields = mutableListOf<Pair<String, Any>>(
            "book" to MiruLog.idHash(bookUrl),
            "mode" to config.config.value.mode,
            "chapters" to book.chapters.size,
            "target" to when (target) {
                ReaderOpenTarget.Empty -> "empty"
                is ReaderOpenTarget.End -> "end:${target.chapterIndex}"
                is ReaderOpenTarget.Chapter -> "chapter:${target.chapterIndex}"
            },
            "source" to source,
            "restore" to restoreSaved,
        )
        val targetChapter = when (target) {
            ReaderOpenTarget.Empty -> null
            is ReaderOpenTarget.End -> target.chapterIndex
            is ReaderOpenTarget.Chapter -> target.chapterIndex
        }
        targetChapter?.let { fields += "chapter" to it }
        MiruLog.event("reader", "open", *fields.toTypedArray())
        val opened = when (target) {
            ReaderOpenTarget.Empty -> {
                _state.update {
                    it.copy(restorePhase = RestorePhase.Failed, error = "No chapters")
                }
                return
            }
            is ReaderOpenTarget.End -> {
                _state.update {
                    it.copy(activeChapterIndex = target.chapterIndex)
                }
                val doc = loadChapter(
                    target.chapterIndex,
                    saved,
                    restoreAnchor = true,
                    makeActive = true,
                    atEnd = true,
                    nav = myNav,
                )
                if (doc != null && !isStaleNav(myNav)) {
                    _state.update { it.copy(endOfBook = true) }
                }
                doc
            }
            is ReaderOpenTarget.Chapter -> {
                _state.update {
                    it.copy(activeChapterIndex = target.chapterIndex)
                }
                loadChapter(target.chapterIndex, saved, target.restoreAnchor, makeActive = true, nav = myNav)
            }
        }
        if (isStaleNav(myNav)) return
        _state.update {
            it.copy(restorePhase = RestorePhase.Ready, scrollToken = it.scrollToken + 1)
        }
        if (opened != null) {
            sessionTracker?.start(bookUrl, _state.value.activeChapterIndex)
            launchPrefetch()
        }
    }

    /**
     * Which resolver branch produced the open target: continue, reopened,
     * saved (the requested chapter restored from the saved anchor), requested
     * or end.
     */
    private fun continueSource(
        target: ReaderOpenTarget,
        requestedChapterIndex: Int?,
        reopened: Boolean,
    ): String = when {
        target is ReaderOpenTarget.End -> "end"
        target is ReaderOpenTarget.Chapter && target.restoreAnchor &&
            requestedChapterIndex != null && !reopened -> "saved"
        requestedChapterIndex == null -> "continue"
        reopened -> "reopened"
        else -> "requested"
    }

    suspend fun goToChapter(
        index: Int,
        atEnd: Boolean = false,
        anchor: ReadingAnchor? = null,
    ) {
        if (_state.value.chapters.none { it.index == index }) return
        // A second tap on the same target must not start a parallel load; a tap
        // on another target wins over the one still running.
        if (_state.value.navigatingTo == index) return
        val myNav = ++navSeq
        cancelAutoRetries()
        sessionTracker?.stop()
        // The old page stays on screen: a full-screen spinner on every chapter
        // change read as a freeze. Only the arrows report the navigation.
        _state.update {
            it.copy(
                navigatingTo = index,
                endOfBook = false,
                activeChapterIndex = if (it.documents.isEmpty()) index else it.activeChapterIndex,
            )
        }
        val saved = anchor?.let {
            SavedReading(it, offsetPx = 0, seq = seq, updatedAt = System.currentTimeMillis())
        }
        var loaded = false
        try {
            loaded = loadChapter(
                index,
                saved,
                restoreAnchor = saved != null,
                makeActive = true,
                atEnd = atEnd,
                nav = myNav,
            ) != null
        } finally {
            // A cancelled or failed load must not leave the arrows busy forever,
            // and clearing navigatingTo + bumping scrollToken atomically avoids
            // a frame where the old strip emits an anchor under the new chapter.
            if (myNav == navSeq) {
                _state.update {
                    it.copy(
                        navigatingTo = null,
                        scrollToken = if (loaded) it.scrollToken + 1 else it.scrollToken,
                    )
                }
            }
        }
        if (myNav != navSeq) return
        if (loaded) {
            sessionTracker?.start(bookUrl, index)
            launchPrefetch()
        }
    }

    /**
     * TTS hand-off path: load and activate a chapter without the restore
     * spinner or the hard anchor scroll. The feed follows the spoken block on
     * its own, so bumping [ReaderSessionState.scrollToken] here would race it.
     *
     * [persist] is false until the hand-off is accepted: writing the target
     * position first would leave the reader in a chapter speech never entered
     * when the controller rejects it.
     */
    suspend fun goToChapterForTts(
        index: Int,
        persist: Boolean = false,
        expectedBookUrl: String? = null,
        expectedSessionGen: Long? = null,
    ): ReaderDocument? {
        if (expectedSessionGen != null && expectedSessionGen != sessionGen) return null
        val current = _state.value
        if (expectedBookUrl != null) {
            if (expectedBookUrl.isBlank() || !sameBookKey(bookUrl, expectedBookUrl)) return null
            val sessionBook = current.book?.bookUrl
            if (sessionBook == null || !sameBookKey(sessionBook, expectedBookUrl)) return null
        }
        if (current.chapters.none { it.index == index }) return null
        val myNav = ++navSeq
        cancelAutoRetries()
        sessionTracker?.stop()
        _state.update { it.copy(endOfBook = false) }
        val document = loadChapter(
            index,
            saved = null,
            restoreAnchor = false,
            makeActive = true,
            nav = myNav,
            persist = persist,
        )
        if (isStaleNav(myNav)) return null
        if (expectedSessionGen != null && sessionGen != expectedSessionGen) return null
        if (expectedBookUrl != null && !sameBookKey(bookUrl, expectedBookUrl)) return null
        if (document != null && !documentBelongsToBook(document, bookUrl)) return null
        if (document != null && expectedBookUrl != null &&
            !documentBelongsToBook(document, expectedBookUrl)
        ) {
            return null
        }
        if (document != null) {
            sessionTracker?.start(bookUrl, index)
            launchPrefetch()
        }
        return document
    }

    /**
     * Moves the active chapter while the user scrolls the continuous manga
     * strip. Deliberately does not bump [ReaderSessionState.scrollToken] and
     * does not touch restorePhase: the strip is already on screen, so the
     * handoff must not jump or flash a loading state. Far chapters are pruned
     * (the strip only keeps the active chapter and its neighbours).
     */
    suspend fun adoptVisibleChapter(
        index: Int,
        anchor: ReadingAnchor?,
        offsetPx: Int = 0,
    ) {
        val current = _state.value
        if (current.restorePhase != RestorePhase.Ready || current.navigatingTo != null) {
            MiruLog.event(
                "reader",
                "visible-chapter-ignored",
                "chapter" to index,
                "reason" to if (current.navigatingTo != null) "navigating" else "not-ready",
            )
            return
        }
        if (current.activeChapterIndex == index) return
        val currentBook = bookUrl
        if (current.book?.let { !sameBookKey(it.bookUrl, currentBook) } == true) return
        val document = current.documents[index] ?: return
        if (!documentBelongsToBook(document, currentBook)) return
        sessionTracker?.stop()
        _state.update {
            it.copy(
                activeChapterIndex = index,
                anchor = anchor?.takeIf { value -> value.chapterUrl == document.chapterUrl }
                    ?: document.firstAnchor()
                    ?: it.anchor,
                offsetPx = offsetPx.coerceAtLeast(0),
                documents = FeedPlanner.prune(it.documents, index),
            )
        }
        rebuildFeed()
        val persistBook = currentBook
        val persistGen = sessionGen
        persistPosition()
        if (persistGen != sessionGen || bookUrl != persistBook) return
        sessionTracker?.start(persistBook, index)
        launchPrefetch()
    }

    private fun launchPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = scope.launch { prefetch() }
    }

    suspend fun prefetch() {
        val next = nextChapterIndex() ?: return
        if (_state.value.documents[next] != null) return
        val status = _state.value.statuses[next]
        if (status == ChapterLoadStatus.Ready || status == ChapterLoadStatus.Loading) return
        val startBookUrl = bookUrl
        val startGen = sessionGen
        val startNav = navSeq
        val document = loadChapter(next, null, false, false) ?: return
        if (startGen != sessionGen || startNav != navSeq || bookUrl != startBookUrl ||
            !documentBelongsToBook(document, startBookUrl)
        ) {
            return
        }
        MiruLog.event("reader", "prefetch", "chapter" to next)
        // Translate the whole chapter now, while the user is still reading the
        // previous one: waiting for the screen or a TTS event leaves the first
        // painted frame of the next chapter in the original language.
        prefetchTranslation?.let { ensure ->
            currentCoroutineContext().ensureActive()
            if (startGen != sessionGen || startNav != navSeq || bookUrl != startBookUrl) return
            MiruLog.event("reader", "prefetch-translation", "chapter" to next)
            ensure(next, document)
        }
    }

    /**
     * Loads the chapter after the visible one without moving the reader. The
     * feed calls this when the reader reaches the end of the loaded window, so
     * reading forward never stops at a gap or needs a tap.
     */
    suspend fun ensureNext(index: Int) {
        if (_state.value.documents.isEmpty()) {
            MiruLog.d("reader", "event=ensure-neighbor-skip reason=no-documents side=next index=$index")
            return
        }
        if (_state.value.chapters.none { it.index == index }) return
        if (_state.value.documents[index] != null) return
        val status = _state.value.statuses[index] ?: ChapterLoadStatus.NotLoaded
        // Failed means the automatic attempts are exhausted: only the visible
        // Retry action may request it again, so scrolling cannot stampede.
        if (status is ChapterLoadStatus.Failed) return
        if (status == ChapterLoadStatus.Loading || status == ChapterLoadStatus.Ready) return
        val token = beginLoad(index) ?: return
        try {
            loadChapter(index, null, restoreAnchor = false, makeActive = false)
        } finally {
            endLoad(index, token)
        }
    }

    /**
     * Loads a chapter behind the active one for the top feed gap, without
     * moving the reader. Only an untouched chapter is requested; Loading,
     * Ready and Failed chapters are left alone so composition retries cannot
     * stampede the content source.
     */
    suspend fun ensurePrevious(index: Int) {
        if (_state.value.documents.isEmpty()) {
            MiruLog.d("reader", "event=ensure-neighbor-skip reason=no-documents side=prev index=$index")
            return
        }
        if (_state.value.chapters.none { it.index == index }) return
        val status = _state.value.statuses[index] ?: ChapterLoadStatus.NotLoaded
        if (status != ChapterLoadStatus.NotLoaded) return
        val token = beginLoad(index) ?: return
        try {
            loadChapter(index, null, restoreAnchor = false, makeActive = false)
        } finally {
            endLoad(index, token)
        }
    }

    private suspend fun beginLoad(index: Int): Any? =
        inFlightMutex.withLock {
            if (inFlight.containsKey(index)) null else Any().also { inFlight[index] = it }
        }

    /**
     * Cleanup must survive cancellation: a plain [withLock] in `finally` would
     * throw immediately on a cancelled coroutine and leave the marker stuck.
     */
    private suspend fun endLoad(index: Int, token: Any) {
        withContext(NonCancellable) {
            inFlightMutex.withLock {
                if (inFlight[index] === token) inFlight.remove(index)
            }
        }
    }

    suspend fun retry(index: Int) {
        cancelAutoRetry(index)
        val current = _state.value
        val myNav = navSeq
        val makeActive = index == current.activeChapterIndex || current.documents.isEmpty()
        val currentDoc = current.documents[index]
        val token = if (currentDoc == null) beginLoad(index) ?: return else null
        try {
            val currentAnchor = current.anchor
            val keepAnchor = makeActive &&
                currentDoc != null &&
                currentAnchor != null &&
                currentAnchor.chapterUrl == currentDoc.chapterUrl
            val saved = if (keepAnchor) {
                SavedReading(
                    anchor = currentAnchor,
                    offsetPx = current.offsetPx,
                    seq = seq,
                    updatedAt = System.currentTimeMillis(),
                )
            } else {
                null
            }
            MiruLog.event(
                "reader",
                "retry-chapter",
                "chapter" to index,
                "keepAnchor" to keepAnchor,
            )
            val loaded = loadChapter(
                index = index,
                saved = saved,
                restoreAnchor = keepAnchor,
                makeActive = makeActive,
                nav = myNav,
                forceRefresh = true,
            )
            if (loaded != null && makeActive && !isStaleNav(myNav) &&
                _state.value.activeChapterIndex == index && documentBelongsToBook(loaded, bookUrl)
            ) {
                sessionTracker?.start(bookUrl, index)
                launchPrefetch()
            }
        } finally {
            if (token != null) endLoad(index, token)
        }
    }

    /**
     * Re-parses the active chapter after cleanup rules changed. Keeps the
     * reading anchor, never touches reading history, and leaves the old
     * document in place when the reload fails.
     *
     * [allowTranslationOnly] is true for a translation-rule change on a cached-
     * only chapter: the source may still be unreachable, but its translated
     * blocks must be cleaned under the new rules. Retry-original passes false.
     */
    suspend fun reloadActiveChapter(allowTranslationOnly: Boolean = false): Boolean {
        val before = _state.value
        val index = before.activeChapterIndex
        if (before.documents[index] == null) {
            logReload(index, ok = false, reason = "not-loaded")
            return false
        }
        val currentBook = bookUrl
        val startGen = sessionGen
        val startNav = navSeq
        val document = try {
            // documentForRulesReload: editing rules must not move "last read".
            content.documentForRulesReload(currentBook, index, allowTranslationOnly)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            MiruLog.w(
                "reader",
                "rules reload failed index=$index error=${error::class.simpleName}",
            )
            logReload(index, ok = false, reason = "error")
            return false
        }
        if (document == null) {
            logReload(index, ok = false, reason = "empty")
            return false
        }
        val now = _state.value
        if (startGen != sessionGen || startNav != navSeq || bookUrl != currentBook ||
            now.activeChapterIndex != index ||
            !documentBelongsToBook(document, currentBook) ||
            now.book?.let { !sameBookKey(it.bookUrl, currentBook) } == true
        ) {
            logReload(index, ok = false, reason = "stale")
            return false
        }
        val anchor = now.anchor?.takeIf {
            it.chapterUrl == document.chapterUrl && document.blockAt(it.blockId) != null
        } ?: document.firstAnchor()
        _state.update {
            it.copy(
                documents = it.documents + (index to document),
                statuses = it.statuses + (index to ChapterLoadStatus.Ready),
                anchor = anchor,
                // The layout changed; a pixel offset from the old parse would
                // land in the middle of a paragraph.
                offsetPx = 0,
            )
        }
        rebuildFeed()
        logReload(index, ok = true, reason = null)
        return true
    }

    private fun logReload(index: Int, ok: Boolean, reason: String?) {
        val event = mutableListOf<Pair<String, Any>>("chapter" to index, "ok" to ok)
        if (reason != null) event += "reason" to reason
        MiruLog.event("reader", "rules-reload", *event.toTypedArray())
    }

    fun onAnchorChanged(anchor: ReadingAnchor, offsetPx: Int) {
        applyAnchor(anchor, offsetPx)
    }

    /**
     * Moves the reader to a TTS cursor without touching [ReaderSessionState.scrollToken]:
     * speech follows text, it must not scroll the page underneath the highlight.
     */
    fun adoptAnchor(anchor: ReadingAnchor) {
        applyAnchor(anchor, _state.value.offsetPx)
    }

    private fun applyAnchor(anchor: ReadingAnchor, offsetPx: Int) {
        val current = _state.value
        if (current.restorePhase != RestorePhase.Ready) return
        // While a prev/next load is in flight the list still shows the previous
        // chapter and keeps emitting its anchors. Adopting them here would move
        // activeChapterIndex back and make the reader jump backwards.
        if (current.navigatingTo != null) {
            MiruLog.event("reader", "anchor-ignored", "reason" to "navigating")
            return
        }
        if (current.documents.isEmpty()) {
            MiruLog.event("reader", "anchor-ignored", "reason" to "no-documents")
            return
        }
        val chapter = current.chapters.firstOrNull { it.chapterUrl == anchor.chapterUrl }
        if (chapter == null) {
            // A document outside `chapters` cannot own the active index: the
            // translation targets never reach it.
            MiruLog.event("reader", "anchor-ignored", "reason" to "unknown-chapter")
            return
        }
        val chapterChanged = chapter.index != current.activeChapterIndex
        _state.update {
            it.copy(anchor = anchor, offsetPx = offsetPx, activeChapterIndex = chapter.index)
        }
        if (chapterChanged) {
            MiruLog.event("reader", "chapter-changed", "chapter" to chapter.index)
            sessionTracker?.let { tracker ->
                scope.launch { tracker.switch(bookUrl, chapter.index) }
            }
            launchPrefetch()
        }
        scheduleSave()
    }

    fun setMode(mode: ReaderMode) {
        config.setMode(mode)
        _state.update { it.copy(mode = mode, scrollToken = it.scrollToken + 1) }
    }

    suspend fun onChapterFinished(index: Int, expectedBookUrl: String? = null) {
        val targetBook = expectedBookUrl ?: bookUrl
        if (targetBook.isBlank()) return
        if (expectedBookUrl != null && !sameBookKey(bookUrl, expectedBookUrl)) return
        val sessionBook = bookUrl
        if (!sameBookKey(sessionBook, targetBook)) return
        val startGen = sessionGen
        readTracker.markFinished(sessionBook, index)
        if (sessionGen != startGen || !sameBookKey(bookUrl, sessionBook)) return
        if (index == _state.value.chapters.lastOrNull()?.index) {
            _state.update { it.copy(endOfBook = true) }
        }
    }

    /**
     * Resolves a TTS chapter hand-off. A natural end-of-chapter marks the
     * finished chapter read exactly once (auto-next or end of book); a manual
     * skip or a hand-off after Pause/Stop ([naturalCompletion] = false) never
     * marks read (FR-082/FR-083). Returns the target chapter index, or null at
     * the book's edge so the caller keeps the cursor where it was.
     *
     * [sessionChapter] is the chapter the SESSION speaks, not the visible one:
     * the feed may adopt the next chapter while speech still plays the
     * previous one, and marking the visible one would be wrong.
     */
    suspend fun onTtsChapterRequest(
        sessionChapter: Int,
        direction: TtsChapterDirection,
        naturalCompletion: Boolean,
        expectedBookUrl: String? = null,
    ): Int? {
        if (expectedBookUrl != null && !sameBookKey(bookUrl, expectedBookUrl)) return null
        if (naturalCompletion) onChapterFinished(sessionChapter, expectedBookUrl)
        if (expectedBookUrl != null && !sameBookKey(bookUrl, expectedBookUrl)) return null
        return when (direction) {
            TtsChapterDirection.Next -> nextChapterIndex(sessionChapter)
            TtsChapterDirection.Previous -> previousChapterIndex(sessionChapter)
        }
    }

    /** Next/previous chapter for TTS hand-off; null keeps the last chapter finite. */
    fun nextChapterIndex(
        from: Int = _state.value.activeChapterIndex,
    ): Int? = adjacentChapterIndex(from, 1)

    fun previousChapterIndex(
        from: Int = _state.value.activeChapterIndex,
    ): Int? = adjacentChapterIndex(from, -1)

    private fun adjacentChapterIndex(from: Int, offset: Int): Int? {
        val chapters = _state.value.chapters
        val position = chapters.indexOfFirst { it.index == from }
        if (position < 0) return null
        return chapters.getOrNull(position + offset)?.index
    }

    fun flush() {
        saveJob?.cancel()
        scope.launch {
            persistPosition()
            sessionTracker?.stop()
        }
    }

    fun pauseSession() {
        scope.launch { sessionTracker?.stop() }
    }

    fun resumeSession() {
        if (_state.value.restorePhase != RestorePhase.Ready) return
        scope.launch { sessionTracker?.resume() }
    }

    private suspend fun loadChapter(
        index: Int,
        saved: SavedReading?,
        restoreAnchor: Boolean,
        makeActive: Boolean,
        atEnd: Boolean = false,
        nav: Int? = null,
        persist: Boolean = true,
        forceRefresh: Boolean = false,
    ): ReaderDocument? {
        val owner = ++loadSeq
        return try {
            loadChapterInternal(
                index, saved, restoreAnchor, makeActive, atEnd, nav, persist, owner, forceRefresh,
            )
        } catch (cancelled: CancellationException) {
            // A cancelled load must not leave the chapter Loading forever: the
            // top gap would spin with no retry. Real Ready/Failed statuses are
            // kept, and a newer load of the same chapter keeps its own Loading.
            resetCancelledLoad(index, owner)
            throw cancelled
        }
    }

    private suspend fun loadChapterInternal(
        index: Int,
        saved: SavedReading?,
        restoreAnchor: Boolean,
        makeActive: Boolean,
        atEnd: Boolean = false,
        nav: Int? = null,
        persist: Boolean = true,
        owner: Int = 0,
        forceRefresh: Boolean = false,
    ): ReaderDocument? {
        if (_state.value.chapters.none { it.index == index }) return null
        if (isStaleNav(nav)) return null
        val startBookUrl = bookUrl
        val startNav = nav ?: navSeq
        val startGen = sessionGen
        val refreshKey = "$startGen:$index"
        val refreshingLoaded = forceRefresh && _state.value.documents[index] != null
        if (refreshingLoaded && !inFlightRefreshes.add(refreshKey)) return null
        try {
            if (!refreshingLoaded) {
                loadOwner[index] = owner
                setStatus(index, ChapterLoadStatus.Loading)
                rebuildFeed()
            }
            val startedAtMs = System.currentTimeMillis()
            var failure: ReaderLoadFailure? = null
            val document = try {
                // Prefetch/previous loads must not move "last read"; only the
                // chapter the user is actually reading touches history.
                if (forceRefresh) {
                    content.documentForRetry(startBookUrl, index)
                } else if (makeActive) {
                    content.document(startBookUrl, index)
                } else {
                    content.documentForPrefetch(startBookUrl, index)
                }
            } catch (cancelled: CancellationException) {
                // Cancellation is not a chapter error; the outer guard resets the
                // Loading status so the gap can retry.
                throw cancelled
            } catch (loadFailure: ReaderLoadFailure) {
                failure = loadFailure
                MiruLog.e("reader", "chapter load failed index=$index error=ReaderLoadFailure")
                null
            } catch (throwable: Throwable) {
                // A stack trace can quote a chapter URL/query; log the class only.
                MiruLog.e(
                    "reader",
                    "chapter load failed index=$index error=${throwable::class.simpleName}",
                )
                null
            }
            if (isStaleLoad(startNav, startBookUrl, startGen)) {
                // A newer tap owns the reader now: neither the chapter nor its
                // outcome may reach the state.
                if (!refreshingLoaded) resetCancelledLoad(index, owner)
                return null
            }
            if (document != null && !documentBelongsToBook(document, startBookUrl)) {
                MiruLog.event(
                    "reader",
                    "chapter-book-mismatch",
                    "chapter" to index,
                )
                if (!refreshingLoaded) resetCancelledLoad(index, owner)
                return null
            }
            if (document == null) {
                MiruLog.event(
                    "reader",
                    "chapter-load",
                    "chapter" to index,
                    "ok" to false,
                    "ms" to (System.currentTimeMillis() - startedAtMs),
                )
                if (refreshingLoaded) {
                    // Refreshing an already-loaded chapter must never hide Retranslate
                    // (by flipping status to Failed) or trigger extra background retries.
                    MiruLog.w("reader", "chapter refresh failed index=$index")
                    return null
                }
                MiruLog.w("reader", "chapter failed index=$index")
                // A transient failure heals on its own. Only an exhausted (or
                // non-retryable) load publishes Failed, so the user sees an error
                // surface instead of a spinner that retries forever.
                val attempt = (autoRetries[index] ?: 0) + 1
                // Only a typed transient transport/parser failure retries itself:
                // an untyped crash and a login wall never heal by repeating.
                if (failure?.retryable == true && failure.authUrl == null &&
                    attempt <= AutoRetryMax
                ) {
                    autoRetries[index] = attempt
                    setStatus(index, ChapterLoadStatus.Loading)
                    rebuildFeed()
                    val retryBookUrl = startBookUrl
                    val retryNavSeq = startNav
                    val retryGen = startGen
                    // LAZY: the job is registered before it can run, so a
                    // concurrent cancel can never miss it or let it clean up first.
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        val self = coroutineContext[Job]
                        try {
                            delay(AutoRetryDelaysMs[(attempt - 1).coerceIn(0, AutoRetryDelaysMs.lastIndex)])
                            if (bookUrl != retryBookUrl || navSeq != retryNavSeq ||
                                sessionGen != retryGen
                            ) {
                                MiruLog.d(
                                    "reader",
                                    "event=auto-retry-skip reason=stale-session index=$index",
                                )
                                return@launch
                            }
                            releaseAutoRetry(index, self)
                            retry(index)
                        } finally {
                            releaseAutoRetry(index, self)
                        }
                    }
                    synchronized(autoRetryLock) { autoRetryJobs.put(index, job) }?.cancel()
                    job.start()
                    return null
                }
                autoRetries.remove(index)
                cancelAutoRetry(index)
                setStatus(
                    index,
                    ChapterLoadStatus.Failed(
                        message = failure?.message ?: "Could not load chapter",
                        title = failure?.title?.takeIf { it.isNotBlank() },
                        authUrl = failure?.authUrl?.takeIf { it.isNotBlank() },
                        challengeUrl = failure?.challengeUrl?.takeIf { it.isNotBlank() },
                        challengeHost = failure?.challengeHost?.takeIf { it.isNotBlank() },
                    ),
                )
                // First open has no previous feed; without this the screen shows
                // an endless spinner instead of the Failed gap with Retry/login.
                rebuildFeed()
                return null
            }
            autoRetries.remove(index)
            cancelAutoRetry(index)
            MiruLog.event(
                "reader",
                "chapter-load",
                "chapter" to index,
                "ok" to true,
                "active" to makeActive,
                "blocks" to document.blocks.size,
                "chars" to document.blocks.sumOf { it.original.length },
                "ms" to (System.currentTimeMillis() - startedAtMs),
            )

            val savedAnchor = saved?.anchor
            val restored = restoreAnchor &&
                savedAnchor != null &&
                savedAnchor.chapterUrl == document.chapterUrl &&
                document.blockAt(savedAnchor.blockId) != null
            val anchor = when {
                atEnd -> document.blocks.lastOrNull()?.let {
                    ReadingAnchor(document.chapterUrl, it.id, it.original.length)
                }
                restored -> savedAnchor
                else -> document.firstAnchor()
            }
            val offset = if (!atEnd && restored) saved.offsetPx else 0

            // Cached translation lands before the document/Ready emission so the
            // first rendered frame is already translated; a miss changes nothing.
            if (makeActive) preloadActiveChapter?.invoke(index, document)

            // The preload suspends: a newer navigation or another book may
            // have started meanwhile.
            if (isStaleLoad(startNav, startBookUrl, startGen)) {
                if (!refreshingLoaded) resetCancelledLoad(index, owner)
                return null
            }
            // Reading forward must not keep every parsed chapter: the feed only
            // needs the active window, and restore reads the position, not this map.
            val window = (index - PruneBack)..(index + PruneAhead)
            if (!refreshingLoaded) loadOwner.remove(index)
            var becameActive = false
            var rejectedFallback = false
            var recoveredFromEmpty = false
            var publishedDocument = document
            _state.update {
                val previousDoc = it.documents[index]
                // Never clobber a loaded original chapter (with text & inline images)
                // with a synthetic translationOnly fallback returned on offline retry.
                if (forceRefresh && previousDoc != null &&
                    !previousDoc.translationOnly && document.translationOnly
                ) {
                    rejectedFallback = true
                    publishedDocument = previousDoc
                    return@update it
                }
                // For a refresh/retry, only keep ownership if the session did not
                // scroll or jump to another chapter while the fetch was in flight.
                val stillOwnsActive = makeActive &&
                    (!forceRefresh || it.activeChapterIndex == index || it.documents.isEmpty())
                becameActive = stillOwnsActive
                val nextDoc = if (forceRefresh && previousDoc != null) {
                    document.copy(revision = maxOf(document.revision, previousDoc.revision + 1L))
                } else {
                    document
                }
                publishedDocument = nextDoc
                val liveAnchor = if (forceRefresh) {
                    it.anchor?.takeIf { currentAnchor ->
                        currentAnchor.chapterUrl == nextDoc.chapterUrl &&
                            nextDoc.blockAt(currentAnchor.blockId) != null
                    }
                } else {
                    null
                }
                val resolvedAnchor = liveAnchor ?: anchor
                val resolvedOffset = if (liveAnchor != null) it.offsetPx else offset
                recoveredFromEmpty = forceRefresh && stillOwnsActive && it.documents.isEmpty()
                it.copy(
                    documents = if (stillOwnsActive) {
                        FeedPlanner.prune(it.documents + (index to nextDoc), index, PruneBack, PruneAhead)
                    } else {
                        it.documents + (index to nextDoc)
                    },
                    statuses = if (stillOwnsActive) {
                        (it.statuses + (index to ChapterLoadStatus.Ready))
                            .filterKeys { loaded -> loaded in window }
                    } else {
                        it.statuses + (index to ChapterLoadStatus.Ready)
                    },
                    activeChapterIndex = if (stillOwnsActive) index else it.activeChapterIndex,
                    anchor = if (stillOwnsActive) resolvedAnchor else it.anchor,
                    offsetPx = if (stillOwnsActive) resolvedOffset else it.offsetPx,
                )
            }
            if (rejectedFallback) {
                MiruLog.w("reader", "event=chapter-refresh-skip-translation-only index=$index")
                return publishedDocument
            }
            // Recovery from an empty session scrolls to the chapter header, which
            // only exists in the rebuilt feed: bump the token in the same update.
            rebuildFeed(bumpScrollToken = recoveredFromEmpty)
            if (becameActive && persist) persistPosition()
            return publishedDocument
        } finally {
            if (refreshingLoaded) inFlightRefreshes.remove(refreshKey)
        }
    }

    private fun setStatus(index: Int, status: ChapterLoadStatus) {
        _state.update { it.copy(statuses = it.statuses + (index to status)) }
    }

    /** True when a newer navigation started after [nav] was captured. */
    private fun isStaleNav(nav: Int?): Boolean = nav != null && nav != navSeq

    /** True when the session switched to another navigation or another open. */
    private fun isStaleLoad(startNav: Int, startBookUrl: String, startGen: Long): Boolean =
        startNav != navSeq || sessionGen != startGen || bookUrl != startBookUrl

    /**
     * Runs under NonCancellable because a cancelled coroutine cannot take the
     * state mutex or publish the NotLoaded feed: the gap would stay Loading.
     */
    private suspend fun resetCancelledLoad(index: Int, owner: Int) {
        withContext(NonCancellable) {
            // Only the load that set Loading may clear it: 3 -> 4 -> 3 leaves
            // two loads of chapter 3, and the stale one must not reset the
            // newer one's spinner.
            if (loadOwner[index] != owner) return@withContext
            loadOwner.remove(index)
            if (_state.value.documents[index] != null) return@withContext
            if (_state.value.statuses[index] != ChapterLoadStatus.Loading) return@withContext
            _state.update {
                it.copy(statuses = it.statuses + (index to ChapterLoadStatus.NotLoaded))
            }
            rebuildFeed()
        }
    }

    private fun rebuildFeed(bumpScrollToken: Boolean = false) {
        // Planned from the very state it replaces, so no observer can see the
        // new scroll token paired with the old feed.
        _state.update { current ->
            current.copy(
                feed = FeedPlanner.plan(
                    chapters = current.chapters,
                    documents = current.documents,
                    statuses = current.statuses,
                    anchor = current.anchor,
                    activeChapterIndex = current.activeChapterIndex,
                ),
                scrollToken = if (bumpScrollToken) current.scrollToken + 1 else current.scrollToken,
            )
        }
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(500)
            persistPosition()
        }
    }

    /** Writes the current position now, past the debounce. */
    suspend fun persistPosition() {
        val current = _state.value
        val anchor = current.anchor ?: return
        val startBookUrl = bookUrl
        if (startBookUrl.isBlank()) return
        val startSession = sessionGen
        seq += 1
        positions.save(
            startBookUrl,
            SavedReading(
                anchor = anchor,
                offsetPx = current.offsetPx,
                seq = seq,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        MiruLog.d(
            "reader",
            "position saved chapter=${anchor.chapterUrl} block=${anchor.blockId.index} seq=$seq",
        )
        recordActiveChapter(startBookUrl, startSession)
    }

    /**
     * Moves the book's history to the active chapter of the committed session.
     * Serialized so debounced saves, TTS commits and flush cannot write
     * chapters out of order; the marker is set only after the write returns so
     * a cancelled touch is retried by the next persistPosition, and a late
     * persist of a closed session never lands on a book opened meanwhile.
     */
    private suspend fun recordActiveChapter(bookUrl: String, session: Long) {
        if (session != sessionGen || this.bookUrl != bookUrl) return
        historyMutex.withLock {
            if (session != sessionGen || this.bookUrl != bookUrl) return@withLock
            val activeChapter = _state.value.activeChapterIndex
            if (recordedHistoryBook == bookUrl && recordedHistoryChapter == activeChapter) {
                return@withLock
            }
            MiruLog.d("reader", "event=active-chapter-history chapter=$activeChapter")
            content.onActiveChapter(bookUrl, activeChapter)
            recordedHistoryBook = bookUrl
            recordedHistoryChapter = activeChapter
        }
    }

    private companion object {
        /** Two automatic attempts before the gap offers a manual Retry. */
        const val AutoRetryMax = 2
        val AutoRetryDelaysMs = longArrayOf(1_000L, 3_000L)
        /** Loaded chapters kept around the active one; the rest are pruned. */
        const val PruneBack = 2
        const val PruneAhead = 2
    }
}
