package dev.mirutime.feature.reader.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.app.features.reader.document.ReadingAnchor
import dev.mirutime.app.features.reader.document.pageIndexForAnchor
import dev.mirutime.feature.reader.Autoscroll
import dev.mirutime.feature.reader.MangaColorFilter
import dev.mirutime.feature.reader.MangaEndAction
import dev.mirutime.feature.reader.MangaFeedPage
import dev.mirutime.feature.reader.MangaFeedPlanner
import dev.mirutime.feature.reader.MangaPageTurn
import dev.mirutime.feature.reader.MangaPagedNavigation
import dev.mirutime.feature.reader.MangaReaderStyle
import dev.mirutime.feature.reader.MangaReadingDirection
import dev.mirutime.feature.reader.MangaReadingMode
import dev.mirutime.feature.reader.MangaTapSide
import dev.mirutime.feature.reader.MangaWebtoonPadding
import dev.mirutime.feature.reader.R
import dev.mirutime.feature.reader.mangaEndAction
import dev.mirutime.feature.reader.mangaTapSide
import dev.mirutime.feature.reader.tapTurn
import dev.mirutime.feature.reader.ui.manga.AnimatedImageProbe
import dev.mirutime.feature.reader.ui.manga.MangaTiledImage
import dev.mirutime.feature.reader.ui.manga.MangaZoomState
import dev.mirutime.feature.reader.ui.manga.mangaColorFilter
import dev.mirutime.feature.reader.ui.manga.mangaPagedGestures
import dev.mirutime.uikit.MiruRadius
import java.io.File
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A scroll must be quiet this long before its window is preloaded (a fling would fetch it all). */
private const val PRELOAD_SETTLE_MS = 120L

/**
 * Dedicated manga viewer. Paged mode is one image per screen with optional
 * RTL layout, double-tap zoom and tap zones; Webtoon mode is one continuous
 * vertical strip. Text chapters keep using [ReaderFeed]/[ReaderPaged].
 *
 * Webtoon deliberately has no pinch zoom: vertical scrolling already owns the
 * gesture, so a double tap there toggles chrome instead of zooming. The page
 * counter hides while chrome is open so the chapter dock never covers it.
 */
@Composable
internal fun ReaderMangaPager(
    document: ReaderDocument,
    pages: List<ReaderBlock>,
    chapterIndex: Int,
    anchor: ReadingAnchor?,
    offsetPx: Int = 0,
    scrollToken: Int,
    style: MangaReaderStyle,
    chromeVisible: Boolean,
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onAnchor: (ReadingAnchor, Int) -> Unit,
    onChapterFinished: (Int) -> Unit,
    onToggleChrome: () -> Unit,
    scrubber: MangaScrubberState,
    onVisiblePage: (Int) -> Unit = {},
    nextChapterFirstPage: String? = null,
    onNearEnd: () -> Unit = {},
    // Continuous webtoon strip: loaded chapters around the active one. Empty
    // falls back to the active chapter's pages only.
    feed: List<MangaFeedPage> = emptyList(),
    onVisibleChapter: (Int, ReadingAnchor?, Int) -> Unit = { _, _, _ -> },
    onNearStart: (Int) -> Unit = {},
    // Local file for one page (the tiled viewer decodes regions from a file).
    pageFile: suspend (String) -> File? = { null },
    // Drops a corrupt cached remote file before retrying.
    onInvalidatePageFile: suspend (String) -> Unit = {},
    // URL → page file already carries the translated lettering; flips trigger a reload.
    isTranslated: (String) -> Boolean = { false },
    // Bumped when the same page file is rewritten; forces a re-read and re-decode.
    pageRevision: (String) -> Int = { 0 },
    // "Translating 2 / 6" while a manga window is being lettered; null when idle.
    // Shown over the page itself so progress is never hidden behind a sheet.
    translationProgress: String? = null,
    // Stops the run that owns [translationProgress]; shown as a close button inside the badge.
    onCancelTranslation: (() -> Unit)? = null,
    // Pages to warm on both sides of the visible one; the same value drives translation.
    preloadAhead: Int = MangaPreloadAhead,
    // One chapter-pages refresh after a page exhausted its automatic retries.
    onRefreshPages: () -> Unit = {},
    onRefreshChapter: (Int) -> Unit = { onRefreshPages() },
    // Continuous-strip autoscroll; the caller owns the global pause conditions.
    autoScroll: Boolean = false,
    autoScrollSpeed: Int = Autoscroll.DefaultSpeed,
    onAutoScrollEnd: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val initialPage = remember(document.chapterUrl) {
        document.pageIndexForAnchor(anchor)
    }
    if (pages.isEmpty()) return
    // One policy per chapter: retry budgets are per image URL, but the
    // chapter-pages refresh happens at most once — a refresh re-creates the
    // pages list, so keying on the list would restart the cycle.
    val pageRetryPolicy = remember(document.chapterUrl) { MangaPageRetryPolicy() }
    var visiblePage by remember(document.chapterUrl) { mutableIntStateOf(initialPage) }
    val colorFilter = remember(style.colorFilter) { mangaColorFilter(style.colorFilter) }
    val endAction = mangaEndAction(visiblePage, pages.lastIndex, canNextChapter)
    val currentOnVisiblePage by rememberUpdatedState(onVisiblePage)
    val currentOnNearEnd by rememberUpdatedState(onNearEnd)
    var readerSize by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(visiblePage) {
        currentOnVisiblePage(visiblePage)
    }

    // Leaving the viewer mid-drag must not leave anchor writes suppressed.
    DisposableEffect(scrubber) {
        onDispose { scrubber.finish() }
    }

    // Warm the next chapter's first page before the reader reaches its end.
    val nearEnd by remember(pages) {
        derivedStateOf { pages.isNotEmpty() && visiblePage >= pages.lastIndex - 2 }
    }
    LaunchedEffect(nearEnd) {
        if (nearEnd) currentOnNearEnd()
    }
    LaunchedEffect(nearEnd, nextChapterFirstPage, pageFile) {
        val ref = nextChapterFirstPage?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        if (!nearEnd) return@LaunchedEffect
        pageFile(ref)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { readerSize = it }
            .background(Color.Black),
    ) {
        // The request size is chosen before the first decode; an unmeasured
        // viewport would decode unbounded and then again at the real size.
        if (readerSize != IntSize.Zero) {
            when (style.mode) {
                MangaReadingMode.Paged -> MangaPagedView(
                    document = document,
                    pages = pages,
                    chapterIndex = chapterIndex,
                    anchor = anchor,
                    scrollToken = scrollToken,
                    preloadAhead = preloadAhead,
                    style = style,
                    colorFilter = colorFilter,
                    chromeVisible = chromeVisible,
                    canPrevChapter = canPrevChapter,
                    canNextChapter = canNextChapter,
                    onPrevChapter = onPrevChapter,
                    onNextChapter = onNextChapter,
                    onAnchor = onAnchor,
                    onChapterFinished = onChapterFinished,
                    onToggleChrome = onToggleChrome,
                    onVisiblePage = { visiblePage = it },
                    scrubber = scrubber,
                    pageFile = pageFile,
                    onInvalidatePageFile = onInvalidatePageFile,
                    isTranslated = isTranslated,
                    pageRevision = pageRevision,
                    retryPolicy = pageRetryPolicy,
                    onRefreshChapter = onRefreshChapter,
                    viewportSize = readerSize,
                )
                MangaReadingMode.Webtoon -> MangaWebtoonView(
                    document = document,
                    pages = pages,
                    chapterIndex = chapterIndex,
                    anchor = anchor,
                    offsetPx = offsetPx,
                    scrollToken = scrollToken,
                    style = style,
                    colorFilter = colorFilter,
                    canPrevChapter = canPrevChapter,
                    canNextChapter = canNextChapter,
                    onPrevChapter = onPrevChapter,
                    onNextChapter = onNextChapter,
                    onAnchor = onAnchor,
                    onChapterFinished = onChapterFinished,
                    onToggleChrome = onToggleChrome,
                    onVisiblePage = { visiblePage = it },
                    scrubber = scrubber,
                    pageFile = pageFile,
                    onInvalidatePageFile = onInvalidatePageFile,
                    isTranslated = isTranslated,
                    pageRevision = pageRevision,
                    onRefreshChapter = onRefreshChapter,
                    viewportSize = readerSize,
                    preloadAhead = preloadAhead,
                    feed = feed,
                    onVisibleChapter = onVisibleChapter,
                    onNearStart = onNearStart,
                    onNearEnd = onNearEnd,
                    autoScroll = autoScroll,
                    autoScrollSpeed = autoScrollSpeed,
                    onAutoScrollEnd = onAutoScrollEnd,
                )
            }

            // App-level dimming only: system brightness is never touched.
            val dim = (1f - style.brightness).coerceIn(0f, 0.8f)
            if (dim > 0f) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = dim)),
                )
            }

            if (translationProgress != null) {
                MangaBadge(
                    text = translationProgress,
                    compact = true,
                    onCancel = onCancelTranslation,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(start = 12.dp, top = 8.dp),
                )
            }

            if (!chromeVisible &&
                ((style.showPageCounter && pages.size > 1) ||
                    endAction == MangaEndAction.EndOfBook)
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (endAction == MangaEndAction.EndOfBook) {
                        MangaBadge(stringResource(R.string.rd_manga_last_chapter))
                    }
                    if (style.showPageCounter && pages.size > 1) {
                        MangaBadge(
                            stringResource(
                                R.string.rd_manga_page_fmt,
                                visiblePage + 1,
                                pages.size,
                            ),
                        )
                    }
                }
            }
        }
    }
}

private const val MangaChapterTransitionMs = 200

/** Everything one chapter's pager needs; a new chapter is a new snapshot. */
private data class MangaChapterSnapshot(
    val chapterIndex: Int,
    val document: ReaderDocument,
    val pages: List<ReaderBlock>,
    val anchor: ReadingAnchor?,
    val scrollToken: Int,
)

/**
 * Chapter handoff for paged manga: the outgoing chapter stays composed while
 * the incoming one slides in, instead of a hard cut. Page indices are never
 * shared between chapters, and only the newest chapter may write anchors.
 */
@Composable
private fun MangaPagedView(
    document: ReaderDocument,
    pages: List<ReaderBlock>,
    chapterIndex: Int,
    anchor: ReadingAnchor?,
    scrollToken: Int,
    preloadAhead: Int = MangaPreloadAhead,
    style: MangaReaderStyle,
    colorFilter: ColorFilter?,
    chromeVisible: Boolean,
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onAnchor: (ReadingAnchor, Int) -> Unit,
    onChapterFinished: (Int) -> Unit,
    onToggleChrome: () -> Unit,
    onVisiblePage: (Int) -> Unit,
    scrubber: MangaScrubberState,
    pageFile: suspend (String) -> File?,
    onInvalidatePageFile: suspend (String) -> Unit,
    isTranslated: (String) -> Boolean,
    pageRevision: (String) -> Int,
    retryPolicy: MangaPageRetryPolicy,
    onRefreshChapter: (Int) -> Unit,
    viewportSize: IntSize,
) {
    // The newest chapter owns the session; the outgoing one keeps rendering
    // for the transition but is not allowed to report or persist anything.
    val latestChapterUrl by rememberUpdatedState(document.chapterUrl)
    val rtl = style.direction == MangaReadingDirection.Rtl
    AnimatedContent(
        targetState = MangaChapterSnapshot(chapterIndex, document, pages, anchor, scrollToken),
        contentKey = { it.document.chapterUrl },
        transitionSpec = {
            if (!style.pageTransition) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                // Chapter order, not page order: a later chapter arrives from the
                // far edge, an earlier one from the near edge (mirrored for RTL).
                val forward = targetState.chapterIndex >= initialState.chapterIndex
                val sign = if (forward) 1 else -1
                val edge = if (rtl) -sign else sign
                (
                    slideInHorizontally(tween(MangaChapterTransitionMs)) { edge * it / 5 } +
                        fadeIn(tween(MangaChapterTransitionMs))
                    ) togetherWith (
                    slideOutHorizontally(tween(MangaChapterTransitionMs)) { -edge * it / 5 } +
                        fadeOut(tween(MangaChapterTransitionMs))
                    )
            }
        },
        modifier = Modifier.fillMaxSize(),
        label = "mangaChapter",
    ) { chapter ->
        val chapterRetryPolicy = remember(chapter.document.chapterUrl) {
            if (chapter.document.chapterUrl == document.chapterUrl) {
                retryPolicy
            } else {
                MangaPageRetryPolicy()
            }
        }
        MangaChapterPager(
            document = chapter.document,
            pages = chapter.pages,
            chapterIndex = chapter.chapterIndex,
            anchor = chapter.anchor,
            scrollToken = chapter.scrollToken,
            preloadAhead = preloadAhead,
            style = style,
            colorFilter = colorFilter,
            chromeVisible = chromeVisible,
            canPrevChapter = canPrevChapter,
            canNextChapter = canNextChapter,
            onPrevChapter = onPrevChapter,
            onNextChapter = onNextChapter,
            onAnchor = onAnchor,
            onChapterFinished = onChapterFinished,
            onToggleChrome = onToggleChrome,
            onVisiblePage = onVisiblePage,
            scrubber = scrubber,
            pageFile = pageFile,
            onInvalidatePageFile = onInvalidatePageFile,
            isTranslated = isTranslated,
            pageRevision = pageRevision,
            retryPolicy = chapterRetryPolicy,
            onRefreshPages = { onRefreshChapter(chapter.chapterIndex) },
            viewportSize = viewportSize,
            isActiveChapter = { latestChapterUrl == chapter.document.chapterUrl },
        )
    }
}

/** True when the device is genuinely short of memory; a 4 GB phone must keep full tiles. */
@Composable
private fun MangaChapterPager(
    document: ReaderDocument,
    pages: List<ReaderBlock>,
    chapterIndex: Int,
    anchor: ReadingAnchor?,
    scrollToken: Int,
    preloadAhead: Int = MangaPreloadAhead,
    style: MangaReaderStyle,
    colorFilter: ColorFilter?,
    chromeVisible: Boolean,
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onAnchor: (ReadingAnchor, Int) -> Unit,
    onChapterFinished: (Int) -> Unit,
    onToggleChrome: () -> Unit,
    onVisiblePage: (Int) -> Unit,
    scrubber: MangaScrubberState,
    pageFile: suspend (String) -> File?,
    onInvalidatePageFile: suspend (String) -> Unit,
    isTranslated: (String) -> Boolean,
    pageRevision: (String) -> Int,
    retryPolicy: MangaPageRetryPolicy,
    onRefreshPages: () -> Unit,
    viewportSize: IntSize,
    // False while this chapter is the outgoing one of a transition: it must
    // not write an anchor, which would switch the session back (applyAnchor
    // sets activeChapterIndex from the anchor's chapter).
    isActiveChapter: () -> Boolean = { true },
) {
    val initialPage = remember(document.chapterUrl) {
        document.pageIndexForAnchor(anchor)
    }
    // Keyed by chapter: a new chapter gets a pager created at the correct page
    // (first page going forward, last page going back) instead of keeping the
    // previous chapter's index (out of range) and jumping with scrollToPage(0).
    val pagerState = key(document.chapterUrl) {
        rememberPagerState(initialPage = initialPage, pageCount = { pages.size })
    }
    val scope = rememberCoroutineScope()
    // One zoom handle per page: the tiled view owns pan/pinch, Compose owns
    // taps and decides whether a horizontal drag pages or pans.
    val zoomStates = remember(pages) { List(pages.size) { MangaZoomState() } }
    val currentOnVisiblePage by rememberUpdatedState(onVisiblePage)
    val currentChromeVisible by rememberUpdatedState(chromeVisible)
    val currentAnchor by rememberUpdatedState(anchor)
    var appliedScrollToken by remember(document.chapterUrl) { mutableIntStateOf(-1) }

    // Restore on chapter change or a re-entered session. state.anchor is not a
    // key: settling updates it and would fight the pager.
    LaunchedEffect(document.chapterUrl, scrollToken) {
        val target = document.pageIndexForAnchor(currentAnchor)
        if (target in pages.indices && pagerState.currentPage != target) {
            pagerState.scrollToPage(target)
        }
        appliedScrollToken = scrollToken
    }

    LaunchedEffect(pagerState.settledPage) {
        zoomStates.forEach(MangaZoomState::reset)
    }

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage to scrubber.dragging }
            .distinctUntilChanged()
            .collect { (pageIndex, dragging) ->
                if (isActiveChapter()) {
                    currentOnVisiblePage(pageIndex)
                    if (!dragging) scrubber.onPageSettled(pageIndex)
                }
            }
    }

    LaunchedEffect(pagerState, pages, chapterIndex, document.chapterUrl, scrubber, scrollToken) {
        snapshotFlow {
            Triple(
                pagerState.settledPage,
                scrubber.dragging,
                appliedScrollToken == scrollToken,
            )
        }
            .distinctUntilChanged()
            .collect { (pageIndex, dragging, ready) ->
                if (!ready || dragging) return@collect
                if (!isActiveChapter()) return@collect
                val page = pages.getOrNull(pageIndex) ?: return@collect
                onAnchor(ReadingAnchor(document.chapterUrl, page.id, 0), 0)
                if (pageIndex == pages.lastIndex) onChapterFinished(chapterIndex)
            }
    }

    // The scrubber drives the pager directly; the anchor collector above stays
    // silent until the drag ends. Only the active chapter may bind.
    SideEffect {
        if (isActiveChapter()) {
            scrubber.bind { target ->
                pagerState.requestScrollToPage(target.coerceIn(0, pages.lastIndex))
            }
        }
    }

    // Warm the surrounding page files; the tiled viewer then decodes only the
    // region it needs instead of a whole downscaled bitmap. Pauses while scrubbing
    // and cancels stale downloads on jump.
    val preloadScheduler = remember(scope) { MangaPreloadScheduler(scope) }
    DisposableEffect(preloadScheduler) {
        onDispose { preloadScheduler.cancelAll() }
    }
    LaunchedEffect(pagerState, pages, pageFile, preloadAhead, scrubber) {
        snapshotFlow { pagerState.currentPage to scrubber.dragging }
            .distinctUntilChanged()
            .collectLatest { (currentPage, dragging) ->
                if (dragging) return@collectLatest
                delay(PRELOAD_SETTLE_MS)
                val urls = mangaPreloadIndices(currentPage, pages.size, preloadAhead)
                    .mapNotNull { index -> pages[index].imageRef?.takeIf { it.isNotBlank() } }
                preloadScheduler.update(urls) { ref -> preloadPage(pageFile, ref) }
            }
    }

    fun turnTo(pageTurn: MangaPageTurn) {
        // Transitions off means an instant page swap, not a shorter animation.
        fun goTo(target: Int) = scope.launch {
            if (style.pageTransition) pagerState.animateScrollToPage(target)
            else pagerState.scrollToPage(target)
        }
        when (pageTurn) {
            MangaPageTurn.Next -> if (pagerState.currentPage < pages.lastIndex) {
                goTo(pagerState.currentPage + 1)
            } else if (canNextChapter) {
                onNextChapter()
            }
            MangaPageTurn.Previous -> if (pagerState.currentPage > 0) {
                goTo(pagerState.currentPage - 1)
            } else if (canPrevChapter) {
                onPrevChapter()
            }
        }
    }

    // Taps are decoded inside the tiled page (it owns pointer interop), so the
    // pager itself keeps no tap handler: a full-screen detector here would be
    // swallowed by the AndroidView and the menu would never open.
    fun handleTap(xFraction: Float) {
        if (viewportSize.width <= 0) return
        if (currentChromeVisible) {
            onToggleChrome()
            return
        }
        val side = mangaTapSide(xFraction * viewportSize.width, viewportSize.width.toFloat())
        if (side == MangaTapSide.Center) {
            onToggleChrome()
        } else if (style.pagedNavigation != MangaPagedNavigation.Swipe) {
            style.tapTurn(side)?.let { pageTurn -> turnTo(pageTurn) }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        HorizontalPager(
            state = pagerState,
            key = { pages.getOrNull(it)?.id?.let { id -> "${id.chapterUrl}#${id.index}" } ?: it },
            modifier = Modifier.fillMaxSize(),
            reverseLayout = mangaReverseLayout(
                mangaRtl = style.direction == MangaReadingDirection.Rtl,
                uiRtl = LocalLayoutDirection.current == LayoutDirection.Rtl,
            ),
            // Each off-screen page keeps a tiled decoder alive; the app no longer holds a second
            // 250 MB engine, so one neighbour on each side is affordable again.
            beyondViewportPageCount = 2,
            // Single-finger swipes are handled by the tiled page so pinch zoom
            // and paging never fight over the same pointer stream.
            userScrollEnabled = false,
        ) { pageIndex ->
            val page = pages.getOrNull(pageIndex) ?: return@HorizontalPager
            MangaPageFileImage(
                url = page.imageRef.orEmpty(),
                contentDescription = page.original.ifBlank {
                    stringResource(
                        R.string.rd_manga_page_fmt,
                        pageIndex + 1,
                        pages.size,
                    )
                },
                paged = true,
                colorFilter = colorFilter,
                pageFile = pageFile,
                onInvalidatePageFile = onInvalidatePageFile,
                translated = isTranslated(page.imageRef.orEmpty()),
                revision = pageRevision(page.imageRef.orEmpty()),
                documentRevision = document.revision,
                retryPolicy = retryPolicy,
                onRefreshPages = onRefreshPages,
                zoomState = zoomStates.getOrNull(pageIndex),
                onTap = { xFraction -> handleTap(xFraction) },
                onDoubleTap = if (style.doubleTapMenu) onToggleChrome else null,
                onSwipe = if (style.pagedNavigation != MangaPagedNavigation.TapEdges) {
                    { direction ->
                        val forward = if (style.direction == MangaReadingDirection.Rtl) {
                            -direction
                        } else {
                            direction
                        }
                        if (forward > 0) {
                            turnTo(MangaPageTurn.Next)
                        } else {
                            turnTo(MangaPageTurn.Previous)
                        }
                    }
                } else {
                    null
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private data class WebtoonScrollSnapshot(
    val visibleKey: Any?,
    val offsetPx: Int,
    val scrolling: Boolean,
    val dragging: Boolean,
    val ready: Boolean,
)

@Composable
private fun MangaWebtoonView(
    document: ReaderDocument,
    pages: List<ReaderBlock>,
    chapterIndex: Int,
    anchor: ReadingAnchor?,
    offsetPx: Int,
    scrollToken: Int,
    style: MangaReaderStyle,
    colorFilter: ColorFilter?,
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onAnchor: (ReadingAnchor, Int) -> Unit,
    onChapterFinished: (Int) -> Unit,
    onToggleChrome: () -> Unit,
    onVisiblePage: (Int) -> Unit,
    scrubber: MangaScrubberState,
    pageFile: suspend (String) -> File?,
    onInvalidatePageFile: suspend (String) -> Unit,
    isTranslated: (String) -> Boolean,
    pageRevision: (String) -> Int,
    onRefreshChapter: (Int) -> Unit,
    viewportSize: IntSize,
    preloadAhead: Int = MangaPreloadAhead,
    feed: List<MangaFeedPage>,
    onVisibleChapter: (Int, ReadingAnchor?, Int) -> Unit,
    onNearStart: (Int) -> Unit,
    onNearEnd: () -> Unit,
    autoScroll: Boolean = false,
    autoScrollSpeed: Int = Autoscroll.DefaultSpeed,
    onAutoScrollEnd: () -> Unit = {},
) {
    // One endless strip: the active chapter plus any neighbour already loaded.
    val strip = remember(feed, document, pages) {
        feed.ifEmpty { MangaFeedPlanner.single(document) }
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = remember {
            webtoonFallbackIndex(strip, chapterIndex, anchor)
        },
    )
    val aheadWindow = preloadAhead.coerceIn(MangaPreloadAheadMin, MangaPreloadAheadMax)
    // The strip pauses from touch-down until the gesture ends or the first
    // movement cancels it (same reading as ReaderFeed): a tap or a long press
    // must never fight a moving page.
    var touching by remember { mutableStateOf(false) }
    ReaderAutoscrollEffect(
        enabled = autoScroll && !touching,
        listState = listState,
        speed = autoScrollSpeed,
        onReachedEnd = onAutoScrollEnd,
    )
    val activeChapter by rememberUpdatedState(chapterIndex)
    val currentAnchor by rememberUpdatedState(anchor)
    val currentOffsetPx by rememberUpdatedState(offsetPx)
    val currentStrip by rememberUpdatedState(strip)
    val currentOnVisiblePage by rememberUpdatedState(onVisiblePage)
    val currentOnVisibleChapter by rememberUpdatedState(onVisibleChapter)
    val currentOnAnchor by rememberUpdatedState(onAnchor)
    val currentOnFinished by rememberUpdatedState(onChapterFinished)
    val currentOnNearStart by rememberUpdatedState(onNearStart)
    val currentOnNearEnd by rememberUpdatedState(onNearEnd)
    val currentOnRefreshChapter by rememberUpdatedState(onRefreshChapter)
    // Measured page heights are cached by URL, so a page keeps its height across
    // chapter stitches and scroll-backs.
    val pageRatios = remember { mutableStateMapOf<String, Float>() }
    val pageRetryPolicies = remember { mutableMapOf<Int, MangaPageRetryPolicy>() }
    val finishedChapters = remember { mutableSetOf<Int>() }
    val scope = rememberCoroutineScope()

    val horizontalPadding = style.webtoonPadding.toDp()
    val horizontalPaddingPx = with(LocalDensity.current) { horizontalPadding.roundToPx() }
    val pageWidth = (viewportSize.width - horizontalPaddingPx * 2).coerceAtLeast(1)

    // Restores only on explicit open / chapter jump / mode switch (scrollToken).
    // Collectors stay silent until appliedScrollToken == scrollToken so the
    // initial frame never writes page 0 over a saved anchor.
    var appliedScrollToken by remember { mutableIntStateOf(-1) }
    var pendingOffsetTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var userInteracted by remember { mutableStateOf(false) }
    var lastLaidOutKey by remember { mutableStateOf<String?>(null) }
    var lastLaidOutOffset by remember { mutableIntStateOf(0) }
    var prevFirstStripId by remember { mutableStateOf(strip.firstOrNull()?.id) }
    var prevStripIds by remember { mutableStateOf(strip.map { it.id }.toSet()) }

    LaunchedEffect(scrollToken) {
        userInteracted = false
        pendingOffsetTarget = null
        val targetStrip = currentStrip
        val target = webtoonFallbackIndex(targetStrip, activeChapter, currentAnchor)
        val targetItem = targetStrip.getOrNull(target)
        val savedOffset = currentOffsetPx.coerceAtLeast(0)
        val targetRef = targetItem?.page?.imageRef
        val knownRatio = targetRef?.let { pageRatios[it] }
        val initialOffset = if (targetItem != null && savedOffset > 0 && knownRatio != null) {
            clampWebtoonOffsetPx(savedOffset, pageWidth, knownRatio)
        } else {
            0
        }
        if (targetItem != null && savedOffset > 0 && knownRatio == null) {
            pendingOffsetTarget = targetItem.id to savedOffset
        }
        if (target in targetStrip.indices) {
            listState.scrollToItem(target, initialOffset)
        }
        if (targetItem != null) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.isNotEmpty() }
                .first { it }
            lastLaidOutKey = targetItem.id
            lastLaidOutOffset = initialOffset
        }
        dev.mirutime.core.log.MiruLog.event(
            "MangaFeed",
            "restore",
            "chapter" to activeChapter,
            "page" to (targetItem?.pageIndex ?: 0),
            "offset" to savedOffset,
            "appliedOffset" to initialOffset,
            "pending" to (pendingOffsetTarget != null),
            "token" to scrollToken,
        )
        appliedScrollToken = scrollToken
    }

    // Prepend guard: only when a previous chapter is actually inserted at the
    // front (newFirstId !in prevStripIds, never on prune), verify LazyColumn
    // kept the reader's current page without cancelling an active fling.
    LaunchedEffect(strip) {
        val newFirstId = strip.firstOrNull()?.id
        val wasPrepended = prevFirstStripId != null &&
            newFirstId != null &&
            newFirstId != prevFirstStripId &&
            newFirstId !in prevStripIds
        prevFirstStripId = newFirstId
        prevStripIds = strip.map { it.id }.toSet()
        if (!wasPrepended || appliedScrollToken != scrollToken) return@LaunchedEffect
        val anchorKey = lastLaidOutKey ?: return@LaunchedEffect
        val expectedIndex = strip.indexOfFirst { it.id == anchorKey }
        if (expectedIndex <= 0) return@LaunchedEffect
        val expectedChapter = strip[expectedIndex].chapterIndex
        withFrameNanos { }
        val actualKey = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key
        if (actualKey != anchorKey) {
            val actualChapter = resolveVisibleMangaPage(strip, actualKey)?.chapterIndex
            if (!listState.isScrollInProgress || actualChapter != expectedChapter) {
                dev.mirutime.core.log.MiruLog.event(
                    "MangaFeed",
                    "prepend-anchor-keep",
                    "expectedIndex" to expectedIndex,
                    "offset" to lastLaidOutOffset,
                )
                listState.scrollToItem(expectedIndex, lastLaidOutOffset)
            }
        }
    }

    // One collector drives the counter, the anchor and the active chapter.
    // Keyed by item.id (not positional index) so prepends/prunes cannot shift pages.
    LaunchedEffect(listState, strip, scrubber, scrollToken) {
        var lastReportedKey: String? = null
        var lastReportedOffset = -1
        var lastReportedDragging = false
        snapshotFlow {
            val firstVisible = listState.layoutInfo.visibleItemsInfo.firstOrNull()
            WebtoonScrollSnapshot(
                visibleKey = firstVisible?.key,
                offsetPx = listState.firstVisibleItemScrollOffset,
                scrolling = listState.isScrollInProgress,
                dragging = scrubber.dragging,
                ready = appliedScrollToken == scrollToken,
            )
        }
            .distinctUntilChanged()
            .collect { snap ->
                if (!snap.ready) return@collect
                val item = resolveVisibleMangaPage(strip, snap.visibleKey) ?: return@collect
                lastLaidOutKey = item.id
                lastLaidOutOffset = snap.offsetPx
                currentOnVisiblePage(item.pageIndex)
                if (!snap.dragging) {
                    scrubber.onPageSettled(item.pageIndex, force = snap.scrolling)
                }
                if (snap.dragging) {
                    lastReportedDragging = true
                    return@collect
                }
                val dragJustFinished = lastReportedDragging
                lastReportedDragging = false
                val keyChanged = item.id != lastReportedKey
                val settledOffsetChanged = !snap.scrolling && snap.offsetPx != lastReportedOffset
                if (!keyChanged && !dragJustFinished && !settledOffsetChanged) return@collect
                // Do not overwrite a pending intra-page offsetPx with 0 while the target page
                // is still waiting for its aspect ratio to settle.
                if (pendingOffsetTarget?.first == item.id && !userInteracted) return@collect
                lastReportedKey = item.id
                lastReportedOffset = snap.offsetPx
                val pageAnchor = ReadingAnchor(item.chapterUrl, item.page.id, 0)
                if (item.chapterIndex != activeChapter) {
                    currentOnVisibleChapter(item.chapterIndex, pageAnchor, snap.offsetPx)
                } else {
                    currentOnAnchor(pageAnchor, snap.offsetPx)
                }
            }
    }

    SideEffect {
        scrubber.bind { target ->
            userInteracted = true
            pendingOffsetTarget = null
            val index = strip.indexOfFirst {
                it.chapterIndex == activeChapter && it.pageIndex == target
            }
            if (index >= 0) listState.requestScrollToItem(index, 0)
        }
    }

    // A chapter counts as read once its last page is on screen.
    LaunchedEffect(listState, strip, appliedScrollToken, scrollToken) {
        if (appliedScrollToken != scrollToken) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.key }
            .distinctUntilChanged()
            .collect { lastKey ->
                val item = resolveVisibleMangaPage(strip, lastKey) ?: return@collect
                if (item.pageIndex == item.chapterPageCount - 1 &&
                    finishedChapters.add(item.chapterIndex)
                ) {
                    currentOnFinished(item.chapterIndex)
                }
            }
    }

    // Keep the strip fed without moving it: load the chapter before the strip's
    // first one, and warm the next one before the active chapter runs out.
    LaunchedEffect(listState, strip, appliedScrollToken, scrollToken) {
        if (appliedScrollToken != scrollToken) return@LaunchedEffect
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            visible.firstOrNull()?.key to visible.lastOrNull()?.key
        }
            .distinctUntilChanged()
            .collect { (firstKey, lastKey) ->
                val firstIndex = strip.indexOfFirst { it.id == firstKey }
                val first = if (firstIndex >= 0) strip[firstIndex] else null
                val last = resolveVisibleMangaPage(strip, lastKey)
                val needPrev = first != null &&
                    firstIndex <= MangaPreloadBehind &&
                    first.chapterIndex == activeChapter
                val needNext = last != null &&
                    last.chapterIndex == activeChapter &&
                    last.pageIndex >= last.chapterPageCount - aheadWindow
                if (needPrev) currentOnNearStart(first.chapterIndex)
                if (needNext) currentOnNearEnd()
            }
    }

    /**
     * Records a measured aspect ratio and completes any deferred intra-page offset restore
     * (without touching scrollBy, since LazyColumn keeps item positions across height updates).
     */
    fun applyRatio(ref: String, ratio: Float) {
        if (ratio <= 0f) return
        val previous = pageRatios[ref]
        if (previous != null) {
            // A translated page must have the same ratio as the original. If it does not, keep
            // the measured height: swapping it would shift every item below the viewport.
            if (previous != ratio) {
                dev.mirutime.core.log.MiruLog.event(
                    "MangaFeed", "ratio-mismatch",
                    "ref" to dev.mirutime.core.log.MiruLog.idHash(ref),
                    "old" to previous, "new" to ratio,
                )
            }
            return
        }
        pageRatios[ref] = ratio
        val pending = pendingOffsetTarget
        if (pending != null && !userInteracted && !listState.isScrollInProgress) {
            val (targetId, savedOffset) = pending
            val visibleKey = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key
            if (visibleKey == targetId) {
                val targetIndex = currentStrip.indexOfFirst { it.id == targetId }
                val targetRef = currentStrip.getOrNull(targetIndex)?.page?.imageRef
                if (targetIndex >= 0 && targetRef == ref) {
                    val clamped = clampWebtoonOffsetPx(savedOffset, pageWidth, ratio)
                    pendingOffsetTarget = null
                    if (clamped > 0) {
                        scope.launch {
                            // Wait one frame so aspectRatio(1f / ratio) is re-measured before scrolling.
                            withFrameNanos { }
                            if (!userInteracted && !listState.isScrollInProgress) {
                                val freshIndex = currentStrip.indexOfFirst { it.id == targetId }
                                if (freshIndex >= 0) {
                                    listState.scrollToItem(freshIndex, clamped)
                                    lastLaidOutKey = targetId
                                    lastLaidOutOffset = clamped
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // One window for the whole strip, the same one the translator uses: five pages forward,
    // two back, all fetched in parallel so the page is on disk before it composes.
    // Pauses during scrubber drags and cancels stale out-of-window downloads on jump.
    val preloadScheduler = remember(scope) { MangaPreloadScheduler(scope) }
    DisposableEffect(preloadScheduler) {
        onDispose { preloadScheduler.cancelAll() }
    }
    LaunchedEffect(listState, strip, preloadAhead, scrubber) {
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key to scrubber.dragging
        }
            .distinctUntilChanged()
            .collectLatest { (visibleKey, dragging) ->
                if (dragging) return@collectLatest
                delay(PRELOAD_SETTLE_MS)
                val currentIdx = strip.indexOfFirst { it.id == visibleKey }
                    .let { if (it >= 0) it else listState.firstVisibleItemIndex }
                val urls = mangaPreloadIndices(currentIdx, strip.size, aheadWindow)
                    .mapNotNull { index ->
                        strip.getOrNull(index)?.page?.imageRef?.takeIf { it.isNotBlank() }
                    }
                preloadScheduler.update(urls) { ref ->
                    val file = preloadPage(pageFile, ref)
                    // The height must be known before the item composes: a page laid out at
                    // the 3:1 fallback then shrinks to its real 1.4:1 when the image reports
                    // its size, which read as "the page only draws when I reach it".
                    if (file != null && pageRatios[ref] == null) {
                        preloadRatio(file)?.let { ratio -> applyRatio(ref, ratio) }
                    }
                }
            }
    }

    LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                // The page view returns false from onTouchEvent, so the list
                // receives the gesture; this tap never competes with scrolling.
                .pointerInput(style.doubleTapMenu) {
                    detectTapGestures(
                        onTap = { onToggleChrome() },
                        onDoubleTap = if (style.doubleTapMenu) {
                            { onToggleChrome() }
                        } else {
                            null
                        },
                    )
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(
                            requireUnconsumed = false,
                            pass = PointerEventPass.Initial,
                        )
                        touching = true
                        userInteracted = true
                        pendingOffsetTarget = null
                        scrubber.clearPreview()
                        waitForUpOrCancellation(pass = PointerEventPass.Initial)
                        touching = false
                    }
                },
            contentPadding = PaddingValues(
                start = horizontalPadding,
                end = horizontalPadding,
                bottom = 24.dp,
            ),
        ) {
            itemsIndexed(
                items = strip,
                key = { _, item -> item.id },
                contentType = { _, item -> if (item.chapterStart) "chapter_start_page" else "page" },
            ) { index, item ->
                // Every page of every stitched chapter is one continuous list;
                // a divider marks the seam instead of a chapter boundary card.
                if (item.chapterStart && index > 0) {
                    MangaChapterDivider(item.chapterTitle)
                }
                val ratio = item.page.imageRef?.let { pageRatios[it] }
                // The measured ratio only reserves layout height. The decode
                // size stays the pre-decode fallback so onSuccess cannot
                // recreate the request and flash a second decode.
                val effectiveRatio = ratio ?: MangaWebtoonFallbackRatio
                MangaPageFileImage(
                    url = item.page.imageRef.orEmpty(),
                    contentDescription = item.page.original.ifBlank {
                        stringResource(
                            R.string.rd_manga_page_fmt,
                            item.pageIndex + 1,
                            item.chapterPageCount,
                        )
                    },
                    paged = false,
                    colorFilter = colorFilter,
                    pageFile = pageFile,
                    onInvalidatePageFile = onInvalidatePageFile,
                    translated = isTranslated(item.page.imageRef.orEmpty()),
                    revision = pageRevision(item.page.imageRef.orEmpty()),
                    documentRevision = item.documentRevision,
                    retryPolicy = pageRetryPolicies.getOrPut(item.chapterIndex) {
                        MangaPageRetryPolicy()
                    },
                    onRefreshPages = { currentOnRefreshChapter(item.chapterIndex) },
                    onImageRatio = { loaded ->
                        item.page.imageRef?.let { ref -> applyRatio(ref, loaded) }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f / effectiveRatio)
                        .clipToBounds(),
                )
            }
            // The seamless strip only continues when the next chapter is
            // actually stitched. If its load failed (or was never started) the
            // end card stays the explicit way forward instead of a dead strip.
            val nextChapterStitched =
                strip.lastOrNull()?.chapterIndex?.let { it > chapterIndex } == true
            if (mangaStripNeedsEndCard(nextChapterStitched, canNextChapter)) {
                item(key = "manga-strip-end") {
                    MangaChapterEnd(
                        canPrevChapter = canPrevChapter,
                        canNextChapter = canNextChapter,
                        onPrevChapter = onPrevChapter,
                        onNextChapter = onNextChapter,
                    )
                }
            }
    }
}

@Composable
private fun MangaChapterDivider(title: String) {
    val tint = Color.White
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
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
            Text(
                text = title,
                color = tint.copy(alpha = 0.9f),
                fontSize = ChapterHeaderMetrics.titleFontSizeSp.sp,
                lineHeight = ChapterHeaderMetrics.titleLineHeightSp.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * The webtoon strip ends with an explicit card unless the next chapter is
 * actually stitched into it: a next chapter that exists but whose load failed
 * must still offer "Next chapter" instead of a dead strip (regression guard).
 */
internal fun mangaStripNeedsEndCard(
    nextChapterStitched: Boolean,
    canNextChapter: Boolean,
): Boolean = !(canNextChapter && nextChapterStitched)

/**
 * The end card is the webtoon's explicit chapter boundary: next/previous
 * chapter actions and a last-chapter label instead of a dead strip.
 */
@Composable
private fun MangaChapterEnd(
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.rd_manga_end_of_chapter),
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
        )
        if (!canNextChapter) {
            Text(
                text = stringResource(R.string.rd_manga_last_chapter),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.7f),
            )
        }
        if (canNextChapter) {
            Button(
                onClick = onNextChapter,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.rd_manga_next_chapter))
            }
        }
        if (canPrevChapter) {
            OutlinedButton(
                onClick = onPrevChapter,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.rd_manga_prev_chapter))
            }
        }
    }
}

/** One resolved page file plus its probed animation flag and height/width ratio. */
private data class LoadedMangaPage(
    val file: File,
    val animated: Boolean,
    val ratio: Float,
)

@Composable
private fun MangaPageFileImage(
    url: String,
    contentDescription: String,
    paged: Boolean,
    colorFilter: ColorFilter?,
    pageFile: suspend (String) -> File?,
    onInvalidatePageFile: suspend (String) -> Unit,
    retryPolicy: MangaPageRetryPolicy,
    onRefreshPages: () -> Unit,
    translated: Boolean = false,
    revision: Int = 0,
    documentRevision: Long = 0L,
    zoomState: MangaZoomState? = null,
    onTap: ((Float) -> Unit)? = null,
    onDoubleTap: (() -> Unit)? = null,
    onSwipe: ((Int) -> Unit)? = null,
    onImageRatio: ((Float) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attempt by remember(url, translated, revision) { mutableIntStateOf(0) }
    // Bumped only after pageFile(url) returns a File so MangaTiledImage never
    // attempts to decode an invalidated/deleted path while a refetch runs.
    var fileVersion by remember(url) { mutableIntStateOf(0) }
    // Keyed on url only: a translate/revision flip re-reads the file, but emptying it here
    // would drop the page and re-decode from scratch, which blanks a visible page.
    var page by remember(url) { mutableStateOf<LoadedMangaPage?>(null) }
    // The fileVersion whose animated decode failed; that version falls back to tiles.
    var animatedFailedVersion by remember(url) { mutableIntStateOf(-1) }
    val currentOnImageRatio by rememberUpdatedState(onImageRatio)
    var failed by remember(url, translated, revision) { mutableStateOf(false) }
    var manualRetried by remember(url, translated, revision) { mutableStateOf(false) }
    var awaitingRefresh by remember(url, translated, revision) { mutableStateOf(false) }
    var lastDocumentRevision by remember(url) { mutableLongStateOf(documentRevision) }
    var retryJob by remember(url, translated, revision) { mutableStateOf<Job?>(null) }

    LaunchedEffect(url, documentRevision) {
        if (documentRevision != lastDocumentRevision) {
            lastDocumentRevision = documentRevision
            if (awaitingRefresh || failed) {
                awaitingRefresh = false
                manualRetried = false
                failed = false
                attempt++
            }
        }
    }
    LaunchedEffect(url, awaitingRefresh) {
        if (!awaitingRefresh) return@LaunchedEffect
        delay(10_000L)
        awaitingRefresh = false
        failed = true
    }

    DisposableEffect(url, translated, revision) {
        onDispose {
            retryJob?.cancel()
            retryJob = null
        }
    }

    fun retryNow(invalidateBrokenFile: Boolean = false) {
        if (retryJob?.isActive == true) return
        retryJob = scope.launch {
            if (invalidateBrokenFile && url.isNotBlank()) {
                try {
                    onInvalidatePageFile(url)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Best-effort invalidation before refetch.
                }
            }
            when (val decision = retryPolicy.onError(url)) {
                is MangaPageRetry.Retry -> {
                    delay(decision.delayMs)
                    attempt++
                }
                // The page list is stale (rotated CDN tokens): ask for one
                // refresh, the tile stays until it lands.
                MangaPageRetry.RefreshPages -> onRefreshPages()
                MangaPageRetry.Stop -> Unit
            }
        }
    }

    LaunchedEffect(url, attempt, translated, revision) {
        retryJob?.cancel()
        retryJob = null
        failed = false
        // The previous file stays on screen until the new one resolves: clearing it here
        // disposes the tiled view and flashes black on every translate/revision flip.
        val loaded = if (url.isBlank()) {
            null
        } else {
            try {
                pageFile(url)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        dev.mirutime.core.log.MiruLog.event(
            "MangaPage", "page-file",
            "url" to dev.mirutime.core.log.MiruLog.idHash(url),
            "got" to (loaded != null),
            "rev" to revision,
            "tr" to translated,
        )
        if (loaded != null) {
            val needsRatio = !paged && currentOnImageRatio != null
            val resolved = withContext(Dispatchers.IO) {
                val animated = AnimatedImageProbe.isAnimated(loaded)
                LoadedMangaPage(
                    file = loaded,
                    animated = animated,
                    ratio = if (animated && needsRatio) preloadRatio(loaded) ?: 0f else 0f,
                )
            }
            page = resolved
            fileVersion++
            animatedFailedVersion = -1
            if (resolved.animated) {
                dev.mirutime.core.log.MiruLog.event(
                    "MangaPage", "animated",
                    "url" to dev.mirutime.core.log.MiruLog.idHash(url),
                    "ratio" to resolved.ratio,
                    "paged" to paged,
                    "rev" to revision,
                    "tr" to translated,
                )
                if (resolved.ratio > 0f) currentOnImageRatio?.invoke(resolved.ratio)
            }
        } else {
            failed = true
            retryNow()
        }
    }

    Box(
        modifier.mangaColorFilter(colorFilter),
        contentAlignment = Alignment.Center,
    ) {
        val resolved = page
        if (resolved != null) {
            if (resolved.animated && animatedFailedVersion != fileVersion) {
                val request = remember(context, resolved.file, fileVersion, revision, translated, attempt) {
                    ImageRequest.Builder(context)
                        .data(resolved.file)
                        // No crossfade: the wrapper hides the drawable's lifecycle observer.
                        .crossfade(false)
                        .memoryCacheKey(
                            "${resolved.file.absolutePath}#$fileVersion#$revision#$translated#$attempt",
                        )
                        .build()
                }
                val imageModifier = if (paged) {
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .mangaPagedGestures(
                            onTap = onTap,
                            onDoubleTap = onDoubleTap,
                            onSwipe = onSwipe,
                        )
                } else {
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                }
                AsyncImage(
                    model = request,
                    contentDescription = contentDescription,
                    contentScale = if (paged) ContentScale.Fit else ContentScale.FillWidth,
                    modifier = imageModifier,
                    onError = {
                        animatedFailedVersion = fileVersion
                        dev.mirutime.core.log.MiruLog.event(
                            "MangaPage", "animated",
                            "url" to dev.mirutime.core.log.MiruLog.idHash(url),
                            "result" to "error",
                            "paged" to paged,
                            "rev" to revision,
                            "tr" to translated,
                        )
                    },
                )
            } else {
                MangaTiledImage(
                    file = resolved.file,
                    contentDescription = contentDescription,
                    paged = paged,
                    revision = revision,
                    attempt = fileVersion,
                    zoomState = zoomState,
                    onTap = onTap,
                    onDoubleTap = onDoubleTap,
                    onSwipe = onSwipe,
                    onRatio = onImageRatio,
                    onError = {
                        failed = true
                        retryNow(invalidateBrokenFile = true)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        if (failed) {
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(MiruRadius.Control))
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.rd_manga_page_failed),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
                OutlinedButton(
                    onClick = {
                        retryJob?.cancel()
                        retryJob = null
                        failed = false
                        val isLocal = url.startsWith("file:", ignoreCase = true) || url.startsWith("/")
                        if (isLocal || manualRetried) {
                            manualRetried = false
                            awaitingRefresh = true
                            onRefreshPages()
                        } else {
                            manualRetried = true
                            awaitingRefresh = false
                            retryJob = scope.launch {
                                if (url.isNotBlank()) {
                                    try {
                                        onInvalidatePageFile(url)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        // Best-effort invalidation before refetch.
                                    }
                                }
                                attempt++
                            }
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                ) {
                    Text(stringResource(R.string.rd_retry))
                }
            }
        }
    }
}

private fun MangaWebtoonPadding.toDp(): Dp = when (this) {
    MangaWebtoonPadding.None -> 0.dp
    MangaWebtoonPadding.Small -> 8.dp
    MangaWebtoonPadding.Medium -> 16.dp
    MangaWebtoonPadding.Large -> 28.dp
}

@Composable
private fun MangaBadge(
    text: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    onCancel: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(MiruRadius.Large))
            .background(Color.Black.copy(alpha = 0.6f))
            .padding(
                start = if (compact) 6.dp else 12.dp,
                end = if (onCancel != null) 2.dp else if (compact) 6.dp else 12.dp,
                top = if (compact) 2.dp else 4.dp,
                bottom = if (compact) 2.dp else 4.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            color = Color.White,
            style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            fontWeight = if (compact) FontWeight.Medium else null,
        )
        if (onCancel != null) {
            val label = stringResource(R.string.rd_manga_translation_cancel)
            Spacer(Modifier.width(4.dp))
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clickable(onClick = onCancel)
                    .semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

private fun mangaColorFilter(filter: MangaColorFilter): ColorFilter? = when (filter) {
    MangaColorFilter.None -> null
    MangaColorFilter.Grayscale -> ColorFilter.colorMatrix(
        ColorMatrix().apply { setToSaturation(0f) },
    )
    MangaColorFilter.Sepia -> ColorFilter.colorMatrix(
        ColorMatrix(
            floatArrayOf(
                0.393f, 0.769f, 0.189f, 0f, 0f,
                0.349f, 0.686f, 0.168f, 0f, 0f,
                0.272f, 0.534f, 0.131f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        ),
    )
    MangaColorFilter.Invert -> ColorFilter.colorMatrix(
        ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            ),
        ),
    )
}

// The pager mirrors page placement in RTL (`placeRelativeWithLayer`) while the
// manga reading direction is physical, so `reverseLayout` is the XOR of both.
internal fun mangaReverseLayout(mangaRtl: Boolean, uiRtl: Boolean): Boolean = mangaRtl xor uiRtl

/** A preload must never take the reader down: a failed page is retried when it is composed. */
private suspend fun preloadPage(pageFile: suspend (String) -> File?, url: String): java.io.File? {
    return try {
        pageFile(url)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        dev.mirutime.core.log.MiruLog.w(
            "MangaFeed",
            "event=preload-failed error=${failure::class.simpleName}",
        )
        null
    }
}

/** Height / width from the file header: a few milliseconds, no bitmap decode. */
private suspend fun preloadRatio(file: java.io.File): Float? = withContext(Dispatchers.IO) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
        bounds.outHeight.toFloat() / bounds.outWidth
    } else {
        null
    }
}
