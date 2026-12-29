package dev.mirutime.feature.reader.ui

import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.feature.reader.paged.PageAlt
import dev.mirutime.feature.reader.paged.PageLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionGlossaryTest {

    private val labels = SelectionMenuLabels(
        copy = "Copy",
        search = "Search",
        replace = "Replace",
        glossary = "Glossary",
        share = "Share",
        dictionary = "Dictionary",
        selectAll = "Select all",
    )

    private fun actions(
        onReplace: ((String) -> Unit)? = null,
        onDictionary: ((String) -> Unit)? = null,
        onAddToGlossary: ((String?, Boolean, String) -> Unit)? = null,
    ) = SelectionActions(
        onSearch = {},
        onShare = {},
        onCopy = {},
        onReplace = onReplace,
        onDictionary = onDictionary,
        onAddToGlossary = onAddToGlossary,
    )

    @Test
    fun `original-only selection is not translated`() {
        assertFalse(
            selectionIsTranslated(
                original = "alpha beta",
                translated = null,
                parallel = false,
                translationFirst = true,
                selected = "beta",
            ),
        )
    }

    @Test
    fun `translated-only mode marks every selection translated`() {
        assertTrue(
            selectionIsTranslated(
                original = "alpha beta",
                translated = "альфа бета",
                parallel = false,
                translationFirst = false,
                selected = "бета",
            ),
        )
    }

    @Test
    fun `parallel selection takes the side that uniquely contains it`() {
        val original = "alpha beta"
        val translated = "альфа бета"
        assertFalse(
            selectionIsTranslated(original, translated, parallel = true, translationFirst = true, selected = "beta"),
        )
        assertFalse(
            selectionIsTranslated(original, translated, parallel = true, translationFirst = false, selected = "beta"),
        )
        assertTrue(
            selectionIsTranslated(original, translated, parallel = true, translationFirst = true, selected = "бета"),
        )
        assertTrue(
            selectionIsTranslated(original, translated, parallel = true, translationFirst = false, selected = "бета"),
        )
    }

    @Test
    fun `parallel ambiguous selection follows translation order`() {
        assertTrue(
            selectionIsTranslated(
                original = "beta",
                translated = "beta",
                parallel = true,
                translationFirst = true,
                selected = "beta",
            ),
        )
        assertFalse(
            selectionIsTranslated(
                original = "beta",
                translated = "beta",
                parallel = true,
                translationFirst = false,
                selected = "beta",
            ),
        )
    }

    @Test
    fun `multiline selection matches wrapped Latin and CJK lines`() {
        assertTrue(containsSelection("alpha beta", "alpha\nbeta"))
        assertTrue(containsSelection("青铜长桌", "青铜\n长桌"))
        assertFalse(containsSelection("alpha beta", "alpha\ngamma"))
        assertFalse(containsSelection("alpha beta", "\n"))
        assertFalse(containsSelection("alpha beta", " \n "))
        assertFalse(containsSelection("alpha beta", " "))
    }

    @Test
    fun `multiline parallel selection resolves the side that contains it`() {
        assertFalse(
            selectionIsTranslated(
                original = "alpha beta",
                translated = "альфа бета",
                parallel = true,
                translationFirst = true,
                selected = "alpha\nbeta",
            ),
        )
        assertTrue(
            selectionIsTranslated(
                original = "alpha beta",
                translated = "альфа бета",
                parallel = true,
                translationFirst = false,
                selected = "альфа\nбета",
            ),
        )
    }

    @Test
    fun `paged line selection texts follow the painted copy`() {
        val both = PageLine(
            blockId = BlockId("ch", 0),
            kind = BlockKind.Paragraph,
            start = 0,
            end = 4,
            heightPx = 12f,
            spacingBeforePx = 0f,
            alt = PageAlt(start = 0, end = 5, heightPx = 8f),
        )
        assertEquals("orig" to "trans", pagedLineSelectionTexts(both, "original", "translation"))

        val translatedOnly = both.copy(alt = PageAlt(start = 0, end = 5, heightPx = 0f))
        assertEquals("" to "trans", pagedLineSelectionTexts(translatedOnly, "original", "translation"))

        val single = both.copy(start = 0, end = 4, alt = null)
        assertEquals("orig" to null, pagedLineSelectionTexts(single, "original", null))
        assertEquals("" to "orig", pagedLineSelectionTexts(single, "unused", "origblock"))
    }

    @Test
    fun `menu items keep the required order with every action available`() {
        val items = selectionMenuItems(
            labels,
            actions(
                onReplace = {},
                onDictionary = {},
                onAddToGlossary = { _, _, _ -> },
            ),
        )
        assertEquals(
            listOf(
                SelectionMenuId.COPY,
                SelectionMenuId.SEARCH,
                SelectionMenuId.REPLACE,
                SelectionMenuId.GLOSSARY,
                SelectionMenuId.SHARE,
                SelectionMenuId.DICTIONARY,
                SelectionMenuId.SELECT_ALL,
            ),
            items.map { it.id },
        )
        assertEquals(
            listOf("Copy", "Search", "Replace", "Glossary", "Share", "Dictionary", "Select all"),
            items.map { it.label },
        )
    }

    @Test
    fun `optional actions disappear without reordering the rest`() {
        val items = selectionMenuItems(labels, actions())
        assertEquals(
            listOf(
                SelectionMenuId.COPY,
                SelectionMenuId.SEARCH,
                SelectionMenuId.SHARE,
                SelectionMenuId.SELECT_ALL,
            ),
            items.map { it.id },
        )
        assertEquals(items.first().id, SelectionMenuId.COPY)
        assertEquals(items.last().id, SelectionMenuId.SELECT_ALL)
    }
}
