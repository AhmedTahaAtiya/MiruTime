package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SurfaceTrimmerTest {
    private fun narrow(inner: String, known: String?, srcWords: Int): String? =
        SurfaceTrimmer.trim(inner, known, srcWords)?.let { inner.substring(it.first, it.last + 1) }

    @Test
    fun dropsLeadingNeighbourWord() {
        assertEquals("Цао Син", narrow("У Цао Син", "Цао Син", 2))
    }

    @Test
    fun dropsTrailingAndLeadingWordsAroundInflectedForm() {
        assertEquals("Цао Сина", narrow("Глаза Цао Сина", "Цао Син", 2))
        assertEquals("Цао Сина", narrow("Старший брат Цао Сина", "Цао Син", 2))
    }

    @Test
    fun keepsGenuinelyDifferentTranslationOfSameLength() {
        assertEquals("Городской господин Оран", narrow("Городской господин Оран", "Городской лорд Оран", 3))
    }

    @Test
    fun stripsEdgePunctuation() {
        assertEquals("Цао Син", narrow("«Цао Син,", "Цао Син", 2))
    }

    @Test
    fun rejectsLongSurfaceWithoutKnownTranslation() {
        assertNull(narrow("Старший брат великого Цао Сина", null, 2))
    }

    @Test
    fun rejectsLongSurfaceThatResemblesNothingKnown() {
        assertNull(narrow("совсем другой длинный текст здесь", "Цао Син", 2))
    }

    @Test
    fun votesGroupIgnoringCase() {
        assertEquals(
            MorphologyCluster.voteGroupKey("Городской Лорд Оран", "ru"),
            MorphologyCluster.voteGroupKey("городской лорд Оран", "ru"),
        )
    }

    @Test
    fun findsInflectedOccurrencesWithoutOverlap() {
        val text = "Затем Цао Син послал Цао Сина вперёд, а Цаорен остался."
        val found = SurfaceTrimmer.findOccurrences(text, "Цао Син").map { text.substring(it.first, it.last + 1) }
        assertEquals(listOf("Цао Син", "Цао Сина"), found)
    }

    @Test
    fun ignoresUnrelatedText() {
        assertEquals(emptyList(), SurfaceTrimmer.findOccurrences("Он пришёл домой.", "Цао Син"))
    }
}
