package dev.mirutime.app.features.glossary.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.mirutime.app.features.translation.data.ChapterTranslation
import dev.mirutime.app.features.translation.data.ChapterTranslationStatus
import dev.mirutime.app.features.translation.domain.ExtractionStats
import dev.mirutime.data.library.ExtractionOutcome
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryDatabase
import dev.mirutime.data.library.LibraryDatabaseConstructor
import dev.mirutime.glossary.EffectiveGlossaryEntry
import dev.mirutime.glossary.EffectiveGlossarySnapshot
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.glossary.TranslatedTermSpan
import dev.mirutime.glossary.TranslationOrigin
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.coroutines.test.runTest

class GlossaryAnalysisTest {

    private fun snapshot(vararg terms: Pair<String, String>) = EffectiveGlossarySnapshot(
        bookId = 1L,
        sourceLanguage = "en",
        targetLanguage = "ru",
        revision = 1L,
        entries = terms.mapIndexed { index, (source, translation) ->
            EffectiveGlossaryEntry(
                termUid = "u$index",
                glossaryUid = "g1",
                scope = GlossaryScope.BOOK,
                layerPriority = 0,
                canonicalOriginal = source,
                variants = emptyList(),
                caseSensitive = false,
                category = null,
                translation = translation,
                origin = TranslationOrigin.USER,
            )
        },
    )

    @Test
    fun cachedChapterCountsReplacementsButNoLearnedTerms() {
        val fresh = chapter(
            extraction = ExtractionStats(
                newTerms = 2,
                updatedTerms = 1,
                accepted = 3,
                leftUntranslated = 0,
            ),
            translation = "Сяо Янь вошёл в зал с Ядро Духа.",
        )
        // Settled from cache: its stats belong to an earlier run, its replaced
        // surfaces are what this run put on screen. Soft glossary translations
        // carry no persisted spans, so the resolver matches the stored text.
        val cached = chapter(
            extraction = null,
            translation = "Сяо Янь покинул зал.",
        )

        assertEquals(
            AnalysisTotals(newTerms = 2, updatedTerms = 1, replaced = 3),
            analysisTotals(
                listOf(fresh, cached),
                snapshot("Xiao Yan" to "Сяо Янь", "Spirit Core" to "Ядро Духа"),
                "ru",
            ),
        )
    }

    @Test
    fun emptyTermSpansStillCountTermOccurrencesFromTheTranslatedText() {
        val softChapter = chapter(
            extraction = null,
            translation = "Воин вошёл в Нефритовый Дворец.",
        )

        val totals = analysisTotals(
            listOf(softChapter),
            snapshot("Jade Palace" to "Нефритовый Дворец"),
            "ru",
        )

        assertEquals(1, totals.replaced)
        assertEquals(0, totals.newTerms)
        assertEquals(0, totals.updatedTerms)
    }

    @Test
    fun persistedSpansAndResolvedMatchesDoNotDoubleCount() {
        val translation = "Он сжал Ядро Духа и вошёл в Нефритовый Дворец."
        val start = translation.indexOf("Ядро Духа")
        val span = TranslatedTermSpan(
            start = start,
            end = start + "Ядро Духа".length,
            termUid = "u1",
            surfaceAtTranslation = "Ядро Духа",
        )
        val chapter = chapter(
            extraction = null,
            translation = translation,
            termSpans = mapOf(0 to listOf(span)),
        )

        val totals = analysisTotals(
            listOf(chapter),
            snapshot("Spirit Core" to "Ядро Духа", "Jade Palace" to "Нефритовый Дворец"),
            "ru",
        )

        assertEquals(2, totals.replaced)
    }

    @Test
    fun missingOrBlankTargetCountsNoReplacements() {
        val chapter = chapter(extraction = null, translation = "Воин вошёл в Нефритовый Дворец.")

        assertEquals(
            0,
            analysisTotals(listOf(chapter), snapshot("Jade Palace" to "Нефритовый Дворец"), "").replaced,
        )
        assertEquals(0, analysisTotals(listOf(chapter), null, "ru").replaced)
    }

    @Test
    fun failedChapterDoesNotCountReplacements() {
        // A failed chapter keeps its previous translations/spans in the state.
        val failed = chapter(
            extraction = null,
            translation = "Воин вошёл в Нефритовый Дворец.",
            status = ChapterTranslationStatus.Failed,
        )

        val totals = analysisTotals(
            listOf(failed),
            snapshot("Jade Palace" to "Нефритовый Дворец"),
            "ru",
        )

        assertEquals(0, totals.replaced)
    }

    @Test
    fun noSettledChapterReportsNothing() {
        assertEquals(AnalysisTotals(0, 0, 0), analysisTotals(emptyList(), null, ""))
    }

    private fun chapter(
        extraction: ExtractionStats?,
        translation: String = "text",
        termSpans: Map<Int, List<TranslatedTermSpan>> = emptyMap(),
        status: ChapterTranslationStatus = ChapterTranslationStatus.Ready,
    ) = ChapterTranslation(
        status = status,
        translations = mapOf(0 to translation),
        configKey = "conf",
        termSpans = termSpans,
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
    fun successfulEmptyAndNoChangeStampsAreNotForced() = runTest {
        val db = Room.inMemoryDatabaseBuilder<LibraryDatabase>(
            factory = LibraryDatabaseConstructor::initialize,
        )
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()
        try {
            val glossary = GlossaryRepository(db)
            glossary.markExtracted(
                1L, "body", "GEMINI", "gemini", "ru",
                termsCount = 0, outcome = ExtractionOutcome.SUCCESS_EMPTY,
            )
            glossary.markExtracted(
                2L, "body", "GEMINI", "gemini", "ru",
                termsCount = 0, outcome = ExtractionOutcome.SUCCESS_TERMS,
            )
            val forced = chaptersNeedingReextract(
                rows = listOf(
                    ChapterRow(chapterId = 1L, sourceHash = "body", model = "gemini"),
                    ChapterRow(chapterId = 2L, sourceHash = "body", model = "gemini"),
                    ChapterRow(chapterId = 3L, sourceHash = "body", model = "gemini"),
                ),
                defaultModel = "gemini",
                isExtracted = { chapterId, hash, model ->
                    glossary.isExtracted(chapterId, hash, "GEMINI", model, "ru")
                },
            )

            assertEquals(setOf(3L), forced)
        } finally {
            db.close()
        }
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
