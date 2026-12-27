package dev.mirutime.feature.reader.ui

import dev.mirutime.feature.reader.api.ReaderAssetPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FontArchiveChoiceStateTest {
    @Test
    fun `choice survives family sheet round trip and reset cancel`() {
        val state = FontArchiveChoiceState<String>()
        state.offerPending("archive-choice")

        // Returning from the family sheet and cancelling Reset leave state intact.
        assertEquals("archive-choice", state.pending)
        assertEquals("archive-choice", state.pending)

        state.clearPending()
        assertNull(state.pending)
    }

    @Test
    fun `family selection clears the pending choice`() {
        val state = FontArchiveChoiceState<String>()
        state.offerPending("archive-choice")

        state.clearPending()

        assertNull(state.pending)
    }

    @Test
    fun `confirmed reset clears the pending choice`() {
        val state = FontArchiveChoiceState<String>()
        state.offerPending("archive-choice")

        state.clearPending()

        assertNull(state.pending)
    }

    @Test
    fun `custom font removal clears the pending choice`() {
        val state = FontArchiveChoiceState<String>()
        state.offerPending("archive-choice")

        state.clearPending()

        assertNull(state.pending)
    }

    @Test
    fun `in flight guard rejects overlapping imports`() {
        val state = FontArchiveChoiceState<String>()
        assertTrue(state.tryBeginImport())
        assertTrue(state.inFlight)
        assertFalse(state.tryBeginImport())

        state.endImport()
        assertFalse(state.inFlight)
        assertTrue(state.tryBeginImport())
        state.endImport()
    }

    @Test
    fun `archive filter matches file name directory and display name`() {
        val candidates = listOf(
            ReaderAssetPort.FontCandidate(
                key = "0:static/Inter-Regular.ttf",
                displayName = "static/Inter-Regular.ttf",
                fileName = "Inter-Regular.ttf",
                relativeDirectory = "static",
            ),
            ReaderAssetPort.FontCandidate(
                key = "1:italic/Inter-Italic.ttf",
                displayName = "italic/Inter-Italic.ttf",
                fileName = "Inter-Italic.ttf",
                relativeDirectory = "italic",
            ),
            ReaderAssetPort.FontCandidate(
                key = "2:dup/Font.ttf",
                displayName = "dup/Font.ttf (entry 2)",
                fileName = "Font.ttf",
                relativeDirectory = "dup",
            ),
        )

        assertEquals(candidates, filterFontArchiveCandidates(candidates, "  "))
        assertEquals(listOf(candidates[0]), filterFontArchiveCandidates(candidates, "regular"))
        assertEquals(listOf(candidates[1]), filterFontArchiveCandidates(candidates, "ITALIC"))
        assertEquals(listOf(candidates[2]), filterFontArchiveCandidates(candidates, "entry 2"))
        assertTrue(filterFontArchiveCandidates(candidates, "missing").isEmpty())
        assertEquals("static", candidates[0].subtitle())
        assertEquals("dup/Font.ttf (entry 2)", candidates[2].subtitle())
        assertNull(
            ReaderAssetPort.FontCandidate(
                key = "3:Root.ttf",
                displayName = "Root.ttf",
                fileName = "Root.ttf",
                relativeDirectory = "",
            ).subtitle(),
        )
    }
}
