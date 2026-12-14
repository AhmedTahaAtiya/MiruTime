package dev.mirutime.feature.reader.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.app.features.reader.document.SentenceSpan
import dev.mirutime.app.features.reader.document.SentenceSplitter
import dev.mirutime.feature.reader.ReaderStyle
import dev.mirutime.feature.tts.api.TtsHighlight
import dev.mirutime.glossary.RenderedTermRange

internal const val SentenceTintAlpha = 0.16f
internal const val WordTintAlpha = 0.30f
internal val SentenceTintCorner = 6.dp

/**
 * One visual paragraph made of several sentence spans (a quoted paragraph or a
 * punctuation-merged one). It is still a single [Text], so spans never become
 * separate paragraphs; the spoken sentence is tinted by line range instead.
 */
@Composable
internal fun GroupTtsText(
    raw: String,
    groupStart: Int,
    groupSpans: List<SentenceSpan>,
    block: ReaderBlock,
    style: ReaderStyle,
    highlight: TtsHighlight?,
    isTranslated: Boolean,
    bleed: Dp,
    textStyle: TextStyle,
    clickableSpans: List<RenderedTermRange> = emptyList(),
    renderedBlockText: String = "",
    bookUrl: String = "",
) {
    val styledBase = style.paragraphText(raw, applyFirstLetterBold = false)
    val text = if (isTranslated && clickableSpans.isNotEmpty()) {
        applyGlossarySpans(
            base = styledBase,
            spans = clickableSpans,
            sliceStart = groupStart,
            sliceEnd = groupStart + raw.length,
            textColor = Color(style.effectiveTextColor()),
        )
    } else {
        styledBase
    }
    val wordRange = ttsHighlightRange(raw.length, block.id, highlight, isTranslated, groupStart)
    // Whole spoken paragraph, not only the sentence inside this display group.
    val cursorInGroup = highlight?.let {
        if (it.blockId == block.id && it.translated == isTranslated &&
            it.start >= groupStart && it.start < groupStart + raw.length
        ) {
            it.start - groupStart
        } else {
            null
        }
    }
    val paragraph = cursorInGroup?.let { SentenceSplitter.paragraphRange(raw, it) }
    val color = highlight?.let { Color(it.colorArgb) }
    val paragraphColor = highlight?.let { Color(it.paragraphColorArgb) }
    var layout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val activeClickableSpans = if (style.glossaryHighlight) clickableSpans else emptyList()
    if (isTranslated && activeClickableSpans.isNotEmpty()) {
        RegisterTermTextLayout(
            key = Triple(block.id, true, groupStart),
            coordinates = coords,
            layoutResult = layout,
            blockBaseOffset = groupStart,
            bookUrl = bookUrl,
            chapterUrl = block.id.chapterUrl,
            renderedText = renderedBlockText,
            spans = activeClickableSpans,
        )
    }
    val glossaryModifier = if (isTranslated && activeClickableSpans.isNotEmpty()) {
        Modifier.drawBehind {
            drawGlossaryBands(
                layout = layout,
                spans = activeClickableSpans,
                sliceStart = groupStart,
                color = textStyle.color,
            )
        }
    } else {
        Modifier
    }
    val highlightModifier = if (color != null && paragraphColor != null &&
        (wordRange != null || paragraph != null)
    ) {
        Modifier.drawBehind {
            val result = layout ?: return@drawBehind
            val bleedPx = bleed.toPx()
            if (paragraph != null) {
                drawFullWidthRangeHighlight(
                    layout = result,
                    start = paragraph.first,
                    endExclusive = paragraph.last + 1,
                    color = paragraphColor.copy(alpha = SentenceTintAlpha),
                    bleedPx = bleedPx,
                )
            }
            if (wordRange != null) {
                drawRoundedRangeHighlight(result, wordRange, color.copy(alpha = WordTintAlpha))
            }
        }
    } else {
        Modifier
    }
    Text(
        text = text,
        style = textStyle,
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords = it }
            .then(glossaryModifier)
            .then(highlightModifier),
        onTextLayout = { result -> if (layout != result) layout = result },
    )
}

/**
 * Full-width sentence tint, one rounded rectangle per visual line the sentence
 * covers. Used inside a display group so the tint keeps the old box look.
 */
internal fun DrawScope.drawFullWidthRangeHighlight(
    layout: TextLayoutResult,
    start: Int,
    endExclusive: Int,
    color: Color,
    bleedPx: Float,
) {
    val length = layout.layoutInput.text.length
    val from = start.coerceIn(0, length)
    val to = endExclusive.coerceIn(from, length)
    if (from >= to) return
    val firstLine = layout.getLineForOffset(from)
    val lastLine = layout.getLineForOffset(to - 1)
    val corner = SentenceTintCorner.toPx()
    for (line in firstLine..lastLine) {
        val top = layout.getLineTop(line)
        val bottom = layout.getLineBottom(line)
        drawRoundRect(
            color = color,
            topLeft = Offset(-bleedPx, top),
            size = Size(size.width + bleedPx * 2f, (bottom - top).coerceAtLeast(1f)),
            cornerRadius = CornerRadius(corner),
        )
    }
}
