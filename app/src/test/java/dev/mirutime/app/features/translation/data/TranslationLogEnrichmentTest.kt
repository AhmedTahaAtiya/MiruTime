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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TranslationLogEnrichmentTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun metadataEvent(
        requestId: String,
        sessionId: String,
        pageIndex: Int? = null,
        pageIndexes: List<Int> = emptyList(),
    ) = TranslationLogEvent(
        requestId = requestId,
        sessionId = sessionId,
        kind = TranslationOperationKind.METADATA,
        timestampMs = 10L,
        provider = ProviderId.GEMINI,
        outcome = TranslationLogOutcome.SUCCESS,
        isFinal = true,
        bookTitle = "Original",
        chapterTitle = "Chapter 1",
        chapterIndex = 1,
        pageIndex = pageIndex,
        pageIndexes = pageIndexes,
    )

    @Test
    fun `enrichment attaches translated metadata to all entries of a session`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file = null, scope = scope)
            store.onEvent(metadataEvent("req-1", "meta-1"))
            store.onEvent(metadataEvent("req-2", "meta-1"))
            store.onEvent(metadataEvent("other", "meta-2"))

            store.enrichMetadata(
                TranslationLogStore.MetadataLogEnrichment(
                    sessionId = "meta-1",
                    translatedBookTitle = "Переведённая книга https://secret.example/x?token=abc",
                    translatedStatus = "Продолжается sk-1234567890secret",
                    translatedGenres = listOf("Фэнтези", "Приключения", "Детектив", "Романтика"),
                    translatedChapterSamples = listOf("Глава 1", "Глава 2"),
                    translatedChapterCount = 2,
                ),
            )
            repeat(40) {
                val ready = store.state.value as TranslationLogUiState.Ready
                if (ready.entries.any { it.requestId == "req-1" && it.translatedBookTitle != null }) return@repeat
                delay(20)
            }
            val entries = (store.state.value as TranslationLogUiState.Ready).entries
            val enriched = entries.filter { it.sessionId == "meta-1" }
            assertEquals(2, enriched.size)
            enriched.forEach {
                assertEquals("Переведённая книга [url]", it.translatedBookTitle)
                assertEquals("Продолжается [redacted]", it.translatedStatus)
                assertEquals(
                    listOf("Фэнтези", "Приключения", "Детектив", "Романтика"),
                    it.translatedGenres,
                )
                assertEquals(listOf("Глава 1", "Глава 2"), it.translatedChapterSamples)
                assertEquals(2, it.translatedChapterCount)
            }
            val other = entries.single { it.sessionId == "meta-2" }
            assertEquals(null, other.translatedBookTitle)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `enrichment without matching entry never creates a synthetic row`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file = null, scope = scope)
            store.onEvent(metadataEvent("req-1", "meta-1"))
            store.enrichMetadata(
                TranslationLogStore.MetadataLogEnrichment(
                    sessionId = "missing-session",
                    translatedBookTitle = "Ghost",
                ),
            )
            // A sentinel through the listener queue drains FIFO after the
            // enrichment, so the assertion below really observes its effect.
            store.listener.onEvent(metadataEvent("sentinel", "meta-2"))
            repeat(40) {
                if ((store.state.value as TranslationLogUiState.Ready).entries.any { it.requestId == "sentinel" }) {
                    return@repeat
                }
                delay(20)
            }
            val entries = (store.state.value as TranslationLogUiState.Ready).entries
            assertEquals(2, entries.size)
            assertTrue(entries.none { it.requestId == "missing-session" })
            assertTrue(entries.all { it.translatedBookTitle == null })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `enrichment waits for disk load and then applies to loaded entries`() = runTest {
        val file = tempFolder.newFile("translation-logs.json")
        file.writeText(
            """[{"requestId":"disk-1","sessionId":"meta-1","kind":"METADATA","timestampMs":10,"provider":"GEMINI","outcome":"SUCCESS"}]""",
        )
        val store = TranslationLogStore(file = file, scope = backgroundScope, saveDebounceMs = 0L)

        // Delivered before loadFromDisk(): the entry is not in memory yet.
        store.enrichMetadata(
            TranslationLogStore.MetadataLogEnrichment(
                sessionId = "meta-1",
                translatedBookTitle = "Переведённая книга",
                translatedStatus = "Продолжается",
            ),
        )
        store.loadFromDisk()

        val ready = withTimeout(5_000) {
            store.state.first { state ->
                state is TranslationLogUiState.Ready &&
                    state.entries.any {
                        it.requestId == "disk-1" && it.translatedBookTitle != null
                    }
            }
        } as TranslationLogUiState.Ready
        val entry = ready.entries.single { it.requestId == "disk-1" }
        assertEquals("Переведённая книга", entry.translatedBookTitle)
        assertEquals("Продолжается", entry.translatedStatus)
    }

    @Test
    fun `enrichment existing entry survives disk reload`() = runTest {
        val file = tempFolder.newFile("translation-logs.json")
        file.delete()
        val store = TranslationLogStore(file = file, scope = backgroundScope, saveDebounceMs = 0L)
        store.onEvent(metadataEvent("req-1", "meta-1"))
        store.enrichMetadata(
            TranslationLogStore.MetadataLogEnrichment(
                sessionId = "meta-1",
                translatedBookTitle = "Книга",
            ),
        )
        store.loadFromDisk()
        val ready = withTimeout(5_000) {
            store.state.first { state ->
                state is TranslationLogUiState.Ready &&
                    state.entries.any {
                        it.requestId == "req-1" && it.translatedBookTitle != null
                    }
            }
        } as TranslationLogUiState.Ready
        val reloaded = ready.entries.single()
        assertEquals("Книга", reloaded.translatedBookTitle)
    }

    @Test
    fun `page indexes and translated fields sanitize and round trip`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TranslationLogStore(file = null, scope = scope)
            store.onEvent(
                TranslationLogEvent(
                    requestId = "manga-1",
                    sessionId = "manga-session",
                    kind = TranslationOperationKind.MANGA,
                    timestampMs = 10L,
                    provider = ProviderId.GOOGLE_PA,
                    outcome = TranslationLogOutcome.SUCCESS,
                    isFinal = true,
                    pageIndex = -1,
                    pageIndexes = listOf(2, -2, 2, 4, 4),
                    bookTitle = "Manga",
                    chapterTitle = "Манга глава",
                    chapterIndex = 2,
                ),
            )
            val entry = (store.state.value as TranslationLogUiState.Ready).entries.single()
            assertEquals(null, entry.pageIndex)
            assertEquals(listOf(2, 4), entry.pageIndexes)
            assertEquals("Manga", entry.bookTitle)
            assertEquals("Манга глава", entry.chapterTitle)
            assertEquals(2, entry.chapterIndex)
        } finally {
            scope.cancel()
        }
    }
}
