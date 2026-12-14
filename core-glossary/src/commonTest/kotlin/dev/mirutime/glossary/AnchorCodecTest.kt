package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnchorCodecTest {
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

    @Test
    fun inlineTranslationPutsTheTargetTermInsideTheBrackets() {
        val snap = snapshot(term("u1", "Kōe", "Коэ"))
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(0 to "Kōe waited outside."),
            matcher = matcher,
            snapshot = snap,
            inner = AnchorInner.TARGET,
        )

        assertEquals("⟦1:Коэ⟧ waited outside.", req.blocks[0])
        val appendix = AnchorCodec.buildLlmPromptAppendix("", req, inner = AnchorInner.TARGET)
        assertTrue("already contain the target-language term" in appendix)
        assertFalse("Replace the text inside each anchor" in appendix)
    }

    @Test
    fun sourceSurfaceStaysInsideTheBracketsByDefault() {
        val snap = snapshot(term("u1", "Kōe", "Коэ"))
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(0 to "Kōe waited outside."),
            matcher = matcher,
            snapshot = snap,
        )

        assertEquals("⟦1:Kōe⟧ waited outside.", req.blocks[0])
        val appendix = AnchorCodec.buildLlmPromptAppendix("", req)
        assertTrue("Replace the text inside each anchor" in appendix)
    }

    @Test
    fun injectsAndValidatesBijectionAndToleratesFormatting() {
        val snap = snapshot(
            term("u1", "Spirit Core", "Ядро Духа"),
            term("u2", "Golden Road", "Золотом Пути", TranslationOrigin.IMPORT),
        )
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(0 to "He took the Spirit Core on the Golden Road."),
            matcher = matcher,
            snapshot = snap,
        )
        assertEquals("He took the ⟦1:Spirit Core⟧ on the ⟦2:Golden Road⟧.", req.blocks[0])

        val appendix = AnchorCodec.buildLlmPromptAppendix("Base prompt.", req)
        assertTrue("Glossary: Spirit Core=Ядро Духа; Golden Road=Золотом Пути" in appendix)

        // Simulate provider spacing, fullwidth colon, and word reordering.
        val translated = mapOf(0 to "На ⟦ 2 ： Золотом Пути ⟧ он взял ⟦1 : Ядро Духа⟧.")
        val result = AnchorCodec.extractAndValidate(
            translatedBlocks = translated,
            request = req,
            targetLang = "ru",
        )
        assertTrue(result.failedBlockIndices.isEmpty())
        assertEquals("На Золотом Пути он взял Ядро Духа.", result.cleanedBlocks[0])
        assertEquals(2, result.spansByBlock[0]?.size)
        assertEquals(setOf("u1", "u2"), result.spansByBlock[0]?.map { it.termUid }?.toSet())
    }

    @Test
    fun skipsLiteralBracketBlocksWithoutDestroyingAuthorText() {
        val snap = snapshot(term("u1", "Spirit Core", "Ядро Духа"))
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(
                0 to "⟦Status: Spirit Core Lv.1⟧",
                1 to "Regular Spirit Core block.",
            ),
            matcher = matcher,
            snapshot = snap,
        )
        assertTrue(0 in req.skippedLiteralBlockIndices)
        assertFalse(0 in req.anchoredBlockIndices)
        assertEquals("⟦Status: Spirit Core Lv.1⟧", req.blocks[0])
        assertEquals("Regular ⟦1:Spirit Core⟧ block.", req.blocks[1])

        val res = AnchorCodec.extractAndValidate(
            translatedBlocks = mapOf(
                0 to "⟦Статус: Ядро Духа Ур.1⟧",
                1 to "Обычный блок ⟦1:Ядра Духа⟧.",
            ),
            request = req,
            targetLang = "ru",
        )
        assertTrue(res.failedBlockIndices.isEmpty())
        // Author's literal brackets on block 0 must remain completely intact!
        assertEquals("⟦Статус: Ядро Духа Ур.1⟧", res.cleanedBlocks[0])
        assertEquals("Обычный блок Ядра Духа.", res.cleanedBlocks[1])
    }

    @Test
    fun appendixMarksTheGlossaryGenderAndForbidsDictionaryForms() {
        val snap = snapshot(
            term("u1", "Aizen", "Айзен", gender = " F "),
            term("u2", "Spirit Core", "Ядро Духа"),
        )
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(0 to "Aizen held the Spirit Core."),
            matcher = matcher,
            snapshot = snap,
        )

        val appendix = AnchorCodec.buildLlmPromptAppendix("Base prompt.", req)
        assertTrue("Aizen=Айзен (f)" in appendix)
        assertTrue("Spirit Core=Ядро Духа" in appendix)
        // Only the entry that has a gender is marked.
        assertFalse("Spirit Core=Ядро Духа (" in appendix)
        assertTrue("character's own gender" in appendix)
        assertTrue("never paste the dictionary form" in appendix)
    }

    @Test
    fun appendixAddsNoGenderMarkerWhenNoEntryHasOne() {
        val snap = snapshot(term("u1", "Spirit Core", "Ядро Духа"))
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(0 to "He took the Spirit Core."),
            matcher = matcher,
            snapshot = snap,
        )

        val appendix = AnchorCodec.buildLlmPromptAppendix("Base prompt.", req)
        assertTrue("Glossary: Spirit Core=Ядро Духа" in appendix)
        assertFalse(')' in appendix)
    }

    @Test
    fun stripsModelInventedAnchorsFromBlocksThatWereNeverAnchored() {
        val snap = snapshot(term("u1", "Spirit Core", "Ядро Духа"))
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(
                0 to "Nothing to anchor here.",
                1 to "Author wrote ⟦x⟧ in prose.",
            ),
            matcher = matcher,
            snapshot = snap,
        )
        assertFalse(0 in req.anchoredBlockIndices)
        assertTrue(1 in req.skippedLiteralBlockIndices)

        val res = AnchorCodec.extractAndValidate(
            translatedBlocks = mapOf(
                0 to "Здесь ⟦1:Ядро Духа⟧ ничего.",
                1 to "Автор написал ⟦x⟧ в тексте.",
            ),
            request = req,
            targetLang = "ru",
        )

        assertEquals("Здесь Ядро Духа ничего.", res.cleanedBlocks[0])
        assertEquals("Автор написал ⟦x⟧ в тексте.", res.cleanedBlocks[1])
    }

    @Test
    fun fabricatedAnchorContentFailsTheBlockWithoutRewriting() {
        val snap = snapshot(term("u1", "Spirit Core", "Ядро Духа"))
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(0 to "He took the Spirit Core."),
            matcher = matcher,
            snapshot = snap,
            inner = AnchorInner.TARGET,
        )

        val res = AnchorCodec.extractAndValidate(
            translatedBlocks = mapOf(0 to "Он взял ⟦1:и пошёл домой⟧ вчера."),
            request = req,
            targetLang = "ru",
        )

        assertEquals(setOf(0), res.failedBlockIndices)
        // A non-term surface is content, not a broken protocol.
        assertTrue(res.structuralFailedBlockIndices.isEmpty())
        assertEquals("Он взял и пошёл домой вчера.", res.cleanedBlocks[0])
        assertTrue(res.spansByBlock.isEmpty())
    }

    @Test
    fun detectsCorruptedDuplicateInventedOrUnclosedAnchorsAndSanitizes() {
        val snap = snapshot(term("u1", "Spirit Core", "Ядро Духа"))
        val matcher = AhoCorasickMatcher.compile(snap.anchorableEntries())
        val req = AnchorCodec.injectAnchors(
            blocks = mapOf(
                0 to "Missing anchor Spirit Core",
                1 to "Duplicate Spirit Core",
                2 to "Invented ID Spirit Core",
                3 to "Broken bracket Spirit Core",
            ),
            matcher = matcher,
            snapshot = snap,
        )
        val res = AnchorCodec.extractAndValidate(
            translatedBlocks = mapOf(
                0 to "Потеряно Ядро Духа",
                1 to "Дубль ⟦2:Ядро Духа⟧ ⟦2:Ядро Духа⟧",
                2 to "Чужой ⟦99:Ядро Духа⟧",
                3 to "Сломано ⟦4:Ядро Духа",
            ),
            request = req,
            targetLang = "ru",
        )
        assertEquals(setOf(0, 1, 2, 3), res.failedBlockIndices)
        assertEquals(setOf(0, 1, 2, 3), res.structuralFailedBlockIndices)
        res.cleanedBlocks.values.forEach { clean ->
            assertFalse('⟦' in clean || '⟧' in clean, "Leaked marker in $clean")
        }
    }
}
