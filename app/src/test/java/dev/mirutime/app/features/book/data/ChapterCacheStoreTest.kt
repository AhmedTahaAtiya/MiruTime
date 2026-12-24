package dev.mirutime.app.features.book.data

import dev.mirutime.app.features.downloads.data.LocalDownloadFileStore
import dev.mirutime.data.library.ChapterBodyEntity
import dev.mirutime.data.library.ChapterEntity
import dev.mirutime.data.library.ChapterPageEntity
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChapterCacheStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val bookUrl = "https://site/book"
    private val chapter = ChapterEntity(
        chapterId = 11,
        bookId = 7,
        idx = 1,
        url = "$bookUrl/1",
        title = "Chapter 1",
        updatedAt = 1,
    )

    private class FakeChapterCacheRepository(val chapter: ChapterEntity) : ChapterCacheRepository {
        val bodies = HashMap<Long, ChapterBodyEntity>()
        val pages = HashMap<Long, ChapterPageEntity>()
        var bodySaves = 0
        var pageSaves = 0

        override suspend fun chapter(bookUrl: String, chapterIndex: Int): ChapterEntity? =
            chapter.takeIf { it.idx == chapterIndex }

        override suspend fun chapterBody(chapterId: Long): ChapterBodyEntity? = bodies[chapterId]

        override suspend fun chapterPage(chapterId: Long): ChapterPageEntity? = pages[chapterId]

        override suspend fun saveChapterBody(body: ChapterBodyEntity) {
            bodySaves++
            bodies[body.chapterId] = body
        }

        override suspend fun saveChapterPage(page: ChapterPageEntity) {
            pageSaves++
            pages[page.chapterId] = page
        }
    }

    @Test
    fun `opening a chapter saves the body once and a reopen does not write again`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))
        val cache = ChapterCacheStore(repo, files, now = { 123L })

        cache.saveText(bookUrl, 1, "<p>hello</p>")
        cache.saveText(bookUrl, 1, "<p>hello</p>")

        assertEquals(1, repo.bodySaves)
        assertNotNull(repo.bodies[11])
        val body = repo.bodies.getValue(11)
        assertTrue(File(body.path).isFile)
        assertEquals(123L, body.fetchedAt)
        assertEquals(File(body.path).length(), body.bytes)
    }

    @Test
    fun `an existing download body is never overwritten on open`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))
        val stored = files.writeText(chapter.bookId, chapter.chapterId, "<p>from download</p>")
        repo.bodies[11] = ChapterBodyEntity(
            chapterId = 11,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 5,
        )

        ChapterCacheStore(repo, files).saveText(bookUrl, 1, "<p>from reader</p>")

        assertEquals(0, repo.bodySaves)
        assertEquals("<p>from download</p>", File(stored.path).readText())
    }

    @Test
    fun `a forced save replaces an existing body`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))
        val cache = ChapterCacheStore(repo, files)

        cache.saveText(bookUrl, 1, "<p>first</p>")
        cache.saveText(bookUrl, 1, "<p>second</p>", replace = true)

        assertEquals(2, repo.bodySaves)
        assertEquals("<p>second</p>", File(repo.bodies.getValue(11).path).readText())
    }

    @Test
    fun `page cache downloads once and sums page bytes`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))
        val cache = ChapterCacheStore(repo, files)
        val urls = listOf("$bookUrl/1.jpg", "$bookUrl/2.png")
        var fetches = 0

        val first = cache.savePages(bookUrl, 1, urls) {
            fetches++
            validJpeg()
        }
        val second = cache.savePages(bookUrl, 1, urls) {
            fetches++
            validJpeg()
        }

        assertTrue(first)
        assertTrue(second)
        assertEquals(2, fetches)
        assertEquals(1, repo.pageSaves)
        assertNotNull(repo.pages[11])
        assertEquals((validJpeg().size * 2).toLong(), repo.pages.getValue(11).totalBytes)
    }

    @Test
    fun `invalid non-image page bytes abort cache write`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))
        val saved = ChapterCacheStore(repo, files).savePages(
            bookUrl,
            1,
            listOf("https://cdn.example/1.jpg"),
        ) { "<html>blocked</html>".toByteArray() }

        assertEquals(false, saved)
        assertEquals(0, repo.pageSaves)
    }

    @Test
    fun `saveChapterImages stores valid inline images and skips HTML`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))
        val stored = files.writeText(chapter.bookId, chapter.chapterId, "<p>chapter</p>")
        repo.bodies[11] = ChapterBodyEntity(
            chapterId = 11,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        val goodUrl = "https://cdn.example/good.jpg"
        val badUrl = "https://cdn.example/bad.jpg"
        val jpeg = validJpeg()
        ChapterCacheStore(repo, files).saveChapterImages(
            bookUrl,
            1,
            listOf(goodUrl, badUrl),
        ) { url ->
            if (url == goodUrl) jpeg else "<html>404</html>".toByteArray()
        }

        assertEquals(jpeg.size, files.readChapterImage(chapter.bookId, chapter.chapterId, goodUrl)?.size)
        assertNull(files.readChapterImage(chapter.bookId, chapter.chapterId, badUrl))
    }

    @Test
    fun `saveChapterImages does not resurrect images after body deletion`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))
        val url = "https://cdn.example/ghost.jpg"
        val jpeg = validJpeg()
        // No body row exists (chapter was deleted or cleared mid-fetch).
        ChapterCacheStore(repo, files).saveChapterImages(bookUrl, 1, listOf(url)) { jpeg }

        assertNull(files.readChapterImage(chapter.bookId, chapter.chapterId, url))
    }

    @Test
    fun `saveText replace cleans up superseded restored body and sibling images`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val root = temp.newFolder("downloads")
        val files = LocalDownloadFileStore(root)
        val oldBody = File(root, "bodies/deadbeef.html").apply {
            parentFile?.mkdirs()
            writeText("<p>old</p>")
        }
        val oldImages = File(root, "bodies/deadbeef_images").apply {
            mkdirs()
            File(this, "abc.jpg").writeBytes(validJpeg())
        }
        repo.bodies[11] = ChapterBodyEntity(
            chapterId = 11,
            format = "html",
            path = oldBody.absolutePath,
            bytes = oldBody.length(),
            sha256 = "old",
            fetchedAt = 1,
        )

        ChapterCacheStore(repo, files).saveText(bookUrl, 1, "<p>new</p>", replace = true)

        assertTrue(File(repo.bodies.getValue(11).path).isFile)
        assertEquals(false, oldBody.exists())
        assertEquals(false, oldImages.exists())
    }

    @Test
    fun `saveChapterImages reports saved skipped failed and handles missing chapter`() = runTest {
        val repo = FakeChapterCacheRepository(chapter)
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))
        val stored = files.writeText(chapter.bookId, chapter.chapterId, "<p>chapter</p>")
        repo.bodies[11] = ChapterBodyEntity(
            chapterId = 11,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        val existingUrl = "https://cdn.example/existing.jpg"
        val newUrl = "https://cdn.example/new.jpg"
        val badUrl = "https://cdn.example/bad.jpg"
        files.writeChapterImage(chapter.bookId, chapter.chapterId, existingUrl, validJpeg())

        val report = ChapterCacheStore(repo, files).saveChapterImages(
            bookUrl,
            1,
            listOf(existingUrl, newUrl, newUrl, badUrl),
        ) { url ->
            when (url) {
                newUrl -> validJpeg()
                else -> "<html>err</html>".toByteArray()
            }
        }
        assertEquals(ChapterImageSaveReport(chapterFound = true, saved = 1, skipped = 1, failed = 1), report)

        val missing = ChapterCacheStore(repo, files).saveChapterImages(
            bookUrl,
            999,
            listOf(newUrl),
        ) { validJpeg() }
        assertEquals(ChapterImageSaveReport(chapterFound = false), missing)
    }

    private fun validJpeg(): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)

    @Test
    fun `a missing chapter row is ignored instead of failing the read`() = runTest {
        val repo = FakeChapterCacheRepository(chapter.copy(idx = 2))
        val files = LocalDownloadFileStore(temp.newFolder("downloads"))

        ChapterCacheStore(repo, files).saveText(bookUrl, 1, "<p>hello</p>")

        assertEquals(0, repo.bodySaves)
        assertNull(repo.bodies[11])
    }
}
