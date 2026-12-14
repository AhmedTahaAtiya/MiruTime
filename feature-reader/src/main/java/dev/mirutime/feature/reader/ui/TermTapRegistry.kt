package dev.mirutime.feature.reader.ui

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.feature.tts.api.TtsHighlight
import dev.mirutime.glossary.OffsetMap
import dev.mirutime.glossary.RenderedTermRange

data class TermHit(
    val bookUrl: String,
    val chapterUrl: String,
    val termUid: String,
    val surfaceText: String,
)

internal class RegisteredTermText(
    val coordinates: LayoutCoordinates,
    val layoutResult: TextLayoutResult,
    val blockBaseOffset: Int,
    val bookUrl: String,
    val chapterUrl: String,
    val renderedText: String,
    val spans: List<RenderedTermRange>,
)

/**
 * Coordinates-based hit-test registry shared across visible translated text
 * composables in Feed and Paged modes so taps on glossary terms are intercepted
 * at `PointerEventPass.Initial` before `awaitReaderTap` toggles chrome or turns pages.
 */
@Stable
internal class TermTapRegistry {
    private val entries = LinkedHashMap<Any, RegisteredTermText>()

    fun register(key: Any, entry: RegisteredTermText) {
        entries[key] = entry
    }

    fun unregister(key: Any) {
        entries.remove(key)
    }

    fun hitTest(
        rootOffset: Offset,
        rootCoordinates: LayoutCoordinates?,
        hitSlopPx: Float,
    ): TermHit? {
        if (rootCoordinates == null || !rootCoordinates.isAttached || entries.isEmpty()) return null
        val rootWidth = rootCoordinates.size.width.toFloat()
        val rootHeight = rootCoordinates.size.height.toFloat()
        if (rootOffset.x < 0f || rootOffset.x > rootWidth || rootOffset.y < 0f || rootOffset.y > rootHeight) {
            return null
        }
        val rootOrigin = rootCoordinates.localToWindow(Offset.Zero)
        val windowPos = rootCoordinates.localToWindow(rootOffset)
        for (entry in entries.values) {
            if (!entry.coordinates.isAttached || entry.spans.isEmpty()) continue
            val entryOrigin = entry.coordinates.localToWindow(Offset.Zero)
            val width = entry.coordinates.size.width.toFloat()
            val height = entry.coordinates.size.height.toFloat()
            // Reject offscreen entries (e.g., adjacent HorizontalPager pages just beyond screen edge).
            if (entryOrigin.x + width <= rootOrigin.x ||
                entryOrigin.x >= rootOrigin.x + rootWidth ||
                entryOrigin.y + height <= rootOrigin.y ||
                entryOrigin.y >= rootOrigin.y + rootHeight
            ) {
                continue
            }
            val local = entry.coordinates.windowToLocal(windowPos)
            if (local.x < -hitSlopPx || local.x > width + hitSlopPx ||
                local.y < -hitSlopPx || local.y > height + hitSlopPx
            ) {
                continue
            }
            val clampedX = local.x.coerceIn(0f, width.coerceAtLeast(0f))
            val clampedY = local.y.coerceIn(0f, height.coerceAtLeast(0f))
            val layout = entry.layoutResult
            val textLength = layout.layoutInput.text.length
            if (textLength <= 0) continue
            val charIndex = layout.getOffsetForPosition(Offset(clampedX, clampedY))
                .coerceIn(0, textLength - 1)
            // The right half of a glyph maps to the next offset; the glyph under
            // the finger is then the previous one.
            val matchedIndex = when {
                entry.spans.any { (entry.blockBaseOffset + charIndex) in it.start until it.end } ->
                    charIndex
                charIndex > 0 -> charIndex - 1
                else -> charIndex
            }
            val matched = entry.spans.firstOrNull {
                (entry.blockBaseOffset + matchedIndex) in it.start until it.end
            } ?: continue
            val box = layout.getBoundingBox(matchedIndex)
            if (local.x < box.left - hitSlopPx || local.x > box.right + hitSlopPx ||
                local.y < box.top - hitSlopPx || local.y > box.bottom + hitSlopPx
            ) {
                continue
            }
            val surfaceSpan = if (matched.isOriginalSuffix) {
                entry.spans.lastOrNull {
                    it.termUid == matched.termUid && !it.isOriginalSuffix && it.end <= matched.start
                } ?: entry.spans.firstOrNull {
                    it.termUid == matched.termUid && !it.isOriginalSuffix
                } ?: matched
            } else {
                matched
            }
            val surface = if (surfaceSpan.start in 0..surfaceSpan.end && surfaceSpan.end <= entry.renderedText.length) {
                entry.renderedText.substring(surfaceSpan.start, surfaceSpan.end)
            } else {
                ""
            }
            return TermHit(
                bookUrl = entry.bookUrl,
                chapterUrl = entry.chapterUrl,
                termUid = matched.termUid,
                surfaceText = surface,
            )
        }
        return null
    }
}

internal val LocalTermTapRegistry = staticCompositionLocalOf<TermTapRegistry?> { null }

@Composable
internal fun RegisterTermTextLayout(
    key: Any,
    coordinates: LayoutCoordinates?,
    layoutResult: TextLayoutResult?,
    blockBaseOffset: Int,
    bookUrl: String,
    chapterUrl: String,
    renderedText: String,
    spans: List<RenderedTermRange>,
) {
    val registry = LocalTermTapRegistry.current ?: return
    DisposableEffect(
        registry,
        key,
        coordinates,
        layoutResult,
        blockBaseOffset,
        bookUrl,
        chapterUrl,
        renderedText,
        spans,
    ) {
        if (coordinates != null && layoutResult != null && spans.isNotEmpty() && bookUrl.isNotBlank()) {
            registry.register(
                key,
                RegisteredTermText(
                    coordinates = coordinates,
                    layoutResult = layoutResult,
                    blockBaseOffset = blockBaseOffset,
                    bookUrl = bookUrl,
                    chapterUrl = chapterUrl,
                    renderedText = renderedText,
                    spans = spans,
                ),
            )
        } else {
            registry.unregister(key)
        }
        onDispose { registry.unregister(key) }
    }
}

/**
 * Decorates a local [base] slice `[sliceStart, sliceEnd)` with muted 0.85em
 * styling for ` (Original)` notes. Glossary terms themselves get no span: their
 * band and underline are painted by [drawGlossaryBands].
 */
internal fun applyGlossarySpans(
    base: AnnotatedString,
    spans: List<RenderedTermRange>,
    sliceStart: Int,
    sliceEnd: Int,
    textColor: Color,
): AnnotatedString {
    if (spans.isEmpty() || base.isEmpty() || sliceEnd <= sliceStart) return base
    var anyAdded = false
    val result = buildAnnotatedString {
        append(base)
        for (span in spans) {
            val localStart = (span.start - sliceStart).coerceIn(0, base.length)
            val localEnd = (span.end - sliceStart).coerceIn(localStart, base.length)
            if (localEnd <= localStart) continue
            // Terms are skipped on purpose: a span background follows the line
            // box and a span underline sits on the baseline, above descenders.
            if (!span.isOriginalSuffix) continue
            anyAdded = true
            addStyle(
                SpanStyle(
                    fontSize = 0.95.em,
                    color = textColor.copy(alpha = 0.78f),
                ),
                localStart,
                localEnd,
            )
        }
    }
    return if (anyAdded) result else base
}

/** Alpha of the term band behind a glossary term. */
private const val GlossaryBandAlpha = 0.06f

// Band extent in font-size multiples, measured from the line baseline. The
// baseline does not move with line spacing, so one font size gets one band.
private const val GlossaryBandAscentEm = 0.88f
private const val GlossaryBandDescentEm = 0.29f

// The underline hangs under the band: a span underline sits on the baseline,
// above descenders, so it crossed every р/у/д/ц. It is deliberately muted so
// the mark reads as a hint, not as a pen stroke over the text.
private val GlossaryUnderlineThickness = 1.dp
private const val GlossaryUnderlineAlpha = 0.55f

/**
 * Draws the glossary band and its underline behind [spans] of the slice that
 * starts at [sliceStart]. A term wrapped by a line break gets one box per
 * visual line, all anchored to their baseline, so both lines mark the same
 * height. [color] is the text colour; the band is its [GlossaryBandAlpha] tint.
 */
internal fun DrawScope.drawGlossaryBands(
    layout: TextLayoutResult?,
    spans: List<RenderedTermRange>,
    sliceStart: Int,
    color: Color,
) {
    if (layout == null || spans.isEmpty() || !color.isSpecified) return
    val fontSize = layout.layoutInput.style.fontSize
    if (!fontSize.isSp) return
    val length = layout.layoutInput.text.length
    val ascent = fontSize.toPx() * GlossaryBandAscentEm
    val descent = fontSize.toPx() * GlossaryBandDescentEm
    val bandColor = color.copy(alpha = GlossaryBandAlpha)
    val underline = GlossaryUnderlineThickness.toPx()
    for (span in spans) {
        if (span.isOriginalSuffix) continue
        val start = (span.start - sliceStart).coerceIn(0, length)
        val end = (span.end - sliceStart).coerceIn(start, length)
        if (end <= start) continue
        val firstLine = layout.getLineForOffset(start)
        val lastLine = layout.getLineForOffset(end - 1)
        for (line in firstLine..lastLine) {
            val from = maxOf(start, layout.getLineStart(line))
            val to = minOf(end, layout.getLineEnd(line, visibleEnd = true))
            if (to <= from) continue
            // Glyph advances keep right-to-left runs inside their own line.
            var left = Float.POSITIVE_INFINITY
            var right = Float.NEGATIVE_INFINITY
            for (offset in from until to) {
                val box = layout.getBoundingBox(offset)
                left = minOf(left, box.left)
                right = maxOf(right, box.right)
            }
            if (!left.isFinite() || right <= left) continue
            val baseline = layout.getLineBaseline(line)
            val width = right - left
            val bottom = baseline + descent
            drawRect(
                color = bandColor,
                topLeft = Offset(left, baseline - ascent),
                size = Size(width, ascent + descent),
            )
            drawRect(
                color = color.copy(alpha = GlossaryUnderlineAlpha),
                topLeft = Offset(left, bottom),
                size = Size(width, underline),
            )
        }
    }
}

/** Maps plain-text TTS offsets into rendered coordinates when ` (Original)` notes are present. */
internal fun mapHighlightToRendered(
    highlight: TtsHighlight?,
    blockId: BlockId,
    offsetMap: OffsetMap?,
): TtsHighlight? {
    if (highlight == null || offsetMap == null) return highlight
    if (highlight.blockId != blockId || !highlight.translated) return highlight
    return highlight.copy(
        start = offsetMap.plainToRendered(highlight.start),
        end = offsetMap.plainToRendered(highlight.end),
    )
}
