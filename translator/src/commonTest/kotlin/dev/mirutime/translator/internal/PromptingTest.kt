package dev.mirutime.translator.internal

import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.PromptSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PromptingTest {
    @Test
    fun `an empty terms array from every group stays an empty array`() {
        assertEquals("[]", aggregateTerms(listOf("[]")))
        assertEquals("[]", aggregateTerms(listOf("[]", "[]")))
    }

    @Test
    fun `a missing or malformed group never reads as a successful empty extraction`() {
        assertNull(aggregateTerms(listOf("[]", null)))
        assertNull(aggregateTerms(listOf("[]", "not-json")))
        assertNull(aggregateTerms(listOf("[]", "{}")))
        assertNull(aggregateTerms(emptyList()))
    }

    @Test
    fun `terms from every group are concatenated in order`() {
        assertEquals(
            """[{"s":"A","t":"А"},{"s":"B","t":"Б"}]""",
            aggregateTerms(listOf("""[{"s":"A","t":"А"}]""", """[{"s":"B","t":"Б"}]""")),
        )
        assertEquals(
            """[{"s":"A","t":"А"}]""",
            aggregateTerms(listOf("""[{"s":"A","t":"А"}]""", "[]")),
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
