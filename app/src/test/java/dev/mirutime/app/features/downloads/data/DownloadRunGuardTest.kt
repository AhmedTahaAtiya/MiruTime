package dev.mirutime.app.features.downloads.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRunGuardTest {
    private fun guard(vararg tokens: String): DownloadRunGuard {
        val remaining = ArrayDeque(tokens.toList())
        return DownloadRunGuard { remaining.removeFirstOrNull() ?: error("no token left") }
    }

    @Test
    fun `start passes a fresh token and retries keep it`() {
        val guard = guard("t1")
        var started: String? = null
        guard.start(1) { started = it }
        assertEquals("t1", started)

        var retried: String? = null
        assertTrue(guard.retry(1, "t1") { retried = it })
        assertEquals("t1", retried)
    }

    @Test
    fun `cancel blocks a late retry from the cancelled run`() {
        val guard = guard("t1")
        var cancelled = 0
        guard.start(1) {}
        guard.cancel(1) { cancelled++ }

        var retried = false
        assertFalse(guard.retry(1, "t1") { retried = true })
        assertFalse(retried)
        assertEquals(1, cancelled)
    }

    @Test
    fun `new start supersedes the old token and clears cancellation`() {
        val guard = guard("t1", "t2")
        guard.start(1) {}
        guard.cancel(1) {}
        var active: String? = null
        guard.start(1) { active = it }
        assertEquals("t2", active)

        assertFalse(guard.retry(1, "t1") {})
        var retried: String? = null
        assertTrue(guard.retry(1, "t2") { retried = it })
        assertEquals("t2", retried)
    }

    @Test
    fun `work resumed after process death adopts its persisted token`() {
        val guard = guard()
        var retried: String? = null
        assertTrue(guard.retry(7, "persisted") { retried = it })
        assertEquals("persisted", retried)

        var second: String? = null
        assertTrue(guard.retry(7, "persisted") { second = it })
        assertEquals("persisted", second)
        assertFalse(guard.retry(7, "other") {})
    }

    @Test
    fun `tokenless legacy work receives a generated token`() {
        val guard = guard("generated", "generated-2")
        var retried: String? = null
        assertTrue(guard.retry(9, "") { retried = it })
        assertEquals("generated", retried)

        var nullToken: String? = null
        assertTrue(guard.retry(10, null) { nullToken = it })
        assertEquals("generated-2", nullToken)

        guard.cancel(9) {}
        assertFalse(guard.retry(9, "generated") {})
    }

    @Test
    fun `callbacks run under the same lock as token transitions`() {
        val guard = DownloadRunGuard { "t1" }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)

        val starter = thread {
            guard.start(1) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val canceller = thread {
            guard.cancel(1) { cancelled.countDown() }
        }

        assertFalse(cancelled.await(150, TimeUnit.MILLISECONDS))
        release.countDown()
        starter.join(2_000)
        canceller.join(2_000)
        assertTrue(cancelled.await(1, TimeUnit.SECONDS))
    }
}
