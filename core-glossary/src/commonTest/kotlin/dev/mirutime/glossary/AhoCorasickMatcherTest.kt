package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AhoCorasickMatcherTest {
    private fun entry(
        uid: String,
        original: String,
        variants: List<String> = emptyList(),
        caseSensitive: Boolean = false,
        scope: GlossaryScope = GlossaryScope.BOOK,
        layerPriority: Int = 0,
    ) = EffectiveGlossaryEntry(
        termUid = uid,
        glossaryUid = "g1",
        scope = scope,
        layerPriority = layerPriority,
        canonicalOriginal = original,
        variants = variants,
        caseSensitive = caseSensitive,
        category = null,
        translation = "T_$uid",
        origin = TranslationOrigin.USER,
    )

    @Test
    fun longestNonOverlappingMatchWinsAndRespectsWordBoundaries() {
        val matcher = AhoCorasickMatcher.compile(
            listOf(
                entry("1", "Core"),
                entry("2", "Spirit Core"),
                entry("3", "Path", caseSensitive = true),
            ),
        )
        val text = "He found a Core inside his Spirit Core, not a Score, on the path to the Path."
        val matches = matcher.findMatches(text)
        assertEquals(
            listOf(
                "Core" to "1",
                "Spirit Core" to "2",
                "Path" to "3",
            ),
            matches.map { it.matchedText to it.entry.termUid },
        )
    }

    @Test
    fun cjkTermsMatchWithoutWhitespaceAndSupportVariants() {
        val matcher = AhoCorasickMatcher.compile(
            listOf(
                entry("1", "灵核", variants = listOf("灵石核心")),
                entry("2", "青云宗"),
            ),
        )
        val matches = matcher.findMatches("他在青云宗炼化了灵石核心和灵核。")
        assertEquals(listOf("2", "1", "1"), matches.map { it.entry.termUid })
    }

    @Test
    fun automatonCacheRespectsRevisionAndLruBound() {
        val cache = GlossaryAutomatonCache(maxEntries = 2)
        val s1 = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, listOf(entry("1", "Spirit Core")))
        val s1Same = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, listOf(entry("1", "Spirit Core")))
        val s1Updated = EffectiveGlossarySnapshot(1L, "en", "ru", 2L, listOf(entry("1", "Spirit Core")))
        val s2 = EffectiveGlossarySnapshot(2L, "en", "ru", 1L, listOf(entry("2", "Golden Road")))
        val s3 = EffectiveGlossarySnapshot(3L, "en", "ru", 1L, listOf(entry("3", "Jade Seal")))

        val m1 = cache.getOrCompile(s1)
        assertSame(m1, cache.getOrCompile(s1Same))
        assertNotSame(m1, cache.getOrCompile(s1Updated))

        // Touch s2 and s3 to evict s1Updated (maxEntries = 2).
        cache.getOrCompile(s2)
        cache.getOrCompile(s3)
        assertNotSame(m1, cache.getOrCompile(s1Updated))
    }

    @Test
    fun stressTest3000And10000Terms() {
        fun runScale(termCount: Int) {
            val entries = (1..termCount).map { i ->
                entry("u$i", "Cultivation Rank $i", variants = listOf("Rank $i"))
            }
            val matcher = AhoCorasickMatcher.compile(entries)
            val paragraph = buildString {
                repeat(40) { idx ->
                    val id = ((idx * 239) % termCount) + 1
                    append("Disciple reached Cultivation Rank $id after absorbing Rank $id. ")
                }
            }
            val matches = matcher.findMatches(paragraph)
            assertEquals(80, matches.size)
            assertTrue(matches.all { it.matchedText.startsWith("Cultivation Rank ") || it.matchedText.startsWith("Rank ") })
        }

        runScale(3_000)
        runScale(10_000)
    }
}
