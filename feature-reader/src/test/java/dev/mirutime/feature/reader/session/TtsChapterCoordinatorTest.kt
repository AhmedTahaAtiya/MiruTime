package dev.mirutime.feature.reader.session

import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.app.features.reader.document.ReaderBook
import dev.mirutime.app.features.reader.document.ReaderChapter
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.feature.reader.ReaderConfig
import dev.mirutime.feature.reader.ReaderConfigStore
import dev.mirutime.feature.reader.ReaderMode
import dev.mirutime.feature.reader.ReaderStyle
import dev.mirutime.feature.reader.MangaReaderStyle
import dev.mirutime.feature.reader.SavedReading
import dev.mirutime.feature.reader.api.ReaderBookMetadata
import dev.mirutime.feature.reader.api.ReaderChapterTranslation
import dev.mirutime.feature.reader.api.ReaderContentSource
import dev.mirutime.feature.reader.api.ReaderPositionStore
import dev.mirutime.feature.reader.api.ReaderSettingsPort
import dev.mirutime.feature.reader.api.ReaderTranslationMode
import dev.mirutime.feature.reader.api.ReaderTranslationPort
import dev.mirutime.feature.tts.TtsChapterDirection
import dev.mirutime.feature.tts.TtsHandoffSource
import dev.mirutime.feature.tts.TtsLanguage
import dev.mirutime.feature.tts.TtsSession
import dev.mirutime.feature.tts.TtsState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TtsChapterCoordinatorTest {
    private val chapters = (1..3).map { ReaderChapter("book#chapter=$it", it, "Chapter $it", false) }
    private val docs = chapters.associate { chapter ->
        chapter.index to ReaderDocument(
            bookUrl = "book",
            chapterUrl = chapter.chapterUrl,
            chapterIndex = chapter.index,
            title = chapter.title,
            blocks = listOf(
                ReaderBlock(BlockId(chapter.chapterUrl, 0), BlockKind.Paragraph, "text"),
            ),
        )
    }

    private class Repo(
        private val chapters: List<ReaderChapter>,
        private val docs: Map<Int, ReaderDocument>,
    ) : ReaderContentSource {
        override suspend fun book(bookUrl: String) = ReaderBook(bookUrl, "Book", chapters)
        override suspend fun document(bookUrl: String, chapterIndex: Int) = docs[chapterIndex]
        override suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean) = Unit
    }

    private class Cfg : ReaderConfigStore {
        private val _config = MutableStateFlow(ReaderConfig())
        override val config: StateFlow<ReaderConfig> = _config.asStateFlow()
        override fun setMode(mode: ReaderMode) = Unit
        override fun setStyle(style: ReaderStyle) = Unit
        override fun setMangaStyle(style: MangaReaderStyle) = Unit
    }

    private class Positions : ReaderPositionStore {
        private val values = mutableMapOf<String, SavedReading>()
        fun saved(bookUrl: String): SavedReading? = values[bookUrl]
        override suspend fun load(bookUrl: String): SavedReading? = values[bookUrl]
        override suspend fun save(bookUrl: String, saved: SavedReading) {
            values[bookUrl] = saved
        }
        override suspend fun clear(bookUrl: String) {
            values.remove(bookUrl)
        }
    }

    private class FakeTranslation(
        var activeModeValue: ReaderTranslationMode? = null,
        var configKeyValue: String? = null,
    ) : ReaderTranslationPort {
        override val state = MutableStateFlow<Map<String, ReaderChapterTranslation>>(emptyMap())
        override val metadata = MutableStateFlow<Map<String, ReaderBookMetadata>>(emptyMap())
        override fun activeMode(bookUrl: String): ReaderTranslationMode? = activeModeValue
        override fun chapterConfigKey(
            bookUrl: String,
            document: ReaderDocument,
        ): String? = configKeyValue
        override fun providerLabel(provider: String): String = ""
        override fun ensureChapter(bookUrl: String, chapterIndex: Int, document: ReaderDocument) = Unit
        override fun forget(chapterUrls: Collection<String>) = Unit
        override fun metadataConfigKey(bookUrl: String): String? = null
        override suspend fun hydrateMetadata(bookUrl: String) = Unit
        override fun submitChapterTitles(
            bookUrl: String,
            title: String,
            chapters: List<Pair<Int, String>>,
        ) = Unit
    }

    private class FakeTts : TtsHandoffSource {
        override val state = MutableStateFlow(TtsState())
        override var sessionLanguage: TtsLanguage? = null
        val switched = mutableListOf<Triple<Int, TtsLanguage, Map<Int, String>>>()
        private val requests = MutableSharedFlow<TtsChapterDirection>(extraBufferCapacity = 4)
        override val chapterRequests: SharedFlow<TtsChapterDirection> = requests.asSharedFlow()
        override var chapterEndedNaturally: Boolean = true
        override var lastStoppedSession: TtsSession? = null
        val played = mutableListOf<String>()
        val refreshed = mutableListOf<Pair<String, Map<Int, String>>>()
        val languages = mutableListOf<TtsLanguage>()
        var stops = 0
        var resumes = 0
        var accept = true
        /** Runs when the controller is asked to accept, before it answers. */
        var onPlayHandoff: () -> Unit = {}

        override fun playHandoff(
            document: ReaderDocument,
            translations: Map<Int, String>,
            language: TtsLanguage,
        ): Boolean {
            onPlayHandoff()
            if (!accept) return false
            played += document.chapterUrl
            languages += language
            return true
        }

        override fun switchLanguage(
            document: ReaderDocument,
            translations: Map<Int, String>,
            blockIndex: Int,
            language: TtsLanguage,
        ) {
            sessionLanguage = language
            switched += Triple(blockIndex, language, translations)
        }

        override fun refreshTranslations(
            document: ReaderDocument,
            translations: Map<Int, String>,
            language: TtsLanguage,
        ) {
            refreshed += document.chapterUrl to translations
        }

        override fun resume() {
            resumes += 1
        }

        override fun stop() {
            stops += 1
        }

        fun request(direction: TtsChapterDirection) {
            requests.tryEmit(direction)
        }
    }

    private fun coordinator(
        tts: FakeTts,
        store: ReaderSessionStore,
        scope: kotlinx.coroutines.CoroutineScope,
        parallel: Boolean = false,
        order: String = "TRANSLATION_FIRST",
        translation: FakeTranslation = FakeTranslation(),
    ) = TtsChapterCoordinator(
        tts = tts,
        session = store,
        translation = translation,
        settings = object : ReaderSettingsPort {
            override val parallelEnabled = parallel
            override val parallelOrder = order
        },
        scope = scope,
        startPlayback = { _, _, _, _, _, _ -> },
        stopPlayback = {},
    )

    private fun playing(chapter: Int) = TtsState(
        status = dev.mirutime.feature.tts.TtsStatus.Playing,
        blockId = BlockId("book#chapter=$chapter", 0),
        bookUrl = "book",
    )

    @Test
    fun `next loads the following chapter and starts it`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply { state.value = playing(1) }
        val coordinator = coordinator(tts, store, this).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        assertEquals(2, store.state.value.activeChapterIndex)
        assertEquals(listOf("book#chapter=2"), tts.played)
        assertFalse(coordinator.handoffInProgress.value)
        coordinator.close()
    }

    @Test
    fun `next at the last chapter stops instead of moving`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 3, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply { state.value = playing(3) }
        val coordinator = coordinator(tts, store, this).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        assertEquals(3, store.state.value.activeChapterIndex)
        assertEquals(1, tts.stops)
        coordinator.close()
    }

    @Test
    fun `a rejected hand-off returns to the spoken chapter`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply {
            state.value = playing(1)
            accept = false
        }
        val coordinator = coordinator(tts, store, this).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        assertEquals(1, store.state.value.activeChapterIndex)
        assertEquals(emptyList<String>(), tts.played)
        coordinator.close()
    }

    @Test
    fun `hand-off persists the target position only after the controller accepts it`() = runTest {
        val repo = Repo(chapters, docs)
        val positions = Positions()
        val store = ReaderSessionStore(repo, positions, Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        assertEquals("book#chapter=1", positions.saved("book")?.anchor?.chapterUrl)
        val tts = FakeTts().apply { state.value = playing(1) }
        var savedWhileAccepting: String? = null
        tts.onPlayHandoff = {
            savedWhileAccepting = positions.saved("book")?.anchor?.chapterUrl
        }
        val coordinator = coordinator(tts, store, this).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        // The target chapter was loaded but still unsaved when the controller
        // decided; only the acceptance writes it.
        assertEquals("book#chapter=1", savedWhileAccepting)
        assertEquals("book#chapter=2", positions.saved("book")?.anchor?.chapterUrl)
        assertEquals(store.state.value.anchor, positions.saved("book")?.anchor)
        coordinator.close()
    }

    @Test
    fun `a rejected hand-off persists the spoken chapter again`() = runTest {
        val repo = Repo(chapters, docs)
        val positions = Positions()
        val store = ReaderSessionStore(repo, positions, Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply {
            state.value = playing(1)
            accept = false
        }
        val coordinator = coordinator(tts, store, this).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        assertEquals(1, store.state.value.activeChapterIndex)
        val saved = positions.saved("book")
        assertEquals("book#chapter=1", saved?.anchor?.chapterUrl)
        assertEquals(0, saved?.anchor?.blockId?.index)
        coordinator.close()
    }

    @Test
    fun `hand-off speaks the original in parallel original first`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply { state.value = playing(1) }
        val coordinator = coordinator(
            tts,
            store,
            this,
            parallel = true,
            order = "ORIGINAL_FIRST",
        ).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        assertEquals(listOf("book#chapter=2"), tts.played)
        assertEquals(listOf(TtsLanguage.Original), tts.languages)
        coordinator.close()
    }

    @Test
    fun `hand-off speaks the translation in parallel translation first`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply { state.value = playing(1) }
        val translation = FakeTranslation(
            activeModeValue = ReaderTranslationMode("en", "ru", "GOOGLE_PA"),
        ).apply {
            state.value = mapOf(
                "book#chapter=2" to ReaderChapterTranslation(
                    status = dev.mirutime.feature.reader.api.ReaderTranslationStatus.Ready,
                    translations = mapOf(0 to "перевод"),
                    configKey = "k",
                    bookUrl = "book",
                ),
            )
        }
        val coordinator = coordinator(
            tts,
            store,
            this,
            parallel = true,
            order = "TRANSLATION_FIRST",
            translation = translation,
        ).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        assertEquals(listOf(TtsLanguage.Translation), tts.languages)
        coordinator.close()
    }

    @Test
    fun `a translation arriving while playing switches the spoken language`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply {
            state.value = playing(1)
            sessionLanguage = TtsLanguage.Original
        }
        val translation = FakeTranslation(
            activeModeValue = ReaderTranslationMode("en", "ru", "GOOGLE_PA"),
        )
        val coordinator = coordinator(
            tts,
            store,
            this,
            parallel = true,
            order = "TRANSLATION_FIRST",
            translation = translation,
        ).also { it.start() }
        runCurrent()

        // Nothing translated yet: the session keeps the original language.
        assertTrue(tts.switched.isEmpty())

        translation.state.value = mapOf(
            "book#chapter=1" to ReaderChapterTranslation(
                status = dev.mirutime.feature.reader.api.ReaderTranslationStatus.Ready,
                translations = mapOf(0 to "перевод"),
                configKey = "k",
                bookUrl = "book",
            ),
        )
        advanceUntilIdle()

        // The translator lives outside the screen composition, so this also
        // covers auto-advance with the screen off.
        assertEquals(1, tts.switched.size)
        assertEquals(0, tts.switched.single().first)
        assertEquals(TtsLanguage.Translation, tts.switched.single().second)
        assertEquals(mapOf(0 to "перевод"), tts.switched.single().third)
        coordinator.close()
    }

    @Test
    fun `a translation arriving with translation off keeps the original language`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply {
            state.value = playing(1)
            sessionLanguage = TtsLanguage.Original
        }
        val translation = FakeTranslation()
        val coordinator = coordinator(
            tts,
            store,
            this,
            parallel = true,
            order = "TRANSLATION_FIRST",
            translation = translation,
        ).also { it.start() }
        runCurrent()

        // No active pair: even a cached entry must not switch the voice.
        translation.state.value = mapOf(
            "book#chapter=1" to ReaderChapterTranslation(
                status = dev.mirutime.feature.reader.api.ReaderTranslationStatus.Ready,
                translations = mapOf(0 to "перевод"),
                configKey = "k",
                bookUrl = "book",
            ),
        )
        advanceUntilIdle()

        assertTrue(tts.switched.isEmpty())
        coordinator.close()
    }

    @Test
    fun `hand-off ignores a translation from another parse`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply { state.value = playing(1) }
        val translation = FakeTranslation(
            activeModeValue = ReaderTranslationMode("en", "ru", "GOOGLE_PA"),
            configKeyValue = "current",
        ).apply {
            state.value = mapOf(
                "book#chapter=2" to ReaderChapterTranslation(
                    status = dev.mirutime.feature.reader.api.ReaderTranslationStatus.Ready,
                    translations = mapOf(0 to "перевод"),
                    configKey = "old-parse",
                    bookUrl = "book",
                ),
            )
        }
        val coordinator = coordinator(
            tts,
            store,
            this,
            parallel = true,
            order = "TRANSLATION_FIRST",
            translation = translation,
        ).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        // The painted screen would hide this entry too: it must not be spoken.
        assertEquals(listOf(TtsLanguage.Original), tts.languages)
        coordinator.close()
    }

    @Test
    fun `hand-off keeps the original language when the chapter has no translation`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply { state.value = playing(1) }
        val coordinator = coordinator(
            tts,
            store,
            this,
            parallel = true,
            order = "TRANSLATION_FIRST",
        ).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        // No translated text yet: the voice must not claim a translation.
        assertEquals(listOf(TtsLanguage.Original), tts.languages)
        coordinator.close()
    }

    @Test
    fun `same language translation revision calls refreshTranslations on live controller`() = runTest {
        val repo = Repo(chapters, docs)
        val store = ReaderSessionStore(repo, Positions(), Cfg(), ReadTracker(repo), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val ch1Url = chapters.first().chapterUrl
        val translation = FakeTranslation(
            activeModeValue = ReaderTranslationMode("en", "ru", "GOOGLE_PA"),
            configKeyValue = "cfg1",
        ).apply {
            state.value = mapOf(
                ch1Url to ReaderChapterTranslation(
                    status = dev.mirutime.feature.reader.api.ReaderTranslationStatus.Ready,
                    translations = mapOf(0 to "Первый"),
                    configKey = "cfg1",
                    bookUrl = "book",
                ),
            )
        }
        val tts = FakeTts().apply {
            sessionLanguage = TtsLanguage.Translation
            state.value = playing(1)
        }
        val coordinator = coordinator(
            tts = tts,
            store = store,
            scope = this,
            translation = translation,
        ).also { it.start() }
        runCurrent()

        translation.state.value = mapOf(
            ch1Url to ReaderChapterTranslation(
                status = dev.mirutime.feature.reader.api.ReaderTranslationStatus.Ready,
                translations = mapOf(0 to "Обновлённый"),
                configKey = "cfg1",
                bookUrl = "book",
                glossaryRevision = 2L,
            ),
        )
        runCurrent()

        assertTrue(tts.refreshed.any { it.first == ch1Url && it.second[0] == "Обновлённый" })
        assertTrue(tts.switched.isEmpty())
        coordinator.close()
    }

    @Test
    fun `hand-off aborts when the session switches books while the target loads`() = runTest {
        val loadGate = CompletableDeferred<Unit>()
        val source = object : ReaderContentSource {
            override suspend fun book(bookUrl: String): ReaderBook =
                ReaderBook(bookUrl, "Book $bookUrl", chapters)

            override suspend fun document(bookUrl: String, chapterIndex: Int): ReaderDocument? {
                if (bookUrl == "book-a" && chapterIndex == 2) loadGate.await()
                return docs.getValue(chapterIndex).copy(bookUrl = bookUrl)
            }

            override suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean) = Unit
        }
        val store = ReaderSessionStore(source, Positions(), Cfg(), ReadTracker(source), this)
        store.open("book-a", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply { state.value = playing(1).copy(bookUrl = "book-a") }
        val coordinator = coordinator(tts, store, this).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        runCurrent()
        store.open("book-b", 1, restoreSaved = false)
        advanceUntilIdle()
        loadGate.complete(Unit)
        advanceUntilIdle()

        assertEquals("book-b", store.state.value.book?.bookUrl)
        assertEquals(1, store.state.value.activeChapterIndex)
        assertTrue(tts.played.isEmpty())
        assertFalse(coordinator.handoffInProgress.value)
        coordinator.close()
    }

    @Test
    fun `stale TTS cursor from another book does not mark the new session chapter finished`() =
        runTest {
            val marked = mutableListOf<Pair<String, Int>>()
            val source = object : ReaderContentSource {
                override suspend fun book(bookUrl: String): ReaderBook =
                    ReaderBook(
                        bookUrl,
                        "Book $bookUrl",
                        listOf(ReaderChapter("shared#chapter=1", 1, "Chapter 1", false)),
                    )

                override suspend fun document(
                    bookUrl: String,
                    chapterIndex: Int,
                ): ReaderDocument = ReaderDocument(
                    bookUrl = bookUrl,
                    chapterUrl = "shared#chapter=1",
                    chapterIndex = chapterIndex,
                    title = "Chapter 1",
                    blocks = listOf(
                        ReaderBlock(BlockId("shared#chapter=1", 0), BlockKind.Paragraph, "text"),
                    ),
                )

                override suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean) {
                    marked += bookUrl to chapterIndex
                }
            }
            val store = ReaderSessionStore(source, Positions(), Cfg(), ReadTracker(source), this)
            store.open("book-a", 1, restoreSaved = false)
            advanceUntilIdle()
            store.open("book-b", 1, restoreSaved = false)
            advanceUntilIdle()
            marked.clear()
            val tts = FakeTts()
            val coordinator = coordinator(tts, store, this).also { it.start() }
            runCurrent()

            // Finish notification belongs to the previous book's cursor while
            // the session already shows book-b with the same chapter URL.
            tts.state.value = TtsState(
                status = dev.mirutime.feature.tts.TtsStatus.Idle,
                atEnd = true,
                blockId = BlockId("shared#chapter=1", 0),
                bookUrl = "book-a",
            )
            advanceUntilIdle()

            assertTrue(marked.isEmpty())
            assertFalse(store.state.value.endOfBook)
            coordinator.close()
        }

    @Test
    fun `hand-off stops when spoken book differs from open session`() = runTest {
        val marked = mutableListOf<Pair<String, Int>>()
        val source = object : ReaderContentSource {
            override suspend fun book(bookUrl: String): ReaderBook =
                ReaderBook(bookUrl, "Book $bookUrl", chapters)

            override suspend fun document(bookUrl: String, chapterIndex: Int): ReaderDocument =
                docs.getValue(chapterIndex).copy(bookUrl = bookUrl)

            override suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean) {
                if (read) marked += bookUrl to chapterIndex
            }
        }
        val store = ReaderSessionStore(source, Positions(), Cfg(), ReadTracker(source), this)
        store.open("book-b", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply {
            state.value = playing(1).copy(bookUrl = "book-a")
        }
        val coordinator = coordinator(tts, store, this).also { it.start() }
        runCurrent()

        tts.request(TtsChapterDirection.Next)
        advanceUntilIdle()

        assertTrue(tts.played.isEmpty())
        assertEquals(1, tts.stops)
        assertTrue(marked.isEmpty())
        assertEquals("book-b", store.state.value.book?.bookUrl)
        coordinator.close()
    }

    @Test
    fun `superseded hand-off early exit does not leave handoffInProgress stuck`() = runTest {
        val loadGate = CompletableDeferred<Unit>()
        val source = object : ReaderContentSource {
            override suspend fun book(bookUrl: String): ReaderBook =
                ReaderBook(bookUrl, "Book $bookUrl", chapters)

            override suspend fun document(bookUrl: String, chapterIndex: Int): ReaderDocument {
                if (chapterIndex == 2 && !loadGate.isCompleted) loadGate.await()
                return docs.getValue(chapterIndex).copy(bookUrl = bookUrl)
            }

            override suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean) = Unit
        }
        val store = ReaderSessionStore(source, Positions(), Cfg(), ReadTracker(source), this)
        store.open("book", 1, restoreSaved = false)
        advanceUntilIdle()
        val tts = FakeTts().apply { state.value = playing(1) }
        val coordinator = coordinator(tts, store, this).also { it.start() }
        runCurrent()

        try {
            tts.request(TtsChapterDirection.Next)
            runCurrent()
            assertTrue(coordinator.handoffInProgress.value)

            // A second request supersedes the loading hand-off and exits early
            // at the last chapter; the old flag must not stay stuck.
            tts.state.value = playing(3)
            tts.request(TtsChapterDirection.Next)
            runCurrent()

            assertFalse(coordinator.handoffInProgress.value)
        } finally {
            loadGate.complete(Unit)
            advanceUntilIdle()
            coordinator.close()
        }
    }
}
