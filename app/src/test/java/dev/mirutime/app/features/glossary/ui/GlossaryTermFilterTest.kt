package dev.mirutime.app.features.glossary.ui

import dev.mirutime.data.library.GlossaryTermEntity
import dev.mirutime.data.library.GlossaryTermItem
import dev.mirutime.glossary.TermCategory
import org.junit.Assert.assertEquals
import org.junit.Test

class GlossaryTermFilterTest {

    private fun term(
        uid: String,
        original: String,
        preferred: String?,
        ignored: Boolean = false,
        category: TermCategory? = null,
    ) = GlossaryTermItem(
        term = GlossaryTermEntity(
            glossaryId = 1L,
            termUid = uid,
            canonicalOriginal = original,
            normalizedOriginal = original.lowercase(),
            category = category?.name,
            ignored = ignored,
            origin = "USER",
            createdAt = 0L,
            updatedAt = 0L,
        ),
        preferred = preferred,
        variants = emptyList(),
    )

    private val terms = listOf(
        term("a", "Aria", "Ария", category = TermCategory.CHARACTER),
        term("b", "Bramble", null),
        term("c", "Cinder", "Пепел", category = TermCategory.PLACE),
        term("d", "Dusk", "Сумрак", ignored = true),
        term("e", "Ember", null, category = TermCategory.PLACE),
    )

    private fun ids(
        status: TermStatus,
        categories: Set<TermCategory> = emptySet(),
        needle: String = "",
    ) = visibleTerms(terms, status, categories, needle).map { it.term.termUid }

    @Test
    fun `status rail splits translated, untranslated and ignored terms`() {
        assertEquals(listOf("b", "e", "a", "c", "d"), ids(TermStatus.ALL))
        assertEquals(listOf("a", "c"), ids(TermStatus.ACTIVE))
        assertEquals(listOf("b", "e"), ids(TermStatus.NO_TRANSLATION))
        assertEquals(listOf("d"), ids(TermStatus.IGNORED))
    }

    @Test
    fun `an ignored term is not active even when it carries a translation`() {
        assertEquals(listOf("d"), ids(TermStatus.IGNORED))
        assertEquals(listOf("a", "c"), ids(TermStatus.ACTIVE))
    }

    @Test
    fun `terms waiting for a translation sort first`() {
        assertEquals(listOf("b", "e", "a", "c", "d"), ids(TermStatus.ALL))
    }

    @Test
    fun `category and search narrow the same axis as the rails`() {
        assertEquals(listOf("a"), ids(TermStatus.ALL, setOf(TermCategory.CHARACTER)))
        assertEquals(listOf("a"), ids(TermStatus.ALL, needle = "ri"))
        assertEquals(listOf("a"), ids(TermStatus.ALL, needle = "ария"))
        assertEquals(emptyList<String>(), ids(TermStatus.ACTIVE, needle = "bramble"))
    }

    @Test
    fun `several categories widen the filter and status still narrows it`() {
        // OR inside the set: both categories survive (a term with no category
        // never matches a chosen one).
        assertEquals(
            listOf("e", "a", "c"),
            ids(TermStatus.ALL, setOf(TermCategory.CHARACTER, TermCategory.PLACE)),
        )
        // AND with the status rail: only the untranslated place term is left.
        assertEquals(
            listOf("e"),
            ids(TermStatus.NO_TRANSLATION, setOf(TermCategory.CHARACTER, TermCategory.PLACE)),
        )
        // An uncategorised term never matches a chosen category.
        assertEquals(
            emptyList<String>(),
            ids(TermStatus.NO_TRANSLATION, setOf(TermCategory.CHARACTER)),
        )
    }

    @Test
    fun `an empty category set means every category`() {
        assertEquals(ids(TermStatus.ALL), ids(TermStatus.ALL, emptySet()))
        // Every category selected still drops the terms that have none.
        assertEquals(listOf("e", "a", "c"), ids(TermStatus.ALL, TermCategory.entries.toSet()))
    }

    @Test
    fun `blank preferred translation counts as missing`() {
        val blank = listOf(term("z", "Zero", "   "))
        assertEquals(
            listOf("z"),
            visibleTerms(blank, TermStatus.NO_TRANSLATION, emptySet(), "").map { it.term.termUid },
        )
        assertEquals(
            emptyList<String>(),
            visibleTerms(blank, TermStatus.ACTIVE, emptySet(), "").map { it.term.termUid },
        )
    }
}
