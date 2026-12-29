package dev.mirutime.app.features.translation.data

import dev.mirutime.core.reader.ChapterContent
import dev.mirutime.data.library.ChapterEntity
import dev.mirutime.data.library.libraryBookKey
import dev.mirutime.app.features.book.data.BookDataProvider
import dev.mirutime.app.features.book.data.MembershipResult
import dev.mirutime.app.features.book.domain.BookChapter
import dev.mirutime.app.features.book.domain.BookDetails
import dev.mirutime.app.features.reader.data.DefaultReaderRepository
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.ProviderId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class TranslationLogTitleResolverTest {
    private val rawUrl = "https://site.example/book/one"
    private val key = libraryBookKey("install-a", rawUrl)
    private val book = LogBookTitle("install-a", rawUrl, "Original Novel")
    private val chapter = ChapterEntity(
        chapterId = 10L,
        bookId = 1L,
        idx = 2,
        url = "$rawUrl/2",
        title = "Original Chapter 2",
        updatedAt = 1L,
    )
    private val config = MetadataConfig(
        source = LanguageCode.parse("en"),
        target = LanguageCode.parse("ru"),
        provider = ProviderId.GEMINI,
        prompt = null,
    )

    private fun resolver(
        metadataState: Map<String, BookMetadataTranslation> = emptyMap(),
        stored: StoredMetadataTranslation? = null,
        configFor: (String) -> MetadataConfig? = { config },
        presentation: (String) -> TranslationPresentation = { TranslationPresentation(chapterTitles = true) },
    ) = TranslationLogTitleResolver(
        lookupUniqueBook = { book },
        lookupChapterTitle = { _, index -> chapter.title.takeIf { index == chapter.idx } },
        metadataStore = object : MetadataTranslationStore {
            override suspend fun load(
                bookUrl: String,
                key: MetadataTranslationKey,
            ): StoredMetadataTranslation? = stored
            override suspend fun loadTitles(
                bookUrls: List<String>,
                key: MetadataTranslationKey,
            ): Map<String, StoredMetadataTranslation> = emptyMap()
            override suspend fun save(
                bookUrl: String,
                key: MetadataTranslationKey,
                patch: MetadataTranslationPatch,
            ) = Unit
        },
        metadataState = { metadataState },
        metadataConfig = configFor,
        presentation = presentation,
    )

    @Test
    fun `full mode prefers live translated title and chapter titles`() = runBlocking {
        val live = mapOf(
            key to BookMetadataTranslation(
                config = config,
                status = MetadataTranslationStatus.Ready,
                title = "Переведённый роман",
                chapterTitles = mapOf(2 to "Переведённая глава 2"),
            ),
        )

        val titles = resolver(metadataState = live).resolve(key, 2)

        assertEquals("Переведённый роман", titles.bookTitle)
        assertEquals("Переведённая глава 2", titles.chapterTitle)
    }

    @Test
    fun `full mode falls back to stored translation and raw chapter fallback`() = runBlocking {
        val stored = StoredMetadataTranslation(
            title = "Сохранённый роман",
            chapterTitles = mapOf(2 to "Сохранённая глава"),
        )

        val titles = resolver(stored = stored).resolve(rawUrl, 2)
        assertEquals("Сохранённый роман", titles.bookTitle)
        assertEquals("Сохранённая глава", titles.chapterTitle)

        val missingChapter = resolver(stored = stored).resolve(rawUrl, 3)
        assertEquals("Сохранённый роман", missingChapter.bookTitle)
        assertEquals(null, missingChapter.chapterTitle)
    }

    @Test
    fun `standard mode uses raw library titles without translation`() = runBlocking {
        val titles = resolver(
            configFor = { null },
            metadataState = emptyMap(),
            stored = StoredMetadataTranslation(title = "Should Not Win"),
        ).resolve(key, 2)

        assertEquals("Original Novel", titles.bookTitle)
        assertEquals("Original Chapter 2", titles.chapterTitle)
    }

    @Test
    fun `chapter titles switch off keeps translated book title but raw chapter`() = runBlocking {
        val live = mapOf(
            key to BookMetadataTranslation(
                config = config,
                status = MetadataTranslationStatus.Ready,
                title = "Переведённый роман",
                chapterTitles = mapOf(2 to "Переведённая глава 2"),
            ),
        )
        val titles = resolver(
            metadataState = live,
            presentation = { TranslationPresentation(chapterTitles = false) },
        ).resolve(rawUrl, 2)

        assertEquals("Переведённый роман", titles.bookTitle)
        assertEquals("Original Chapter 2", titles.chapterTitle)
    }

    @Test
    fun `resolveBookTitle resolves single book without chapter`() = runBlocking {
        val stored = StoredMetadataTranslation(title = "Сохранённый роман")
        val resolver = resolver(stored = stored)

        assertEquals("Сохранённый роман", resolver.resolveBookTitle(key))
        assertNull(resolver.resolveBookTitle(""))
    }

    @Test
    fun `full mode raw fallback returns null when lookup throws`() = runBlocking {
        val resolver = TranslationLogTitleResolver(
            lookupUniqueBook = { error("lookup failed") },
            lookupChapterTitle = { _, _ -> error("chapter lookup failed") },
            metadataConfig = { error("config failed") },
            rawTitleFallback = { "Fallback Book" },
        )

        val titles = resolver.resolve(key, 2)

        assertEquals("Fallback Book", titles.bookTitle)
        assertEquals(null, titles.chapterTitle)
    }

    @Test
    fun `ambiguous raw url never uses the raw title fallback`() = runBlocking {
        var fallbackCalled = false
        val resolver = TranslationLogTitleResolver(
            lookupUniqueBook = { null },
            metadataConfig = { null },
            rawTitleFallback = {
                fallbackCalled = true
                "Wrong Install Book"
            },
            isAmbiguousBook = { true },
        )

        val titles = resolver.resolve(rawUrl, 2)

        assertNull(titles.bookTitle)
        assertFalse(fallbackCalled)
    }

    @Test
    fun `reader repository carries resolved book and chapter log titles`() = runBlocking {
        val provider = object : BookDataProvider {
            override suspend fun book(bookUrl: String): BookDetails = error("not used")
            override suspend fun chapters(bookUrl: String): List<BookChapter> = emptyList()
            override suspend fun chapterContent(bookUrl: String, chapterIndex: Int) = ChapterContent(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                title = "Raw Chapter 2",
                html = "<p>Hello</p>",
                chapterUrl = "$rawUrl/2",
            )
            override suspend fun moveShelf(bookUrl: String, shelfId: String) = Unit
            override suspend fun ensureHistoryBook(bookUrl: String) = Unit
            override suspend fun setInLibrary(bookUrl: String, inLibrary: Boolean) = MembershipResult(true)
            override fun setChapterDownloaded(bookUrl: String, range: IntRange, downloaded: Boolean) = Unit
            override suspend fun downloadNext100(bookUrl: String) = Unit
            override suspend fun markChapterRead(bookUrl: String, chapterIndex: Int, read: Boolean) = Unit
        }
        val repository = DefaultReaderRepository(
            provider = provider,
            logTitlesFor = { _, _ -> LogTitles("Переведённый роман", "Переведённая глава 2") },
        )

        val document = repository.document(rawUrl, 2)!!

        assertEquals("Переведённый роман", document.bookTitle)
        assertEquals("Переведённая глава 2", document.logChapterTitle)
        assertEquals("Raw Chapter 2", document.title)
    }
}
