package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CandidateExtractorTest {
    @Test
    fun possessiveFormMergesIntoBaseTerm() {
        val result = CandidateExtractor.extractFromBlocks(
            listOf("He saw Cao Xing today.", "Then the eyes of Cao Xing's army glowed, said Cao Xing."),
            "en",
        )
        assertTrue(result.any { it.canonicalOriginal == "Cao Xing" && it.count == 3 })
        assertFalse(result.any { it.canonicalOriginal.endsWith("'s") })
    }

    @Test
    fun wordUsedMoreOftenLowercaseIsNotATerm() {
        val result = CandidateExtractor.extractFromBlocks(
            listOf(
                "They held the Territory firmly.",
                "Each territory sent troops, and every territory obeyed, while a territory waited.",
                "The lord met Cao Xing in the hall.",
            ),
            "en",
        )
        assertFalse(result.any { it.canonicalOriginal == "Territory" })
    }

    @Test
    fun filtersSentenceInitialNoiseAndExtractsRecurringProperTerms() {
        val ch1 = listOf(
            "However, Michael absorbed the Spirit Core and refined the Spirit Core.",
            "Suddenly, Michael felt the Golden Road open.",
        )
        val ch2 = listOf(
            "However, Michael refined another Spirit Core in the hall.",
            "Meanwhile, the Golden Road shimmered.",
        )
        val ch3 = listOf(
            "However, Michael used the Spirit Core inside the Golden Road while holding a Spirit Core.",
            "Indeed, Michael smiled.",
        )

        val perChapter = listOf(ch1, ch2, ch3).map { CandidateExtractor.extractFromBlocks(it, "en") }
        val aggregated = perChapter.flatten()
            .groupBy { it.normalizedOriginal }
            .mapValues { (_, list) ->
                Triple(
                    list.sumOf { it.count },
                    list.size,
                    list.sumOf { it.midSentenceCount },
                )
            }

        val spirit = aggregated.getValue("spirit core")
        assertTrue(
            CandidateExtractor.shouldPromoteToObserving(
                totalOccurrences = spirit.first,
                chapterCount = spirit.second,
                midSentenceCount = spirit.third,
                wordCount = 2,
                sourceLanguage = "en",
            ),
        )
        val golden = aggregated.getValue("golden road")
        assertFalse(
            CandidateExtractor.shouldPromoteToObserving(
                totalOccurrences = golden.first,
                chapterCount = golden.second,
                midSentenceCount = golden.third,
                wordCount = 2,
                sourceLanguage = "en",
            ),
        )
        // Sentence-initial "However" must never become a candidate.
        assertFalse("however" in aggregated)
    }

    @Test
    fun germanSingleWordNounsAreNotAutoPromoted() {
        assertFalse(
            CandidateExtractor.shouldPromoteToObserving(
                totalOccurrences = 20,
                chapterCount = 10,
                midSentenceCount = 15,
                wordCount = 1,
                sourceLanguage = "de",
            ),
        )
        assertTrue(
            CandidateExtractor.shouldPromoteToObserving(
                totalOccurrences = 6,
                chapterCount = 3,
                midSentenceCount = 4,
                wordCount = 2,
                sourceLanguage = "de",
            ),
        )
    }

    @Test
    fun extractsCjkBracketsKatakanaAndRepeatedHanzi() {
        val cjk = CandidateExtractor.extractFromBlocks(
            listOf("他在「青云宗」内修炼《太虚剑诀》，灵核与灵核共鸣，并且看到了カタカナ。"),
            sourceLanguage = "zh",
        )
        val originals = cjk.map { it.canonicalOriginal }.toSet()
        assertTrue("青云宗" in originals)
        assertTrue("太虚剑诀" in originals)
        assertTrue("灵核" in originals)
        assertTrue("カタカナ" in originals)
    }

    @Test
    fun incrementalChapterSumEqualsFullCorpusRescan() {
        val chapters = listOf(
            listOf("Lin Ming found the Spirit Core in Azure Pavilion."),
            listOf("Inside Azure Pavilion, Lin Ming stored the Spirit Core."),
            listOf("Lin Ming left Azure Pavilion with the Spirit Core."),
            listOf("The Spirit Core saved Lin Ming outside Azure Pavilion."),
        )
        val fullCorpus = CandidateExtractor.extractFromBlocks(chapters.flatten(), "en")
            .associate { it.normalizedOriginal to (it.count to it.midSentenceCount) }

        val incremental = LinkedHashMap<String, Pair<Int, Int>>()
        chapters.forEach { blocks ->
            CandidateExtractor.extractFromBlocks(blocks, "en").forEach { c ->
                val prev = incremental[c.normalizedOriginal] ?: (0 to 0)
                incremental[c.normalizedOriginal] = (prev.first + c.count) to (prev.second + c.midSentenceCount)
            }
        }
        assertEquals(fullCorpus, incremental)
    }
}

class CjkExtractionTest {
    @Test
    fun japaneseCompoundsSurviveAndFragmentsDoNot() {
        val result = CandidateExtractor.extractFromBlocks(
            listOf("冒険者ギルドでネットスーパーとアイテムボックスを買った。向田剛志とフェルは美味を食べた。"),
            "ja",
        )
        val terms = result.map { it.canonicalOriginal }.toSet()
        assertTrue("冒険者ギルド" in terms, "mixed Han+Katakana compound: $terms")
        assertTrue("ネットスーパー" in terms)
        assertTrue("アイテムボックス" in terms)
        assertTrue("向田剛志" in terms)
        assertTrue("フェル" in terms)
        assertFalse("美味" in terms)
        assertFalse("ネット" in terms)
        assertFalse("スーパー" in terms)
    }

    @Test
    fun chineseNamesAndStructuredTermsGetCategories() {
        val result = CandidateExtractor.extractFromBlocks(
            listOf("陈墨在云岚宗修炼斗气，纳兰嫣然拿出了神象镇狱劲、治疗符和海之心甲。"),
            "zh",
        )
        val byName = result.associateBy { it.canonicalOriginal }
        assertTrue("陈墨" in byName)
        assertTrue("云岚宗" in byName)
        assertTrue("纳兰嫣然" in byName)
        assertTrue("神象镇狱劲" in byName, byName.keys.toString())
        assertTrue("治疗符" in byName)
        assertTrue("海之心甲" in byName)
        assertFalse("修炼" in byName)
    }
}
