package dev.mirutime.feature.reader.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.em
import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.feature.reader.api.ReaderGlossaryBlock
import dev.mirutime.feature.reader.paged.PageAlt
import dev.mirutime.feature.reader.paged.PageLine
import dev.mirutime.feature.reader.paged.ReaderPage
import dev.mirutime.feature.tts.api.TtsHighlight
import dev.mirutime.glossary.EffectiveGlossaryEntry
import dev.mirutime.glossary.EffectiveGlossarySnapshot
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.glossary.GlossaryTextResolver
import dev.mirutime.glossary.RenderedTermRange
import dev.mirutime.glossary.ShowOriginalMode
import dev.mirutime.glossary.TranslatedTermSpan
import dev.mirutime.glossary.TranslationOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermTapAndGlossaryTest {

    private fun bookApprovedEntry(
        termUid: String,
        original: String,
        translation: String,
    ) = EffectiveGlossaryEntry(
        termUid = termUid,
        glossaryUid = "g1",
        scope = GlossaryScope.BOOK,
        layerPriority = 0,
        canonicalOriginal = original,
        variants = emptyList(),
        caseSensitive = false,
        category = null,
        translation = translation,
        note = null,
        origin = TranslationOrigin.USER,
    )

    @Test
    fun `applyGlossarySpans dims original suffix and leaves terms to the drawn band`() {
        val textColor = Color(0xFF112233)
        val spans = listOf(
            RenderedTermRange(start = 4, end = 12, termUid = "t1", isOriginalSuffix = false),
            RenderedTermRange(start = 12, end = 24, termUid = "t1", isOriginalSuffix = true),
            RenderedTermRange(start = 40, end = 48, termUid = "t2", isOriginalSuffix = false),
        )
        val styled = applyGlossarySpans(
            base = AnnotatedString("The Sun Core (Sun Core) glows."),
            spans = spans,
            sliceStart = 0,
            sliceEnd = 30,
            textColor = textColor,
        )

        // Terms carry no span: band and underline are painted from the line
        // baseline, so a span background/underline cannot add a second mark.
        assertEquals(1, styled.spanStyles.size)
        val suffixStyle = styled.spanStyles[0]
        assertEquals(12, suffixStyle.start)
        assertEquals(24, suffixStyle.end)
        assertEquals(0.95.em, suffixStyle.item.fontSize)
        // 0.78 keeps the suffix muted but at ~7:1 contrast on a dark theme.
        assertTrue(suffixStyle.item.color.alpha in 0.70f..0.85f)
        assertTrue(styled.spanStyles.none { it.item.textDecoration != null })
        assertTrue(styled.spanStyles.none { it.item.background.isSpecified })
    }

    @Test
    fun `mapHighlightToRendered shifts translated TTS offsets past ShowOriginal suffix`() {
        val snapshot = EffectiveGlossarySnapshot(
            bookId = 1L,
            sourceLanguage = "en",
            targetLanguage = "ru",
            revision = 1L,
            entries = listOf(bookApprovedEntry("u1", "Cloud Sect", "Секта Облаков")),
        )
        val raw = "Адепт Секта Облаков вошёл в зал."
        val spans = listOf(
            TranslatedTermSpan(
                start = 6,
                end = 19,
                termUid = "u1",
                surfaceAtTranslation = "Секта Облаков",
            ),
        )
        val resolved = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = raw,
            spans = spans,
            snapshot = snapshot,
            showOriginalMode = ShowOriginalMode.FIRST_IN_CHAPTER,
            targetLang = "ru",
        )
        // "вошёл" sits right after the injected " (Cloud Sect)" suffix in renderedText.
        val plainWordStart = resolved.plainText.indexOf("вошёл")
        val plainWordEnd = plainWordStart + "вошёл".length
        val blockId = BlockId("ch1", 0)
        val originalHighlight = TtsHighlight(
            blockId = blockId,
            start = plainWordStart,
            end = plainWordEnd,
            colorArgb = 0xFFFFFF00,
            paragraphColorArgb = 0x33FFFF00,
            translated = true,
        )

        val mapped = mapHighlightToRendered(originalHighlight, blockId, resolved.offsetMap)
        assertNotNull(mapped)
        val renderedWordStart = resolved.renderedText.indexOf("вошёл")
        assertEquals(renderedWordStart, mapped!!.start)
        assertEquals(renderedWordStart + "вошёл".length, mapped.end)

        // Original speech is never shifted by translated glossary OffsetMap.
        val nonTranslated = originalHighlight.copy(translated = false)
        assertEquals(nonTranslated, mapHighlightToRendered(nonTranslated, blockId, resolved.offsetMap))
    }

    @Test
    fun `pagedActiveParagraph and ttsFollowPage align via rendered OffsetMap in parallel mode`() {
        val chUrl = "book#ch=1"
        val blockId = BlockId(chUrl, 0)
        val block = ReaderBlock(blockId, BlockKind.Paragraph, "Cloud Sect arrived.")
        val snapshot = EffectiveGlossarySnapshot(
            bookId = 1L,
            sourceLanguage = "en",
            targetLanguage = "ru",
            revision = 1L,
            entries = listOf(bookApprovedEntry("u1", "Cloud Sect", "Секта Облаков")),
        )
        val resolved = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = "Секта Облаков прибыла. Затем ушла.",
            spans = listOf(TranslatedTermSpan(0, 13, "u1", "Секта Облаков")),
            snapshot = snapshot,
            showOriginalMode = ShowOriginalMode.EVERY_OCCURRENCE,
            targetLang = "ru",
        )
        val glossaryBlock = ReaderGlossaryBlock(
            plainText = resolved.plainText,
            renderedText = resolved.renderedText,
            clickableSpans = resolved.clickableSpans,
            offsetMap = resolved.offsetMap,
        )
        val secondSentencePlainStart = resolved.plainText.indexOf("Затем")
        val secondSentenceRenderedStart = resolved.renderedText.indexOf("Затем")

        val pages = listOf(
            ReaderPage(
                lines = listOf(
                    PageLine(
                        blockId = blockId,
                        kind = BlockKind.Paragraph,
                        start = 0,
                        end = block.original.length,
                        heightPx = 40f,
                        spacingBeforePx = 0f,
                        alt = PageAlt(0, secondSentenceRenderedStart, 30f),
                    ),
                ),
            ),
            ReaderPage(
                lines = listOf(
                    PageLine(
                        blockId = blockId,
                        kind = BlockKind.Paragraph,
                        start = 0,
                        end = block.original.length,
                        heightPx = 40f,
                        spacingBeforePx = 0f,
                        alt = PageAlt(secondSentenceRenderedStart, resolved.renderedText.length, 30f),
                    ),
                ),
            ),
        )

        val plainHighlight = TtsHighlight(
            blockId = blockId,
            start = secondSentencePlainStart,
            end = resolved.plainText.length,
            colorArgb = 1L,
            paragraphColorArgb = 2L,
            translated = true,
        )
        val mapped = mapHighlightToRendered(plainHighlight, blockId, glossaryBlock.offsetMap)
        assertEquals(1, ttsFollowPage(pages, mapped))

        val activePara = pagedActiveParagraph(
            page = pages[1],
            blocks = mapOf(blockId to block),
            translations = mapOf(blockId to glossaryBlock.plainText),
            highlight = plainHighlight,
            splitSentences = true,
            renderedBlocks = mapOf(blockId to glossaryBlock),
        )
        assertNotNull(activePara)
        assertTrue(secondSentenceRenderedStart in activePara!!)
        val otherHighlight = plainHighlight.copy(blockId = BlockId(chUrl, 99))
        assertEquals(otherHighlight, mapHighlightToRendered(otherHighlight, blockId, glossaryBlock.offsetMap))
        assertNull(mapHighlightToRendered(null, blockId, glossaryBlock.offsetMap))
    }
}
