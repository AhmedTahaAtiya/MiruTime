package dev.mirutime.feature.reader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mirutime.feature.reader.R
import dev.mirutime.core.log.MiruLog
import dev.mirutime.uikit.MiruRadius
import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.app.features.reader.document.ReaderDisplay
import dev.mirutime.app.features.reader.document.ReaderSplit
import dev.mirutime.app.features.reader.document.SentenceSplitter
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.app.features.reader.document.ReadingAnchor
import dev.mirutime.feature.reader.ChapterLoadStatus
import dev.mirutime.feature.reader.PagedDirection
import dev.mirutime.feature.reader.PagedTapLayout
import dev.mirutime.feature.reader.ReaderStyle
import dev.mirutime.feature.reader.api.ReaderGlossaryBlock
import dev.mirutime.feature.reader.paged.PageAlt
import dev.mirutime.feature.reader.paged.PageBreaker
import dev.mirutime.feature.reader.paged.PageLine
import dev.mirutime.feature.reader.paged.PagedVisualLine
import dev.mirutime.feature.reader.paged.ReaderPage
import dev.mirutime.feature.reader.paged.pairedRows
import dev.mirutime.feature.reader.ui.ChapterHeaderMetrics
import dev.mirutime.feature.reader.ui.chapterTitleStyle
import dev.mirutime.feature.reader.ui.ReaderChapterHeader
import dev.mirutime.feature.reader.ui.headingTextStyle
import dev.mirutime.feature.reader.ui.paragraphText
import dev.mirutime.feature.reader.ui.toTextStyle
import dev.mirutime.feature.tts.api.TtsHighlight
import dev.mirutime.glossary.RenderedTermRange
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Gap between the two copies of a parallel pair; included in the page height. */
internal val PagedAltGap = 6.dp
private const val PAGED_ALT_SCALE = 0.85f
private const val PAGED_ALT_ALPHA = 0.72f

@Composable
internal fun ReaderPaged(
    document: ReaderDocument?,
    status: ChapterLoadStatus?,
    style: ReaderStyle,
    contentPadding: PaddingValues,
    chapterIndex: Int,
    chapterTitle: String,
    translationLabel: String?,
    translations: Map<BlockId, String>,
    renderedBlocks: Map<BlockId, ReaderGlossaryBlock> = emptyMap(),
    glossaryRevision: Long = 0L,
    bookUrl: String = "",
    onTermTap: ((TermHit) -> Unit)? = null,
    parallel: Boolean = false,
    translationFirst: Boolean = true,
    ttsHighlight: TtsHighlight? = null,
    focusToken: Int = 0,
    doubleTapMenu: Boolean,
    anchor: ReadingAnchor?,
    scrollToken: Int,
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onRetry: (Int) -> Unit,
    onOpenAuth: (String) -> Unit = {},
    onSolveChallenge: ((Int, String?, String?) -> Unit)? = null,
    onAnchor: (ReadingAnchor, Int) -> Unit,
    onChapterFinished: (Int) -> Unit,
    onToggleChrome: () -> Unit,
    chromeVisible: Boolean = false,
    selectionActions: SelectionActions? = null,
) {
    val textColor = Color(style.effectiveTextColor())
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding),
    ) {
        if (document == null) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(doubleTapMenu, chromeVisible) {
                        var lastTap: ReaderTap? = null
                        awaitEachGesture {
                            val tap = awaitReaderTap(lastTap) { _, isDouble ->
                                // Same rule as a loaded page: with the menu open any
                                // tap closes it, even in two-tap mode.
                                if (chromeVisible ||
                                    menuTapToggles(isDouble = isDouble, doubleTapMenu = doubleTapMenu)
                                ) {
                                    onToggleChrome()
                                }
                            }
                            lastTap = if (tap?.isDouble == true) null else tap
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                // Scrollable + min-height viewport so a long failure stays reachable
                // at 200% font scale while short states remain centered.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = maxHeight)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (status is ChapterLoadStatus.Failed) {
                        status.title?.takeIf { it.isNotBlank() }?.let { failureTitle ->
                            Text(
                                text = failureTitle,
                                color = textColor,
                                style = MaterialTheme.typography.titleSmall,
                                textAlign = TextAlign.Center,
                            )
                        }
                        Text(
                            text = stringResource(R.string.rd_chapter_error),
                            color = textColor,
                            textAlign = TextAlign.Center,
                        )
                        status.message.takeIf { it.isNotBlank() }?.let { detail ->
                            Text(
                                text = detail,
                                color = textColor,
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (status.authUrl != null) {
                            TextButton(onClick = { onOpenAuth(status.authUrl) }) {
                                Text(stringResource(R.string.rd_open_login), color = textColor)
                            }
                        }
                        val solve = onSolveChallenge
                        val challengeUrl = status.challengeUrl
                        val challengeHost = status.challengeHost
                        if (solve != null && (challengeUrl != null || challengeHost != null)) {
                            TextButton(
                                onClick = { solve(chapterIndex, challengeUrl, challengeHost) },
                            ) {
                                Text(stringResource(R.string.rd_solve_check), color = textColor)
                            }
                        }
                        TextButton(onClick = { onRetry(chapterIndex) }) {
                            Text(stringResource(R.string.rd_retry), color = textColor)
                        }
                    } else {
                        CircularProgressIndicator(color = textColor)
                    }
                }
            }
        } else {
            // Pagination failure is a layout fact, not a reading-mode change:
            // retry re-measures locally and the Paged mode stays selected.
            var paginationRetry by remember(document.chapterUrl, document.revision) {
                mutableIntStateOf(0)
            }
            val imageRetryPolicy = remember(document.chapterUrl) {
                InlineImageRetryPolicy()
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val density = LocalDensity.current
                val layoutDirection = LocalLayoutDirection.current
                val textMeasurer = rememberTextMeasurer()
                val widthPx = with(density) { maxWidth.toPx() }
                val heightPx = with(density) { maxHeight.toPx() }
                val locale = LocalConfiguration.current.locales[0].toLanguageTag()
                val hasTranslationBadge = translationLabel != null
                val layoutStyle = remember(style) {
                    style.copy(
                        pagedTapLayout = PagedTapLayout.Horizontal,
                        pagedDirection = PagedDirection.Horizontal,
                        pageTransition = true,
                    )
                }
                val layoutKey = remember(
                    widthPx,
                    heightPx,
                    layoutStyle,
                    density.fontScale,
                    locale,
                    document.revision,
                    parallel,
                    translationFirst,
                    chapterTitle,
                    hasTranslationBadge,
                    translations,
                    renderedBlocks,
                    glossaryRevision,
                ) {
                    buildString {
                        append(widthPx)
                        append('|')
                        append(heightPx)
                        append('|')
                        append(layoutStyle.hashCode())
                        append('|')
                        append(density.fontScale)
                        append('|')
                        append(locale)
                        append('|')
                        append(document.revision)
                        append('|')
                        append(style.splitSentences)
                        append('|')
                        append(parallel)
                        append('|')
                        append(translationFirst)
                        append('|')
                        append(chapterTitle)
                        append('|')
                        append(hasTranslationBadge)
                        append('|')
                        // A late translation must re-paginate the whole chapter.
                        append(translations.hashCode())
                        append('|')
                        append(glossaryRevision)
                        append('|')
                        append(renderedBlocks.hashCode())
                    }
                }
                val pages = remember(layoutKey, document, translations, renderedBlocks, paginationRetry) {
                    try {
                        measurePages(
                            document = document,
                            style = style,
                            textMeasurer = textMeasurer,
                            widthPx = widthPx,
                            pageHeightPx = heightPx,
                            density = density,
                            layoutDirection = layoutDirection,
                            chapterTitle = chapterTitle,
                            translationLabel = translationLabel,
                            translations = translations,
                            renderedBlocks = renderedBlocks,
                            parallel = parallel,
                            translationFirst = translationFirst,
                        )
                    } catch (throwable: Throwable) {
                        MiruLog.e("reader", "pagination failed", throwable)
                        null
                    }
                }
                if (pages.isNullOrEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.rd_paged_failed),
                            color = textColor,
                        )
                        TextButton(onClick = { paginationRetry += 1 }) {
                            Text(stringResource(R.string.rd_retry), color = textColor)
                        }
                    }
                } else {
                    ReaderPagedPager(
                        pages = pages,
                        document = document,
                        style = style,
                        density = density,
                        anchor = anchor,
                        scrollToken = scrollToken,
                        chapterIndex = chapterIndex,
                        chapterTitle = chapterTitle,
                        translationLabel = translationLabel,
                        translations = translations,
                        renderedBlocks = renderedBlocks,
                        bookUrl = bookUrl,
                        onTermTap = onTermTap,
                        translationFirst = translationFirst,
                        parallel = parallel,
                        ttsHighlight = ttsHighlight,
                        focusToken = focusToken,
                        doubleTapMenu = doubleTapMenu,
                        canPrevChapter = canPrevChapter,
                        canNextChapter = canNextChapter,
                        onPrevChapter = onPrevChapter,
                        onNextChapter = onNextChapter,
                        onAnchor = onAnchor,
                        onChapterFinished = onChapterFinished,
                        onToggleChrome = onToggleChrome,
                        chromeVisible = chromeVisible,
                        selectionActions = selectionActions,
                        imageRetryPolicy = imageRetryPolicy,
                        onRefreshChapter = { onRetry(chapterIndex) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReaderPagedPager(
    pages: List<ReaderPage>,
    document: ReaderDocument,
    style: ReaderStyle,
    density: Density,
    anchor: ReadingAnchor?,
    scrollToken: Int,
    chapterIndex: Int,
    chapterTitle: String,
    translationLabel: String?,
    translations: Map<BlockId, String>,
    renderedBlocks: Map<BlockId, ReaderGlossaryBlock> = emptyMap(),
    bookUrl: String = "",
    isCurrentPage: Boolean = true,
    onTermTap: ((TermHit) -> Unit)? = null,
    translationFirst: Boolean = true,
    parallel: Boolean = false,
    ttsHighlight: TtsHighlight? = null,
    focusToken: Int = 0,
    doubleTapMenu: Boolean,
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onAnchor: (ReadingAnchor, Int) -> Unit,
    onChapterFinished: (Int) -> Unit,
    onToggleChrome: () -> Unit,
    chromeVisible: Boolean = false,
    selectionActions: SelectionActions?,
    imageRetryPolicy: InlineImageRetryPolicy,
    documentRevision: Long = 0L,
    onRefreshChapter: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val initialPage = remember(pages, anchor) {
        PageBreaker.pageForAnchor(pages, anchor)
    }
    val pagerState = rememberPagerState(
        initialPage = initialPage,
        pageCount = { pages.size },
    )
    val scope = rememberCoroutineScope()
    val blocks = remember(document) { document.blocks.associateBy { it.id } }

    // Restore on reflow and mode switches. state.anchor is deliberately not a
    // key: settle updates it, and keying on it would fight the pager.
    val previousParallel = remember { mutableStateOf(parallel) }
    LaunchedEffect(pages, scrollToken, parallel) {
        val switched = previousParallel.value != parallel
        previousParallel.value = parallel
        // The anchor offset was measured against the other layout (translated
        // only vs paired), so a parallel switch restores the block start.
        val target = PageBreaker.pageForAnchor(
            pages = pages,
            anchor = if (switched) anchor?.copy(charOffset = 0) else anchor,
        )
        if (target in pages.indices) pagerState.scrollToPage(target)
    }

    // Focus: jump to the page that owns the spoken block. The page is already
    // laid out, so animateScrollToPage keeps the turning animation consistent
    // with manual navigation.
    LaunchedEffect(focusToken) {
        if (focusToken <= 0) return@LaunchedEffect
        val blockId = ttsHighlight?.blockId ?: return@LaunchedEffect
        val target = pages.indexOfFirst { page ->
            page.lines.any { it.blockId == blockId }
        }
        if (target in pages.indices) pagerState.animateScrollToPage(target)
    }

    // TTS auto-follow: turn to the page that owns the spoken cursor, exactly
    // like the feed. Pages are sized by text, so a long block may span several
    // pages; matching the char offset (not just the block) turns the page as
    // soon as the cursor crosses the boundary.
    val ttsTargetPage = remember(pages, ttsHighlight, renderedBlocks) {
        val mapped = ttsHighlight?.let {
            mapHighlightToRendered(it, it.blockId, renderedBlocks[it.blockId]?.offsetMap)
        }
        ttsFollowPage(pages, mapped)
    }
    LaunchedEffect(ttsTargetPage, pages) {
        if (ttsTargetPage in pages.indices && ttsTargetPage != pagerState.currentPage) {
            pagerState.animateScrollToPage(ttsTargetPage)
        }
    }

    LaunchedEffect(pagerState, pages, chapterIndex) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { pageIndex ->
                val page = pages.getOrNull(pageIndex) ?: return@collect
                val pageAnchor = page.anchor ?: return@collect
                onAnchor(pageAnchor, 0)
                if (pageIndex == pages.lastIndex) onChapterFinished(chapterIndex)
            }
    }

    // In RTL the text flows right to left, so "previous" sits on the right edge.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val tapRegistry = remember { TermTapRegistry() }
    var rootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val termHitSlopPx = with(density) { 6.dp.toPx() }
    CompositionLocalProvider(LocalTermTapRegistry provides tapRegistry) {
        Box(
            modifier = modifier
                .onGloballyPositioned { rootCoords = it }
                .pointerInput(
                    pages,
                    canPrevChapter,
                    canNextChapter,
                    doubleTapMenu,
                    style.pagedTapLayout,
                    style.pageTransition,
                    chromeVisible,
                    rtl,
                    onTermTap,
                ) {
                    var lastHandledTap: ReaderTap? = null
                    awaitEachGesture {
                        // SelectionContainer sits inside the pager, so taps are read
                        // at the Initial pass: handled short taps consume their up
                        // before selection sees them, while long presses and swipes
                        // pass through untouched.
                        val tap = awaitReaderTap(
                            previousTap = lastHandledTap,
                            onHitTest = { pos ->
                                val handler = onTermTap ?: return@awaitReaderTap false
                                val hit = tapRegistry.hitTest(pos, rootCoords, termHitSlopPx)
                                    ?: return@awaitReaderTap false
                                handler(hit)
                                true
                            },
                        ) { position, isDouble ->
                            // When chrome is visible, any content tap dismisses it
                            // first instead of turning the page underneath it.
                            if (chromeVisible) {
                                onToggleChrome()
                                return@awaitReaderTap
                            }
                            when (resolvePagedTapAction(position, size, style.pagedTapLayout, rtl)) {
                                PagedTapAction.Prev -> {
                                    if (pagerState.currentPage > 0) {
                                        val target = pagerState.currentPage - 1
                                        scope.launch {
                                            if (style.pageTransition) {
                                                pagerState.animateScrollToPage(target)
                                            } else {
                                                pagerState.scrollToPage(target)
                                            }
                                        }
                                    } else if (canPrevChapter) {
                                        onPrevChapter()
                                    }
                                }
                                PagedTapAction.Next -> {
                                    if (pagerState.currentPage < pages.lastIndex) {
                                        val target = pagerState.currentPage + 1
                                        scope.launch {
                                            if (style.pageTransition) {
                                                pagerState.animateScrollToPage(target)
                                            } else {
                                                pagerState.scrollToPage(target)
                                            }
                                        }
                                    } else if (canNextChapter) {
                                        onNextChapter()
                                    }
                                }
                                PagedTapAction.Menu -> {
                                    if (menuTapToggles(isDouble = isDouble, doubleTapMenu = doubleTapMenu)) {
                                        onToggleChrome()
                                    }
                                }
                            }
                        }
                        // A recognized pair is closed: the next tap starts a new one.
                        lastHandledTap = if (tap?.isDouble == true) null else tap
                    }
                },
        ) {
            val pageContent: @Composable (Int) -> Unit = { pageIndex ->
                val page = pages.getOrNull(pageIndex)
                if (page != null) {
                    ReaderPageContent(
                        page = page,
                        blocks = blocks,
                        style = style,
                        density = density,
                        chapterTitle = chapterTitle,
                        translationLabel = translationLabel,
                        translations = translations,
                        renderedBlocks = renderedBlocks,
                        bookUrl = bookUrl,
                        isCurrentPage = pageIndex == pagerState.currentPage,
                        translationFirst = translationFirst,
                        ttsHighlight = ttsHighlight,
                        selectionActions = selectionActions,
                        imageRetryPolicy = imageRetryPolicy,
                        documentRevision = document.revision,
                        onRefreshChapter = onRefreshChapter,
                    )
                }
            }
            if (style.pagedDirection == PagedDirection.Vertical) {
                VerticalPager(
                    state = pagerState,
                    key = { it },
                    modifier = Modifier.fillMaxSize(),
                ) { pageIndex -> pageContent(pageIndex) }
            } else {
                HorizontalPager(
                    state = pagerState,
                    key = { it },
                    modifier = Modifier.fillMaxSize(),
                ) { pageIndex -> pageContent(pageIndex) }
            }
        }
    }
}

@Composable
private fun ReaderPageContent(
    page: ReaderPage,
    blocks: Map<BlockId, ReaderBlock>,
    style: ReaderStyle,
    density: Density,
    chapterTitle: String,
    translationLabel: String?,
    translations: Map<BlockId, String>,
    renderedBlocks: Map<BlockId, ReaderGlossaryBlock> = emptyMap(),
    bookUrl: String = "",
    isCurrentPage: Boolean = true,
    onTermTap: ((TermHit) -> Unit)? = null,
    translationFirst: Boolean = true,
    ttsHighlight: TtsHighlight? = null,
    selectionActions: SelectionActions?,
    imageRetryPolicy: InlineImageRetryPolicy,
    documentRevision: Long = 0L,
    onRefreshChapter: () -> Unit,
) {
    val textColor = Color(style.effectiveTextColor())
    val paragraphStyle = style.toTextStyle()
    val headingStyle = style.headingTextStyle()
    val selectionLabels = rememberSelectionMenuLabels()
    val selectionContextResolver: (String) -> SelectionGlossaryContext = remember(
        page,
        blocks,
        translations,
        renderedBlocks,
        translationFirst,
    ) {
        { selected ->
            val singleLine = !selected.contains('\n')
            val matched = page.lines.firstOrNull { line ->
                if (line.isChapterHeader) return@firstOrNull false
                val block = blocks[line.blockId] ?: return@firstOrNull false
                val translated = pagedTranslatedText(line.blockId, translations, renderedBlocks)
                if (singleLine) {
                    val (originalPart, translatedPart) = pagedLineSelectionTexts(
                        line,
                        block.original,
                        translated,
                    )
                    containsSelection(originalPart, selected) ||
                        containsSelection(translatedPart.orEmpty(), selected)
                } else {
                    containsSelection(block.original, selected) ||
                        containsSelection(translated.orEmpty(), selected)
                }
            }
            if (matched == null) {
                SelectionGlossaryContext()
            } else {
                val block = blocks.getValue(matched.blockId)
                val translated = pagedTranslatedText(matched.blockId, translations, renderedBlocks)
                val (originalSide, translatedSide) = if (singleLine) {
                    pagedLineSelectionTexts(matched, block.original, translated)
                } else {
                    block.original to translated
                }
                // shortcut: SelectionState exposes only text, not the selected
                // selectable, so a repeated surface on the page (or in both
                // parallel copies) resolves to the first matching line/order.
                SelectionGlossaryContext(
                    originalBlockText = block.original,
                    isTranslated = selectionIsTranslated(
                        original = originalSide,
                        translated = translatedSide,
                        parallel = matched.alt != null,
                        translationFirst = translationFirst,
                        selected = selected,
                    ),
                )
            }
        }
    }
    val activeParagraph = remember(page, blocks, translations, renderedBlocks, ttsHighlight, style.splitSentences) {
        pagedActiveParagraph(page, blocks, translations, ttsHighlight, style.splitSentences, renderedBlocks)
    }
    PagedSelection(
        style = style,
        selectionActions = selectionActions,
        selectionLabels = selectionLabels,
        selectionContextResolver = selectionContextResolver,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .clipToBounds(),
        ) {
            page.lines.forEachIndexed { index, line ->
                key(line.blockId, line.start, line.isChapterHeader, index) {
                    val spacing = if (index == 0) 0f else line.spacingBeforePx
                    if (spacing > 0f) {
                        Spacer(Modifier.height(with(density) { spacing.toDp() }))
                    }
                    if (line.isChapterHeader) {
                        // The reserved height equals the measured header height, so
                        // the painted header fills the page exactly.
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(with(density) { line.heightPx.toDp() }),
                        ) {
                            ReaderChapterHeader(
                                title = chapterTitle,
                                style = style,
                                translationLabel = translationLabel,
                            )
                        }
                    } else {
                        when (line.kind) {
                            BlockKind.Image -> {
                                val imageBlock = blocks[line.blockId]
                                val ref = imageBlock?.imageRef
                                if (ref.isNullOrBlank()) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(with(density) { line.heightPx.toDp() })
                                            .clip(RoundedCornerShape(MiruRadius.Chip))
                                            .background(textColor.copy(alpha = 0.08f)),
                                    )
                                } else {
                                    ReaderInlineImage(
                                        ref = ref,
                                        contentDescription = imageBlock.original.ifBlank { null },
                                        textColor = textColor,
                                        retryPolicy = imageRetryPolicy,
                                        documentRevision = documentRevision,
                                        onRefreshChapter = onRefreshChapter,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(with(density) { line.heightPx.toDp() })
                                            .clip(RoundedCornerShape(MiruRadius.Chip)),
                                    )
                                }
                            }
                            BlockKind.Divider -> {
                                Text(
                                    text = "· · ·",
                                    style = paragraphStyle,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.height(with(density) { line.heightPx.toDp() }),
                                )
                            }
                            BlockKind.Heading, BlockKind.Paragraph -> {
                                val block = blocks[line.blockId]
                                val glossaryBlock = renderedBlocks[line.blockId]
                                val translated = (glossaryBlock?.renderedText?.takeIf { it.isNotBlank() }
                                    ?: translations[line.blockId])
                                    ?.takeIf { it.isNotBlank() }
                                val mappedHighlight = if (translated != null) {
                                    mapHighlightToRendered(ttsHighlight, line.blockId, glossaryBlock?.offsetMap)
                                } else {
                                    ttsHighlight
                                }
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .then(
                                            pagedLineHighlightModifier(
                                                line = line,
                                                paragraph = if (line.blockId == mappedHighlight?.blockId) {
                                                    activeParagraph
                                                } else {
                                                    null
                                                },
                                                paragraphColorArgb = mappedHighlight?.paragraphColorArgb ?: 0L,
                                                translated = mappedHighlight?.translated == true,
                                            ),
                                        ),
                                ) {
                                    val paired = line.alt
                                    if (paired != null) {
                                        PairedText(
                                            line = line,
                                            alt = paired,
                                            block = block,
                                            translated = translated,
                                            glossaryBlock = glossaryBlock,
                                            bookUrl = bookUrl,
                                            isCurrentPage = isCurrentPage,
                                            textColor = textColor,
                                            style = style,
                                            density = density,
                                            translationFirst = translationFirst,
                                            ttsHighlight = mappedHighlight,
                                        )
                                    } else {
                                        val raw = lineText(block, line, translated)
                                        val baseStyle = if (line.kind == BlockKind.Heading) {
                                            headingStyle
                                        } else {
                                            paragraphStyle
                                        }
                                        val indent = line.start == 0 || line.isSegmentStart
                                        val clickableSpans = if (translated != null) {
                                            glossaryBlock?.clickableSpans.orEmpty()
                                        } else {
                                            emptyList()
                                        }
                                        val styledText = if (
                                            line.kind == BlockKind.Paragraph &&
                                            translated == null &&
                                            !line.isSegmentStart
                                        ) {
                                            style.paragraphText(
                                                raw = raw,
                                                applyFirstLetterBold = line.start == 0,
                                            )
                                        } else if (clickableSpans.isNotEmpty() && translated != null) {
                                            applyGlossarySpans(
                                                base = AnnotatedString(raw),
                                                spans = clickableSpans,
                                                sliceStart = line.start,
                                                sliceEnd = line.end,
                                                textColor = textColor,
                                            )
                                        } else {
                                            AnnotatedString(raw)
                                        }
                                        val activeClickable = if (style.glossaryHighlight) clickableSpans else emptyList()
                                        PagedTextLine(
                                            text = styledText,
                                            style = baseStyle.copy(
                                                textIndent = if (indent) baseStyle.textIndent else null,
                                            ),
                                            heightPx = line.heightPx,
                                            density = density,
                                            wordRange = ttsHighlightRange(
                                                textLength = raw.length,
                                                blockId = line.blockId,
                                                highlight = mappedHighlight,
                                                isTranslated = translated != null,
                                                baseOffset = line.start,
                                            ),
                                            wordColor = mappedHighlight?.let {
                                                Color(it.colorArgb).copy(alpha = WordTintAlpha)
                                            },
                                            oneLine = true,
                                            glossaryKey = if (isCurrentPage && activeClickable.isNotEmpty()) {
                                                Triple(line.blockId, line.start, index)
                                            } else {
                                                null
                                            },
                                            blockBaseOffset = line.start,
                                            bookUrl = bookUrl,
                                            chapterUrl = line.blockId.chapterUrl,
                                            renderedBlockText = translated.orEmpty(),
                                            clickableSpans = activeClickable,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * One parallel row: a translated visual line, an original visual line, or both.
 * Rows are built per visual line by [pairedRows] (symmetric, one line per row),
 * so a long pair breaks across pages instead of being clipped as a whole.
 */
@Composable
private fun PairedText(
    line: PageLine,
    alt: PageAlt,
    block: ReaderBlock?,
    translated: String?,
    glossaryBlock: ReaderGlossaryBlock? = null,
    bookUrl: String = "",
    isCurrentPage: Boolean = true,
    textColor: Color = Color.Unspecified,
    style: ReaderStyle,
    density: Density,
    translationFirst: Boolean,
    ttsHighlight: TtsHighlight?,
) {
    val primarySource = glossaryBlock?.renderedText?.takeIf { it.isNotBlank() } ?: translated.orEmpty()
    val primary = slice(primarySource, alt.start, alt.end)
    val secondary = slice(block?.original.orEmpty(), line.start, line.end)
    val clickableSpans = glossaryBlock?.clickableSpans.orEmpty()
    val activeClickable = if (style.glossaryHighlight) clickableSpans else emptyList()
    val styledPrimary = if (clickableSpans.isNotEmpty() && primary.isNotEmpty()) {
        applyGlossarySpans(
            base = AnnotatedString(primary),
            spans = clickableSpans,
            sliceStart = alt.start,
            sliceEnd = alt.end,
            textColor = if (textColor == Color.Unspecified) Color(style.effectiveTextColor()) else textColor,
        )
    } else {
        AnnotatedString(primary)
    }
    val gapPx = with(density) { PagedAltGap.toPx() }
    // An empty translated span marks an original-only row from pairedRows.
    val hasPrimary = alt.end > alt.start
    val hasBoth = hasPrimary && alt.heightPx > 0f
    val hasAlt = !hasPrimary || alt.heightPx > 0f
    val largeHeightPx = when {
        hasBoth -> (line.heightPx - gapPx - alt.heightPx).coerceAtLeast(0f)
        hasPrimary || hasAlt -> line.heightPx
        else -> 0f
    }
    val translatedHeightPx = when {
        hasBoth -> if (translationFirst) largeHeightPx else alt.heightPx
        hasPrimary -> line.heightPx
        else -> 0f
    }
    val originalHeightPx = when {
        hasBoth -> if (translationFirst) alt.heightPx else largeHeightPx
        hasAlt -> line.heightPx
        else -> 0f
    }
    val primaryBase = if (line.kind == BlockKind.Heading) {
        style.headingTextStyle()
    } else {
        style.toTextStyle()
    }
    val secondaryBase = style.pagedSecondaryTextStyle(line.kind)
    val translatedBase = if (translationFirst) primaryBase else secondaryBase
    val originalBase = if (translationFirst) secondaryBase else primaryBase
    val translatedStyle = translatedBase.copy(
        textIndent = if (line.isSegmentStart) translatedBase.textIndent else null,
    )
    val originalStyle = originalBase.copy(
        textIndent = if (line.isSegmentStart) originalBase.textIndent else null,
    )
    val wordColor = ttsHighlight?.let { Color(it.colorArgb).copy(alpha = WordTintAlpha) }
    val translatedText: @Composable () -> Unit = {
        PagedTextLine(
            text = styledPrimary,
            style = translatedStyle,
            heightPx = translatedHeightPx,
            density = density,
            wordRange = ttsHighlightRange(
                textLength = primary.length,
                blockId = line.blockId,
                highlight = ttsHighlight,
                isTranslated = true,
                baseOffset = alt.start,
            ),
            wordColor = wordColor,
            oneLine = false,
            glossaryKey = if (isCurrentPage && activeClickable.isNotEmpty()) {
                Triple(line.blockId, alt.start, "paired")
            } else {
                null
            },
            blockBaseOffset = alt.start,
            bookUrl = bookUrl,
            chapterUrl = line.blockId.chapterUrl,
            renderedBlockText = primarySource,
            clickableSpans = activeClickable,
        )
    }
    val originalText: @Composable () -> Unit = {
        PagedTextLine(
            text = AnnotatedString(secondary),
            style = originalStyle,
            heightPx = originalHeightPx,
            density = density,
            wordRange = ttsHighlightRange(
                textLength = secondary.length,
                blockId = line.blockId,
                highlight = ttsHighlight,
                isTranslated = false,
                baseOffset = line.start,
            ),
            wordColor = wordColor,
            oneLine = false,
        )
    }
    Column(Modifier.fillMaxWidth()) {
        if (translationFirst) {
            if (hasPrimary) translatedText()
            if (hasBoth) Spacer(Modifier.height(PagedAltGap))
            if (hasAlt) originalText()
        } else {
            if (hasAlt) originalText()
            if (hasBoth) Spacer(Modifier.height(PagedAltGap))
            if (hasPrimary) translatedText()
        }
    }
}

/**
 * One paged visual line. The paragraph tint is drawn on the surrounding box by
 * [pagedLineHighlightModifier]; this draws the spoken word range as a rounded
 * pill behind its glyphs so paged mode marks the same word as the feed.
 */
@Composable
private fun PagedTextLine(
    text: AnnotatedString,
    style: TextStyle,
    heightPx: Float,
    density: Density,
    wordRange: IntRange?,
    wordColor: Color?,
    oneLine: Boolean,
    glossaryKey: Any? = null,
    blockBaseOffset: Int = 0,
    bookUrl: String = "",
    chapterUrl: String = "",
    renderedBlockText: String = "",
    clickableSpans: List<RenderedTermRange> = emptyList(),
) {
    var layout by remember(text, wordRange) { mutableStateOf<TextLayoutResult?>(null) }
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    if (glossaryKey != null && clickableSpans.isNotEmpty()) {
        RegisterTermTextLayout(
            key = glossaryKey,
            coordinates = coords,
            layoutResult = layout,
            blockBaseOffset = blockBaseOffset,
            bookUrl = bookUrl,
            chapterUrl = chapterUrl,
            renderedText = renderedBlockText,
            spans = clickableSpans,
        )
    }
    val modifier = Modifier
        .fillMaxWidth()
        .height(with(density) { heightPx.toDp() })
        .then(
            if (glossaryKey != null && clickableSpans.isNotEmpty()) {
                Modifier.onGloballyPositioned { coords = it }
            } else {
                Modifier
            },
        )
        .then(
            if (clickableSpans.isNotEmpty()) {
                Modifier.drawBehind {
                    drawGlossaryBands(
                        layout = layout,
                        spans = clickableSpans,
                        sliceStart = blockBaseOffset,
                        color = style.color,
                    )
                }
            } else {
                Modifier
            },
        )
        .then(
            if (wordRange != null && wordColor != null) {
                Modifier.drawBehind {
                    layout?.let { drawRoundedRangeHighlight(it, wordRange, wordColor) }
                }
            } else {
                Modifier
            },
        )
    val onLayout: (TextLayoutResult) -> Unit = { layout = it }
    if (oneLine) {
        Text(
            text = text,
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            modifier = modifier,
            onTextLayout = onLayout,
        )
    } else {
        Text(
            text = text,
            style = style,
            overflow = TextOverflow.Clip,
            modifier = modifier,
            onTextLayout = onLayout,
        )
    }
}

/** Secondary copy of a parallel pair: the same metrics as the feed stack. */
internal fun ReaderStyle.pagedSecondaryTextStyle(kind: BlockKind): TextStyle {
    val base = if (kind == BlockKind.Heading) headingTextStyle() else toTextStyle()
    val size = fontSizeSp * PAGED_ALT_SCALE
    return base.copy(
        fontSize = size.sp,
        lineHeight = (size * lineHeight).sp,
        color = Color(effectiveTextColor()).copy(alpha = PAGED_ALT_ALPHA),
    )
}

internal fun slice(source: String, start: Int, end: Int): String {
    if (source.isEmpty()) return ""
    val from = start.coerceIn(0, source.length)
    val to = end.coerceIn(from, source.length)
    return source.substring(from, to)
}

/** Visual lines of a measured run, offsets relative to that run. */
internal fun TextLayoutResult.visualLines(): List<PagedVisualLine> =
    List(lineCount) { index ->
        val start = getLineStart(index)
        val end = getLineEnd(lineIndex = index, visibleEnd = true).coerceAtLeast(start)
        PagedVisualLine(
            start = start,
            end = end,
            heightPx = (getLineBottom(index) - getLineTop(index)).coerceAtLeast(0f),
        )
    }

private fun pagedTranslatedText(
    blockId: BlockId,
    translations: Map<BlockId, String>,
    renderedBlocks: Map<BlockId, ReaderGlossaryBlock>,
): String? =
    (renderedBlocks[blockId]?.renderedText?.takeIf { it.isNotBlank() }
        ?: translations[blockId])?.takeIf { it.isNotBlank() }

/** The text actually painted for one paged line: original and/or translation. */
internal fun pagedLineSelectionTexts(
    line: PageLine,
    original: String,
    translated: String?,
): Pair<String, String?> {
    val alt = line.alt
    if (alt == null) {
        return if (translated != null) {
            "" to slice(translated, line.start, line.end)
        } else {
            slice(original, line.start, line.end) to null
        }
    }
    val hasPrimary = alt.end > alt.start
    val showOriginal = !hasPrimary || alt.heightPx > 0f
    val originalPart = if (showOriginal) slice(original, line.start, line.end) else ""
    val translatedPart = if (translated != null && hasPrimary) {
        slice(translated, alt.start, alt.end)
    } else {
        ""
    }
    return originalPart to translatedPart
}

/**
 * One selectable paged line with its own SelectionState. A SelectionState must
 * never be shared between containers, and each line is its own container so
 * the search menu item belongs to exactly the text that was selected.
 */
@Composable
private fun PagedSelection(
    style: ReaderStyle,
    selectionActions: SelectionActions?,
    selectionLabels: SelectionMenuLabels,
    selectionContextResolver: (String) -> SelectionGlossaryContext = { SelectionGlossaryContext() },
    content: @Composable () -> Unit,
) {
    if (!style.selectableText) {
        content()
        return
    }
    val state = rememberSelectionState()
    BackHandler(
        enabled = LocalReaderSelectionBackEnabled.current && state.selectedTexts.isNotEmpty(),
    ) { state.clear() }
    val modifier = if (selectionActions != null) {
        Modifier.selectionActionsMenu(
            state = state,
            labels = selectionLabels,
            actions = selectionActions,
            selectionContextResolver = selectionContextResolver,
        )
    } else {
        Modifier
    }
    SelectionContainer(state = state, modifier = modifier) { content() }
}

/** Cursor comparison in the space the line paints (alt span for translations). */
private fun PageLine.containsTtsCursor(translated: Boolean, cursor: Int): Boolean {
    val altSpan = if (translated) alt else null
    return containsCursor(
        start = altSpan?.start ?: start,
        end = altSpan?.end ?: end,
        cursor = cursor,
    )
}

/**
 * Page that owns the spoken cursor. Matching the char offset (not just the
 * block) matters because one block can span several pages: the page must turn
 * when the cursor crosses the boundary, not when the next block starts.
 * Falls back to the block's first page when offsets are in another space
 * (for example translated speech over original-based parallel lines).
 */
internal fun ttsFollowPage(pages: List<ReaderPage>, highlight: TtsHighlight?): Int {
    if (highlight == null) return -1
    val exact = pages.indexOfFirst { page ->
        page.lines.any { line ->
            line.blockId == highlight.blockId &&
                line.containsTtsCursor(highlight.translated, highlight.start)
        }
    }
    if (exact >= 0) return exact
    return pages.indexOfFirst { page ->
        page.lines.any { it.blockId == highlight.blockId }
    }
}

private fun pagedLineHighlightModifier(
    line: PageLine,
    paragraph: IntRange?,
    paragraphColorArgb: Long,
    translated: Boolean,
): Modifier {
    if (paragraph == null) return Modifier
    // A paired line slices the original by line.start/end and the translated
    // text by its alt offsets, so the span is compared in the spoken space.
    val span = pagedTintRange(line, translated)
    if (span.first < paragraph.first || span.last + 1 > paragraph.last + 1) return Modifier
    return Modifier.background(
        Color(paragraphColorArgb).copy(alpha = SentenceTintAlpha),
        RoundedCornerShape(SentenceTintCorner),
    )
}

/**
 * Range a paged line compares against the paragraph tint: the copy being
 * spoken, in its own string space. Speaking the original must not use the
 * translated offsets of a paired line.
 */
internal fun pagedTintRange(line: PageLine, translated: Boolean): IntRange {
    val alt = if (translated) line.alt else null
    return (alt?.start ?: line.start) until (alt?.end ?: line.end)
}

/**
 * Range of the paragraph being spoken on this page: the active display group
 * when sentences are split (each group is painted as its own paragraph),
 * otherwise the blank-line paragraph. Null when the page does not speak.
 */
internal fun pagedActiveParagraph(
    page: ReaderPage,
    blocks: Map<BlockId, ReaderBlock>,
    translations: Map<BlockId, String>,
    highlight: TtsHighlight?,
    splitSentences: Boolean,
    renderedBlocks: Map<BlockId, ReaderGlossaryBlock> = emptyMap(),
): IntRange? {
    if (highlight == null || page.lines.none { it.blockId == highlight.blockId }) return null
    val block = blocks[highlight.blockId] ?: return null
    val glossaryBlock = renderedBlocks[highlight.blockId]
    val effectiveHighlight = if (highlight.translated) {
        mapHighlightToRendered(highlight, highlight.blockId, glossaryBlock?.offsetMap) ?: return null
    } else {
        highlight
    }
    if (!effectiveHighlight.translated) {
        val text = block.original
        if (!ReaderSplit.shouldSplit(block, splitSentences)) {
            return SentenceSplitter.paragraphRange(text, effectiveHighlight.start)
        }
        val groups = ReaderDisplay.groupsForText(text, SentenceSplitter.spans(text), splitEnabled = true)
        return activeGroupRange(groups, effectiveHighlight, effectiveHighlight.blockId, false)
    }
    val plainSource = (glossaryBlock?.plainText?.takeIf { it.isNotBlank() }
        ?: translations[highlight.blockId])
        ?.takeIf { it.isNotBlank() }
        ?: return null
    val renderedLength = glossaryBlock?.renderedText?.takeIf { it.isNotBlank() }?.length
        ?: plainSource.length
    val offsetMap = glossaryBlock?.offsetMap
    if (!ReaderSplit.shouldSplit(block, splitSentences)) {
        val plainRange = SentenceSplitter.paragraphRange(plainSource, highlight.start) ?: return null
        if (offsetMap == null) return plainRange
        val start = offsetMap.plainToRendered(plainRange.first).coerceIn(0, renderedLength)
        val endInclusive = offsetMap.plainToRendered(plainRange.last + 1)
            .coerceIn(start, renderedLength) - 1
        return if (endInclusive >= start) start..endInclusive else start..start
    }
    val plainGroups = ReaderDisplay.groupsForText(
        plainSource,
        SentenceSplitter.spans(plainSource),
        splitEnabled = true,
    )
    val groups = mapDisplayGroupsToRendered(plainGroups, offsetMap, renderedLength)
    return activeGroupRange(groups, effectiveHighlight, effectiveHighlight.blockId, true)
}

private fun lineText(block: ReaderBlock?, line: PageLine, translated: String?): String {
    if (translated != null) {
        val start = line.start.coerceIn(0, translated.length)
        val end = line.end.coerceIn(start, translated.length)
        return translated.substring(start, end)
    }
    val raw = block?.original.orEmpty()
    val source = if (block?.kind == BlockKind.Divider && raw.isBlank()) "· · ·" else raw
    if (source.isEmpty()) return ""
    val start = line.start.coerceIn(0, source.length)
    val end = line.end.coerceIn(start, source.length)
    return source.substring(start, end)
}

/**
 * True when a tap lands within [timeout] of the previous one. Nothing
 * pending is 0, so the first tap never counts as a double tap. Both times
 * come from pointer events: the release of the previous tap and the press of
 * the current one, so the hold of the finger is not counted.
 */
internal fun isMenuDoubleTap(now: Long, lastTapAt: Long, timeout: Long): Boolean =
    lastTapAt != 0L && now - lastTapAt <= timeout

/**
 * One short tap handled by the reader, kept so the next gesture can recognize
 * a double tap before SelectionContainer sees its down.
 */
internal data class ReaderTap(
    val at: Long,
    val position: Offset,
    val isDouble: Boolean = false,
)

/**
 * True when the tap must toggle the reader menu. In two-tap mode only the
 * second tap of the pair toggles it, in one-tap mode only the first one, so a
 * double tap never toggles the menu twice.
 */
internal fun menuTapToggles(isDouble: Boolean, doubleTapMenu: Boolean): Boolean =
    if (doubleTapMenu) isDouble else !isDouble

/**
 * Awaits the up of a gesture whose down this handler already consumed.
 * [waitForUpOrCancellation] bails out as soon as any change is consumed, which
 * is exactly what a child does in reaction to our consumed down.
 */
private suspend fun AwaitPointerEventScope.awaitUpOfOwnedGesture(): PointerInputChange? {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Main)
        val change = event.changes.firstOrNull() ?: return null
        if (change.changedToUpIgnoreConsumed()) return change
        if (!change.pressed) return null
    }
}

/**
 * Waits for one reader tap and returns it when handled.
 *
 * The down is read at the Initial pass so a double tap is recognized before
 * SelectionContainer sees it: a tap that follows another handled tap within the
 * double-tap timeout and near the same spot consumes its down, because
 * SelectionContainer triggers word selection on the second down.
 *
 * The up is read at the Main pass, which runs bottom-up: every child — a button
 * or SelectionContainer — handles it before this ancestor. A consumed up means
 * a child took the gesture, so the reader returns null instead of toggling the
 * menu on top of that action.
 */
internal enum class PagedTapAction { Prev, Next, Menu }

internal fun resolvePagedTapAction(
    position: Offset,
    size: IntSize,
    layout: PagedTapLayout,
    rtl: Boolean = false,
): PagedTapAction {
    if (size.width <= 0 || size.height <= 0) return PagedTapAction.Menu
    return when (layout) {
        PagedTapLayout.Horizontal -> {
            val width = size.width.toFloat()
            val prevEdge = if (rtl) position.x > width * 0.75f else position.x < width * 0.25f
            val nextEdge = if (rtl) position.x < width * 0.25f else position.x > width * 0.75f
            when {
                prevEdge -> PagedTapAction.Prev
                nextEdge -> PagedTapAction.Next
                else -> PagedTapAction.Menu
            }
        }
        PagedTapLayout.Vertical -> {
            val height = size.height.toFloat()
            when {
                position.y < height * 0.25f -> PagedTapAction.Prev
                position.y > height * 0.75f -> PagedTapAction.Next
                else -> PagedTapAction.Menu
            }
        }
        PagedTapLayout.OneHanded -> {
            val width = size.width.toFloat()
            if (position.x < width * 0.25f || position.x > width * 0.75f) {
                PagedTapAction.Next
            } else {
                PagedTapAction.Menu
            }
        }
    }
}

internal suspend fun AwaitPointerEventScope.awaitReaderTap(
    previousTap: ReaderTap?,
    onHitTest: ((Offset) -> Boolean)? = null,
    onTap: (position: Offset, isDouble: Boolean) -> Unit,
): ReaderTap? {
    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    val secondTap = previousTap != null &&
        isMenuDoubleTap(
            now = down.uptimeMillis,
            lastTapAt = previousTap.at,
            timeout = viewConfiguration.doubleTapTimeoutMillis,
        ) &&
        (down.position - previousTap.position).getDistance() <= viewConfiguration.touchSlop * 4f
    if (secondTap) down.consume()
    // Main runs bottom-up: every child (a button, SelectionContainer) handles
    // the up before this ancestor does, so a consumed up means the tap belongs
    // to that child and the reader must not toggle the menu on top of it.
    // The second down of a recognized pair was consumed above, so a child that
    // also consumes this gesture's up (text selection) must not cancel the
    // pair: the consumed down already told it the reader owns the gesture.
    val up = if (secondTap) {
        awaitUpOfOwnedGesture() ?: return null
    } else {
        waitForUpOrCancellation(pass = PointerEventPass.Main) ?: return null
    }
    if (up.isConsumed && !secondTap) return null
    val moved = (up.position - down.position).getDistance()
    if (moved > viewConfiguration.touchSlop) return null
    // A long press belongs to text selection: it is never a menu tap, and the
    // pointer is left alone so SelectionContainer keeps the gesture.
    if (up.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) return null
    if (!secondTap && onHitTest?.invoke(up.position) == true) return null
    onTap(up.position, secondTap)
    return ReaderTap(up.uptimeMillis, up.position, secondTap)
}
