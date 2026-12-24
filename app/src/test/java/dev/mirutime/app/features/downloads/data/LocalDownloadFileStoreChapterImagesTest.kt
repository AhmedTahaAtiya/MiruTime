package dev.mirutime.app.features.downloads.data

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalDownloadFileStoreChapterImagesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `chapter images write read invalidate and delete with chapter and book`() {
        val root = temp.newFolder("downloads")
        val store = LocalDownloadFileStore(root)
        val url = "https://cdn.example/art/1.jpg?token=abc"
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

        val storedPath = store.writeChapterImage(1L, 11L, url, bytes)
        assertNotNull(storedPath)
        assertArrayEquals(bytes, store.readChapterImage(1L, 11L, url))
        assertArrayEquals(bytes, store.readChapterImageForBook(1L, url))
        assertNotNull(store.findChapterImageByUrl(url))
        assertEquals(1L to 11L, store.chapterTargetForUrl(url))

        // Cold store instance still finds saved image for EPUB export.
        val cold = LocalDownloadFileStore(root)
        assertNull(cold.findChapterImageByUrl(url))
        assertNull(cold.chapterTargetForUrl(url))
        assertArrayEquals(bytes, cold.readChapterImageForBook(1L, url))
        assertNotNull(cold.findChapterImageByUrl(url))
        cold.registerChapterImages(1L, 11L, listOf(url))
        assertEquals(1L to 11L, cold.chapterTargetForUrl(url))

        // Invalidate deletes file but keeps target mapping so refetch writes back.
        store.invalidateChapterImageByUrl(url)
        assertNull(store.findChapterImageByUrl(url))
        assertNull(store.readChapterImage(1L, 11L, url))
        assertEquals(1L to 11L, store.chapterTargetForUrl(url))

        // Delete chapter removes sibling _images directory and prunes index.
        store.writeChapterImage(1L, 11L, url, bytes)
        store.writeText(1L, 11L, "<p>hi</p>")
        val imgDir = File(root, "text/1/11_images")
        assertTrue(imgDir.isDirectory)
        store.deleteChapterFiles(1L, 11L)
        assertFalse(imgDir.exists())
        assertNull(store.chapterTargetForUrl(url))

        // Delete book removes text/<bookId> including any chapter images.
        store.writeChapterImage(2L, 22L, url, bytes)
        store.deleteBookFiles(2L)
        assertFalse(File(root, "text/2").exists())
        assertNull(store.readChapterImageForBook(2L, url))
    }

    @Test
    fun `writeChapterImageIfRegistered refuses unregistered or deleted targets`() {
        val root = temp.newFolder("downloads")
        val store = LocalDownloadFileStore(root)
        val url = "https://cdn.example/art/2.jpg"
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val imgDir = File(root, "text/3/33_images")

        assertNull(store.writeChapterImageIfRegistered(3L, 33L, url, bytes))
        assertFalse(imgDir.exists())

        store.registerChapterImages(3L, 33L, listOf(url))
        assertNotNull(store.writeChapterImageIfRegistered(3L, 33L, url, bytes))
        assertTrue(imgDir.isDirectory)

        store.deleteChapterFiles(3L, 33L)
        assertFalse(imgDir.exists())
        assertNull(store.writeChapterImageIfRegistered(3L, 33L, url, bytes))
        assertFalse(imgDir.exists())

        store.registerChapterImages(3L, 33L, listOf(url))
        store.clearChapterImageIndex()
        assertNull(store.writeChapterImageIfRegistered(3L, 33L, url, bytes))
        assertFalse(imgDir.exists())
    }

    @Test
    fun `restored body path resolves writes and cleans up sibling images dir`() {
        val root = temp.newFolder("downloads")
        val store = LocalDownloadFileStore(root)
        val body = File(root, "bodies/deadbeef.html").apply {
            parentFile?.mkdirs()
            writeText("<p><img src=\"https://cdn.example/restored.jpg\"/></p>")
        }
        val imgDir = File(root, "bodies/deadbeef_images").apply { mkdirs() }
        val existingUrl = "https://cdn.example/restored.jpg"
        val fetchedUrl = "https://cdn.example/late.jpg"
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 7)
        val lateBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 8)
        val sha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(existingUrl.toByteArray())
            .joinToString("") { "%02x".format(it) }
        File(imgDir, "$sha.jpg").writeBytes(bytes)

        store.registerChapterImages(9L, 99L, listOf(existingUrl, fetchedUrl), body.absolutePath)

        assertEquals(File(imgDir, "$sha.jpg").canonicalPath, store.findChapterImageByUrl(existingUrl)?.canonicalPath)
        assertArrayEquals(bytes, store.readChapterImageForBook(9L, existingUrl))
        assertArrayEquals(bytes, store.readChapterImage(9L, 99L, existingUrl))

        val writtenPath = store.writeChapterImageIfRegistered(9L, 99L, fetchedUrl, lateBytes)
        assertNotNull(writtenPath)
        assertEquals(imgDir.canonicalPath, File(writtenPath!!).parentFile?.canonicalPath)
        assertArrayEquals(lateBytes, store.readChapterImageForBook(9L, fetchedUrl))

        store.deleteChapterFiles(9L, 99L, body.absolutePath)
        assertFalse(body.exists())
        assertFalse(imgDir.exists())
        assertNull(store.findChapterImageByUrl(existingUrl))
        assertNull(store.findChapterImageByUrl(fetchedUrl))
    }

    @Test
    fun `deleteBookFiles deletes recorded restored body images and register clears stale dir`() {
        val root = temp.newFolder("downloads")
        val store = LocalDownloadFileStore(root)
        val body = File(root, "bodies/cafebabe.html").apply {
            parentFile?.mkdirs()
            writeText("<p>hi</p>")
        }
        val restoredDir = File(root, "bodies/cafebabe_images").apply { mkdirs() }
        val url = "https://cdn.example/restored2.jpg"
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2)

        store.registerChapterImages(5L, 55L, listOf(url), body.absolutePath)
        assertNotNull(store.writeChapterImageIfRegistered(5L, 55L, url, bytes))
        assertTrue(restoredDir.isDirectory)

        // Transitioning back to default downloads/text/<bookId>/<chapterId>.html clears recorded dir.
        val defaultBody = File(root, "text/5/55.html").apply {
            parentFile?.mkdirs()
            writeText("<p>fresh</p>")
        }
        store.registerChapterImages(5L, 55L, listOf(url), defaultBody.absolutePath)
        val newWritten = store.writeChapterImageIfRegistered(5L, 55L, url, bytes)
        assertEquals(File(root, "text/5/55_images").canonicalPath, File(newWritten!!).parentFile?.canonicalPath)

        // Re-record restored dir and verify deleteBookFiles removes it from disk too.
        store.registerChapterImages(5L, 55L, listOf(url), body.absolutePath)
        store.deleteBookFiles(5L)
        assertFalse(restoredDir.exists())
        assertFalse(File(root, "text/5").exists())
        assertNull(store.chapterTargetForUrl(url))
    }

    @Test
    fun `lru eviction drops least recently used target and traversal is rejected`() {
        val root = temp.newFolder("downloads")
        val store = LocalDownloadFileStore(root)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 1)

        // Register 4000 URLs, touch url0 so it becomes MRU, then add url4000 -> url1 evicted, url0 kept.
        val urls = (0 until 4_000).map { "https://cdn.example/$it.jpg" }
        store.registerChapterImages(1L, 10L, urls)
        assertEquals(1L to 10L, store.chapterTargetForUrl(urls[0]))
        store.registerChapterImages(1L, 10L, listOf("https://cdn.example/4000.jpg"))

        assertEquals(1L to 10L, store.chapterTargetForUrl(urls[0]))
        assertNull(store.chapterTargetForUrl(urls[1]))
        assertEquals(1L to 10L, store.chapterTargetForUrl("https://cdn.example/4000.jpg"))

        // Root itself and parent traversal must be rejected.
        assertFalse(store.textExists(root.absolutePath))
        assertFalse(store.textExists(File(root, "../escape.html").absolutePath))

        // hasValidChapterImage checks magic bytes only.
        store.writeChapterImage(2L, 20L, "https://cdn.example/ok.jpg", jpeg)
        store.writeChapterImage(2L, 20L, "https://cdn.example/bad.jpg", "<html>x</html>".toByteArray())
        assertTrue(store.hasValidChapterImage(2L, 20L, "https://cdn.example/ok.jpg"))
        assertFalse(store.hasValidChapterImage(2L, 20L, "https://cdn.example/bad.jpg"))
    }
}
