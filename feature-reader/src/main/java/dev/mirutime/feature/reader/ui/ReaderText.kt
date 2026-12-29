package dev.mirutime.feature.reader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.mirutime.core.log.MiruLog
import dev.mirutime.feature.reader.api.MIRU_BYPASS_LOCAL_IMAGE_HEADER
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mirutime.feature.reader.R
import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.app.features.reader.document.DisplayGroup
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.app.features.reader.document.ReaderDisplay
import dev.mirutime.app.features.reader.document.ReaderSplit
import dev.mirutime.app.features.reader.document.SentenceSpan
import dev.mirutime.app.features.reader.document.SentenceSplitter
import dev.mirutime.feature.reader.ReaderStyle
import dev.mirutime.feature.reader.api.ReaderGlossaryBlock
import dev.mirutime.feature.reader.paged.parallelPairs
import dev.mirutime.feature.tts.api.TtsHighlight
import dev.mirutime.glossary.OffsetMap
import dev.mirutime.glossary.RenderedTermRange
import dev.mirutime.uikit.MiruRadius
import coil3.compose.AsyncImage
import kotlin.math.min

@Composable
internal fun ReaderBlockView(
    block: ReaderBlock,
    style: ReaderStyle,
    translated: String? = null,
    parallel: Boolean = false,
    translationFirst: Boolean = true,
    ttsHighlight: TtsHighlight? = null,
    selectionActions: SelectionActions? = null,
    bleed: Dp = 0.dp,
    glossaryBlock: ReaderGlossaryBlock? = null,
    bookUrl: String = "",
    inlineImageRetryPolicy: InlineImageRetryPolicy? = null,
    documentRevision: Long = 0L,
    onRefreshChapter: (() -> Unit)? = null,
) {
    val searchable = SelectionSearch.isSearchable(block.kind)
    val selectionState = rememberSelectionState()
    val selectionLabels = rememberSelectionMenuLabels()
    val plainTranslated = glossaryBlock?.plainText?.takeIf { it.isNotBlank() } ?: translated
    val renderedTranslated = glossaryBlock?.renderedText?.takeIf { it.isNotBlank() } ?: plainTranslated
    val clickableSpans = glossaryBlock?.clickableSpans.orEmpty()
    val offsetMap = glossaryBlock?.offsetMap
    val translatedHighlight = mapHighlightToRendered(ttsHighlight, block.id, offsetMap)
    val body: @Composable () -> Unit = {
        when {
            plainTranslated != null && renderedTranslated != null && searchable && parallel ->
                ParallelTranslation(
                    block = block,
                    plainTranslated = plainTranslated,
                    renderedTranslated = renderedTranslated,
                    offsetMap = offsetMap,
                    clickableSpans = clickableSpans,
                    bookUrl = bookUrl,
                    style = style,
                    translationFirst = translationFirst,
                    highlight = ttsHighlight,
                    translatedHighlight = translatedHighlight,
                    bleed = bleed,
                )
            plainTranslated != null && renderedTranslated != null && searchable ->
                TranslatedText(
                    kind = block.kind,
                    plainText = plainTranslated,
                    renderedText = renderedTranslated,
                    offsetMap = offsetMap,
                    clickableSpans = clickableSpans,
                    bookUrl = bookUrl,
                    style = style,
                    block = block,
                    highlight = translatedHighlight,
                    bleed = bleed,
                )
            else -> OriginalText(
                block = block,
                style = style,
                highlight = ttsHighlight,
                bleed = bleed,
                inlineImageRetryPolicy = inlineImageRetryPolicy,
                documentRevision = documentRevision,
                onRefreshChapter = onRefreshChapter,
            )
        }
    }
    // Long press selects everywhere; short taps are handled at the Initial
    // pass, so they never reach selection as taps or double taps.
    val content: @Composable () -> Unit = {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
        ) { body() }
    }
    if (style.selectableText) {
        BackHandler(
            enabled = LocalReaderSelectionBackEnabled.current && selectionState.selectedTexts.isNotEmpty(),
        ) { selectionState.clear() }
        val menuModifier = if (searchable && selectionActions != null) {
            Modifier.selectionActionsMenu(
                state = selectionState,
                labels = selectionLabels,
                actions = selectionActions,
                selectionContextResolver = { selected ->
                    SelectionGlossaryContext(
                        originalBlockText = block.original,
                        isTranslated = selectionIsTranslated(
                            original = block.original,
                            translated = renderedTranslated,
                            parallel = parallel,
                            translationFirst = translationFirst,
                            selected = selected,
                        ),
                    )
                },
            )
        } else {
            Modifier
        }
        SelectionContainer(state = selectionState, modifier = menuModifier) { content() }
    } else {
        content()
    }
}

/** Reader actions appended to the system text selection menu. */
@Immutable
data class SelectionActions(
    val onSearch: (String) -> Unit,
    val onShare: (String) -> Unit,
    val onCopy: (String) -> Unit,
    /** Null when the screen has no term-replacement destination. */
    val onReplace: ((String) -> Unit)? = null,
    /** Null when no installed app handles PROCESS_TEXT. */
    val onDictionary: ((String) -> Unit)? = null,
    /** Null when the glossary feature is off or unavailable. */
    val onAddToGlossary: ((originalBlockText: String?, isTranslated: Boolean, selectedText: String) -> Unit)? = null,
)

/** Menu labels are resolved in composition; the menu builder is not composable. */
internal data class SelectionMenuLabels(
    val copy: String,
    val search: String,
    val replace: String,
    val glossary: String,
    val share: String,
    val dictionary: String,
    val selectAll: String,
)

@Composable
internal fun rememberSelectionMenuLabels(): SelectionMenuLabels {
    val copy = stringResource(R.string.rd_selection_copy)
    val search = stringResource(R.string.rd_selection_search)
    val replace = stringResource(R.string.rd_selection_replace)
    val glossary = stringResource(R.string.rd_selection_glossary)
    val share = stringResource(R.string.rd_selection_share)
    val dictionary = stringResource(R.string.rd_selection_dictionary)
    val selectAll = stringResource(R.string.rd_selection_select_all)
    return remember(copy, search, replace, glossary, share, dictionary, selectAll) {
        SelectionMenuLabels(copy, search, replace, glossary, share, dictionary, selectAll)
    }
}

internal enum class SelectionMenuId { COPY, SEARCH, REPLACE, GLOSSARY, SHARE, DICTIONARY, SELECT_ALL }

internal data class SelectionMenuItem(val id: SelectionMenuId, val label: String)

internal fun selectionMenuItems(
    labels: SelectionMenuLabels,
    actions: SelectionActions,
): List<SelectionMenuItem> = buildList {
    add(SelectionMenuItem(SelectionMenuId.COPY, labels.copy))
    add(SelectionMenuItem(SelectionMenuId.SEARCH, labels.search))
    actions.onReplace?.let { add(SelectionMenuItem(SelectionMenuId.REPLACE, labels.replace)) }
    actions.onAddToGlossary?.let { add(SelectionMenuItem(SelectionMenuId.GLOSSARY, labels.glossary)) }
    add(SelectionMenuItem(SelectionMenuId.SHARE, labels.share))
    actions.onDictionary?.let { add(SelectionMenuItem(SelectionMenuId.DICTIONARY, labels.dictionary)) }
    add(SelectionMenuItem(SelectionMenuId.SELECT_ALL, labels.selectAll))
}

internal data class SelectionGlossaryContext(
    val originalBlockText: String? = null,
    val isTranslated: Boolean = false,
)

/**
 * Whether a selection built from several paged line fragments still belongs to
 * [text]. Fragments are joined with a newline, so a wrapped CJK line needs the
 * compact form and a wrapped Latin line needs a space where the break was.
 */
internal fun containsSelection(text: String, selected: String): Boolean {
    if (text.isEmpty() || selected.isBlank()) return false
    if (text.contains(selected)) return true
    val parts = selected.split('\n').filter { it.isNotBlank() }
    if (parts.size < 2) return false
    val compact = parts.joinToString("")
    if (text.contains(compact)) return true
    val spaced = parts.joinToString(" ")
    return spaced != compact && text.contains(spaced)
}

internal fun selectionIsTranslated(
    original: String,
    translated: String?,
    parallel: Boolean,
    translationFirst: Boolean,
    selected: String,
): Boolean {
    if (translated == null) return false
    if (!parallel) return true
    val inOriginal = containsSelection(original, selected)
    val inTranslated = containsSelection(translated, selected)
    return when {
        inTranslated && !inOriginal -> true
        inOriginal && !inTranslated -> false
        else -> translationFirst
    }
}

/**
 * Replaces the system Copy/Select-all menu with the reader's ordered items.
 * Only our own keys survive the filter, so ProcessText and smart-select items
 * stay out of the overflow.
 */
internal fun Modifier.selectionActionsMenu(
    state: SelectionState,
    labels: SelectionMenuLabels,
    actions: SelectionActions,
    selectionContextResolver: (String) -> SelectionGlossaryContext = { SelectionGlossaryContext() },
): Modifier = filterTextContextMenuComponents { it.key is SelectionMenuId }
    .appendTextContextMenuComponents {
        if (SelectionSearch.normalize(state.selectedTexts).isEmpty()) {
            return@appendTextContextMenuComponents
        }
        fun actionItem(key: SelectionMenuId, label: String, onPick: (String) -> Unit) {
            item(key = key, label = label) {
                val text = SelectionSearch.normalize(state.selectedTexts)
                close()
                state.clear()
                if (text.isNotEmpty()) onPick(text)
            }
        }
        selectionMenuItems(labels, actions).forEach { entry ->
            when (entry.id) {
                SelectionMenuId.COPY -> item(key = entry.id, label = entry.label) {
                    val raw = state.selectedTexts.joinToString("\n")
                    close()
                    state.clear()
                    if (raw.isNotEmpty()) actions.onCopy(raw)
                }
                SelectionMenuId.SEARCH -> actionItem(entry.id, entry.label, actions.onSearch)
                SelectionMenuId.REPLACE -> actions.onReplace?.let { actionItem(entry.id, entry.label, it) }
                SelectionMenuId.GLOSSARY -> actions.onAddToGlossary?.let { addToGlossary ->
                    item(key = entry.id, label = entry.label) {
                        val text = SelectionSearch.normalize(state.selectedTexts)
                        close()
                        state.clear()
                        if (text.isNotEmpty()) {
                            val context = selectionContextResolver(text)
                            addToGlossary(context.originalBlockText, context.isTranslated, text)
                        }
                    }
                }
                SelectionMenuId.SHARE -> actionItem(entry.id, entry.label, actions.onShare)
                SelectionMenuId.DICTIONARY -> actions.onDictionary?.let { actionItem(entry.id, entry.label, it) }
                SelectionMenuId.SELECT_ALL -> item(key = entry.id, label = entry.label) {
                    state.selectAll()
                }
            }
        }
    }

@Composable
private fun OriginalText(
    block: ReaderBlock,
    style: ReaderStyle,
    highlight: TtsHighlight?,
    bleed: Dp,
    inlineImageRetryPolicy: InlineImageRetryPolicy? = null,
    documentRevision: Long = 0L,
    onRefreshChapter: (() -> Unit)? = null,
) {
    when (block.kind) {
        BlockKind.Heading -> TtsHighlightedText(
            raw = block.original,
            block = block,
            style = style,
            highlight = highlight,
            applyFirstLetterBold = false,
            paragraphTint = cursorParagraphRange(highlight, block.id, block.original, isTranslated = false),
            bleed = bleed,
            textStyle = style.headingTextStyle(),
        )
        BlockKind.Divider -> Text("· · ·", style = style.toTextStyle())
        BlockKind.Image -> {
            val ref = block.imageRef
            if (ref.isNullOrBlank()) {
                Text(block.original.ifBlank { "Image" }, style = style.toTextStyle())
            } else {
                ReaderInlineImage(
                    ref = ref,
                    contentDescription = block.original.ifBlank { null },
                    textColor = style.toTextStyle().color,
                    retryPolicy = inlineImageRetryPolicy,
                    documentRevision = documentRevision,
                    onRefreshChapter = onRefreshChapter,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 520.dp)
                        .clip(RoundedCornerShape(MiruRadius.Chip)),
                )
            }
        }
        BlockKind.Paragraph -> {
            val spans = remember(block.sentences, block.original) { ReaderSplit.originalSpans(block) }
            val cursorParagraph = cursorParagraphRange(
                highlight,
                block.id,
                block.original,
                isTranslated = false,
            )
            if (ReaderSplit.shouldSplit(block, style.splitSentences) && spans.isNotEmpty()) {
                // Spans stay sentence-level; display groups keep quoted
                // paragraphs and punctuation-only fragments together. A one-span
                // group keeps the old per-sentence Text, so narration is unchanged.
                val groups = remember(block.sentences, block.original, style.splitSentences) {
                    ReaderDisplay.groupsForBlock(block, splitEnabled = true)
                }
                val activeGroup = activeGroupRange(groups, highlight, block.id, isTranslated = false)
                Column(verticalArrangement = Arrangement.spacedBy(style.paragraphSpacingDp.dp)) {
                    groups.forEach { group ->
                        if (group.spans.size <= 1) {
                            val span = group.spans.firstOrNull() ?: SentenceSpan(group.start, group.end)
                            val rawStart = span.start.coerceIn(0, block.original.length)
                            val rawEnd = span.end.coerceIn(rawStart, block.original.length)
                            val sentence = block.original.substring(rawStart, rawEnd)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        paragraphTintModifier(
                                            paragraph = activeGroup,
                                            start = rawStart,
                                            end = rawEnd,
                                            paragraphColorArgb = highlight?.paragraphColorArgb ?: 0L,
                                            bleed = bleed,
                                        ),
                                    ),
                            ) {
                                TtsHighlightedText(
                                    raw = sentence,
                                    block = block,
                                    style = style,
                                    highlight = highlight,
                                    applyFirstLetterBold = false,
                                    baseOffset = rawStart,
                                    textStyle = style.toTextStyle(),
                                )
                            }
                        } else {
                            val rawStart = group.start.coerceIn(0, block.original.length)
                            val rawEnd = group.end.coerceIn(rawStart, block.original.length)
                            GroupTtsText(
                                raw = block.original.substring(rawStart, rawEnd),
                                groupStart = rawStart,
                                groupSpans = group.spans,
                                block = block,
                                style = style,
                                highlight = highlight,
                                isTranslated = false,
                                bleed = bleed,
                                textStyle = style.toTextStyle(),
                            )
                        }
                    }
                }
            } else if (highlight != null) {
                TtsHighlightedText(
                    raw = block.original,
                    block = block,
                    style = style,
                    highlight = highlight,
                    paragraphTint = cursorParagraph,
                    bleed = bleed,
                    textStyle = style.toTextStyle(),
                )
            } else {
                Text(
                    text = style.paragraphText(block.original),
                    style = style.toTextStyle(),
                )
            }
        }
    }
}

@Composable
internal fun ReaderInlineImage(
    ref: String,
    contentDescription: String?,
    textColor: Color,
    modifier: Modifier = Modifier,
    retryPolicy: InlineImageRetryPolicy? = null,
    documentRevision: Long = 0L,
    onRefreshChapter: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var attempt by remember(ref) { mutableIntStateOf(0) }
    var loading by remember(ref, attempt) { mutableStateOf(true) }
    var failed by remember(ref, attempt) { mutableStateOf(false) }
    var pendingDelayMs by remember(ref) { mutableStateOf<Long?>(null) }
    var manualAttempt by remember(ref) { mutableStateOf(false) }
    var awaitingRefresh by remember(ref) { mutableStateOf(false) }
    var ignoreCallbacksForAttempt by remember(ref) { mutableIntStateOf(-1) }
    var lastRevision by remember(ref) { mutableLongStateOf(documentRevision) }

    LaunchedEffect(ref, documentRevision) {
        if (documentRevision != lastRevision) {
            lastRevision = documentRevision
            retryPolicy?.clearManualRefresh()
            if (awaitingRefresh || failed) {
                awaitingRefresh = false
                manualAttempt = false
                pendingDelayMs = null
                ignoreCallbacksForAttempt = -1
                loading = true
                failed = false
                attempt++
            }
        }
    }
    LaunchedEffect(ref, pendingDelayMs) {
        val waitMs = pendingDelayMs ?: return@LaunchedEffect
        delay(waitMs)
        pendingDelayMs = null
        attempt++
    }
    LaunchedEffect(ref, awaitingRefresh) {
        if (!awaitingRefresh) return@LaunchedEffect
        // If chapter refresh fails or never changes revision, stop spinning and
        // expose the manual Retry button.
        delay(10_000L)
        retryPolicy?.clearManualRefresh()
        MiruLog.d("reader", "event=inline-image-refresh-timeout attempt=$attempt")
        awaitingRefresh = false
        manualAttempt = false
        ignoreCallbacksForAttempt = attempt
        loading = false
        failed = true
    }

    val request = remember(context, ref, attempt) {
        ImageRequest.Builder(context)
            .data(ref)
            // Coil's crossfade wrapper hides the observer from the animated
            // drawable, so the animation never stops when the item leaves.
            .crossfade(false)
            .apply {
                if (attempt > 0) {
                    memoryCachePolicy(CachePolicy.WRITE_ONLY)
                    diskCachePolicy(CachePolicy.WRITE_ONLY)
                    httpHeaders(
                        NetworkHeaders.Builder()
                            .set(MIRU_BYPASS_LOCAL_IMAGE_HEADER, "1")
                            .build(),
                    )
                }
            }
            .build()
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.background(textColor.copy(alpha = 0.05f)),
    ) {
        androidx.compose.runtime.key(attempt) {
            AsyncImage(
                model = request,
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                onLoading = {
                    if (attempt != ignoreCallbacksForAttempt && !awaitingRefresh) {
                        loading = true
                        failed = false
                    }
                },
                onSuccess = {
                    ignoreCallbacksForAttempt = -1
                    loading = false
                    failed = false
                    pendingDelayMs = null
                    manualAttempt = false
                    awaitingRefresh = false
                    retryPolicy?.reset(ref)
                },
                onError = { result ->
                    if (attempt == ignoreCallbacksForAttempt || awaitingRefresh) {
                        return@AsyncImage
                    }
                    val cause = result.result.throwable::class.simpleName
                    MiruLog.d("reader", "event=inline-image-error attempt=$attempt error=$cause")
                    val policy = retryPolicy
                    val decision = if (policy == null) {
                        InlineImageRetry.Stop
                    } else if (manualAttempt) {
                        manualAttempt = false
                        if (onRefreshChapter != null) {
                            policy.onManualError()
                        } else {
                            InlineImageRetry.Stop
                        }
                    } else {
                        policy.onAutoError(ref)
                    }
                    when (decision) {
                        is InlineImageRetry.Retry -> {
                            loading = true
                            failed = false
                            pendingDelayMs = decision.delayMs
                        }
                        InlineImageRetry.RefreshChapter -> {
                            if (onRefreshChapter != null) {
                                MiruLog.event("reader", "inline-image-refresh-chapter")
                                awaitingRefresh = true
                                loading = true
                                failed = false
                                onRefreshChapter()
                            } else {
                                loading = false
                                failed = true
                            }
                        }
                        InlineImageRetry.Stop -> {
                            loading = false
                            failed = true
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (loading && !failed) {
            CircularProgressIndicator(
                strokeWidth = 2.dp,
                color = textColor.copy(alpha = 0.55f),
                modifier = Modifier.size(22.dp),
            )
        } else if (failed) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.rd_image_load_failed),
                    color = textColor.copy(alpha = 0.72f),
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                TextButton(
                    onClick = {
                        pendingDelayMs = null
                        awaitingRefresh = false
                        ignoreCallbacksForAttempt = -1
                        manualAttempt = true
                        loading = true
                        failed = false
                        MiruLog.d("reader", "event=inline-image-manual-retry attempt=${attempt + 1}")
                        attempt++
                    },
                ) {
                    Text(stringResource(R.string.rd_retry), color = textColor)
                }
            }
        }
    }
}

@Composable
private fun TranslatedText(
    kind: BlockKind,
    plainText: String,
    renderedText: String,
    offsetMap: OffsetMap?,
    clickableSpans: List<RenderedTermRange>,
    bookUrl: String,
    style: ReaderStyle,
    block: ReaderBlock? = null,
    highlight: TtsHighlight? = null,
    bleed: Dp = 0.dp,
) {
    val textStyle = if (kind == BlockKind.Heading) style.headingTextStyle() else style.toTextStyle()
    val cursorParagraph = block?.let { cursorParagraphRange(highlight, it.id, renderedText, isTranslated = true) }
    // Split paragraphs tint each sentence box; the tint spans the paragraph and
    // the box top bleed closes the gap to the previous sentence.
    if (block != null && ReaderSplit.shouldSplit(block, style.splitSentences)) {
        val plainGroups = remember(plainText, style.splitSentences) {
            val spans = SentenceSplitter.spans(plainText)
            ReaderDisplay.groupsForText(plainText, spans, splitEnabled = true)
        }
        val renderedGroups = remember(plainGroups, renderedText, offsetMap) {
            mapDisplayGroupsToRendered(plainGroups, offsetMap, renderedText.length)
        }
        val activeGroup = activeGroupRange(renderedGroups, highlight, block.id, isTranslated = true)
        Column(verticalArrangement = Arrangement.spacedBy(style.paragraphSpacingDp.dp)) {
            renderedGroups.forEach { group ->
                if (group.spans.size <= 1) {
                    val span = group.spans.firstOrNull() ?: SentenceSpan(group.start, group.end)
                    val sentence = renderedText.sliceSpan(span.start, span.end)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                paragraphTintModifier(
                                    paragraph = activeGroup,
                                    start = span.start,
                                    end = span.end,
                                    paragraphColorArgb = highlight?.paragraphColorArgb ?: 0L,
                                    bleed = bleed,
                                ),
                            ),
                    ) {
                        TtsHighlightedText(
                            raw = sentence,
                            block = block,
                            style = style,
                            highlight = highlight,
                            applyFirstLetterBold = false,
                            isTranslated = true,
                            baseOffset = span.start,
                            textStyle = textStyle,
                            clickableSpans = clickableSpans,
                            renderedBlockText = renderedText,
                            bookUrl = bookUrl,
                        )
                    }
                } else {
                    GroupTtsText(
                        raw = renderedText.sliceSpan(group.start, group.end),
                        groupStart = group.start,
                        groupSpans = group.spans,
                        block = block,
                        style = style,
                        highlight = highlight,
                        isTranslated = true,
                        bleed = bleed,
                        textStyle = textStyle,
                        clickableSpans = clickableSpans,
                        renderedBlockText = renderedText,
                        bookUrl = bookUrl,
                    )
                }
            }
        }
    } else if (block != null) {
        TtsHighlightedText(
            raw = renderedText,
            block = block,
            style = style,
            highlight = highlight,
            applyFirstLetterBold = false,
            isTranslated = true,
            paragraphTint = cursorParagraph,
            bleed = bleed,
            textStyle = textStyle,
            clickableSpans = clickableSpans,
            renderedBlockText = renderedText,
            bookUrl = bookUrl,
        )
    } else {
        val text = if (clickableSpans.isNotEmpty()) {
            applyGlossarySpans(
                base = style.paragraphText(renderedText, applyFirstLetterBold = false),
                spans = clickableSpans,
                sliceStart = 0,
                sliceEnd = renderedText.length,
                textColor = Color(style.effectiveTextColor()),
            )
        } else {
            style.paragraphText(renderedText, applyFirstLetterBold = false)
        }
        Text(
            text = text,
            style = textStyle,
        )
    }
}

internal fun mapDisplayGroupsToRendered(
    groups: List<DisplayGroup>,
    offsetMap: OffsetMap?,
    renderedLength: Int,
): List<DisplayGroup> {
    if (offsetMap == null) return groups
    return groups.map { group ->
        val rStart = offsetMap.plainToRendered(group.start).coerceIn(0, renderedLength)
        val rEnd = offsetMap.plainToRendered(group.end).coerceIn(rStart, renderedLength)
        val mappedSpans = group.spans.map { sp ->
            val s = offsetMap.plainToRendered(sp.start).coerceIn(0, renderedLength)
            val e = offsetMap.plainToRendered(sp.end).coerceIn(s, renderedLength)
            SentenceSpan(s, e)
        }
        DisplayGroup(start = rStart, end = rEnd, spans = mappedSpans)
    }
}

/** One painted copy of a Feed parallel pair; start offsets point into the full strings. */
internal data class FeedPairCopy(
    val translated: String,
    val translatedStart: Int,
    val original: String,
    val originalStart: Int,
)

/**
 * Feed parallel plan. Split paragraphs use the very same sentence pairing as
 * paged mode, so original and translated keep joint boundaries; every other
 * block stays one whole-block pair. Both-blank pairs are dropped and blank
 * sides are skipped when painting, matching paged mode.
 */
internal fun feedPairPlan(
    block: ReaderBlock,
    translated: String,
    splitSentences: Boolean,
    renderedTranslated: String = translated,
    offsetMap: OffsetMap? = null,
): List<FeedPairCopy> =
    ReaderDisplay.mergePunctuationPairs(block.original, parallelPairs(block, translated, splitSentences))
        .mapNotNull { pair ->
            val rStart = offsetMap?.plainToRendered(pair.translated.start) ?: pair.translated.start
            val rEnd = offsetMap?.plainToRendered(pair.translated.end) ?: pair.translated.end
            val primary = renderedTranslated.sliceSpan(rStart, rEnd)
            val secondary = block.original.sliceSpan(pair.original.start, pair.original.end)
            if (primary.isBlank() && secondary.isBlank()) {
                null
            } else {
                FeedPairCopy(
                    translated = primary,
                    translatedStart = rStart.coerceIn(0, renderedTranslated.length),
                    original = secondary,
                    originalStart = pair.original.start,
                )
            }
        }

private fun String.sliceSpan(start: Int, end: Int): String {
    val from = start.coerceIn(0, length)
    val to = end.coerceIn(from, length)
    return substring(from, to)
}

/**
 * Translation and original stacked vertically. The first language is the
 * primary/large copy; the other is small/dimmed. Split paragraphs pair each
 * translated sentence with its original sentence; every other block keeps the
 * whole-block stack.
 */
@Composable
private fun ParallelTranslation(
    block: ReaderBlock,
    plainTranslated: String,
    renderedTranslated: String,
    offsetMap: OffsetMap?,
    clickableSpans: List<RenderedTermRange>,
    bookUrl: String,
    style: ReaderStyle,
    translationFirst: Boolean,
    highlight: TtsHighlight? = null,
    translatedHighlight: TtsHighlight? = null,
    bleed: Dp = 0.dp,
) {
    val primaryStyle = if (block.kind == BlockKind.Heading) {
        style.headingTextStyle()
    } else {
        style.toTextStyle()
    }
    val secondaryStyle = style.pagedSecondaryTextStyle(block.kind)
    val translatedStyle = if (translationFirst) primaryStyle else secondaryStyle
    val originalStyle = if (translationFirst) secondaryStyle else primaryStyle
    // shortcut: mirrors paged PagedAltGap; share a token if it ever changes.
    val copyGap = 6.dp
    val pairMode = ReaderSplit.shouldSplit(block, style.splitSentences)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        if (pairMode) {
            val pairPlan = remember(
                block.sentences,
                plainTranslated,
                renderedTranslated,
                offsetMap,
                style.splitSentences,
            ) {
                feedPairPlan(
                    block = block,
                    translated = plainTranslated,
                    splitSentences = style.splitSentences,
                    renderedTranslated = renderedTranslated,
                    offsetMap = offsetMap,
                )
            }
            // Pairs inside one display group flow together; only a group start
            // gets the paragraph gap. Pair identity/highlight is unchanged.
            val groupStarts = remember(block.sentences, block.original, style.splitSentences) {
                ReaderDisplay.groupStarts(ReaderDisplay.groupsForBlock(block, splitEnabled = true))
            }
            // Tint only the display group that is being spoken, not the whole
            // blank-line paragraph: a split group is its own visual paragraph.
            val spokenTranslated = highlight?.translated == true
            val activeSpokenHighlight = if (spokenTranslated) translatedHighlight else highlight
            val spokenGroups = remember(
                block.sentences,
                block.original,
                plainTranslated,
                renderedTranslated,
                offsetMap,
                style.splitSentences,
                spokenTranslated,
            ) {
                if (spokenTranslated) {
                    val plainGroups = ReaderDisplay.groupsForText(
                        plainTranslated,
                        SentenceSplitter.spans(plainTranslated),
                        splitEnabled = true,
                    )
                    mapDisplayGroupsToRendered(plainGroups, offsetMap, renderedTranslated.length)
                } else {
                    ReaderDisplay.groupsForBlock(block, splitEnabled = true)
                }
            }
            val pairParagraph = activeGroupRange(spokenGroups, activeSpokenHighlight, block.id, spokenTranslated)
            pairPlan.forEachIndexed { index, copy ->
                val startsGroup = index == 0 || copy.originalStart in groupStarts
                if (index > 0 && startsGroup) {
                    Spacer(Modifier.height(style.paragraphSpacingDp.dp))
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            parallelPairHighlightModifier(
                                copy,
                                activeSpokenHighlight,
                                pairParagraph,
                                bleed,
                            ),
                        ),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(copyGap)) {
                        ParallelPairCopy(
                            copy = copy,
                            block = block,
                            style = style,
                            translatedStyle = translatedStyle,
                            originalStyle = originalStyle,
                            translationFirst = translationFirst,
                            originalHighlight = highlight,
                            translatedHighlight = translatedHighlight,
                            startsGroup = startsGroup,
                            clickableSpans = clickableSpans,
                            renderedBlockText = renderedTranslated,
                            bookUrl = bookUrl,
                        )
                    }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(copyGap)) {
                val translatedBlock: @Composable () -> Unit = {
                    SplitTtsText(
                        text = renderedTranslated,
                        block = block,
                        style = style,
                        textStyle = translatedStyle,
                        highlight = translatedHighlight,
                        isTranslated = true,
                        bleed = bleed,
                        clickableSpans = clickableSpans,
                        renderedBlockText = renderedTranslated,
                        bookUrl = bookUrl,
                    )
                }
                val originalBlock: @Composable () -> Unit = {
                    SplitTtsText(
                        text = block.original,
                        block = block,
                        style = style,
                        textStyle = originalStyle,
                        highlight = highlight,
                        isTranslated = false,
                        bleed = bleed,
                    )
                }
                if (translationFirst) {
                    translatedBlock()
                    originalBlock()
                } else {
                    originalBlock()
                    translatedBlock()
                }
            }
        }
    }
}

@Composable
private fun ParallelPairCopy(
    copy: FeedPairCopy,
    block: ReaderBlock,
    style: ReaderStyle,
    translatedStyle: TextStyle,
    originalStyle: TextStyle,
    translationFirst: Boolean,
    originalHighlight: TtsHighlight?,
    translatedHighlight: TtsHighlight?,
    startsGroup: Boolean = true,
    clickableSpans: List<RenderedTermRange> = emptyList(),
    renderedBlockText: String = "",
    bookUrl: String = "",
) {
    // A pair inside a merged group flows on from the previous one: only the
    // group start gets the first-line indent, so a quoted paragraph does not
    // look like several paragraphs again.
    val translatedTextStyle = if (startsGroup) translatedStyle else translatedStyle.copy(textIndent = null)
    val originalTextStyle = if (startsGroup) originalStyle else originalStyle.copy(textIndent = null)
    val translatedCopy: @Composable () -> Unit = {
        if (copy.translated.isNotBlank()) {
            TtsHighlightedText(
                raw = copy.translated,
                block = block,
                style = style,
                highlight = translatedHighlight,
                applyFirstLetterBold = false,
                isTranslated = true,
                baseOffset = copy.translatedStart,
                textStyle = translatedTextStyle,
                clickableSpans = clickableSpans,
                renderedBlockText = renderedBlockText,
                bookUrl = bookUrl,
            )
        }
    }
    val originalCopy: @Composable () -> Unit = {
        if (copy.original.isNotBlank()) {
            TtsHighlightedText(
                raw = copy.original,
                block = block,
                style = style,
                highlight = originalHighlight,
                applyFirstLetterBold = false,
                isTranslated = false,
                baseOffset = copy.originalStart,
                textStyle = originalTextStyle,
            )
        }
    }
    if (translationFirst) {
        translatedCopy()
        originalCopy()
    } else {
        originalCopy()
        translatedCopy()
    }
}

/**
 * Metrics of the chapter header shared by every reader mode.
 *
 * The paged mode reserves the header height before it paints anything, so the
 * numbers that decide the look live here and nowhere else: the paginator
 * measures the very same title with the very same style and width, then the
 * composable is drawn inside the space that was measured.
 */
object ChapterHeaderMetrics {
    val topPadding = 28.dp
    val ornamentSize = 26.dp
    val ornamentGap = 12.dp
    val badgeGap = 10.dp
    val badgeHeight = 18.dp
    val badgeHorizontalPadding = 7.dp
    val badgeVerticalPadding = 1.dp
    val badgeIconSize = 12.dp
    val badgeIconGap = 4.dp
    const val badgeFontSizeSp = 10
    const val badgeLineHeightSp = 12
    val bottomPadding = 12.dp
    const val titleFontSizeSp = 22
    const val titleLineHeightSp = 30
    const val ornamentAlpha = 0.55f
    const val badgeAlpha = 0.07f
}

/** Chapter title: reader font and colour, but a fixed display size. */
fun ReaderStyle.chapterTitleStyle(): TextStyle = toTextStyle().copy(
    fontSize = ChapterHeaderMetrics.titleFontSizeSp.sp,
    lineHeight = ChapterHeaderMetrics.titleLineHeightSp.sp,
    fontWeight = FontWeight.Bold,
    textAlign = TextAlign.Start,
    textIndent = null,
)

/**
 * The one chapter header of the reader: ornament, title and, when translation
 * is on, the active-mode badge. Feed, button and paged mode all draw it, so
 * the chapter title is never repeated. The chapter position is not repeated
 * here either - the chrome already shows "Chapter X / Y".
 */
@Composable
fun ReaderChapterHeader(
    title: String,
    style: ReaderStyle,
    translationLabel: String?,
    showDivider: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val tint = Color(style.effectiveTextColor())
    val dividerModifier = if (showDivider) {
        Modifier.drawBehind {
            val lineWidth = min(72.dp.toPx(), size.width * 0.25f)
            val startX = (size.width - lineWidth) / 2f
            val y = 10.dp.toPx()
            drawLine(
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        tint.copy(alpha = 0.2f),
                        Color.Transparent,
                    ),
                    startX = startX,
                    endX = startX + lineWidth,
                ),
                start = Offset(startX, y),
                end = Offset(startX + lineWidth, y),
                strokeWidth = 1.dp.toPx(),
            )
        }
    } else {
        Modifier
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(dividerModifier)
            .padding(
                top = ChapterHeaderMetrics.topPadding,
                bottom = ChapterHeaderMetrics.bottomPadding,
            ),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(
                painter = painterResource(R.drawable.ic_reader_title_book),
                contentDescription = null,
                tint = tint.copy(alpha = ChapterHeaderMetrics.ornamentAlpha),
                modifier = Modifier
                    .size(ChapterHeaderMetrics.ornamentSize)
                    .offset(y = 3.dp),
            )
            Spacer(Modifier.width(ChapterHeaderMetrics.ornamentGap))
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = style.chapterTitleStyle(),
                )
                if (translationLabel != null) {
                    Spacer(Modifier.height(ChapterHeaderMetrics.badgeGap))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TranslationBadge(
                            label = translationLabel,
                            style = style,
                            description = stringResource(R.string.rd_translation_badge_desc),
                            resetKey = title,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Small pill under the title that states the active translation mode and the
 * chapter's translation status.
 */
@Composable
private fun TranslationBadge(
    label: String,
    style: ReaderStyle,
    description: String,
    // A new chapter restarts the elapsed counter even if both are loading.
    resetKey: Any?,
) {
    val textColor = Color(style.effectiveTextColor())
    val loadingSuffix = stringResource(R.string.rd_translation_loading)
    val isLoading = label.contains(loadingSuffix)
    var elapsedSec by remember(resetKey, isLoading) { mutableIntStateOf(0) }
    LaunchedEffect(resetKey, isLoading) {
        elapsedSec = 0
        if (!isLoading) return@LaunchedEffect
        while (true) {
            delay(1_000)
            elapsedSec++
        }
    }
    val displayLabel = if (isLoading && elapsedSec > 0) {
        val elapsedText = stringResource(R.string.rd_translation_loading_seconds, elapsedSec)
        label.replaceFirst(loadingSuffix, "$loadingSuffix $elapsedText")
    } else {
        label
    }
    Row(
        modifier = Modifier
            // Grow with the (scaled) label instead of clipping at 200% font.
            .heightIn(min = ChapterHeaderMetrics.badgeHeight)
            .clip(RoundedCornerShape(percent = 50))
            .background(textColor.copy(alpha = ChapterHeaderMetrics.badgeAlpha))
            .padding(
                horizontal = ChapterHeaderMetrics.badgeHorizontalPadding,
                vertical = ChapterHeaderMetrics.badgeVerticalPadding,
            )
            .semantics(mergeDescendants = true) {
                contentDescription = "$description: $displayLabel"
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.Translate,
            contentDescription = null,
            tint = textColor.copy(alpha = 0.7f),
            modifier = Modifier.size(ChapterHeaderMetrics.badgeIconSize),
        )
        Spacer(Modifier.width(ChapterHeaderMetrics.badgeIconGap))
        Text(
            text = displayLabel,
            color = textColor.copy(alpha = 0.8f),
            fontSize = ChapterHeaderMetrics.badgeFontSizeSp.sp,
            lineHeight = ChapterHeaderMetrics.badgeLineHeightSp.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            softWrap = false,
        )
    }
}

fun ReaderStyle.toTextStyle(): TextStyle = TextStyle(
    color = Color(effectiveTextColor()),
    fontFamily = resolvedFontFamily(),
    fontSize = fontSizeSp.sp,
    lineHeight = (fontSizeSp * lineHeight).sp,
    letterSpacing = letterSpacingSp().sp,
    textAlign = if (justify) TextAlign.Justify else TextAlign.Start,
    textDecoration = if (underline) TextDecoration.Underline else null,
    fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
    fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
    textIndent = if (paragraphIndent) TextIndent(firstLine = (fontSizeSp * 2).sp) else null,
    shadow = textShadow(),
)

fun ReaderStyle.headingTextStyle(): TextStyle = toTextStyle().copy(
    fontSize = 25.sp,
    lineHeight = 32.sp,
    fontWeight = FontWeight.SemiBold,
)

private fun ReaderStyle.textShadow(): Shadow? =
    if (shadow) {
        Shadow(
            color = Color(effectiveTextColor()).copy(alpha = 0.5f),
            offset = Offset(1.5f, 1.5f),
            blurRadius = 3f,
        )
    } else {
        null
    }

@Composable
private fun SplitTtsText(
    text: String,
    block: ReaderBlock,
    style: ReaderStyle,
    textStyle: androidx.compose.ui.text.TextStyle,
    highlight: TtsHighlight?,
    isTranslated: Boolean,
    bleed: Dp = 0.dp,
    clickableSpans: List<RenderedTermRange> = emptyList(),
    renderedBlockText: String = "",
    bookUrl: String = "",
) {
    // Reached only when the block is not split (its callers already decided),
    // so one paragraph tint covers the whole copy.
    TtsHighlightedText(
        raw = text,
        block = block,
        style = style,
        highlight = highlight,
        applyFirstLetterBold = false,
        isTranslated = isTranslated,
        paragraphTint = cursorParagraphRange(highlight, block.id, text, isTranslated),
        bleed = bleed,
        textStyle = textStyle,
        clickableSpans = clickableSpans,
        renderedBlockText = renderedBlockText,
        bookUrl = bookUrl,
    )
}

/**
 * Range of the spoken words inside one raw text slice, or null when the
 * highlight does not belong to this copy/sentence.
 */
internal fun ttsHighlightRange(
    textLength: Int,
    blockId: BlockId,
    highlight: TtsHighlight?,
    isTranslated: Boolean,
    baseOffset: Int = 0,
): IntRange? {
    if (highlight == null ||
        highlight.blockId != blockId ||
        !highlight.rangeEnabled ||
        highlight.translated != isTranslated ||
        highlight.start >= highlight.end
    ) return null
    val start = (highlight.start - baseOffset).coerceIn(0, textLength)
    val end = (highlight.end - baseOffset).coerceIn(start, textLength)
    return if (start < end) start until end else null
}

/**
 * Renders one text slice and draws the spoken range as rounded per-line pills.
 * A wrapped sentence gets one pill per visual line instead of one hard
 * rectangle around the whole block.
 */
@Composable
private fun TtsHighlightedText(
    raw: String,
    block: ReaderBlock,
    style: ReaderStyle,
    highlight: TtsHighlight?,
    textStyle: TextStyle,
    applyFirstLetterBold: Boolean = style.firstLetterBold,
    isTranslated: Boolean = false,
    baseOffset: Int = 0,
    paragraphTint: IntRange? = null,
    bleed: Dp = 0.dp,
    modifier: Modifier = Modifier,
    clickableSpans: List<RenderedTermRange> = emptyList(),
    renderedBlockText: String = "",
    bookUrl: String = "",
) {
    val styledBase = style.paragraphText(raw, applyFirstLetterBold)
    val text = if (isTranslated && clickableSpans.isNotEmpty()) {
        applyGlossarySpans(
            base = styledBase,
            spans = clickableSpans,
            sliceStart = baseOffset,
            sliceEnd = baseOffset + raw.length,
            textColor = Color(style.effectiveTextColor()),
        )
    } else {
        styledBase
    }
    val range = ttsHighlightRange(raw.length, block.id, highlight, isTranslated, baseOffset)
    val color = highlight?.let { Color(it.colorArgb).copy(alpha = WordTintAlpha) }
    val paragraphColor = highlight?.let { Color(it.paragraphColorArgb).copy(alpha = SentenceTintAlpha) }
    var layout by remember(text, range, paragraphTint) { mutableStateOf<TextLayoutResult?>(null) }
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val activeClickableSpans = if (style.glossaryHighlight) clickableSpans else emptyList()
    if (isTranslated && activeClickableSpans.isNotEmpty()) {
        RegisterTermTextLayout(
            key = Triple(block.id, true, baseOffset),
            coordinates = coords,
            layoutResult = layout,
            blockBaseOffset = baseOffset,
            bookUrl = bookUrl,
            chapterUrl = block.id.chapterUrl,
            renderedText = renderedBlockText,
            spans = activeClickableSpans,
        )
    }
    val highlightModifier = if ((range != null && color != null) || (paragraphTint != null && paragraphColor != null)) {
        Modifier.drawBehind {
            val result = layout ?: return@drawBehind
            if (paragraphTint != null && paragraphColor != null) {
                drawFullWidthRangeHighlight(
                    layout = result,
                    start = paragraphTint.first,
                    endExclusive = paragraphTint.last + 1,
                    color = paragraphColor,
                    bleedPx = bleed.toPx(),
                )
            }
            if (range != null && color != null) {
                drawRoundedRangeHighlight(result, range, color)
            }
        }
    } else {
        Modifier
    }
    val glossaryModifier = if (isTranslated && activeClickableSpans.isNotEmpty()) {
        Modifier.drawBehind {
            drawGlossaryBands(
                layout = layout,
                spans = activeClickableSpans,
                sliceStart = baseOffset,
                color = textStyle.color,
            )
        }
    } else {
        Modifier
    }
    Text(
        text = text,
        style = textStyle,
        modifier = modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords = it }
            .then(glossaryModifier)
            .then(highlightModifier),
        onTextLayout = { result -> if (layout != result) layout = result },
    )
}

internal fun DrawScope.drawRoundedRangeHighlight(
    layout: TextLayoutResult,
    range: IntRange,
    color: Color,
) {
    val length = layout.layoutInput.text.length
    val start = range.first.coerceIn(0, length)
    // `ttsHighlightRange` is a half-open range: include the last character.
    val endExclusive = (range.last + 1).coerceIn(start, length)
    if (start >= endExclusive) return
    val firstLine = layout.getLineForOffset(start)
    val lastLine = layout.getLineForOffset(endExclusive - 1)
    val padH = 1.dp.toPx()
    val corner = 4.dp.toPx()
    for (line in firstLine..lastLine) {
        val lineStart = layout.getLineStart(line)
        val lineEnd = layout.getLineEnd(line, visibleEnd = true)
        val from = maxOf(start, lineStart)
        val to = minOf(endExclusive, lineEnd)
        if (to <= from) continue
        // Union the glyph boxes of every character on this line. Line boxes
        // include leading and would paint the gaps between lines.
        var left = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        var top = Float.POSITIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY
        for (offset in from until to) {
            val box = layout.getBoundingBox(offset)
            left = minOf(left, box.left)
            right = maxOf(right, box.right)
            top = minOf(top, box.top)
            bottom = maxOf(bottom, box.bottom)
        }
        if (!left.isFinite() || !top.isFinite()) continue
        drawRoundRect(
            color = color,
            topLeft = Offset(left - padH, top),
            size = Size(
                (right - left + padH * 2f).coerceAtLeast(1f),
                (bottom - top).coerceAtLeast(1f),
            ),
            cornerRadius = CornerRadius(corner),
        )
    }
}

/**
 * True when the spoken cursor [cursor] falls inside a text span [start, end).
 * Guards against empty spans so the last sentence still matches its end.
 */
internal fun containsCursor(start: Int, end: Int, cursor: Int): Boolean =
    cursor >= start && cursor < end.coerceAtLeast(start + 1)

/**
 * Range of the blank-line paragraph in [text] that holds the spoken cursor, or
 * null when the highlight is not for this copy/block. Tinting this range keeps
 * one block that holds several paragraphs from flooding as a single band.
 */
internal fun cursorParagraphRange(
    highlight: TtsHighlight?,
    blockId: BlockId,
    text: String,
    isTranslated: Boolean,
): IntRange? {
    if (highlight == null || highlight.blockId != blockId || highlight.translated != isTranslated) {
        return null
    }
    return SentenceSplitter.paragraphRange(text, highlight.start)
}

/**
 * Range of the display group (one visual paragraph) that holds the spoken
 * cursor, or null. In split mode every group is painted as its own paragraph,
 * so the tint follows the group instead of the whole blank-line paragraph.
 */
internal fun activeGroupRange(
    groups: List<DisplayGroup>,
    highlight: TtsHighlight?,
    blockId: BlockId,
    isTranslated: Boolean,
): IntRange? {
    if (highlight == null || highlight.blockId != blockId || highlight.translated != isTranslated) return null
    val group = groups.firstOrNull { containsCursor(it.start, it.end, highlight.start) } ?: return null
    return group.start until group.end
}

/**
 * True when the half-open span [start, end) overlaps [paragraph]. A merged
 * pair may start before or end after the paragraph and still be spoken.
 */
internal fun overlapsParagraph(paragraph: IntRange?, start: Int, end: Int): Boolean =
    paragraph != null && start <= paragraph.last && end > paragraph.first

/**
 * Full-width tint for a span [start, end) that overlaps the cursor paragraph.
 * A pair merged from several sentences is still one visual row, so it tints
 * when it overlaps; a row from another paragraph stays untinted.
 */
private fun paragraphTintModifier(
    paragraph: IntRange?,
    start: Int,
    end: Int,
    paragraphColorArgb: Long,
    bleed: Dp,
): Modifier {
    if (!overlapsParagraph(paragraph, start, end)) return Modifier
    return Modifier.fullWidthTint(
        Color(paragraphColorArgb).copy(alpha = SentenceTintAlpha),
        bleed,
    )
}

/**
 * The sentence/paragraph tint of the reader. It bleeds sideways into the
 * paragraph padding so the highlight reaches the same edges in the feed, a
 * split paragraph and a parallel pair, and never covers the blank line above
 * the text. A clipping ancestor would hide the bleed.
 */
private fun Modifier.fullWidthTint(color: Color, bleed: Dp): Modifier = drawBehind {
    val bleedPx = bleed.toPx()
    drawRoundRect(
        color = color,
        topLeft = Offset(-bleedPx, 0f),
        size = Size(size.width + bleedPx * 2f, size.height),
        cornerRadius = CornerRadius(SentenceTintCorner.toPx()),
    )
}

/** Tints one parallel pair when the cursor is inside either of its copies. */
private fun parallelPairHighlightModifier(
    copy: FeedPairCopy,
    highlight: TtsHighlight?,
    paragraph: IntRange?,
    bleed: Dp,
): Modifier {
    if (highlight == null || paragraph == null) return Modifier
    val start = if (highlight.translated) copy.translatedStart else copy.originalStart
    val length = if (highlight.translated) copy.translated.length else copy.original.length
    return paragraphTintModifier(
        paragraph,
        start,
        start + length,
        highlight.paragraphColorArgb,
        bleed,
    )
}

fun ReaderStyle.paragraphText(
    raw: String,
    applyFirstLetterBold: Boolean = firstLetterBold,
): AnnotatedString =
    if (!applyFirstLetterBold || raw.isEmpty()) {
        AnnotatedString(raw)
    } else {
        buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(raw.first()) }
            append(raw.substring(1))
        }
    }

private fun ReaderStyle.resolvedFontFamily(): FontFamily =
    ReaderFontCatalog.fontFamily(fontFamily, customFontPath)
