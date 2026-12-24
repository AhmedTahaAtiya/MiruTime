package dev.mirutime.app.features.book.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageFailureTest {
    @Test
    fun `success has no failure`() {
        assertNull(pageFailureFor(200))
        assertNull(pageFailureFor(206))
    }

    @Test
    fun `auth and cloudflare responses pause the source`() {
        assertEquals(ChapterFailureKind.AUTH_REQUIRED, pageFailureFor(401)?.kind)
        assertEquals(ChapterFailureKind.AUTH_REQUIRED, pageFailureFor(403)?.kind)
        assertEquals(ChapterFailureKind.RATE_LIMITED, pageFailureFor(429)?.kind)
    }

    @Test
    fun `not found is terminal`() {
        assertEquals(ChapterFailureKind.NOT_FOUND, pageFailureFor(404)?.kind)
        assertEquals(false, pageFailureFor(404)?.retryable)
    }

    @Test
    fun `transport and server responses are retryable`() {
        assertTrue(pageFailureFor(0)!!.retryable)
        assertTrue(pageFailureFor(503)!!.retryable)
        assertEquals(ChapterFailureKind.NETWORK, pageFailureFor(503)?.kind)
    }

    @Test
    fun `an empty successful body is retried, never stored`() {
        assertEquals(
            ChapterFailureKind.NETWORK,
            runCatching { pageBytesFor(200, ByteArray(0)) }.exceptionOrNull()
                ?.let { (it as ChapterDownloadException).kind },
        )
        assertEquals(
            ChapterFailureKind.NETWORK,
            runCatching { pageBytesFor(204, null) }.exceptionOrNull()
                ?.let { (it as ChapterDownloadException).kind },
        )
        assertEquals(
            ChapterFailureKind.NETWORK,
            runCatching { pageBytesFor(200, "<html>cf</html>".toByteArray()) }.exceptionOrNull()
                ?.let { (it as ChapterDownloadException).kind },
        )
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals(jpeg.size, pageBytesFor(200, jpeg).size)
        // Strict 14-byte BMP header accepted; plain ASCII "BM..." rejected.
        val validBmp = byteArrayOf(
            0x42, 0x4D,
            0x36, 0x00, 0x00, 0x00, // bfSize = 54
            0x00, 0x00, 0x00, 0x00, // reserved
            0x36, 0x00, 0x00, 0x00, // bfOffBits = 54
        )
        assertEquals(validBmp.size, pageBytesFor(200, validBmp).size)
        assertEquals(
            ChapterFailureKind.NETWORK,
            runCatching { pageBytesFor(200, "BMhello world, not a bitmap".toByteArray()) }
                .exceptionOrNull()
                ?.let { (it as ChapterDownloadException).kind },
        )
    }
}
