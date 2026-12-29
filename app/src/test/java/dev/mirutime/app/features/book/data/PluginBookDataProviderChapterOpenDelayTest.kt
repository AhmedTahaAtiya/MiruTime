package dev.mirutime.app.features.book.data

import dev.mirutime.app.di.TextFetchResult
import dev.mirutime.core.api.BookMeta
import dev.mirutime.core.api.CatalogPage
import dev.mirutime.core.api.Chapter
import dev.mirutime.core.api.ChapterContent
import dev.mirutime.core.api.ContentType
import dev.mirutime.core.api.Outcome
import dev.mirutime.core.api.PluginMetadata
import dev.mirutime.core.api.PluginSource
import dev.mirutime.core.api.VideoStream
import dev.mirutime.data.library.BookEntity
import dev.mirutime.data.library.ChapterBodyEntity
import dev.mirutime.data.library.ChapterEntity
import dev.mirutime.data.library.LibraryDao
import dev.mirutime.data.library.LibraryRepository
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PluginBookDataProviderChapterOpenDelayTest {

    private val url = "https://site/book/1"
    private val sourceId = "fake-source"

    private class FakePluginSource(
        private val content: ChapterContent = ChapterContent.Text("Chapter text"),
        private val onChapterContent: () -> Unit = {},
    ) : PluginSource {
        override val metadata = PluginMetadata(
            id = "fake-source",
            name = "Fake",
            baseUrl = "https://site/",
            contentType = ContentType.NOVEL,
            language = "en",
            api = 1,
            version = "1",
            sha256 = "sha",
        )

        override suspend fun catalog(index: Int): Outcome<CatalogPage> = error("unused")

        override suspend fun search(index: Int, query: String): Outcome<CatalogPage> =
            error("unused")

        override suspend fun catalogFiltered(
            index: Int,
            filters: Map<String, List<String>>,
        ): Outcome<CatalogPage> = error("unused")

        override suspend fun book(url: String): Outcome<BookMeta> = error("unused")

        override suspend fun chapters(url: String): Outcome<List<Chapter>> =
            Outcome.Ok(listOf(Chapter("Chapter 1", "https://site/ch/1")))

        override suspend fun chapterContent(html: String, url: String): Outcome<ChapterContent> {
            onChapterContent()
            return Outcome.Ok(content)
        }

        override suspend fun filters(): Outcome<List<Map<String, String>>> = error("unused")

        override suspend fun settingsSchema(): Outcome<List<Map<String, String>>> =
            error("unused")
    }

    @After
    fun tearDown() {
        PluginBookIndex.clear()
    }

    private fun providerWith(
        source: PluginSource = FakePluginSource(),
        delayMs: (String) -> Long = { 0L },
        sleep: suspend (Long) -> Unit = {},
        fetch: suspend (String, String, String?) -> TextFetchResult = { _, _, _ ->
            TextFetchResult("<html>ok</html>", 200)
        },
        library: LibraryRepository? = null,
    ) = PluginBookDataProvider(
        library = library,
        pluginSourceFor = { source },
        chapterOpenDelayMs = delayMs,
        sleep = sleep,
        fetchTextResult = fetch,
    )

    @Test
    fun `chapter open delay runs before the network fetch with the resolved source id`() = runTest {
        PluginBookIndex.put(url, sourceId)
        val events = mutableListOf<String>()
        val delaySources = mutableListOf<String>()
        val deltas = mutableListOf<Long>()
        val fetches = mutableListOf<List<String?>>()
        val provider = providerWith(
            delayMs = { id ->
                delaySources += id
                events += "delay"
                1_500L
            },
            sleep = { millis ->
                deltas += millis
                events += "sleep"
            },
            fetch = { id, chapterUrl, charset ->
                fetches += listOf(id, chapterUrl, charset)
                events += "fetch"
                TextFetchResult("<html>ok</html>", 200)
            },
        )

        val content = provider.chapterContent(url, 1)

        assertNotNull(content)
        assertEquals(listOf(sourceId), delaySources)
        assertEquals(listOf(1_500L), deltas)
        assertEquals(listOf("delay", "sleep", "fetch"), events)
        assertEquals(
            listOf(sourceId, "https://site/ch/1", null),
            fetches.single(),
        )
    }

    @Test
    fun `zero chapter open delay skips the wait`() = runTest {
        PluginBookIndex.put(url, sourceId)
        var sleeps = 0
        var fetches = 0
        val provider = providerWith(
            delayMs = { 0L },
            sleep = { sleeps++ },
            fetch = { _, _, _ ->
                fetches++
                TextFetchResult("<html>ok</html>", 200)
            },
        )

        assertNotNull(provider.chapterContent(url, 1))
        assertEquals(0, sleeps)
        assertEquals(1, fetches)
    }

    @Test
    fun `cancellation from sleep is not swallowed and prevents the fetch`() = runTest {
        PluginBookIndex.put(url, sourceId)
        val cancel = CancellationException("cancelled")
        var fetches = 0
        val provider = providerWith(
            delayMs = { 1_000L },
            sleep = { throw cancel },
            fetch = { _, _, _ ->
                fetches++
                TextFetchResult("<html>ok</html>", 200)
            },
        )

        try {
            provider.chapterContent(url, 1)
            fail("expected cancellation to propagate")
        } catch (e: CancellationException) {
            assertSame(cancel, e)
        }
        assertEquals(0, fetches)
    }

    @Test
    fun `videoStreams waits before asking the plugin for streams`() = runTest {
        PluginBookIndex.put(url, sourceId)
        val events = mutableListOf<String>()
        val delaySources = mutableListOf<String>()
        val deltas = mutableListOf<Long>()
        val source = FakePluginSource(
            content = ChapterContent.Video(
                listOf(VideoStream(url = "https://cdn.test/video.m3u8")),
            ),
            onChapterContent = { events += "parse" },
        )
        val provider = providerWith(
            source = source,
            delayMs = { id ->
                delaySources += id
                events += "delay"
                2_000L
            },
            sleep = { millis ->
                deltas += millis
                events += "sleep"
            },
        )

        val result = provider.videoStreams(url, 1)

        assertTrue(result is Outcome.Ok)
        assertEquals(
            listOf("https://cdn.test/video.m3u8"),
            (result as Outcome.Ok).value.map { it.url },
        )
        assertEquals(listOf(sourceId), delaySources)
        assertEquals(listOf(2_000L), deltas)
        assertEquals(listOf("delay", "sleep", "parse"), events)
    }

    @Test
    fun `zero chapter open delay skips the wait for videoStreams`() = runTest {
        PluginBookIndex.put(url, sourceId)
        var sleeps = 0
        var parses = 0
        val source = FakePluginSource(
            content = ChapterContent.Video(
                listOf(VideoStream(url = "https://cdn.test/video.m3u8")),
            ),
            onChapterContent = { parses++ },
        )
        val provider = providerWith(
            source = source,
            delayMs = { 0L },
            sleep = { sleeps++ },
        )

        val result = provider.videoStreams(url, 1)

        assertTrue(result is Outcome.Ok)
        assertEquals(0, sleeps)
        assertEquals(1, parses)
    }

    @Test
    fun `forced chapter retry takes the open delay`() = runTest {
        PluginBookIndex.put(url, sourceId)
        var sleeps = 0
        var fetches = 0
        val provider = providerWith(
            delayMs = { 1_500L },
            sleep = { sleeps++ },
            fetch = { _, _, _ ->
                fetches++
                TextFetchResult("<html>ok</html>", 200)
            },
        )

        assertNotNull(provider.chapterContentForced(url, 1))
        assertEquals(1, sleeps)
        assertEquals(1, fetches)
    }

    @Test
    fun `downloadChapterText does not take the chapter open delay`() = runTest {
        PluginBookIndex.put(url, sourceId)
        var sleeps = 0
        var fetches = 0
        val provider = providerWith(
            delayMs = { 5_000L },
            sleep = { sleeps++ },
            fetch = { _, _, _ ->
                fetches++
                TextFetchResult("<html>chapter</html>", 200)
            },
        )

        val text = provider.downloadChapterText(url, 1, sourceId)

        assertTrue(text.isNotBlank())
        assertEquals(0, sleeps)
        assertEquals(1, fetches)
    }

    @Test
    fun `downloaded chapter body returns without delay or fetch`() = runTest {
        PluginBookIndex.put(url, sourceId)
        val file = Files.createTempFile("miru-chapter", ".html").toFile()
        try {
            file.writeText("<p>cached body</p>")
            val book = BookEntity(
                bookId = 7,
                installId = sourceId,
                url = url,
                title = "Book",
                author = "Author",
                coverUrl = null,
                contentType = "Novel",
                rating = 0.0,
                shelfId = "reading",
                totalChapters = 1,
                inLibrary = true,
                addedAt = 1L,
                updatedAt = 1L,
                lastReadAt = null,
                lastChapterId = null,
                lastChapterIndex = null,
                chapterListHash = null,
                lastUpdateAt = null,
                genresJson = "[]",
            )
            val chapter = ChapterEntity(
                chapterId = 1L,
                bookId = 7,
                idx = 1,
                url = "https://site/ch/1",
                title = "Stored 1",
                updatedAt = 1L,
            )
            val body = ChapterBodyEntity(
                chapterId = 1L,
                format = "html",
                path = file.absolutePath,
                bytes = file.length(),
                sha256 = "sha",
                fetchedAt = 1L,
            )
            val dao = Proxy.newProxyInstance(
                LibraryDao::class.java.classLoader,
                arrayOf(LibraryDao::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "bookByUrl" -> book.takeIf { it.url == args?.get(0) }
                    "chapterByIndex" -> chapter.takeIf { it.idx == args?.get(1) }
                    "chapterBody" -> body.takeIf { it.chapterId == args?.get(0) }
                    else -> throw AssertionError("Unexpected DAO call: ${method.name}")
                }
            } as LibraryDao
            var sleeps = 0
            var fetches = 0
            val provider = providerWith(
                delayMs = { 5_000L },
                sleep = { sleeps++ },
                fetch = { _, _, _ ->
                    fetches++
                    TextFetchResult("<html>ok</html>", 200)
                },
                library = LibraryRepository(dao),
            )

            val content = provider.chapterContent(url, 1)

            assertNotNull(content)
            assertTrue(content!!.html.contains("cached body"))
            assertEquals(0, sleeps)
            assertEquals(0, fetches)
        } finally {
            file.delete()
        }
    }
}
