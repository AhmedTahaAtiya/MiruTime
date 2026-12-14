package dev.mirutime.app.features.glossary.data

import dev.mirutime.app.features.translation.data.ChapterTranslation
import dev.mirutime.app.features.translation.data.ChapterTranslationStatus
import dev.mirutime.app.features.translation.domain.ExtractionStats
import dev.mirutime.glossary.TranslatedTermSpan
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.coroutines.test.runTest

class GlossaryAnalysisTest {

    @Test
    fun cachedChapterCountsReplacementsButNoLearnedTerms() {
        val fresh = chapter(
            extraction = ExtractionStats(
                newTerms = 2,
                updatedTerms = 1,
                accepted = 3,
                leftUntranslated = 0,
            ),
            spanCount = 2,
        )
        // Settled from cache: its stats belong to an earlier run, its replaced
        // surfaces are what this run put on screen.
        val cached = chapter(extraction = null, spanCount = 1)

        assertEquals(
            AnalysisTotals(newTerms = 2, updatedTerms = 1, replaced = 3),
            analysisTotals(listOf(fresh, cached)),
        )
    }

    @Test
    fun noSettledChapterReportsNothing() {
        assertEquals(AnalysisTotals(0, 0, 0), analysisTotals(emptyList()))
    }

    private fun chapter(extraction: ExtractionStats?, spanCount: Int) = ChapterTranslation(
        status = ChapterTranslationStatus.Ready,
        translations = mapOf(0 to "text"),
        configKey = "conf",
        termSpans = mapOf(0 to List(spanCount) { TranslatedTermSpan(0, 1, "uid-$it", "x") }),
        extraction = extraction,
    )

    @Test
    fun nullRangeKeepsEveryPositiveChapter() {
        assertEquals(
            listOf(1, 2, 5, 9),
            analysisChapterIndexes(listOf(5, 1, 2, 9), null),
        )
    }

    @Test
    fun invertedRangeSelectsNothing() {
        assertEquals(
            emptyList<Int>(),
            analysisChapterIndexes(listOf(1, 2, 3), 3..1),
        )
    }

    @Test
    fun boundsAreInclusive() {
        assertEquals(
            listOf(2, 3, 4, 5),
            analysisChapterIndexes(listOf(1, 2, 3, 4, 5, 6), 2..5),
        )
    }

    @Test
    fun rangeNeverInventsChaptersMissingFromTheBook() {
        assertEquals(
            listOf(4),
            analysisChapterIndexes(listOf(1, 4, 8), 3..6),
        )
    }

    @Test
    fun duplicatesCollapseAndNonPositiveNumbersDrop() {
        assertEquals(
            listOf(2, 4),
            analysisChapterIndexes(listOf(4, 2, 2, 4, 0, -1), 0..4),
        )
    }

    @Test
    fun translatedAndStampedChapterIsNotForced() = runTest {
        val forced = chaptersNeedingReextract(
            rows = listOf(ChapterRow(chapterId = 1L, sourceHash = "body", model = "gemini")),
            defaultModel = "gemini",
            isExtracted = { _, hash, model -> hash == "body" && model == "gemini" },
        )

        assertEquals(emptySet<Long>(), forced)
    }

    @Test
    fun translatedButNeverStampedChapterIsForced() = runTest {
        val forced = chaptersNeedingReextract(
            rows = listOf(ChapterRow(chapterId = 1L, sourceHash = "body", model = "gemini")),
            defaultModel = "gemini",
            isExtracted = { _, _, _ -> false },
        )

        assertEquals(setOf(1L), forced)
    }

    @Test
    fun chapterWithoutStoredTranslationKeepsTheOrdinaryFlow() = runTest {
        val forced = chaptersNeedingReextract(
            rows = emptyList(),
            defaultModel = "gemini",
            isExtracted = { _, _, _ -> false },
        )

        assertEquals(emptySet<Long>(), forced)
    }

    @Test
    fun staleSourceHashIsForced() = runTest {
        val stamped = setOf("old-body")
        val forced = chaptersNeedingReextract(
            rows = listOf(ChapterRow(chapterId = 3L, sourceHash = "new-body", model = "gemini")),
            defaultModel = "gemini",
            isExtracted = { _, hash, _ -> hash in stamped },
        )

        assertEquals(setOf(3L), forced)
    }

    @Test
    fun missingModelFallsBackToTheProviderDefault() = runTest {
        val seen = mutableListOf<String>()
        val forced = chaptersNeedingReextract(
            rows = listOf(ChapterRow(chapterId = 7L, sourceHash = "body", model = null)),
            defaultModel = "gemini-default",
            isExtracted = { _, _, model ->
                seen += model
                model == "gemini-default"
            },
        )

        assertEquals(listOf("gemini-default"), seen)
        assertEquals(emptySet<Long>(), forced)
    }

    @Test
    fun noModelAtAllCannotBeStampedSoTheChapterIsForced() = runTest {
        val forced = chaptersNeedingReextract(
            rows = listOf(ChapterRow(chapterId = 7L, sourceHash = "body", model = null)),
            defaultModel = null,
            isExtracted = { _, _, _ -> error("no model to look up") },
        )

        assertEquals(setOf(7L), forced)
    }
}
