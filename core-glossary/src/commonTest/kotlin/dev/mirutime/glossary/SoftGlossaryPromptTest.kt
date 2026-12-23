package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SoftGlossaryPromptTest {
    private fun snapshot(vararg entries: EffectiveGlossaryEntry) = EffectiveGlossarySnapshot(
        bookId = 1L,
        sourceLanguage = "en",
        targetLanguage = "ru",
        revision = 1L,
        entries = entries.toList(),
    )

    private fun term(
        uid: String,
        orig: String,
        tr: String?,
        origin: TranslationOrigin = TranslationOrigin.USER,
        gender: String? = null,
    ) = EffectiveGlossaryEntry(
        termUid = uid,
        glossaryUid = "g1",
        scope = GlossaryScope.BOOK,
        layerPriority = 0,
        canonicalOriginal = orig,
        variants = emptyList(),
        caseSensitive = false,
        category = TermCategory.ITEM,
        gender = gender,
        translation = tr,
        origin = origin,
    )

    private fun entriesOf(vararg entries: EffectiveGlossaryEntry) = entries.toList()

    @Test
    fun buildsInstructionsAndGlossaryWithGenderBadges() {
        val appendix = SoftGlossaryPrompt.build(
            entriesOf(
                term("u1", "Aizen", "Айзен", gender = " F "),
                term("u2", "Spirit Core", "Ядро Духа"),
            ),
        )

        assertTrue(
            appendix.startsWith(
                "The glossary below lists preferred target-language renderings for terms that occur in this chapter.",
            ),
        )
        assertTrue(
            appendix.contains(
                "Use each rendering when the corresponding source term appears, and inflect it naturally " +
                    "for its grammatical role in the sentence.",
            ),
        )
        assertTrue(
            appendix.contains(
                "Prefer natural, fluent phrasing over a literal or forced insertion; " +
                    "if a term cannot fit grammatically, translate the concept faithfully instead.",
            ),
        )
        assertTrue(appendix.contains("character's own gender"))
        assertTrue(appendix.contains("distinct from the grammatical gender of the source-language word"))
        assertTrue(appendix.contains("do not invent gender information when uncertain"))
        assertTrue(appendix.contains("\nGlossary: Aizen=Айзен (f); Spirit Core=Ядро Духа"))
        // Only the entry that has a gender is marked.
        assertFalse("Spirit Core=Ядро Духа (" in appendix)
        assertFalse('⟦' in appendix || '⟧' in appendix)
    }

    @Test
    fun emptyEntriesBuildNoAppendix() {
        assertEquals("", SoftGlossaryPrompt.build(emptyList()))
        assertEquals("", SoftGlossaryPrompt.build(entriesOf(term("u1", "Spirit Core", null))))
        assertEquals("", SoftGlossaryPrompt.build(entriesOf(term("u1", "Spirit Core", "   "))))
    }

    @Test
    fun capsTheGlossaryAt32Terms() {
        val entries = (0 until 40).map { i -> term("u$i", "Term $i", "Термин $i") }
        val appendix = SoftGlossaryPrompt.build(entries)
        val listed = appendix.substringAfter("\nGlossary: ").split("; ")
        assertEquals(32, listed.size)
        assertEquals("Term 0=Термин 0", listed.first())
        assertEquals("Term 31=Термин 31", listed.last())
        assertFalse("Term 32=Термин 32" in appendix)
    }

    @Test
    fun relevantEntriesKeepFirstAppearanceOrderLongestMatchAndSkipBlankTranslations() {
        val snap = snapshot(
            term("u1", "Azure Dragon", "Лазурный Дракон"),
            term("u2", "Star Lotus", "Звёздный Лотос"),
            term("u3", "Core", "Ядро"),
            term("u4", "Spirit Core", "Ядро Духа"),
            term("u5", "Missing", null),
        )
        // Compile all entries, including the untranslated one, so the skip is
        // exercised rather than hidden by snapshot.translatedEntries().
        val matcher = AhoCorasickMatcher.compile(snap.entries)
        val relevant = SoftGlossaryPrompt.relevantEntries(
            blocks = listOf(
                "Star Lotus bloomed near the Spirit Core and Missing.",
                "Azure Dragon arrived and Star Lotus left.",
            ),
            matcher = matcher,
        )

        assertEquals(
            listOf("Star Lotus", "Spirit Core", "Azure Dragon"),
            relevant.map { it.canonicalOriginal },
        )
        val appendix = SoftGlossaryPrompt.build(relevant)
        assertTrue(
            appendix.endsWith(
                "Glossary: Star Lotus=Звёздный Лотос; Spirit Core=Ядро Духа; Azure Dragon=Лазурный Дракон",
            ),
        )
    }

    @Test
    fun relevantEntriesRespectTheCap() {
        val entries = (0 until 40).map { i -> term("u$i", "Term $i", "Термин $i") }
        val matcher = AhoCorasickMatcher.compile(entries)
        val relevant = SoftGlossaryPrompt.relevantEntries(
            blocks = listOf(entries.joinToString(" ") { it.canonicalOriginal }),
            matcher = matcher,
        )

        assertEquals(32, relevant.size)
        assertEquals("Term 0", relevant.first().canonicalOriginal)
        assertEquals("Term 31", relevant.last().canonicalOriginal)
    }

    @Test
    fun zeroOrNegativeLimitProducesNoAppendix() {
        val entries = entriesOf(term("u1", "Aizen", "Айзен"))
        val matcher = AhoCorasickMatcher.compile(entries)

        assertEquals(emptyList(), SoftGlossaryPrompt.relevantEntries(listOf("Aizen"), matcher, maxTerms = 0))
        assertEquals(emptyList(), SoftGlossaryPrompt.relevantEntries(listOf("Aizen"), matcher, maxTerms = -1))
        assertEquals("", SoftGlossaryPrompt.build(entries, maxTerms = 0))
        assertEquals("", SoftGlossaryPrompt.build(entries, maxTerms = -3))
    }

    @Test
    fun unknownGenderTagIsPassedThroughVerbatim() {
        val appendix = SoftGlossaryPrompt.build(
            entriesOf(
                term("u1", "Aizen", "Айзен", gender = " x "),
                term("u2", "Rukia", "Рукия", gender = "N"),
            ),
        )

        assertTrue(appendix.endsWith("Glossary: Aizen=Айзен (x); Rukia=Рукия (n)"))
    }
}
