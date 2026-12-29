package dev.mirutime.app.features.downloads.data

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadDelayTest {
    @Test
    fun `zero and negative bases have no delay`() {
        val random = Random(42)
        assertEquals(0L, jitteredDelayMs(0L, random = random))
        assertEquals(0L, jitteredDelayMs(-2_000L, random = random))
    }

    @Test
    fun `jitter stays between base and base plus a quarter by default`() {
        val random = Random(1234)
        val base = 2_000L
        repeat(200) {
            val delay = jitteredDelayMs(base, random = random)
            assertTrue(delay in base..(base + base / 4))
        }
    }

    @Test
    fun `zero percent jitter returns the exact base`() {
        val random = Random(42)
        repeat(50) {
            assertEquals(2_000L, jitteredDelayMs(2_000L, jitterPercent = 0, random = random))
        }
    }

    @Test
    fun `fifty percent jitter stays between base and one and a half base`() {
        val random = Random(42)
        val base = 4_000L
        val samples = (1..100).map {
            jitteredDelayMs(base, jitterPercent = 50, random = random)
        }
        assertTrue(samples.all { it in base..(base + base / 2) })
        assertTrue(samples.toSet().size > 1)
    }

    @Test
    fun `jitter percent is clamped to zero and fifty`() {
        val random = Random(42)
        assertEquals(
            2_000L,
            jitteredDelayMs(2_000L, jitterPercent = -10, random = random),
        )
        repeat(50) {
            val delay = jitteredDelayMs(2_000L, jitterPercent = 500, random = random)
            assertTrue(delay in 2_000L..3_000L)
        }
    }

    @Test
    fun `small bases stay within bounds and do not throw`() {
        val random = Random(7)
        for (base in 1L..10L) {
            repeat(50) {
                val delay = jitteredDelayMs(base, random = random)
                assertTrue(delay in base..(base + base / 4))
            }
        }
    }

    @Test
    fun `jitter values vary across draws`() {
        val random = Random(99)
        val base = 10_000L
        val samples = (1..50).map { jitteredDelayMs(base, random = random) }.toSet()
        assertTrue(samples.size > 1)
        assertTrue(samples.all { it in base..(base + base / 4) })
    }

    @Test
    fun `effective delay inherits the global value when there is no override`() {
        val random = Random(42)
        repeat(50) {
            val delay = effectiveDelayMs(
                overrideMs = null,
                globalMs = 2_000,
                jitterPercent = 25,
                random = random,
            )
            assertTrue(delay in 2_000L..2_500L)
        }
        assertEquals(
            0L,
            effectiveDelayMs(overrideMs = null, globalMs = 0, jitterPercent = 25),
        )
    }

    @Test
    fun `effective delay uses a positive override instead of the global value`() {
        val random = Random(42)
        repeat(50) {
            val delay = effectiveDelayMs(
                overrideMs = 4_000,
                globalMs = 2_000,
                jitterPercent = 25,
                random = random,
            )
            assertTrue(delay in 4_000L..5_000L)
        }
    }

    @Test
    fun `effective delay applies the given jitter percent to the chosen base`() {
        val random = Random(42)
        repeat(50) {
            val delay = effectiveDelayMs(
                overrideMs = 4_000,
                globalMs = 2_000,
                jitterPercent = 0,
                random = random,
            )
            assertEquals(4_000L, delay)
        }
        repeat(50) {
            val delay = effectiveDelayMs(
                overrideMs = null,
                globalMs = 2_000,
                jitterPercent = 50,
                random = random,
            )
            assertTrue(delay in 2_000L..3_000L)
        }
    }

    @Test
    fun `explicit zero override disables the delay even when the global one is on`() {
        assertEquals(
            0L,
            effectiveDelayMs(overrideMs = 0, globalMs = 2_000, jitterPercent = 25),
        )
        assertEquals(
            0L,
            effectiveDelayMs(overrideMs = -500, globalMs = 2_000, jitterPercent = 25),
        )
    }
}
