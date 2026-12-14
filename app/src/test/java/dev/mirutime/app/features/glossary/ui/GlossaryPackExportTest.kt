package dev.mirutime.app.features.glossary.ui

import dev.mirutime.data.library.GlossaryEntity
import dev.mirutime.data.library.GlossaryTermEntity
import dev.mirutime.data.library.GlossaryTermItem
import dev.mirutime.glossary.GlossaryScope
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A pack is user-curated content: surfaces an LLM observed while translating
 * stay local, or every export would ship machine spellings as if the user had
 * written them.
 */
class GlossaryPackExportTest {

    private fun item(
        source: String,
        preferred: String,
        variants: List<String> = emptyList(),
        observed: List<String> = emptyList(),
    ) = GlossaryTermItem(
        term = GlossaryTermEntity(
            glossaryId = 1L,
            termUid = "u-$source",
            canonicalOriginal = source,
            normalizedOriginal = source.lowercase(),
            caseSensitive = true,
            ignored = false,
            origin = "USER",
            createdAt = 1L,
            updatedAt = 1L,
        ),
        preferred = preferred,
        variants = variants,
        observedVariants = observed,
    )

    @Test
    fun `a pack carries curated variants and never observed surfaces`() {
        val glossary = GlossaryEntity(
            glossaryId = 1L,
            uid = "g1",
            scope = GlossaryScope.GLOBAL.name,
            bookId = null,
            name = "Shared",
            sourceLanguage = "zh",
            targetLanguage = "ru",
            enabled = true,
            createdAt = 1L,
            updatedAt = 1L,
        )

        val pack = buildPack(
            glossary = glossary,
            items = listOf(
                item("萧炎", "Сяо Янь", variants = listOf("Сяо Янь-младший"), observed = listOf("Сяо Яня")),
            ),
            targetLang = "ru",
        )

        assertEquals(listOf("Сяо Янь-младший"), pack.terms.single().variants)
        assertEquals("Shared", pack.name)
    }

    @Test
    fun `an ignored term is not exported`() {
        val glossary = GlossaryEntity(
            glossaryId = 1L,
            uid = "g1",
            scope = GlossaryScope.GLOBAL.name,
            bookId = null,
            name = "Shared",
            sourceLanguage = "zh",
            targetLanguage = "ru",
            enabled = true,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val ignored = item("云韵", "Юньюнь").let {
            it.copy(term = it.term.copy(ignored = true))
        }

        val pack = buildPack(glossary, listOf(ignored), "ru")

        assertEquals(emptyList<Any>(), pack.terms)
    }
}
