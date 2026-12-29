package dev.mirutime.feature.reader.ui.manga

import android.os.Build
import dev.mirutime.core.log.MiruLog
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Hard cap on bytes read from one page; anything larger stays on the static path. */
private const val MAX_PROBE_BYTES = 16 * 1024 * 1024

internal enum class AnimatedProbeResult { Animated, Static, Invalid }

/**
 * Detects animated GIF/WebP page files from their container blocks without
 * decoding pixels. Only headers and the blocks up to the second GIF frame or
 * the WebP animation chunks are read. IO errors and malformed files fall back
 * to the static tiled path.
 */
internal object AnimatedImageProbe {
    suspend fun isAnimated(file: File): Boolean = withContext(Dispatchers.IO) {
        val result = try {
            BufferedInputStream(FileInputStream(file)).use { stream ->
                probe(stream, MAX_PROBE_BYTES, allowAnimatedWebp = Build.VERSION.SDK_INT >= 28)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            MiruLog.d(
                "MangaPage",
                "event=animated-probe-error id=${MiruLog.idHash(file.absolutePath)} error=${error::class.simpleName}",
            )
            return@withContext false
        }
        if (result == AnimatedProbeResult.Invalid) {
            MiruLog.d("MangaPage", "event=animated-probe-invalid id=${MiruLog.idHash(file.absolutePath)}")
        }
        result == AnimatedProbeResult.Animated
    }

    internal fun probe(
        input: InputStream,
        limit: Int = MAX_PROBE_BYTES,
        allowAnimatedWebp: Boolean = true,
    ): AnimatedProbeResult {
        val bounded = BoundedInput(input, limit)
        val magic = ByteArray(4)
        if (!bounded.readExact(magic)) return AnimatedProbeResult.Invalid
        return when {
            magic.matchesAscii("GIF8") -> parseGif(bounded)
            magic.matchesAscii("RIFF") -> parseWebp(bounded, allowAnimatedWebp)
            else -> AnimatedProbeResult.Static
        }
    }

    internal fun probeBytes(
        bytes: ByteArray,
        allowAnimatedWebp: Boolean = true,
    ): AnimatedProbeResult = probe(ByteArrayInputStream(bytes), bytes.size, allowAnimatedWebp)
}

private class BoundedInput(private val source: InputStream, private val limit: Int) {
    private val scratch = ByteArray(4096)
    private var consumed = 0

    fun readByte(): Int {
        if (consumed >= limit) return -1
        val value = source.read()
        if (value < 0) return -1
        consumed++
        return value
    }

    fun readExact(target: ByteArray): Boolean {
        var offset = 0
        while (offset < target.size) {
            if (consumed >= limit) return false
            val chunk = minOf(target.size - offset, limit - consumed)
            val read = source.read(target, offset, chunk)
            if (read < 0) return false
            offset += read
            consumed += read
        }
        return true
    }

    fun skip(count: Long): Boolean {
        var remaining = count
        while (remaining > 0L) {
            if (consumed >= limit) return false
            val chunk = minOf(remaining, (limit - consumed).toLong(), scratch.size.toLong()).toInt()
            val read = source.read(scratch, 0, chunk)
            if (read < 0) return false
            consumed += read
            remaining -= read
        }
        return true
    }
}

private fun parseGif(input: BoundedInput): AnimatedProbeResult {
    val version = ByteArray(2)
    if (!input.readExact(version)) return AnimatedProbeResult.Invalid
    val major = version[0]
    if (!(major == '7'.code.toByte() || major == '9'.code.toByte()) || version[1] != 'a'.code.toByte()) {
        return AnimatedProbeResult.Invalid
    }
    val lsd = ByteArray(7)
    if (!input.readExact(lsd)) return AnimatedProbeResult.Invalid
    val packed = lsd[4].toInt() and 0xFF
    if ((packed and 0x80) != 0 && !input.skip(colorTableBytes(packed).toLong())) {
        return AnimatedProbeResult.Invalid
    }
    var frames = 0
    while (true) {
        val marker = input.readByte()
        if (marker < 0) return AnimatedProbeResult.Invalid
        when (marker) {
            0x3B -> return if (frames >= 2) AnimatedProbeResult.Animated else AnimatedProbeResult.Static
            0x21 -> {
                // Extension: label byte, then data sub-blocks until a zero length.
                if (input.readByte() < 0) return AnimatedProbeResult.Invalid
                if (!skipSubBlocks(input)) return AnimatedProbeResult.Invalid
            }
            0x2C -> {
                // Image descriptor (9 bytes), optional local colour table,
                // LZW minimum code size, then the LZW data sub-blocks.
                val descriptor = ByteArray(9)
                if (!input.readExact(descriptor)) return AnimatedProbeResult.Invalid
                val imagePacked = descriptor[8].toInt() and 0xFF
                if ((imagePacked and 0x80) != 0 && !input.skip(colorTableBytes(imagePacked).toLong())) {
                    return AnimatedProbeResult.Invalid
                }
                if (input.readByte() < 0) return AnimatedProbeResult.Invalid
                if (!skipSubBlocks(input)) return AnimatedProbeResult.Invalid
                frames++
                if (frames >= 2) return AnimatedProbeResult.Animated
            }
            else -> return AnimatedProbeResult.Invalid
        }
    }
}

private fun colorTableBytes(packed: Int): Int = 3 * (1 shl ((packed and 0x07) + 1))

private fun skipSubBlocks(input: BoundedInput): Boolean {
    while (true) {
        val size = input.readByte()
        if (size < 0) return false
        if (size == 0) return true
        if (!input.skip(size.toLong())) return false
    }
}

private fun parseWebp(input: BoundedInput, allowAnimatedWebp: Boolean): AnimatedProbeResult {
    val rest = ByteArray(8)
    if (!input.readExact(rest)) return AnimatedProbeResult.Invalid
    if (!rest.matchesAscii("WEBP", offset = 4)) return AnimatedProbeResult.Static
    val riffSize = leUInt(rest, 0)
    if (riffSize <= 4L) return AnimatedProbeResult.Invalid
    var remaining = riffSize - 4L
    val header = ByteArray(8)
    while (remaining > 0L) {
        if (remaining < 8L) {
            // RIFF chunks are word-aligned; a single trailing pad byte is legal.
            return if (remaining == 1L && input.skip(1L)) {
                AnimatedProbeResult.Static
            } else {
                AnimatedProbeResult.Invalid
            }
        }
        if (!input.readExact(header)) return AnimatedProbeResult.Invalid
        val chunkSize = leUInt(header, 4)
        val padded = chunkSize + (chunkSize and 1L)
        if (chunkSize > Int.MAX_VALUE.toLong() || padded > remaining - 8L) {
            return AnimatedProbeResult.Invalid
        }
        when (String(header, 0, 4, Charsets.US_ASCII)) {
            "VP8X" -> {
                if (chunkSize < 1L) return AnimatedProbeResult.Invalid
                val flags = input.readByte()
                if (flags < 0) return AnimatedProbeResult.Invalid
                // VP8X flag bit 1 marks an animated WebP; without it the file
                // is static and skipping its (possibly huge) payload would be
                // wasted disk IO on every translated WebP page.
                val animated = (flags and 0x02) != 0
                return if (animated && allowAnimatedWebp) {
                    AnimatedProbeResult.Animated
                } else {
                    AnimatedProbeResult.Static
                }
            }
            "ANIM", "ANMF" -> return if (allowAnimatedWebp) {
                AnimatedProbeResult.Animated
            } else {
                AnimatedProbeResult.Static
            }
            // Simple (non-animated) WebP carries one top-level image chunk.
            "VP8 ", "VP8L" -> return AnimatedProbeResult.Static
            else -> if (!input.skip(padded)) return AnimatedProbeResult.Invalid
        }
        remaining -= 8L + padded
    }
    return AnimatedProbeResult.Static
}

private fun leUInt(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFF) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFF) shl 24)

private fun ByteArray.matchesAscii(text: String, offset: Int = 0): Boolean {
    if (size < offset + text.length) return false
    for (index in text.indices) {
        if (this[offset + index] != text[index].code.toByte()) return false
    }
    return true
}
