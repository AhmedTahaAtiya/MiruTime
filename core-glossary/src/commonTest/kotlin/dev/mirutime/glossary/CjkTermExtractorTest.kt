package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CjkTermExtractorTest {
    private val whitespace = TermSegmenter { text, _ ->
        Regex("\\S+").findAll(text).map { m -> TermToken(m.value, m.range.first, m.range.last + 1) }.toList()
    }

    @Test
    fun joinsAdjacentWordsButNeverCrossesAVerbOrParticle() {
        val result = CjkTermExtractor(whitespace).extractFromBlocks(
            listOf(List(4) { "陈墨 就 笑 了 。 云韵 抬 手 。 云岚宗 修炼 斗气 。" }.joinToString(" ")),
            "zh",
        )
        val terms = result.map { it.canonicalOriginal }.toSet()
        assertTrue("陈墨" in terms, terms.toString())
        assertTrue("云韵" in terms, terms.toString())
        assertTrue("云岚宗" in terms, terms.toString())
        assertTrue("斗气" in terms, terms.toString())
        assertFalse("陈墨就" in terms, terms.toString())
        assertFalse("云韵抬" in terms, terms.toString())
    }

    @Test
    fun keepsStructuredMultiwordTermsFromWordBoundaries() {
        val result = CjkTermExtractor(whitespace).extractFromBlocks(
            listOf(List(4) { "神象 镇狱 劲 。 治疗 符 。 海之 心甲 。 纳兰 嫣然 。 加玛 帝国 。" }.joinToString(" ")),
            "zh",
        )
        val terms = result.map { it.canonicalOriginal }.toSet()
        assertTrue("神象镇狱劲" in terms, terms.toString())
        assertTrue("治疗符" in terms, terms.toString())
        assertTrue("海之心甲" in terms, terms.toString())
        assertTrue("纳兰嫣然" in terms, terms.toString())
        assertTrue("加玛帝国" in terms, terms.toString())
    }

    @Test
    fun repetitiveWordIsATermWhileAOneOffWordIsNot() {
        val block = buildList {
            repeat(4) { add("陈墨 抬 手 。") }
            add("他 心中 一片 平静 。")
        }.joinToString(" ")
        val terms = CjkTermExtractor(whitespace).extractFromBlocks(listOf(block), "zh")
            .map { it.canonicalOriginal }
            .toSet()
        assertTrue("陈墨" in terms, terms.toString())
        assertFalse("平静" in terms, terms.toString())
    }

    @Test
    fun dropsAFrequentTermWithExtraCharactersGluedOn() {
        val block = buildList {
            repeat(8) { add("陈墨 抬 手 。") }
            repeat(3) { add("陈墨干 笑 了 。") }
        }.joinToString(" ")
        val terms = CjkTermExtractor(whitespace).extractFromBlocks(listOf(block), "zh")
            .map { it.canonicalOriginal }
            .toSet()
        assertTrue("陈墨" in terms, terms.toString())
        assertFalse("陈墨干" in terms, terms.toString())
    }

    @Test
    fun keepsANameWhoseFirstCharacterIsCommonElsewhere() {
        // `云` appears hundreds of times (`云韵`, `云岚宗`). That must not make
        // `云棱` look like a fragment of it.
        val block = buildList {
            repeat(6) { add("云棱 站 在 门前 。") }
            repeat(40) { add("云韵 抬 手 。") }
        }.joinToString(" ")
        val terms = CjkTermExtractor(whitespace).extractFromBlocks(listOf(block), "zh")
            .map { it.canonicalOriginal }
            .toSet()
        assertTrue("云棱" in terms, terms.toString())
        assertFalse("云棱站" in terms, terms.toString())
    }
}
