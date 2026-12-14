package dev.mirutime.translator.internal

import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChunkingAnchorTest {
    @Test
    fun splitToBudgetNeverTearsAnchorOnWhitespaceOrSentence() {
        val text = "He walked slowly along the road while holding the ⟦1:Immortal Spirit Core⟧ tightly."
        val plan = splitToBudget(
            units = listOf(TranslationUnit("0", text)),
            maxChars = 58, // lands directly inside `⟦1:Immortal Spirit Core⟧`
            provider = ProviderId.OPENAI,
        )
        assertTrue(plan.units.size >= 2)
        plan.units.forEach { unit ->
            val opens = unit.text.count { it == '⟦' }
            val closes = unit.text.count { it == '⟧' }
            assertTrue(opens == closes, "Torn anchor in part: ${unit.text}")
            assertFalse(unit.text.contains("⟦1:Immortal\n"), "Split inside anchor")
        }
    }

    @Test
    fun hardSplitMovesCutOutsideAnchor() {
        val text = "abcdefghij⟦12:VeryLongCultivationTechniqueWithoutSpaces⟧klmnopqrstuvwxyz"
        val plan = splitToBudget(
            units = listOf(TranslationUnit("0", text)),
            maxChars = 25,
            provider = ProviderId.GEMINI,
        )
        assertTrue(plan.units.size >= 2)
        assertTrue(
            plan.units.any { it.text.contains("⟦12:VeryLongCultivationTechniqueWithoutSpaces⟧") },
            "Anchor must stay intact in one part: ${plan.units.map { it.text }}",
        )
    }

    @Test
    fun renderPromptPreservesDefaultAndEscapesAppendixPlaceholders() {
        val en = LanguageCode.parse("en")
        val ru = LanguageCode.parse("ru")

        val withAppendixOnDefault = renderPrompt(
            PromptSpec(text = "", ephemeralAppendix = "Rules with literal {target_language}"),
            source = en,
            target = ru,
        )
        assertTrue(withAppendixOnDefault.startsWith("Translate from en to ru."))
        assertTrue(withAppendixOnDefault.endsWith("\n\nRules with literal {target_language}"))

        val basePlain = renderBasePrompt(PromptSpec(text = ""), en, ru)
        val baseWithAppendix = renderBasePrompt(
            PromptSpec(text = "", ephemeralAppendix = "Rules"),
            en,
            ru,
        )
        assertEquals(stableHash(basePlain), stableHash(baseWithAppendix))

        val customRendered = renderPrompt(
            PromptSpec(
                text = "Custom {source_language}->{target_language}",
                ephemeralAppendix = "Literal {source_language}",
            ),
            source = en,
            target = ru,
        )
        assertEquals("Custom en->ru\n\nLiteral {source_language}", customRendered)
    }
}
