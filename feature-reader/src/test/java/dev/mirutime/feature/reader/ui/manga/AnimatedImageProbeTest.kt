package dev.mirutime.feature.reader.ui.manga

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimatedImageProbeTest {

    @Test
    fun gifSingleFrameIsStatic() {
        assertEquals(AnimatedProbeResult.Static, AnimatedImageProbe.probeBytes(gifBytes(frames = 1)))
    }

    @Test
    fun gifTwoFramesIsAnimated() {
        assertEquals(AnimatedProbeResult.Animated, AnimatedImageProbe.probeBytes(gifBytes(frames = 2)))
    }

    @Test
    fun gifWithGlobalColorTableIsAnimated() {
        assertEquals(
            AnimatedProbeResult.Animated,
            AnimatedImageProbe.probeBytes(gifBytes(frames = 2, withGlobalColorTable = true)),
        )
    }

    @Test
    fun gifTrailerWithoutFramesIsStatic() {
        val bytes = "GIF89a".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(1, 0, 1, 0, 0, 0, 0, 0x3B)
        assertEquals(AnimatedProbeResult.Static, AnimatedImageProbe.probeBytes(bytes))
    }

    @Test
    fun gifTruncatedInSecondFrameIsInvalid() {
        val full = gifBytes(frames = 2)
        val truncated = full.copyOf(full.size - 6)
        assertEquals(AnimatedProbeResult.Invalid, AnimatedImageProbe.probeBytes(truncated))
    }

    @Test
    fun gifBrokenBlockMarkerIsInvalid() {
        val bytes = gifBytes(frames = 1)
        // Header (6) + LSD (7) + extension (8) = 21; the image descriptor marker follows.
        bytes[21] = 0x99.toByte()
        assertEquals(AnimatedProbeResult.Invalid, AnimatedImageProbe.probeBytes(bytes))
    }

    @Test
    fun gifBadVersionIsInvalid() {
        val bytes = gifBytes(frames = 1)
        // Header "GIF89a": byte 4 is the version digit, not the magic.
        bytes[4] = 'X'.code.toByte()
        assertEquals(AnimatedProbeResult.Invalid, AnimatedImageProbe.probeBytes(bytes))
    }

    @Test
    fun gif87aTwoFramesIsAnimated() {
        assertEquals(
            AnimatedProbeResult.Animated,
            AnimatedImageProbe.probeBytes(gifBytes(frames = 2, header = "GIF87a")),
        )
    }

    @Test
    fun gifWithLocalColorTableIsAnimated() {
        assertEquals(
            AnimatedProbeResult.Animated,
            AnimatedImageProbe.probeBytes(gifBytes(frames = 2, withLocalColorTable = true)),
        )
    }

    @Test
    fun gifMultiSubBlockExtensionIsSkipped() {
        val netscape = byteArrayOf(0x21, 0xFF.toByte(), 0x0B) +
            "NETSCAPE2.0".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0x03, 0x01, 0x00, 0x00, 0x00)
        assertEquals(
            AnimatedProbeResult.Animated,
            AnimatedImageProbe.probeBytes(gifBytes(frames = 2, extraExtension = netscape)),
        )
    }

    @Test
    fun gifAnimatedStaysAnimatedWithoutAnimatedWebpSupport() {
        assertEquals(
            AnimatedProbeResult.Animated,
            AnimatedImageProbe.probeBytes(gifBytes(frames = 2), allowAnimatedWebp = false),
        )
    }

    @Test
    fun webpStaticChunkIsStatic() {
        val bytes = rippleWebp("VP8 " to ByteArray(4))
        assertEquals(AnimatedProbeResult.Static, AnimatedImageProbe.probeBytes(bytes))
    }

    @Test
    fun webpVp8xAnimationFlagIsAnimated() {
        val flags = byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals(AnimatedProbeResult.Animated, AnimatedImageProbe.probeBytes(rippleWebp("VP8X" to flags)))
    }

    @Test
    fun webpVp8xWithoutAnimationFlagIsStatic() {
        val flags = byteArrayOf(0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals(AnimatedProbeResult.Static, AnimatedImageProbe.probeBytes(rippleWebp("VP8X" to flags)))
    }

    @Test
    fun webpAnimChunkIsAnimated() {
        assertEquals(
            AnimatedProbeResult.Animated,
            AnimatedImageProbe.probeBytes(rippleWebp("ANIM" to ByteArray(6))),
        )
    }

    @Test
    fun webpAnmfChunkIsAnimated() {
        assertEquals(
            AnimatedProbeResult.Animated,
            AnimatedImageProbe.probeBytes(rippleWebp("ANMF" to ByteArray(8))),
        )
    }

    @Test
    fun webpOddChunkPaddingIsHandled() {
        val bytes = rippleWebp("JUNK" to ByteArray(3), "ANIM" to ByteArray(6))
        assertEquals(AnimatedProbeResult.Animated, AnimatedImageProbe.probeBytes(bytes))
    }

    @Test
    fun webpTruncatedHeaderIsInvalid() {
        val full = rippleWebp("VP8 " to ByteArray(8))
        // Cuts inside the chunk header, before the payload type is even read.
        assertEquals(AnimatedProbeResult.Invalid, AnimatedImageProbe.probeBytes(full.copyOf(16)))
    }

    @Test
    fun webpTruncatedPayloadStaysStatic() {
        val full = rippleWebp("VP8 " to ByteArray(8))
        assertEquals(AnimatedProbeResult.Static, AnimatedImageProbe.probeBytes(full.copyOf(full.size - 3)))
    }

    @Test
    fun webpStaticDoesNotReadPayload() {
        val bytes = rippleWebp("VP8 " to ByteArray(50_000) { 1 })
        val counting = CountingInputStream(bytes.inputStream())
        assertEquals(
            AnimatedProbeResult.Static,
            AnimatedImageProbe.probe(counting, limit = bytes.size),
        )
        assertTrue("read ${counting.read} bytes", counting.read <= 24)
    }

    @Test
    fun webpStaticExtendedDoesNotReadPayload() {
        val flags = byteArrayOf(0x10) + ByteArray(50_000)
        val bytes = rippleWebp("VP8X" to flags)
        val counting = CountingInputStream(bytes.inputStream())
        assertEquals(
            AnimatedProbeResult.Static,
            AnimatedImageProbe.probe(counting, limit = bytes.size),
        )
        assertTrue("read ${counting.read} bytes", counting.read <= 24)
    }

    @Test
    fun webpAnimatedIsStaticWithoutAnimatedWebpSupport() {
        val vp8x = rippleWebp("VP8X" to byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0))
        val anim = rippleWebp("ANIM" to ByteArray(6))
        assertEquals(
            AnimatedProbeResult.Static,
            AnimatedImageProbe.probeBytes(vp8x, allowAnimatedWebp = false),
        )
        assertEquals(
            AnimatedProbeResult.Static,
            AnimatedImageProbe.probeBytes(anim, allowAnimatedWebp = false),
        )
    }

    @Test
    fun otherFormatsAreStatic() {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)
        assertEquals(AnimatedProbeResult.Static, AnimatedImageProbe.probeBytes(png))
        assertEquals(AnimatedProbeResult.Static, AnimatedImageProbe.probeBytes("RIFF".toByteArray() + ByteArray(20)))
    }

    @Test
    fun shortInputIsInvalid() {
        assertEquals(AnimatedProbeResult.Invalid, AnimatedImageProbe.probeBytes(byteArrayOf(1, 2, 3)))
        assertEquals(AnimatedProbeResult.Invalid, AnimatedImageProbe.probeBytes(ByteArray(0)))
    }

    @Test
    fun limitStopsReadingAndRejects() {
        val gif = gifBytes(frames = 2)
        val counting = CountingInputStream(gif.inputStream())
        val result = AnimatedImageProbe.probe(counting, limit = 20)
        assertEquals(AnimatedProbeResult.Invalid, result)
        assertTrue("read ${counting.read} bytes", counting.read <= 20)
    }

    @Test
    fun fileProbeAndMissingFile() = runBlocking {
        val animated = File.createTempFile("miru-animated", ".gif").apply { writeBytes(gifBytes(frames = 2)) }
        val still = File.createTempFile("miru-still", ".gif").apply { writeBytes(gifBytes(frames = 1)) }
        try {
            assertTrue(AnimatedImageProbe.isAnimated(animated))
            assertFalse(AnimatedImageProbe.isAnimated(still))
        } finally {
            animated.delete()
            still.delete()
        }
        val missing = File(animated.absolutePath + ".missing")
        assertFalse(missing.exists())
        assertFalse(AnimatedImageProbe.isAnimated(missing))
    }

    private fun gifBytes(
        frames: Int,
        withGlobalColorTable: Boolean = false,
        withLocalColorTable: Boolean = false,
        header: String = "GIF89a",
        extraExtension: ByteArray? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(1, 0, 1, 0, if (withGlobalColorTable) 0x80.toByte() else 0, 0, 0))
        if (withGlobalColorTable) out.write(ByteArray(6))
        if (extraExtension != null) out.write(extraExtension)
        // Graphic control extension: 21 F9 04 <4 bytes> 00.
        out.write(byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0, 0, 0, 0, 0))
        repeat(frames) {
            out.write(0x2C)
            // Descriptor: left/top/width/height (2 LE each), packed.
            out.write(byteArrayOf(0, 0, 0, 0, 1, 0, 1, 0, if (withLocalColorTable) 0x80.toByte() else 0))
            if (withLocalColorTable) out.write(ByteArray(6))
            out.write(0x02) // LZW minimum code size.
            // One data sub-block (2 bytes) then the zero terminator.
            out.write(byteArrayOf(0x02, 0x4C, 0x01, 0x00))
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    private fun rippleWebp(vararg chunks: Pair<String, ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        for ((fourcc, payload) in chunks) {
            body.write(fourcc.toByteArray(Charsets.US_ASCII))
            body.write(le32(payload.size))
            body.write(payload)
            if (payload.size % 2 == 1) body.write(0)
        }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(le32(bodyBytes.size))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun le32(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte(),
    )

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var read: Int = 0
            private set

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) read++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) read += count
            return count
        }
    }
}
