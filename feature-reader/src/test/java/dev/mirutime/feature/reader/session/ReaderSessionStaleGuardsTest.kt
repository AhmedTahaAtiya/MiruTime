package dev.mirutime.feature.reader.session

import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.app.features.reader.document.ReaderBook
import dev.mirutime.app.features.reader.document.ReaderChapter
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.feature.reader.ChapterLoadStatus
import dev.mirutime.feature.reader.ReaderConfig
import dev.mirutime.feature.reader.ReaderConfigStore
import dev.mirutime.feature.reader.ReaderMode
import dev.mirutime.feature.reader.ReaderStyle
import dev.mirutime.feature.reader.MangaReaderStyle
import dev.mirutime.feature.reader.SavedReading
import dev.mirutime.feature.reader.api.ReaderContentSource
import dev.mirutime.feature.reader.api.ReaderPositionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderSessionStaleGuardsTest {
    private val chapters = (1..4).map { ReaderChapter("book#chapter=$it", it, "Chapter $it", false) }

    private fun docs(bookUrl: String): Map<Int, ReaderDocument> =
        chapters.associate { chapter ->
            chapter.index to ReaderDocument(
                bookUrl = bookUrl,
                chapterUrl = chapter.chapterUrl,
                chapterIndex = chapter.index,
                title = chapter.title,
                blocks = listOf(
                    ReaderBlock(BlockId(chapter.chapterUrl, 0), BlockKind.Paragraph, "first"),
                ),
            )
        }

    private class TwoBookSource(
        private val chapters: List<ReaderChapter>,
        private val docsByBook: Map<String, Map<Int, ReaderDocument>>,
        private val prefetchGate: CompletableDeferred<Unit>? = null,
        private val activeGate: CompletableDeferred<Unit>? = null,
        private val prefetchBook: String? = null,
    ) : ReaderContentSource {
        override suspend fun book(bookUrl: String): ReaderBook =
            ReaderBook(bookUrl, "Book $bookUrl", chapters)

        override suspend fun document(bookUrl: String, chapterIndex: Int): ReaderDocument? {
            if (bookUrl == prefetchBook && activeGate != null) activeGate.await()
            return docsByBook[bookUrl]?.get(chapterIndex)
        }

        override suspend fun documentForPrefetch(
            bookUrl: String,
            chapterIndex: Int,
        ): ReaderDocument? {
            if (bookUrl == prefetchBook && prefetchGate != null) prefetchGate.await()
            return docsByBook[bookUrl]?.get(chapterIndex)
        }

        override suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean) = Unit
    }

    private class Positions : ReaderPositionStore {
        override suspend fun load(bookUrl: String): SavedReading? = null
        override suspend fun save(bookUrl: String, saved: SavedReading) = Unit
        override suspend fun clear(bookUrl: String) = Unit
    }

    private class Cfg : ReaderConfigStore {
        private val _config = MutableStateFlow(ReaderConfig(style = ReaderStyle.Default))
        override val config: StateFlow<ReaderConfig> = _config.asStateFlow()
        override fun setMode(mode: ReaderMode) {
            _config.update { it.copy(mode = mode) }
        }
        override fun setStyle(style: ReaderStyle) {
            _config.update { it.copy(style = style) }
        }
        override fun setMangaStyle(style: MangaReaderStyle) = Unit
    }

    @Test
    fun `stale prefetch from previous book cannot land in the new session`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val books = mapOf("book-a" to docs("book-a"), "book-b" to docs("book-b"))
        val source = TwoBookSource(
            chapters = chapters,
            docsByBook = books,
            prefetchGate = gate,
            prefetchBook = "book-a",
        )
        val store = ReaderSessionStore(
            content = source,
            positions = Positions(),
            config = Cfg(),
            readTracker = ReadTracker(source),
            scope = this,
        )

        store.open("book-a", 1, restoreSaved = false)
        runCurrent()
        // Prefetch chapter 2 of book-a is blocked at the source gate.
        store.open("book-b", 1, restoreSaved = false)
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        val state = store.state.value
        assertEquals("book-b", state.book?.bookUrl)
        assertTrue(state.documents.values.all { it.bookUrl == "book-b" })
        assertFalse(state.documents.values.any { it.bookUrl == "book-a" })
        assertEquals(1, state.activeChapterIndex)
        assertEquals(ChapterLoadStatus.Ready, state.statuses[1])
    }

    @Test
    fun `stale active load from previous book is discarded after open`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val books = mapOf("book-a" to docs("book-a"), "book-b" to docs("book-b"))
        val source = TwoBookSource(
            chapters = chapters,
            docsByBook = books,
            activeGate = gate,
            prefetchBook = "book-a",
        )
        val store = ReaderSessionStore(
            content = source,
            positions = Positions(),
            config = Cfg(),
            readTracker = ReadTracker(source),
            scope = this,
        )

        val firstOpen = launch { store.open("book-a", 1, restoreSaved = false) }
        runCurrent()
        gate.complete(Unit)
        store.open("book-b", 1, restoreSaved = false)
        advanceUntilIdle()
        firstOpen.join()
        advanceUntilIdle()

        assertEquals("book-b", store.state.value.book?.bookUrl)
        assertTrue(store.state.value.documents.values.all { it.bookUrl == "book-b" })
    }

    @Test
    fun `source returning a document of another book is rejected`() = runTest {
        val books = mapOf("book-a" to docs("book-a"), "book-b" to docs("book-b"))
        val wrong = object : ReaderContentSource by TwoBookSource(chapters, books) {
            override suspend fun document(bookUrl: String, chapterIndex: Int): ReaderDocument? =
                books.getValue("book-b").getValue(chapterIndex)
        }
        val store = ReaderSessionStore(
            content = wrong,
            positions = Positions(),
            config = Cfg(),
            readTracker = ReadTracker(wrong),
            scope = this,
        )

        store.open("book-a", 1, restoreSaved = false)
        advanceUntilIdle()

        val state = store.state.value
        assertEquals("book-a", state.book?.bookUrl)
        assertTrue(state.documents.isEmpty())
        assertEquals(ChapterLoadStatus.NotLoaded, state.statuses[1])
    }

    @Test
    fun `reload started before reopen of the same book and chapter cannot overwrite the new session`() =
        runTest {
            val reloadGate = CompletableDeferred<Unit>()
            val staleDoc = docs("book-a").getValue(2).copy(title = "Stale reload")
            val freshDoc = docs("book-a").getValue(2).copy(title = "Fresh open")
            val source = object : ReaderContentSource {
                override suspend fun book(bookUrl: String): ReaderBook =
                    ReaderBook(bookUrl, "Book $bookUrl", chapters)

                override suspend fun document(bookUrl: String, chapterIndex: Int): ReaderDocument? =
                    if (bookUrl == "book-a" && chapterIndex == 2) freshDoc
                    else docs(bookUrl)[chapterIndex]

                override suspend fun documentForRulesReload(
                    bookUrl: String,
                    chapterIndex: Int,
                    allowTranslationOnly: Boolean,
                ): ReaderDocument? {
                    reloadGate.await()
                    return staleDoc
                }

                override suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean) =
                    Unit
            }
            val store = ReaderSessionStore(
                content = source,
                positions = Positions(),
                config = Cfg(),
                readTracker = ReadTracker(source),
                scope = this,
            )
            store.open("book-a", 2, restoreSaved = false)
            advanceUntilIdle()

            val reload = launch { store.reloadActiveChapter() }
            runCurrent()
            store.open("book-a", 2, restoreSaved = false)
            advanceUntilIdle()
            reloadGate.complete(Unit)
            advanceUntilIdle()

            assertFalse(reload.isActive)
            assertEquals(freshDoc, store.state.value.documents.getValue(2))
            assertEquals("book-a", store.state.value.book?.bookUrl)
        }
}
