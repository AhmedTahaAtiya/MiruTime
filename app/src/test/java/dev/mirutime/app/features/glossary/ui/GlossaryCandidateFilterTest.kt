package dev.mirutime.app.features.glossary.ui

import dev.mirutime.data.library.GlossaryCandidateEntity
import dev.mirutime.data.library.GlossaryTermEntity
import dev.mirutime.data.library.GlossaryTermItem
import org.junit.Assert.assertEquals
import org.junit.Test

class GlossaryCandidateFilterTest {

    private fun candidate(source: String, count: Int = 3) = GlossaryCandidateEntity(
        bookId = 1L,
        source = source,
        count = count,
        chapters = 2,
        category = null,
        scannedAt = 0L,
    )

    private fun term(original: String) = GlossaryTermItem(
        term = GlossaryTermEntity(
            glossaryId = 1L,
            termUid = original.lowercase(),
            canonicalOriginal = original,
            normalizedOriginal = original.lowercase(),
            category = null,
            ignored = false,
            origin = "USER",
            createdAt = 0L,
            updatedAt = 0L,
        ),
        preferred = "перевод",
        variants = emptyList(),
    )

    @Test
    fun `a candidate that already has a term is hidden`() {
        val rows = listOf(candidate("Aria"), candidate("Bramble"), candidate("Cinder"))
        val shown = visibleCandidates(rows, listOf(term("Aria")), needle = "").map { it.source }
        assertEquals(listOf("Bramble", "Cinder"), shown)
    }

    @Test
    fun `matching ignores case and surrounding spaces`() {
        val rows = listOf(candidate("  ARIA "), candidate("bramble"))
        val shown = visibleCandidates(rows, listOf(term("Aria"), term("Bramble")), needle = "").map { it.source }
        assertEquals(emptyList<String>(), shown)
    }

    @Test
    fun `no terms keeps every candidate in scan order`() {
        val rows = listOf(candidate("Aria", 9), candidate("Bramble", 2))
        assertEquals(rows, visibleCandidates(rows, emptyList(), needle = ""))
        assertEquals(
            emptyList<GlossaryCandidateEntity>(),
            visibleCandidates(emptyList(), listOf(term("Aria")), needle = ""),
        )
    }

    @Test
    fun `the search narrows by source, ignoring case and edge spaces`() {
        val rows = listOf(candidate("Aria"), candidate("Bramble"), candidate("Cinder"))
        assertEquals(
            listOf("Aria"),
            visibleCandidates(rows, emptyList(), needle = "  ar ").map { it.source },
        )
        assertEquals(
            emptyList<String>(),
            visibleCandidates(rows, emptyList(), needle = "zephyr"),
        )
        // A blank query is no filter at all, and the term filter still applies.
        assertEquals(
            listOf("Bramble"),
            visibleCandidates(rows, listOf(term("Aria"), term("Cinder")), needle = "   ").map { it.source },
        )
    }

    @Test
    fun `candidate variants keep their frequency order`() {
        val row = candidate("Kōe").copy(variantsJson = """["Кое","Кэо","Коэ-сан"]""")
        assertEquals(listOf("Кое", "Кэо", "Коэ-сан"), candidateVariants(row))
    }

    @Test
    fun `a candidate without usable variants shows none`() {
        assertEquals(emptyList<String>(), candidateVariants(candidate("Kōe")))
        assertEquals(emptyList<String>(), candidateVariants(candidate("Kōe").copy(variantsJson = "")))
        assertEquals(emptyList<String>(), candidateVariants(candidate("Kōe").copy(variantsJson = "not json")))
        assertEquals(emptyList<String>(), candidateVariants(candidate("Kōe").copy(variantsJson = """{"a":1}""")))
        assertEquals(listOf("Кое"), candidateVariants(candidate("Kōe").copy(variantsJson = """[" Кое ", ""]""")))
    }
}
