package dev.mirutime.app.features.settings.ui

import dev.mirutime.app.features.translation.data.TranslationLogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationLogsReportTest {

    @Test
    fun `report includes sanitized book and chapter context`() {
        val report = formatSanitizedLogReport(
            TranslationLogEntry(
                requestId = "req-1",
                sessionId = "sess-1",
                kind = "CHAPTER",
                timestampMs = 1L,
                provider = "GEMINI",
                outcome = "FAILED",
                bookTitle = "My Novel https://secret.example/book?token=abc",
                chapterTitle = "Chapter 5 sk-1234567890secret",
                chapterIndex = 5,
                attempts = emptyList(),
            ),
        )

        assertTrue(report.contains("book=My Novel [url]"))
        assertTrue(report.contains("chapter=Chapter 5 [redacted]"))
        assertTrue(report.contains("chapterIndex=5"))
        assertFalse(report.contains("secret.example"))
        assertFalse(report.contains("sk-1234567890secret"))
    }

    @Test
    fun `report lists multi-book titles up to the sanitized cap with book count`() {
        val report = formatSanitizedLogReport(
            TranslationLogEntry(
                requestId = "req-2",
                sessionId = "sess-2",
                kind = "TITLE",
                timestampMs = 1L,
                provider = "GOOGLE_FREE",
                outcome = "SUCCESS",
                bookTitles = listOf("One", "Two", "Three", "Four"),
                bookCount = 5,
            ),
        )

        assertTrue(report.contains("books=One, Two, Three"))
        assertTrue(report.contains("bookCount=5"))
        assertFalse(report.contains("Four"))
    }

    @Test
    fun `report leaves legacy entries without context unchanged`() {
        val report = formatSanitizedLogReport(
            TranslationLogEntry(
                requestId = "req-3",
                sessionId = "sess-3",
                kind = "TEST",
                timestampMs = 1L,
                provider = "OPENAI",
                outcome = "SUCCESS",
            ),
        )

        assertFalse(report.contains("book="))
        assertFalse(report.contains("chapter="))
        assertFalse(report.contains("page="))
        assertFalse(report.contains("translatedBook="))
        assertTrue(report.contains("timestamp="))
        assertTrue(report.contains("sessionId=sess-3"))
    }

    @Test
    fun `report shows 1-based pages translated metadata and sanitized values`() {
        val report = formatSanitizedLogReport(
            TranslationLogEntry(
                requestId = "req-4",
                sessionId = "sess-4",
                kind = "METADATA",
                timestampMs = 1L,
                provider = "GOOGLE_FREE",
                outcome = "SUCCESS",
                pageIndex = 4,
                pageIndexes = listOf(2, 4),
                translatedBookTitle = "Translated https://secret.example/x?token=abc",
                translatedStatus = "Ongoing sk-1234567890secret",
                translatedGenres = listOf("Fantasy", "Adventure", "Mystery", "Extra"),
                translatedChapterSamples = listOf("One", "Two", "Three", "Four"),
                translatedChapterCount = 10,
            ),
        )

        assertTrue(report.contains("page=5"))
        assertTrue(report.contains("pages=3, 5"))
        assertTrue(report.contains("translatedBook=Translated [url]"))
        assertTrue(report.contains("translatedStatus=Ongoing [redacted]"))
        assertTrue(report.contains("translatedGenres=Fantasy, Adventure, Mystery, Extra"))
        assertTrue(report.contains("translatedChapters=One; Two; Three"))
        assertTrue(report.contains("translatedChapterCount=10"))
        assertFalse(report.contains("secret.example"))
        assertFalse(report.contains("sk-1234567890secret"))
    }

    @Test
    fun `timestamp formatter includes date and time`() {
        val text = formatLogTimestamp(
            timestampMs = 0L,
            locale = java.util.Locale.US,
            zone = java.time.ZoneOffset.UTC,
        )
        assertEquals("1970-01-01 00:00:00", text)
    }
}
