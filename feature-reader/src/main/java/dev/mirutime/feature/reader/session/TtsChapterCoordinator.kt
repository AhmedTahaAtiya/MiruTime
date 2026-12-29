package dev.mirutime.feature.reader.session

import dev.mirutime.app.features.reader.document.ReadingAnchor
import dev.mirutime.core.log.MiruLog
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.core.reader.sameBookKey
import dev.mirutime.feature.reader.api.ReaderSettingsPort
import dev.mirutime.feature.reader.api.ReaderTranslationPort
import dev.mirutime.feature.reader.api.translationEnsureTargets
import dev.mirutime.feature.reader.api.ttsHandoffApplies
import dev.mirutime.feature.reader.api.ChapterConfigKeyCache
import dev.mirutime.feature.reader.api.ReaderChapterTranslation
import dev.mirutime.feature.reader.api.TtsTextSource
import dev.mirutime.feature.reader.api.ttsTextSource
import dev.mirutime.feature.tts.TtsChapterDirection
import dev.mirutime.feature.tts.TtsHandoffSource
import dev.mirutime.feature.tts.TtsState
import dev.mirutime.feature.tts.TtsStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Owns the TTS chapter hand-off outside the reader composition. The controller
 * only asks for the adjacent chapter; this coordinator loads it, ensures its
 * translation and restarts speech, even when the Activity is stopped or being
 * recreated. It also owns the foreground-service lifecycle so playback does not
 * depend on a recomposition.
 */
class TtsChapterCoordinator(
    private val tts: TtsHandoffSource,
    private val session: ReaderSessionStore,
    private val translation: ReaderTranslationPort,
    private val settings: ReaderSettingsPort,
    private val scope: CoroutineScope,
    private val startPlayback: (
        bookTitle: String,
        chapterTitle: String,
        coverUrl: String?,
        chapterIndex: Int,
        chapterCount: Int,
        bookUrl: String,
    ) -> Unit,
    private val stopPlayback: () -> Unit,
) {
    sealed interface Event {
        data object EndOfBook : Event
        data class Failed(val reason: String) : Event
    }

    private val _handoffInProgress = MutableStateFlow(false)
    val handoffInProgress: StateFlow<Boolean> = _handoffInProgress.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 4)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private val jobs = mutableListOf<Job>()
    private var handoffJob: Job? = null
    // A cancelled hand-off still runs its finally block; only the latest
    // generation may clear handoffInProgress or touch the session.
    private var handoffGeneration = 0
    // The hand-off hashes the chapter text twice otherwise (ensureChapter builds
    // the same request). Memoize like the screen does.
    private val configKeys = ChapterConfigKeyCache()

    fun start() {
        if (jobs.isNotEmpty()) return
        jobs += scope.launch {
            tts.chapterRequests.collect { direction ->
                val generation = ++handoffGeneration
                handoffJob?.cancel()
                handoffJob = scope.launch { handleHandoff(direction, generation) }
            }
        }
        jobs += scope.launch { observePlayback() }
        jobs += scope.launch { observeTranslations() }
        jobs += scope.launch { observeFinishedChapter() }
        jobs += scope.launch { observeLanguage() }
    }

    /** Stops playback without tearing down the app-scoped collectors. */
    fun stop() {
        handoffGeneration += 1
        handoffJob?.cancel()
        handoffJob = null
        _handoffInProgress.value = false
        tts.stop()
        stopPlayback()
    }

    /** Test/lifecycle teardown: cancels the app-scoped collectors too. */
    fun close() {
        handoffGeneration += 1
        handoffJob?.cancel()
        handoffJob = null
        jobs.forEach { it.cancel() }
        jobs.clear()
        _handoffInProgress.value = false
    }

    /** Re-publishes the FGS after a late notification permission grant. */
    fun ensurePlayback() {
        val status = tts.state.value.status
        if (status == TtsStatus.Playing || status == TtsStatus.Loading) {
            publishStart(session.state.value)
        }
    }

    /**
     * Keeps the spoken language in step with the page while speech runs. The
     * hand-off only sees the translation state at the moment it starts the next
     * chapter; a translation that arrives later (the normal case, and the only
     * case with the screen off) is applied here, from the same rule the hand-off
     * uses. One owner: the reader screen no longer restarts the session.
     */
    private suspend fun observeLanguage() {
        combine(tts.state, translation.state, session.state) { ttsState, translations, sessionState ->
            val sessionBook = sessionState.book?.bookUrl
            val spokenMatchesSession = ttsState.bookUrl?.let { spoken ->
                sessionBook != null && sameBookKey(spoken, sessionBook)
            } ?: true
            LanguageInput(
                tts = ttsState,
                translations = translations,
                documents = sessionState.documents.values
                    .filter { sameBookKey(it.bookUrl, sessionBook) },
                bookUrl = sessionBook,
                bookMatchesRoute = sessionBook != null &&
                    sessionBelongsToRoute(sessionState, sessionBook) &&
                    spokenMatchesSession,
            )
        }
            .distinctUntilChanged()
            .collect { input ->
                if (!input.bookMatchesRoute) return@collect
                val blockId = input.tts.blockId ?: return@collect
                if (input.tts.status == TtsStatus.Idle || input.tts.status == TtsStatus.Failed) {
                    return@collect
                }
                if (_handoffInProgress.value) return@collect
                val document = input.documents.firstOrNull { it.chapterUrl == blockId.chapterUrl }
                    ?: return@collect
                val bookUrl = input.bookUrl?.takeIf { it.isNotBlank() } ?: return@collect
                val current = tts.sessionLanguage ?: return@collect
                val source = textSource(bookUrl, document, input.translations)
                if (source.language == current) {
                    tts.refreshTranslations(
                        document = document,
                        translations = source.translations,
                        language = source.language,
                    )
                    return@collect
                }
                MiruLog.event(
                    "tts",
                    "language-switch",
                    "chapter" to document.chapterIndex,
                    "block" to blockId.index,
                    "language" to source.language.name.lowercase(),
                )
                tts.switchLanguage(
                    document = document,
                    translations = source.translations,
                    blockIndex = blockId.index,
                    language = source.language,
                )
            }
    }

    private data class LanguageInput(
        val tts: TtsState,
        val translations: Map<String, ReaderChapterTranslation>,
        val documents: List<ReaderDocument>,
        val bookUrl: String?,
        val bookMatchesRoute: Boolean,
    )

    /** Text/language for one document, filtered exactly like the page does. */
    private fun textSource(
        bookUrl: String,
        document: ReaderDocument,
        translations: Map<String, ReaderChapterTranslation>,
    ): TtsTextSource {
        val mode = translation.activeMode(bookUrl)
        val available = if (mode?.hasPair == true) translations else emptyMap()
        val expectedKey = configKeys.keyFor(
            document = document,
            mode = mode,
            promptKey = translation.promptKey(bookUrl),
        ) { target -> translation.chapterConfigKey(bookUrl, target) }
        val entry = available[document.chapterUrl]
            ?.takeIf { expectedKey == null || it.configKey == expectedKey }
        return ttsTextSource(
            parallelEnabled = settings.parallelEnabled,
            parallelOrder = settings.parallelOrder,
            translations = entry?.translations,
        )
    }

    private suspend fun handleHandoff(direction: TtsChapterDirection, generation: Int) {
        if (generation != handoffGeneration) return
        try {
            handleHandoffInternal(direction, generation)
        } finally {
            // Covers early returns too: a superseding request must never leave
            // the anchor guard stuck after the previous job was cancelled.
            if (generation == handoffGeneration) _handoffInProgress.value = false
        }
    }

    private suspend fun handleHandoffInternal(direction: TtsChapterDirection, generation: Int) {
        val startState = session.state.value
        val startBook = startState.book?.bookUrl.orEmpty()
        val startGen = session.sessionGeneration
        val spokenBook = tts.state.value.bookUrl?.takeIf { it.isNotBlank() }
        if (spokenBook != null && startBook.isNotBlank() && !sameBookKey(spokenBook, startBook)) {
            MiruLog.event(
                "tts",
                "handoff-skip",
                "reason" to "spoken-book-mismatch",
            )
            tts.stop()
            return
        }
        val sessionChapter = sessionChapter()
        val target = session.onTtsChapterRequest(
            sessionChapter = sessionChapter,
            direction = direction,
            naturalCompletion = tts.chapterEndedNaturally,
            expectedBookUrl = startBook.takeIf { it.isNotBlank() },
        )
        if (sessionGenerationChanged(startGen, startBook)) {
            MiruLog.event(
                "tts",
                "handoff-skip",
                "chapter" to sessionChapter,
                "reason" to "session-changed",
            )
            tts.stop()
            return
        }
        if (target == null) {
            when (direction) {
                TtsChapterDirection.Previous -> tts.resume()
                TtsChapterDirection.Next -> {
                    tts.stop()
                    _events.tryEmit(Event.EndOfBook)
                }
            }
            return
        }

        val previousAnchor = session.state.value.anchor?.takeIf { anchor ->
            anchor.chapterUrl == session.state.value.documents[sessionChapter]?.chapterUrl
        }
        if (generation != handoffGeneration) return
        _handoffInProgress.value = true
        MiruLog.event(
            "tts",
            "handoff-request",
            "direction" to direction.name,
            "chapter" to sessionChapter,
            "target" to target,
        )
        try {
            val document = session.goToChapterForTts(
                index = target,
                expectedBookUrl = startBook.takeIf { it.isNotBlank() },
                expectedSessionGen = startGen,
            )
            if (generation != handoffGeneration) return
            if (document == null) {
                if (sessionGenerationChanged(startGen, startBook)) {
                    MiruLog.event(
                        "tts",
                        "handoff-skip",
                        "chapter" to target,
                        "reason" to "session-changed",
                    )
                    tts.stop()
                    return
                }
                MiruLog.event("tts", "handoff-failed", "chapter" to target)
                _events.tryEmit(Event.Failed("chapter load"))
                tts.stop()
                return
            }
            val after = session.state.value
            val bookUrl = after.book?.bookUrl.orEmpty()
            val expectedBook = startBook.takeIf { it.isNotBlank() }
            if (sessionGenerationChanged(startGen, startBook) ||
                bookUrl.isBlank() || !sameBookKey(document.bookUrl, bookUrl) ||
                !sessionBelongsToRoute(after, bookUrl) ||
                (expectedBook != null && !sameBookKey(bookUrl, expectedBook)) ||
                (expectedBook != null && !sameBookKey(document.bookUrl, expectedBook))
            ) {
                MiruLog.event("tts", "handoff-skip", "chapter" to target, "reason" to "book-mismatch")
                _events.tryEmit(Event.Failed("book mismatch"))
                tts.stop()
                return
            }
            if (!ttsHandoffApplies(after.activeChapterIndex, target)) {
                tts.stop()
                return
            }
            translation.ensureChapter(bookUrl, target, document)
            nextLoadedChapter(target, bookUrl)?.let { (index, next) ->
                translation.ensureChapter(bookUrl, index, next)
            }
            if (generation != handoffGeneration) return
            // Same entry the reader would paint: an entry from another parse or
            // config must not be spoken with the wrong language.
            val source = textSource(bookUrl, document, translation.state.value)
            val started = tts.playHandoff(document, source.translations, source.language)
            if (!started) {
                // Timer/Stop/Pause dropped the request: return to the chapter
                // and cursor that were actually spoken, without a hard scroll.
                if (sessionGenerationChanged(startGen, startBook)) {
                    tts.stop()
                    return
                }
                val revertChapter = revertChapter(sessionChapter)
                session.goToChapterForTts(
                    index = revertChapter,
                    expectedBookUrl = startBook.takeIf { it.isNotBlank() },
                    expectedSessionGen = startGen,
                )
                if (sessionGenerationChanged(startGen, startBook)) {
                    tts.stop()
                    return
                }
                val revertAnchor = tts.lastStoppedSession?.takeIf {
                    sameBookKey(it.bookUrl, bookUrl)
                }?.let {
                    ReadingAnchor(
                        chapterUrl = it.chapterUrl,
                        blockId = dev.mirutime.app.features.reader.document.BlockId(
                            it.chapterUrl,
                            it.blockIndex,
                        ),
                        charOffset = it.charOffset,
                        sentenceIndex = it.sentenceIndex,
                    )
                } ?: previousAnchor
                revertAnchor?.let(session::adoptAnchor)
                // The target chapter was never persisted; the reverted one is
                // now the reader's real position.
                session.persistPosition()
                MiruLog.event(
                    "tts",
                    "handoff-revert",
                    "chapter" to revertChapter,
                    "target" to target,
                )
                _events.tryEmit(Event.Failed("handoff rejected"))
            } else {
                // Speech owns the target chapter now: only this write makes the
                // reader position follow it.
                session.persistPosition()
                MiruLog.event("tts", "handoff-commit", "chapter" to target)
                MiruLog.event("tts", "handoff-start", "chapter" to target)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            MiruLog.event(
                "tts",
                "handoff-error",
                "class" to (error::class.simpleName ?: "unknown"),
            )
            _events.tryEmit(Event.Failed("handoff"))
            tts.stop()
        } finally {
            if (generation == handoffGeneration) _handoffInProgress.value = false
        }
    }

    private fun sessionChapter(): Int {
        val chapterUrl = tts.state.value.blockId?.chapterUrl
        return session.state.value.chapters.firstOrNull { it.chapterUrl == chapterUrl }?.index
            ?: session.state.value.activeChapterIndex
    }

    private fun revertChapter(previous: Int): Int {
        val current = session.state.value
        return current.chapters.firstOrNull { it.index == previous }?.index
            ?: current.activeChapterIndex
    }

    private fun nextLoadedChapter(from: Int, bookUrl: String): Pair<Int, dev.mirutime.app.features.reader.document.ReaderDocument>? {
        val state = session.state.value
        val nextIndex = state.chapters.firstOrNull { it.index > from }?.index ?: return null
        val document = state.documents[nextIndex] ?: return null
        if (!sameBookKey(document.bookUrl, bookUrl)) return null
        return nextIndex to document
    }

    private suspend fun observePlayback() {
        combine(
            tts.state,
            session.state,
            translation.metadata,
        ) { ttsState, sessionState, metadata ->
            val book = sessionState.book ?: return@combine PlaybackKey.empty(ttsState.status)
            if (!sessionBelongsToRoute(sessionState, book.bookUrl)) {
                return@combine PlaybackKey.empty(ttsState.status)
            }
            val chapter = sessionState.chapters.firstOrNull {
                it.index == sessionState.activeChapterIndex
            } ?: return@combine PlaybackKey.empty(ttsState.status)
            PlaybackKey(
                status = ttsState.status,
                bookTitle = metadata[book.bookUrl]?.title ?: book.title,
                chapterTitle = if (translation.activeMode(book.bookUrl)?.chapterTitles == false) {
                    chapter.title
                } else {
                    metadata[book.bookUrl]?.chapterTitles?.get(chapter.index) ?: chapter.title
                },
                coverUrl = book.coverUrl,
                chapterIndex = chapter.index,
                chapterCount = sessionState.chapters.size,
                bookUrl = book.bookUrl,
            )
        }
            .distinctUntilChanged()
            .collect { key ->
                when (key.status) {
                    TtsStatus.Playing, TtsStatus.Loading -> publish(key)
                    TtsStatus.Idle, TtsStatus.Failed -> stopPlayback()
                    TtsStatus.Paused -> Unit
                }
            }
    }

    private suspend fun observeTranslations() {
        session.state
            .map { state ->
                Triple(
                    state.restorePhase,
                    state.activeChapterIndex,
                    state.documents.keys.toSet() to state.book?.bookUrl,
                )
            }
            .distinctUntilChanged()
            .collect { (restorePhase, active, documentsAndBook) ->
                if (restorePhase != RestorePhase.Ready) return@collect
                val (documentKeys, bookUrl) = documentsAndBook
                if (bookUrl.isNullOrBlank()) return@collect
                val sessionState = session.state.value
                if (!sessionBelongsToRoute(sessionState, bookUrl)) return@collect
                val documents = sessionState.documents
                val targets = translationEnsureTargets(active, documentKeys)
                // The visible chapter never gets translated when `active` lags
                // behind the chapter on screen: show both sides here.
                MiruLog.event(
                    "tts",
                    "ensure-targets",
                    "active" to active,
                    "targets" to targets.joinToString(","),
                    "loaded" to documentKeys.sorted().joinToString(","),
                )
                targets.forEach { index ->
                    documents[index]
                        ?.takeIf { sameBookKey(it.bookUrl, bookUrl) }
                        ?.let { translation.ensureChapter(bookUrl, index, it) }
                }
            }
    }

    private suspend fun observeFinishedChapter() {
        tts.state
            .map { it.status to it.atEnd }
            .distinctUntilChanged()
            .collect { (status, atEnd) ->
                if (status != TtsStatus.Idle || !atEnd) return@collect
                val ttsState = tts.state.value
                val blockId = ttsState.blockId ?: return@collect
                val state = session.state.value
                val book = state.book ?: return@collect
                if (!sessionBelongsToRoute(state, book.bookUrl)) return@collect
                val spokenBook = ttsState.bookUrl ?: return@collect
                if (!sameBookKey(spokenBook, book.bookUrl)) return@collect
                val index = state.chapters
                    .firstOrNull { it.chapterUrl == blockId.chapterUrl }
                    ?.index
                    ?: return@collect
                session.onChapterFinished(index, expectedBookUrl = book.bookUrl)
            }
    }

    private fun sessionGenerationChanged(startGen: Long, startBook: String): Boolean {
        if (session.sessionGeneration != startGen) return true
        if (startBook.isBlank()) return session.state.value.book != null
        val currentBook = session.state.value.book?.bookUrl ?: return true
        return !sameBookKey(currentBook, startBook)
    }

    private fun publishStart(state: ReaderSessionState) {
        val book = state.book ?: return
        if (!sessionBelongsToRoute(state, book.bookUrl)) return
        val chapter = state.chapters.firstOrNull { it.index == state.activeChapterIndex } ?: return
        publish(
            PlaybackKey(
                status = tts.state.value.status,
                bookTitle = translation.metadata.value[book.bookUrl]?.title ?: book.title,
                chapterTitle = if (translation.activeMode(book.bookUrl)?.chapterTitles == false) {
                    chapter.title
                } else {
                    translation.metadata.value[book.bookUrl]
                        ?.chapterTitles
                        ?.get(chapter.index)
                        ?: chapter.title
                },
                coverUrl = book.coverUrl,
                chapterIndex = chapter.index,
                chapterCount = state.chapters.size,
                bookUrl = book.bookUrl,
            ),
        )
    }

    private fun publish(key: PlaybackKey) {
        if (key.bookTitle.isBlank()) return
        runCatching {
            startPlayback(
                key.bookTitle,
                key.chapterTitle,
                key.coverUrl,
                key.chapterIndex,
                key.chapterCount,
                key.bookUrl,
            )
        }.onFailure { error ->
            MiruLog.event(
                "tts",
                "tts-service-start",
                "ok" to false,
                "class" to (error::class.simpleName ?: "unknown"),
            )
        }
    }

    private data class PlaybackKey(
        val status: TtsStatus,
        val bookTitle: String,
        val chapterTitle: String,
        val coverUrl: String?,
        val chapterIndex: Int,
        val chapterCount: Int,
        val bookUrl: String,
    ) {
        companion object {
            fun empty(status: TtsStatus) = PlaybackKey(status, "", "", null, 0, 0, "")
        }
    }
}
