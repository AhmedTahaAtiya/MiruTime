package dev.mirutime.feature.tts

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsImageSignalTest {

    @Test
    fun `signal is allowed only outside the visible foreground screen`() {
        val cases = listOf(
            Triple(true, true, false) to false,
            Triple(true, true, true) to true,
            Triple(true, false, false) to true,
            Triple(true, false, true) to true,
            Triple(false, true, false) to true,
            Triple(false, true, true) to true,
            Triple(false, false, false) to true,
            Triple(false, false, true) to true,
        )
        cases.forEach { (input, expected) ->
            val (foreground, interactive, locked) = input
            assertEquals(
                "foreground=$foreground interactive=$interactive locked=$locked",
                expected,
                ttsImageSignalAllowed(foreground, interactive, locked),
            )
        }
        assertFalse(ttsImageSignalAllowed(appForeground = true, screenInteractive = true, keyguardLocked = false))
    }

    @Test
    fun `pcm tone has expected length amplitude and faded edges`() {
        val sampleRate = 44_100
        val durationMs = 140
        val pcm = imageSignalPcm(sampleRate, durationMs)

        assertEquals(sampleRate * durationMs / 1000, pcm.size)
        val ceiling = Short.MAX_VALUE * 0.12
        assertTrue(pcm.all { abs(it.toInt()) <= ceiling })
        assertTrue(pcm.maxOf { abs(it.toInt()) } > Short.MAX_VALUE * 0.05)
        assertEquals(0, pcm.first().toInt())
        assertEquals(0, pcm.last().toInt())
    }

    @Test
    fun `pcm respects custom sample rate and rejects invalid duration`() {
        assertEquals(400, imageSignalPcm(sampleRate = 8_000, durationMs = 50).size)
        assertTrue(imageSignalPcm(sampleRate = 44_100, durationMs = 0).isEmpty())
        assertTrue(imageSignalPcm(sampleRate = 0, durationMs = 140).isEmpty())
    }
}
