package dev.mirutime.app.features.translation.data

import dev.mirutime.app.features.settings.data.DefaultTranslationLogMaxEntries
import dev.mirutime.app.features.settings.data.defaultTranslationLogProviders
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationLogEvent
import dev.mirutime.translator.TranslationLogOutcome
import dev.mirutime.translator.TranslationOperationKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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

    @Test
    fun `clear never leaves or resurrects log files under rapid final events`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        val tmpFile = File(file.parentFile, "${file.name}.tmp")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file, scope = scope, maxEntries = 10, saveDebounceMs = 0L)
            store.loadFromDisk()
            repeat(30) { iter ->
                repeat(4) { i ->
                    store.onEvent(
                        TranslationLogEvent(
                            requestId = "race-$iter-$i",
                            sessionId = "s-$iter",
                            kind = TranslationOperationKind.CHAPTER,
                            timestampMs = 1000L + iter * 10L + i,
                            provider = ProviderId.OPENAI_COMPATIBLE,
                            httpStatus = 200,
                            outcome = TranslationLogOutcome.SUCCESS,
                            isFinal = true,
                        ),
                    )
                }
                store.clear()
                delay(25)
                val afterClear = store.state.value as TranslationLogUiState.Ready
                assertTrue("Expected empty entries on iteration $iter", afterClear.entries.isEmpty())
                assertTrue("Log file resurrected on iteration $iter", !file.exists())
                assertTrue("Temp log file leaked on iteration $iter", !tmpFile.exists())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `defaults keep all providers and 1000 entries`() {
        assertEquals(ProviderId.entries.toSet(), TranslationLogStore.DEFAULT_ENABLED_PROVIDERS)
        assertEquals(DefaultTranslationLogMaxEntries, TranslationLogStore.MAX_ENTRIES)
        assertEquals(defaultTranslationLogProviders, ProviderId.entries.map { it.name })
        assertEquals(listOf(100, 500, 1000, 5000), TranslationLogStore.MAX_ENTRY_OPTIONS)
    }

    @Test
    fun `old log json without context fields still loads as Ready`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        file.writeText(
            """[{"requestId":"legacy-1","sessionId":"s-1","kind":"CHAPTER","timestampMs":10,"provider":"GEMINI","outcome":"SUCCESS","isFinal":true}]""",
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file, scope = scope, saveDebounceMs = 0L)
            store.loadFromDisk()
            val ready = store.state.value as TranslationLogUiState.Ready
            val entry = ready.entries.single()
            assertEquals("legacy-1", entry.requestId)
            assertNull(entry.bookTitle)
            assertTrue(entry.bookTitles.isEmpty())
            assertNull(entry.bookCount)
            assertNull(entry.chapterTitle)
            assertNull(entry.chapterIndex)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `context fields are stored sanitized and persisted round trip`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file, scope = scope, saveDebounceMs = 0L)
            store.loadFromDisk()
            store.onEvent(
                TranslationLogEvent(
                    requestId = "ctx-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 500L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                    bookTitle = "My Book https://secret.example/path?token=abc",
                    chapterTitle = "Chapter\n1 sk-1234567890secret",
                    chapterIndex = 3,
                ),
            )
            store.onEvent(
                TranslationLogEvent(
                    requestId = "ctx-multi",
                    sessionId = "s-2",
                    kind = TranslationOperationKind.TITLE,
                    timestampMs = 600L,
                    provider = ProviderId.GOOGLE_FREE,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                    bookTitles = listOf("One", "Two", "Three", "Four"),
                    bookCount = 5,
                ),
            )
            val ready = store.state.value as TranslationLogUiState.Ready
            val single = ready.entries.first { it.requestId == "ctx-1" }
            assertEquals("My Book [url]", single.bookTitle)
            assertEquals("Chapter 1 [redacted]", single.chapterTitle)
            assertEquals(3, single.chapterIndex)
            val multi = ready.entries.first { it.requestId == "ctx-multi" }
            assertEquals(listOf("One", "Two", "Three"), multi.bookTitles)
            assertEquals(5, multi.bookCount)
            repeat(30) {
                if (file.isFile && file.readText().contains("ctx-multi")) return@repeat
                delay(20)
            }
        } finally {
            scope.cancel()
        }
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store2 = TranslationLogStore(file, scope = scope2, saveDebounceMs = 500L)
            store2.loadFromDisk()
            val ready = store2.state.value as TranslationLogUiState.Ready
            assertEquals("My Book [url]", ready.entries.first { it.requestId == "ctx-1" }.bookTitle)
            assertEquals(listOf("One", "Two", "Three"), ready.entries.first { it.requestId == "ctx-multi" }.bookTitles)
        } finally {
            scope2.cancel()
        }
    }

    @Test
    fun `disabled provider drops new events but lets tracked request finish`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(
                file = null,
                scope = scope,
                enabledProviders = setOf(ProviderId.GEMINI),
            )
            store.onEvent(
                TranslationLogEvent(
                    requestId = "gem-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 1L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.RUNNING,
                    isFinal = false,
                ),
            )
            store.onEvent(
                TranslationLogEvent(
                    requestId = "open-1",
                    sessionId = "s-2",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 2L,
                    provider = ProviderId.OPENAI,
                    outcome = TranslationLogOutcome.RUNNING,
                    isFinal = false,
                ),
            )
            store.onEvent(
                TranslationLogEvent(
                    requestId = "open-1",
                    sessionId = "s-2",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 2L,
                    provider = ProviderId.OPENAI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            // Disable Gemini after its request was already tracked.
            store.updateLoggingSettings(enabledProviders = emptySet())
            store.onEvent(
                TranslationLogEvent(
                    requestId = "gem-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 1L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            store.onEvent(
                TranslationLogEvent(
                    requestId = "gem-2",
                    sessionId = "s-3",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 3L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            val ready = store.state.value as TranslationLogUiState.Ready
            assertEquals(listOf("gem-1"), ready.entries.map { it.requestId })
            assertEquals(TranslationLogOutcome.SUCCESS.name, ready.entries.single().outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `disabling all providers lets queued running request complete through listener`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(
                file = null,
                scope = scope,
                enabledProviders = setOf(ProviderId.GEMINI),
            )
            store.listener.onEvent(
                TranslationLogEvent(
                    requestId = "queued-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 1L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.RUNNING,
                    isFinal = false,
                ),
            )
            store.updateLoggingSettings(enabledProviders = emptySet())
            store.listener.onEvent(
                TranslationLogEvent(
                    requestId = "queued-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 1L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            // The queued RUNNING event must have been accepted at receipt time,
            // and its terminal update must settle the tracked entry.
            repeat(40) {
                val ready = store.state.value as TranslationLogUiState.Ready
                if (ready.entries.size == 1 && ready.entries.single().outcome == TranslationLogOutcome.SUCCESS.name) {
                    return@repeat
                }
                delay(20)
            }
            val ready = store.state.value as TranslationLogUiState.Ready
            assertEquals(listOf("queued-1"), ready.entries.map { it.requestId })
            assertEquals(TranslationLogOutcome.SUCCESS.name, ready.entries.single().outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `new disabled events through listener are dropped`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(
                file = null,
                scope = scope,
                enabledProviders = setOf(ProviderId.GEMINI),
            )
            store.updateLoggingSettings(enabledProviders = emptySet())
            store.listener.onEvent(
                TranslationLogEvent(
                    requestId = "blocked-1",
                    sessionId = "s-1",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 1L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            // A sentinel accepted event guarantees the blocked one was drained too.
            store.updateLoggingSettings(enabledProviders = setOf(ProviderId.GEMINI))
            store.listener.onEvent(
                TranslationLogEvent(
                    requestId = "sentinel-1",
                    sessionId = "s-2",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 2L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            repeat(40) {
                if ((store.state.value as TranslationLogUiState.Ready).entries.isNotEmpty()) return@repeat
                delay(20)
            }
            val ready = store.state.value as TranslationLogUiState.Ready
            assertEquals(listOf("sentinel-1"), ready.entries.map { it.requestId })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `lowering limit truncates immediately and persists`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(
                file = file,
                scope = scope,
                maxEntries = 5,
                saveDebounceMs = 0L,
            )
            store.loadFromDisk()
            for (i in 1..5) {
                store.onEvent(
                    TranslationLogEvent(
                        requestId = "req-$i",
                        sessionId = "s",
                        kind = TranslationOperationKind.CHAPTER,
                        timestampMs = i.toLong(),
                        provider = ProviderId.GEMINI,
                        outcome = TranslationLogOutcome.SUCCESS,
                        isFinal = true,
                    ),
                )
            }
            assertEquals(5, (store.state.value as TranslationLogUiState.Ready).entries.size)

            store.updateLoggingSettings(maxEntries = 2)
            repeat(40) {
                if ((store.state.value as TranslationLogUiState.Ready).entries.size == 2) return@repeat
                delay(20)
            }
            val trimmed = (store.state.value as TranslationLogUiState.Ready).entries
            assertEquals(listOf("req-5", "req-4"), trimmed.map { it.requestId })
            repeat(40) {
                if (file.isFile && file.readText().contains("req-4") && !file.readText().contains("req-3")) {
                    return@repeat
                }
                delay(20)
            }
            assertTrue(file.readText().contains("req-4"))
            assertTrue(!file.readText().contains("req-3"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `disk load trims excess entries to the configured limit`() = runBlocking {
        val file = tempFolder.newFile("translation-logs.json")
        file.writeText(
            """[
                {"requestId":"old-1","sessionId":"s","kind":"CHAPTER","timestampMs":1,"provider":"GEMINI","outcome":"SUCCESS"},
                {"requestId":"old-2","sessionId":"s","kind":"CHAPTER","timestampMs":2,"provider":"GEMINI","outcome":"SUCCESS"},
                {"requestId":"old-3","sessionId":"s","kind":"CHAPTER","timestampMs":3,"provider":"GEMINI","outcome":"SUCCESS"}
            ]""",
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file, scope = scope, maxEntries = 2, saveDebounceMs = 0L)
            store.loadFromDisk()
            val ready = store.state.value as TranslationLogUiState.Ready
            assertEquals(listOf("old-3", "old-2"), ready.entries.map { it.requestId })
            repeat(30) {
                if (file.isFile && !file.readText().contains("old-1")) return@repeat
                delay(20)
            }
            assertTrue(!file.readText().contains("old-1"))
        } finally {
            scope.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `rapid limit changes trim against the latest configured limit`() = runTest {
        val store = TranslationLogStore(
            file = null,
            scope = backgroundScope,
            maxEntries = 5000,
        )
        for (i in 1..120) {
            store.onEvent(
                TranslationLogEvent(
                    requestId = "burst-$i",
                    sessionId = "s",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = i.toLong(),
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
        }
        // Both updates are queued before either launch runs: the intermediate
        // 100 limit must not trim entries once the final limit is back to 5000.
        store.updateLoggingSettings(maxEntries = 100)
        store.updateLoggingSettings(maxEntries = 5000)
        advanceUntilIdle()

        val ready = store.state.value as TranslationLogUiState.Ready
        assertEquals(120, ready.entries.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `events queued before clear cannot resurrect cleared entries`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val store = TranslationLogStore(file = null, scope = scope)
        runCurrent()
        store.listener.onEvent(
            TranslationLogEvent(
                requestId = "inflight-1",
                sessionId = "s",
                kind = TranslationOperationKind.CHAPTER,
                timestampMs = 1L,
                provider = ProviderId.GEMINI,
                outcome = TranslationLogOutcome.RUNNING,
                isFinal = false,
            ),
        )
        // Queued RUNNING has not been drained yet when the user clears.
        store.clear()
        store.listener.onEvent(
            TranslationLogEvent(
                requestId = "inflight-1",
                sessionId = "s",
                kind = TranslationOperationKind.CHAPTER,
                timestampMs = 1L,
                provider = ProviderId.GEMINI,
                outcome = TranslationLogOutcome.SUCCESS,
                isFinal = true,
            ),
        )
        advanceUntilIdle()

        val ready = store.state.value as TranslationLogUiState.Ready
        scope.cancel()
        assertTrue(ready.entries.isEmpty())
    }

    @Test
    fun `settings update keeps existing entries when limit fits`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file = null, scope = scope, maxEntries = 10)
            store.onEvent(
                TranslationLogEvent(
                    requestId = "keep-1",
                    sessionId = "s",
                    kind = TranslationOperationKind.CHAPTER,
                    timestampMs = 1L,
                    provider = ProviderId.GEMINI,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                ),
            )
            store.updateLoggingSettings(maxEntries = 500)
            val ready = store.state.value as TranslationLogUiState.Ready
            assertEquals(listOf("keep-1"), ready.entries.map { it.requestId })
        } finally {
            scope.cancel()
        }
    }
}
