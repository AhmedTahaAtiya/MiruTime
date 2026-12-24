package dev.mirutime.app.features.translation.data

import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationLogEvent
import dev.mirutime.translator.TranslationLogOutcome
import dev.mirutime.translator.TranslationOperationKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranslationLogStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `upserts attempts by requestId caps ring buffer and clears cleanly`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file, scope = scope, maxEntries = 3, saveDebounceMs = 0L)
            store.loadFromDisk()
            store.onEvent(
                TranslationLogEvent(
                    requestId = "req-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 100L,
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    outcome = TranslationLogOutcome.RUNNING,
                    isFinal = false,
                ),
            )
            store.onEvent(
                TranslationLogEvent(
                    requestId = "req-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 100L,
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    httpStatus = 200,
                    attemptDurationMs = 120L,
                    totalDurationMs = 120L,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            for (i in 2..4) {
                store.onEvent(
                    TranslationLogEvent(
                        requestId = "req-$i",
                        sessionId = "s-$i",
                        kind = TranslationOperationKind.TEST,
                        timestampMs = 100L + i,
                        provider = ProviderId.GEMINI,
                        outcome = TranslationLogOutcome.SUCCESS,
                        isFinal = true,
                    ),
                )
            }
            val ready = store.state.value as TranslationLogUiState.Ready
            assertEquals(3, ready.entries.size)
            assertEquals("req-4", ready.entries.first().requestId)

            store.clear()
            val afterClear = store.state.value as TranslationLogUiState.Ready
            assertTrue(afterClear.entries.isEmpty())
            assertTrue(!file.exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `converts leftover RUNNING entries loaded from disk to CANCELLED`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        file.writeText(
            """[{"requestId":"old-1","sessionId":"s-1","kind":"CHAPTER","timestampMs":10,"provider":"GEMINI","outcome":"RUNNING","attempts":[]}]""",
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file, scope = scope, saveDebounceMs = 500L)
            store.loadFromDisk()
            val ready = store.state.value as TranslationLogUiState.Ready
            assertEquals(1, ready.entries.size)
            assertEquals(TranslationLogOutcome.CANCELLED.name, ready.entries.first().outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `listener preserves FIFO order and late RUNNING never regresses settled entry`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file = null, scope = scope)
            repeat(50) { i ->
                val id = "burst-$i"
                store.listener.onEvent(
                    TranslationLogEvent(
                        requestId = id,
                        sessionId = "s",
                        kind = TranslationOperationKind.TEST,
                        timestampMs = 1000L + i,
                        provider = ProviderId.OPENAI_COMPATIBLE,
                        outcome = TranslationLogOutcome.RUNNING,
                        isFinal = false,
                    ),
                )
                store.listener.onEvent(
                    TranslationLogEvent(
                        requestId = id,
                        sessionId = "s",
                        kind = TranslationOperationKind.TEST,
                        timestampMs = 1000L + i,
                        provider = ProviderId.OPENAI_COMPATIBLE,
                        httpStatus = 200,
                        outcome = TranslationLogOutcome.SUCCESS,
                        isFinal = true,
                    ),
                )
            }
            // Wait until channel drains
            var ready = store.state.value as TranslationLogUiState.Ready
            repeat(40) {
                if (ready.entries.size == 50 && ready.entries.all { it.outcome == "SUCCESS" }) return@repeat
                delay(20)
                ready = store.state.value as TranslationLogUiState.Ready
            }
            assertEquals(50, ready.entries.size)
            assertTrue(ready.entries.all { it.outcome == TranslationLogOutcome.SUCCESS.name })

            // Explicit out-of-order late RUNNING event must not regress SUCCESS
            store.onEvent(
                TranslationLogEvent(
                    requestId = "burst-0",
                    sessionId = "s",
                    kind = TranslationOperationKind.TEST,
                    timestampMs = 1000L,
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    outcome = TranslationLogOutcome.RUNNING,
                    isFinal = false,
                ),
            )
            val afterLate = (store.state.value as TranslationLogUiState.Ready)
                .entries.first { it.requestId == "burst-0" }
            assertEquals(TranslationLogOutcome.SUCCESS.name, afterLate.outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `clear suppresses subsequent events for cleared RUNNING requests`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file = null, scope = scope)
            store.onEvent(
                TranslationLogEvent(
                    requestId = "inflight-1",
                    sessionId = "s",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 500L,
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    outcome = TranslationLogOutcome.RUNNING,
                    isFinal = false,
                ),
            )
            store.clear()
            store.onEvent(
                TranslationLogEvent(
                    requestId = "inflight-1",
                    sessionId = "s",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 500L,
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    httpStatus = 200,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            val ready = store.state.value as TranslationLogUiState.Ready
            assertTrue(ready.entries.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `corrupt json enters Error state and clear recovers cleanly`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        file.writeText("{not valid json")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file, scope = scope, saveDebounceMs = 0L)
            store.loadFromDisk()
            assertTrue(store.state.value is TranslationLogUiState.Error)

            store.clear()
            val ready = store.state.value as TranslationLogUiState.Ready
            assertTrue(ready.entries.isEmpty())
            assertTrue(!file.exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `persists final entries across TranslationLogStore instances`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        file.delete()
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store1 = TranslationLogStore(file, scope = scope1, saveDebounceMs = 0L)
            store1.loadFromDisk()
            store1.onEvent(
                TranslationLogEvent(
                    requestId = "persist-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.TEST,
                    timestampMs = 999L,
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    model = "demo",
                    httpStatus = 200,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            repeat(30) {
                if (file.isFile && file.readText().contains("persist-1")) return@repeat
                delay(20)
            }
            assertTrue(file.isFile)
        } finally {
            scope1.cancel()
        }
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store2 = TranslationLogStore(file, scope = scope2, saveDebounceMs = 500L)
            store2.loadFromDisk()
            val ready = store2.state.value as TranslationLogUiState.Ready
            assertEquals(1, ready.entries.size)
            assertEquals("persist-1", ready.entries.first().requestId)
        } finally {
            scope2.cancel()
        }
    }
}
