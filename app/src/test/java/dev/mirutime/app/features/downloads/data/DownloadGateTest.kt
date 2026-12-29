package dev.mirutime.app.features.downloads.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadGateTest {
    @Test
    fun `second book waits until the first releases the gate`() = runTest {
        val gate = DownloadGate()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val first = launch {
            gate.withBookTurn {
                events += "first-start"
                entered.complete(Unit)
                release.await()
                events += "first-end"
            }
        }
        entered.await()
        val second = launch {
            gate.withBookTurn { events += "second-start" }
        }
        runCurrent()

        assertEquals(listOf("first-start"), events)

        release.complete(Unit)
        first.join()
        second.join()

        assertEquals(listOf("first-start", "first-end", "second-start"), events)
    }

    @Test
    fun `cancelling a waiting book leaves the gate to the holder`() = runTest {
        val gate = DownloadGate()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var secondRan = false
        val first = launch {
            gate.withBookTurn {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val second = launch {
            gate.withBookTurn { secondRan = true }
        }
        runCurrent()
        second.cancel()
        second.join()
        assertFalse(second.isActive)
        assertFalse(secondRan)

        val third = async { gate.withBookTurn { "third" } }
        runCurrent()
        assertFalse(third.isCompleted)
        release.complete(Unit)
        first.join()

        assertEquals("third", third.await())
        assertFalse(secondRan)
    }

    @Test
    fun `exception inside the holder releases the lock for the next caller`() = runTest {
        val gate = DownloadGate()
        val started = CompletableDeferred<Unit>()
        val holder = async {
            runCatching {
                gate.withBookTurn {
                    started.complete(Unit)
                    error("boom")
                }
            }
        }
        started.await()
        val next = async { gate.withBookTurn { "next" } }

        assertTrue(holder.await().exceptionOrNull() is IllegalStateException)
        assertEquals("next", next.await())
    }
}
