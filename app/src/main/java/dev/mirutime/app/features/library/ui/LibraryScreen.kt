package dev.mirutime.app.features.library.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.mirutime.uikit.MiruButton
import dev.mirutime.uikit.MiruButtonStyle
import dev.mirutime.uikit.MiruCard
import dev.mirutime.uikit.MiruCompactButton
import dev.mirutime.uikit.MiruContinueCard
import dev.mirutime.uikit.MiruRadius
import dev.mirutime.uikit.MiruSize
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.app.R
import dev.mirutime.app.design.logRangeSelect
import dev.mirutime.app.shell.TabBarDecoration
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.isLargeText
import dev.mirutime.uikit.miruCardBorder
import dev.mirutime.uikit.miruCardElevation
import dev.mirutime.uikit.miruCardSurface
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.app.design.components.BookCover
import dev.mirutime.app.design.components.CardStylePicker
import dev.mirutime.uikit.MiruSearchBar
import dev.mirutime.uikit.ChipRail
import dev.mirutime.uikit.ChipOption
import dev.mirutime.uikit.FilterChipGroup
import dev.mirutime.uikit.MiruChipFlow
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruIconButton
import dev.mirutime.uikit.MiruIconButtonStyle
import dev.mirutime.uikit.MiruPhotoZone
import dev.mirutime.uikit.MiruRoundIconButton
import dev.mirutime.uikit.miruPhotoInk
import dev.mirutime.uikit.MiruSlider
import dev.mirutime.uikit.SkeletonBar
import dev.mirutime.uikit.SkeletonBox
import dev.mirutime.uikit.SheetHeaderAction
import dev.mirutime.uikit.SheetSection
import dev.mirutime.uikit.SettingsSwitchRow
import dev.mirutime.app.core.libraryListKey
import dev.mirutime.app.core.libraryRowKey
import dev.mirutime.data.library.LibraryGenreFacet
import dev.mirutime.data.library.genreKey
import dev.mirutime.data.library.libraryBookKey
import dev.mirutime.core.api.getOrNull
import dev.mirutime.core.log.MiruLog
import dev.mirutime.app.di.ReaderGraph
import dev.mirutime.app.features.library.data.BulkActionResult
import dev.mirutime.app.features.library.data.LibraryDataProvider
import dev.mirutime.data.library.LibraryFacets
import dev.mirutime.app.features.library.data.LibraryPageCursor
import dev.mirutime.app.features.library.data.LibraryPageFilters
import dev.mirutime.app.features.library.data.LibraryPageSize
import dev.mirutime.app.features.library.data.LibraryShelfSummary
import dev.mirutime.app.features.library.data.expandGenreKeys
import dev.mirutime.app.features.library.data.pruneMissing
import dev.mirutime.app.features.library.data.sortAppliesToQuery
import dev.mirutime.app.design.rememberPersistedBoolean
import dev.mirutime.app.design.rememberPersistedEnum
import dev.mirutime.app.design.rememberPersistedOptionalEnum
import dev.mirutime.app.design.rememberPersistedStringSet
import dev.mirutime.app.features.library.domain.CardStyle
import dev.mirutime.app.features.library.domain.ContentType
import dev.mirutime.app.features.library.domain.LibraryBook
import dev.mirutime.app.features.library.domain.LibrarySort
import dev.mirutime.app.features.library.domain.defaultDirection
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.translation.data.TitleSurface
import dev.mirutime.app.features.translation.ui.TitleItem
import dev.mirutime.app.features.translation.ui.rememberTranslatedTitles
import dev.mirutime.app.features.library.domain.Shelf
import dev.mirutime.app.features.library.domain.SortDirection
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import dev.mirutime.uikit.MiruSearchDebounceMillis

private enum class LayoutMode { Grid, List }

private enum class BulkAction { Delete, Move, Read, Unread }

// Returning from a book/bulk action refreshes only the pages the user had
// actually scrolled through, capped so a deep list never refetches all rows.
private const val MaxReloadPages = 15

// Library order: search first, shelf chips, mini-filters, last-read block, then
// the grid. Full filter state lives here so the big sheet and the mini-filters
// stay in two-way sync.
@Composable
fun LibraryScreen(
    contentPadding: PaddingValues,
    readerGraph: ReaderGraph,
    provider: LibraryDataProvider,
    refreshKey: Int = 0,
    onBookOpen: (String) -> Unit = {},
    // A bulk delete drops the row, so cached catalogue/search snapshots keep a
    // stale inLibrary badge until the shell invalidates them.
    onLibraryChanged: () -> Unit = {},
) {
    var query by rememberSaveable { mutableStateOf("") }
    // Seed from the restored query: an empty first pass would load the
    // unfiltered page and reload again after the debounce, which also resets
    // the restored scroll.
    var appliedQuery by remember { mutableStateOf(query.trim()) }
    // What the user picked stays picked: shelves, filters and sort live in
    // PersistedState, so opening a book or restarting the app keeps them.
    // Empty shelf set = the All tab; empty sets = no source/genre filter.
    var selShelves by rememberPersistedStringSet("library.shelves")
    var selSources by rememberPersistedStringSet("library.sources")
    var type by rememberPersistedOptionalEnum<ContentType>("library.type")
    var genres by rememberPersistedStringSet("library.genres")
    var sort by rememberPersistedEnum("library.sort", LibrarySort.LastRead)
    var sortDir by rememberPersistedEnum("library.sortDir", SortDirection.Desc)
    var showQuickFilters by rememberPersistedBoolean("library.showQuickFilters", false)
    var showShelves by rememberPersistedBoolean("library.showShelves", false)
    // Layout and columns are shared with the catalogue grid and Settings ->
    // Library (BOOKS_LIST_LAYOUT_MODE / BOOKS_GRID_COLUMNS in AppSettings).
    val layout = if (AppSettings.listLayout == "list") LayoutMode.List else LayoutMode.Grid
    // At 200 % three columns leave 6–8 characters per line; the approved
    // rule is two columns from 1.3× up, while the stored setting stays.
    val fontScale = LocalDensity.current.fontScale
    val columns = if (fontScale >= 1.3f) 2 else AppSettings.gridColumns.coerceIn(2, 6)
    // One shared style (LIBRARY_SOURCE_STRIP_POSITION): setting it here also
    // drives the dashboard rails and the catalog grid. List layout always
    // renders C (the file's horizontal variant).
    val cardStyle = AppSettings.cardStyle
    val effectiveColumns = if (layout == LayoutMode.Grid && cardStyle != CardStyle.Horizontal) {
        columns
    } else {
        1
    }
    val scrollSignature = remember(
        layout,
        effectiveColumns,
        cardStyle,
        selShelves,
        selSources,
        type,
        genres,
        sort,
        sortDir,
        appliedQuery,
    ) {
        LibraryScrollSignature(
            listShape = "${layout.name}:$effectiveColumns:${cardStyle.name}",
            filterKey = listOf(
                selShelves.sorted().joinToString(","),
                selSources.sorted().joinToString(","),
                type?.name.orEmpty(),
                genres.sorted().joinToString(","),
                sort.name,
                sortDir.name,
                appliedQuery,
            ).joinToString("|"),
        )
    }

    // Seed frame 0 synchronously from the process-scoped view cache so
    // returning from a book never flashes a skeleton, progress row, cover
    // reload, or scroll jump (mirrors SourceCatalogScreen / CatalogSession).
    val initialSnapshot = remember { LibraryViewCache.snapshotFor(scrollSignature.filterKey) }
    val seededFromCache = initialSnapshot != null

    // Shelves are one ordered list: Reading + Completed pinned on top,
    // everything else is manageable (08-library.md). Deleting a shelf is
    // safe: its books are reparented to Reading, never dropped.
    var shelves by remember { mutableStateOf(initialSnapshot?.shelves ?: emptyList()) }
    var lastRead by remember { mutableStateOf(initialSnapshot?.lastRead) }
    // A repaired cover URL outlives a disposed card; keep it keyed by book so
    // scrolling away never brings the broken art back.
    val coverFixes = remember { mutableStateMapOf<String, String>() }
    // Facets and shelf counters come from SQL, not from every loaded page.
    var facets by remember {
        mutableStateOf(initialSnapshot?.facets ?: LibraryFacets(emptyList(), emptyList()))
    }
    // Only a real facet answer may prune a saved filter: a failed load must
    // not wipe the user's selection.
    var facetsLoaded by remember { mutableStateOf(initialSnapshot?.facetsLoaded ?: false) }
    var shelfSummaries by remember {
        mutableStateOf(initialSnapshot?.shelfSummaries ?: emptyList())
    }
    // Per-shelf tabs: every active filter applies, the shelf pick does not.
    var shelfCounts by remember { mutableStateOf(initialSnapshot?.shelfCounts ?: emptyMap()) }
    // A separate flag: an empty map is both "not loaded yet" and "the filter
    // matched nothing", and only the second one is a truthful All 0.
    var shelfCountsLoaded by remember {
        mutableStateOf(initialSnapshot?.shelfCountsLoaded ?: false)
    }
    var metaLoaded by remember { mutableStateOf(seededFromCache) }
    // The list is a keyset/bm25 pager: only visible pages live in memory.
    var pager by remember { mutableStateOf(initialSnapshot?.pager ?: LibraryPagerState()) }
    var coverReloadTick by remember { mutableIntStateOf(0) }
    var selectAllBusy by remember { mutableStateOf(false) }

    var filterOpen by rememberSaveable { mutableStateOf(false) }
    var sourceSheetOpen by rememberSaveable { mutableStateOf(false) }
    var genresSheetOpen by rememberSaveable { mutableStateOf(false) }
    var sortSheetOpen by rememberSaveable { mutableStateOf(false) }
    var shelfManagerOpen by remember { mutableStateOf(false) }
    var importOpen by remember { mutableStateOf(false) }
    // True from the picker handoff until importFiles + the library reload
    // finish; the sheet stays open and shows a blocking progress state.
    var importing by remember { mutableStateOf(false) }
    // Selection is UI-only and keyed by the stable book URL. Cleared after a
    // fully successful bulk action; failed URLs stay selected for a retry.
    var selection by remember { mutableStateOf(LibrarySelection()) }
    BackHandler(enabled = selection.active) { selection = LibrarySelection() }
    var bulkBusy by remember { mutableStateOf(false) }
    var bulkDeleteOpen by remember { mutableStateOf(false) }
    var bulkMoveOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val resources = LocalResources.current
    val ioScope = rememberCoroutineScope()

    val initialScroll = remember { initialSnapshot?.takeIf { it.signature == scrollSignature } }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialScroll?.scrollIndex ?: 0,
        initialFirstVisibleItemScrollOffset = initialScroll?.scrollOffset ?: 0,
    )
    var scrollRestoreDone by remember { mutableStateOf(seededFromCache) }
    var leaving by remember { mutableStateOf(false) }
    fun saveSnapshot(reason: String) {
        if (!scrollRestoreDone && LibraryScrollMemory.index != null) return
        if (pager.pagesLoaded <= 0 || pager.loadingFirst) return
        val index = listState.firstVisibleItemIndex
        val offset = listState.firstVisibleItemScrollOffset
        if (pager.books.isNotEmpty()) {
            LibraryScrollMemory.save(index = index, offset = offset, signature = scrollSignature)
        }
        if (metaLoaded) {
            LibraryViewCache.save(
                LibraryViewSnapshot(
                    signature = scrollSignature,
                    pager = pager,
                    shelves = shelves,
                    lastRead = lastRead,
                    facets = facets,
                    facetsLoaded = facetsLoaded,
                    shelfSummaries = shelfSummaries,
                    shelfCounts = shelfCounts,
                    shelfCountsLoaded = shelfCountsLoaded,
                    scrollIndex = index,
                    scrollOffset = offset,
                ),
            )
        }
        MiruLog.d(
            "library",
            "event=scroll-capture reason=$reason index=$index offset=$offset pages=${pager.pagesLoaded}",
        )
    }
    fun captureScroll(reason: String) = saveSnapshot(reason)
    // Keep the cached snapshot in sync with data updates without jumping scroll.
    LaunchedEffect(
        scrollSignature,
        pager,
        shelves,
        lastRead,
        facets,
        facetsLoaded,
        shelfSummaries,
        shelfCounts,
        shelfCountsLoaded,
        metaLoaded,
        scrollRestoreDone,
        leaving,
    ) {
        if (leaving || !scrollRestoreDone || !metaLoaded || pager.loadingFirst || pager.pagesLoaded <= 0) {
            return@LaunchedEffect
        }
        LibraryViewCache.save(
            LibraryViewSnapshot(
                signature = scrollSignature,
                pager = pager,
                shelves = shelves,
                lastRead = lastRead,
                facets = facets,
                facetsLoaded = facetsLoaded,
                shelfSummaries = shelfSummaries,
                shelfCounts = shelfCounts,
                shelfCountsLoaded = shelfCountsLoaded,
                scrollIndex = listState.firstVisibleItemIndex,
                scrollOffset = listState.firstVisibleItemScrollOffset,
            ),
        )
    }
    // Keep the scroll position fresh while the list is stable so a reload
    // during an exit transition can never overwrite it with a clamped index.
    LaunchedEffect(listState, scrollSignature, pager.books.isNotEmpty(), pager.loadingFirst, scrollRestoreDone, leaving) {
        if (leaving || !scrollRestoreDone || pager.loadingFirst || pager.books.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (index, offset) ->
                if (!leaving && !pager.loadingFirst) {
                    LibraryScrollMemory.save(index = index, offset = offset, signature = scrollSignature)
                    LibraryViewCache.updateScroll(signature = scrollSignature, index = index, offset = offset)
                }
            }
    }
    val currentSaveSnapshot by androidx.compose.runtime.rememberUpdatedState(::saveSnapshot)
    DisposableEffect(listState) {
        onDispose {
            if (!leaving) {
                currentSaveSnapshot("dispose")
            }
        }
    }
    // The button appears once the user is more than one viewport into the
    // list; the first pass keeps a restored position instead of snapping up.
    val showScrollToTop by remember(listState) {
        derivedStateOf {
            // firstVisibleItemIndex ignores the pinned sticky header; a scan of
            // visibleItemsInfo would keep reporting index 0 and never show it.
            val first = listState.firstVisibleItemIndex
            shouldShowScrollToTop(
                firstVisibleItemIndex = first,
                visibleItemCount = scrollingItemCount(
                    visibleIndices = listState.layoutInfo.visibleItemsInfo.map { it.index },
                    firstVisibleItemIndex = first,
                ),
            )
        }
    }
    var scrollResetPrimed by remember { mutableStateOf(false) }
    var lastFilterKey by remember { mutableStateOf(scrollSignature.filterKey) }
    fun currentFilters() = LibraryPageFilters(
        shelfIds = selShelves,
        sources = selSources,
        contentType = type,
        // Chips select genre keys; SQL matches stored spellings, so a key
        // expands to its variants (the key itself until facets load).
        genres = expandGenreKeys(genres, facets.genres),
    )
    val filters = remember(selShelves, selSources, type, genres, facets) { currentFilters() }

    // Older builds persisted raw genre names; the chips are keyed by genreKey
    // now. PersistedState rewrites the store on this assignment.
    LaunchedEffect(Unit) {
        val keys = genres.mapTo(mutableSetOf(), ::genreKey)
        if (keys != genres) genres = keys
    }

    // One page-fetch loop for first load, retry and the post-mutation refresh;
    // [generation] makes a stale response a no-op. Pages are accumulated into a
    // single batch and committed once so the list never shrinks down to page 1
    // (which clamped LazyListState during exit transitions and refreshes).
    suspend fun loadPages(
        generation: Int,
        targetPages: Int,
        pageFilters: LibraryPageFilters,
        silent: Boolean = false,
    ) {
        if (silent) {
            val started = pager.beginSilent()
            if (started === pager) return
            pager = started
        }
        try {
            val requestedPages = targetPages.coerceIn(1, MaxReloadPages)
            var cursor: LibraryPageCursor? = null
            var loaded = 0
            var lastSlice: dev.mirutime.app.features.library.data.LibraryPageSlice? = null
            val accumulated = ArrayList<LibraryBook>(requestedPages * LibraryPageSize)
            val seenKeys = HashSet<String>(requestedPages * LibraryPageSize)
            var firstTotal: Int? = null
            while (loaded < requestedPages) {
                val slice = try {
                    provider.libraryPage(
                        query = appliedQuery,
                        cursor = cursor,
                        limit = LibraryPageSize,
                        filters = pageFilters,
                        sort = sort,
                        direction = sortDir,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MiruLog.w("library", "event=page-partial-error loaded=$loaded requested=$requestedPages silent=$silent", e)
                    if (generation == pager.generation) {
                        if (silent) {
                            pager = pager.failSilent(generation)
                        } else if (lastSlice == null) {
                            pager = pager.failFirst(generation)
                        } else {
                            pager = pager.applyBatch(
                                generation = generation,
                                books = accumulated,
                                cursor = lastSlice.nextCursor,
                                hasMore = lastSlice.hasMore,
                                total = lastSlice.total ?: firstTotal,
                                pagesLoaded = loaded,
                                moreError = true,
                            )
                        }
                    }
                    return
                }
                if (generation != pager.generation) return
                if (firstTotal == null) firstTotal = slice.total
                slice.books.forEach { book ->
                    if (seenKeys.add(book.bookKey)) accumulated.add(book)
                }
                lastSlice = slice
                loaded++
                cursor = slice.nextCursor ?: break
                if (!slice.hasMore) break
            }
            val finalSlice = lastSlice ?: return
            pager = if (silent) {
                pager.applySilentBatch(
                    generation = generation,
                    books = accumulated,
                    cursor = finalSlice.nextCursor,
                    hasMore = finalSlice.hasMore,
                    total = finalSlice.total ?: firstTotal,
                    pagesLoaded = loaded,
                )
            } else {
                pager.applyBatch(
                    generation = generation,
                    books = accumulated,
                    cursor = finalSlice.nextCursor,
                    hasMore = finalSlice.hasMore,
                    total = finalSlice.total ?: firstTotal,
                    pagesLoaded = loaded,
                )
            }
            MiruLog.event(
                "library",
                "page",
                "queryLen" to appliedQuery.length,
                "loaded" to pager.books.size,
                "pages" to pager.pagesLoaded,
                "hasMore" to pager.hasMore,
                "total" to (pager.total ?: -1),
                "silent" to silent,
            )
        } finally {
            if (silent && generation == pager.generation && pager.silentRefreshing) {
                pager = pager.endSilent(generation)
            }
        }
    }

    fun requestFirstPage() {
        coverReloadTick++
        pager = pager.beginFirst()
        val generation = pager.generation
        val pageFilters = currentFilters()
        ioScope.launch { loadPages(generation, 1, pageFilters) }
    }

    fun requestMore() {
        if (!pager.hasMore || pager.loadMoreBlocked) return
        val cursor = pager.cursor ?: return
        pager = pager.beginMore()
        val generation = pager.generation
        val pageFilters = currentFilters()
        ioScope.launch {
            val slice = try {
                provider.libraryPage(
                    query = appliedQuery,
                    cursor = cursor,
                    limit = LibraryPageSize,
                    filters = pageFilters,
                    sort = sort,
                    direction = sortDir,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MiruLog.w("library", "Library next page failed", e)
                pager = pager.failMore(generation)
                return@launch
            }
            pager = pager.applyMore(generation, slice)
        }
    }

    fun retryMore() {
        pager = pager.retryMore()
        requestMore()
    }

    // Errors keep the previous numbers: a tab that lost its count would read
    // as an empty shelf, which is worse than a stale number.
    suspend fun loadShelfCounts() {
        MiruLog.d(
            "library",
            "event=shelf-counts start sources=${selSources.size} genres=${genres.size} " +
                "type=${type?.name ?: "all"} queryLen=${appliedQuery.length}",
        )
        val requested = currentFilters()
        val requestedQuery = appliedQuery
        val counts = try {
            provider.shelfBookCounts(requested, requestedQuery)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MiruLog.w("library", "event=shelf-counts failed", e)
            return
        }
        MiruLog.d("library", "event=shelf-counts done shelves=${counts.size}")
        // A bulk action or a new search can answer late: never overwrite counts
        // for the newer facets or query.
        val now = currentFilters()
        if (now.sources == requested.sources && now.genres == requested.genres &&
            now.contentType == requested.contentType && appliedQuery == requestedQuery
        ) {
            shelfCounts = counts
            // Only a real answer counts as loaded; on failure the All tab keeps
            // showing no number instead of a wrong zero.
            shelfCountsLoaded = true
        }
    }

    suspend fun reloadMeta() {
        shelves = runCatching { provider.shelves() }
            .onFailure { MiruLog.w("library", "Shelf reload failed", it) }
            .getOrDefault(shelves)
        lastRead = runCatching { provider.lastRead() }
            .onFailure { MiruLog.w("library", "Resume reload failed", it) }
            .getOrNull()
        facets = runCatching { provider.libraryFacets() }
            .onFailure { MiruLog.w("library", "Facet reload failed", it) }
            .onSuccess { facetsLoaded = true }
            .getOrDefault(facets)
        shelfSummaries = runCatching { provider.shelfSummaries() }
            .onFailure { MiruLog.w("library", "Shelf summary reload failed", it) }
            .getOrDefault(shelfSummaries)
        loadShelfCounts()
    }

    // Refresh the pages the user actually loaded, capped. A page-count change
    // or filter change in flight is handled by the generation guard.
    suspend fun refreshPages() {
        // A retry after a failed first load must also cover a pending restore.
        val target = maxOf(
            pager.pagesLoaded,
            restorePageCount(LibraryScrollMemory.indexIfMatches(scrollSignature), effectiveColumns),
        ).coerceIn(1, MaxReloadPages)
        pager = pager.beginFirst()
        val generation = pager.generation
        loadPages(generation, target, currentFilters())
    }

    // Meta reads are independent of paging. A live restore (refreshKey) also
    // refreshes the pages already on screen instead of only page one.
    var revisionHandled by remember { mutableStateOf(false) }
    LaunchedEffect(provider, refreshKey) {
        if (leaving) return@LaunchedEffect
        val refresh = revisionHandled
        val targetPages = if (refresh) pager.pagesLoaded.coerceIn(1, MaxReloadPages) else 0
        if (!refresh && !seededFromCache) metaLoaded = false
        val freshShelves = runCatching { provider.shelves() }
            .onFailure { MiruLog.w("library", "Shelf load failed", it) }
            .getOrNull()
        if (freshShelves != null && freshShelves != shelves) shelves = freshShelves
        runCatching { provider.lastRead() }
            .onFailure { MiruLog.w("library", "Resume load failed", it) }
            .onSuccess { if (it != lastRead) lastRead = it }
        val freshFacets = runCatching { provider.libraryFacets() }
            .onFailure { MiruLog.w("library", "Facet load failed", it) }
            .getOrNull()
        if (freshFacets != null) {
            facetsLoaded = true
            if (freshFacets != facets) facets = freshFacets
        }
        val freshSummaries = runCatching { provider.shelfSummaries() }
            .onFailure { MiruLog.w("library", "Shelf summary load failed", it) }
            .getOrNull()
        if (freshSummaries != null && freshSummaries != shelfSummaries) shelfSummaries = freshSummaries
        metaLoaded = true
        revisionHandled = true
        if (targetPages > 0 && !leaving) {
            coverReloadTick++
            loadPages(pager.generation, targetPages, currentFilters(), silent = true)
        }
    }

    // If a shelf was deleted externally or restored, prune deleted IDs from the active selection.
    LaunchedEffect(shelves) {
        if (shelves.isNotEmpty() && selShelves.isNotEmpty()) {
            val known = shelves.map { it.id }.toSet()
            val pruned = selShelves.intersect(known)
            if (pruned != selShelves) selShelves = pruned
        }
    }

    // A saved genre key or source id can outlive what it filtered (books
    // deleted, plugin removed, backup restored): the chip leaves the sheet
    // while the filter keeps binding, so the list is empty with nothing
    // visible to undo. Only a real facet answer prunes.
    LaunchedEffect(facetsLoaded, facets) {
        if (!facetsLoaded) return@LaunchedEffect
        val genreKeys = facets.genres.mapTo(HashSet()) { it.key }
        val prunedGenres = pruneMissing(genres, genreKeys)
        if (prunedGenres != genres) {
            MiruLog.event("library", "prune-genres", "before" to genres.size, "after" to prunedGenres.size)
            genres = prunedGenres
        }
        val sourceIds = facets.sources.toHashSet()
        val prunedSources = pruneMissing(selSources, sourceIds)
        if (prunedSources != selSources) {
            MiruLog.event("library", "prune-sources", "before" to selSources.size, "after" to prunedSources.size)
            selSources = prunedSources
        }
    }

    // Filter state is user-visible config, not content: safe to log as counts.
    LaunchedEffect(selShelves, selSources, type, genres, sort, sortDir) {
        MiruLog.event(
            "library",
            "filters",
            "shelves" to selShelves.size,
            "sources" to selSources.size,
            "type" to (type?.name ?: "all"),
            "genres" to genres.size,
            "sort" to sort.name,
            "dir" to sortDir.name,
        )
    }

    // The shelf pick is not a key: the other tabs keep their counts. A live
    // restore (refreshKey) changes the rows behind them without a filter change;
    // the search term is a facet of its own, so it reloads the counts too.
    LaunchedEffect(
        provider, selSources, type, genres, refreshKey, appliedQuery, metaLoaded, facets,
    ) {
        // Facets must be there before a genre key expands back to spellings:
        // a pass without them counts the raw key and reports "All 0" while the
        // list itself is full. metaLoaded is set after facets, never before;
        // facets stays a key so a restore that swaps them recounts.
        if (!metaLoaded) return@LaunchedEffect
        loadShelfCounts()
    }

    val sources = facets.sources
    val allGenres = facets.genres
    // The 300 ms debounce is still a real pending state, not an empty result.
    val searchPending = query.trim() != appliedQuery
    // Search is bm25 relevance; global sort is intentionally not applied while
    // a query is active, so its controls must not look live.
    val sortEnabled = sortAppliesToQuery(query)

    // Search is debounced, then the pager reloads from offset zero for the
    // current term; filters/sort change under it stay SQL-side.
    LaunchedEffect(provider, query) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            appliedQuery = ""
        } else {
            delay(MiruSearchDebounceMillis)
            appliedQuery = trimmed
        }
        MiruLog.event("library", "search", "queryLen" to trimmed.length)
    }

    LaunchedEffect(
        provider,
        selShelves,
        selSources,
        type,
        genres,
        sort,
        sortDir,
        appliedQuery,
        // Facets are NOT a key: they are assigned before metaLoaded flips, so
        // the first pass already has them, while a later facet change (after a
        // bulk action) must not collapse the pages the user already loaded.
        metaLoaded,
    ) {
        // Shelves are empty until meta lands, so a cold start cannot tell a
        // restored-but-deleted shelf from a real one. Wait for meta; the
        // skeleton covers this frame.
        if (!metaLoaded) return@LaunchedEffect
        // A restored shelf selection can name a shelf that no longer exists. The
        // prune effect below clears it and re-runs this one, so skip the stale
        // query instead of firing it and flashing an empty result.
        if (shelves.isNotEmpty() && selShelves.any { id -> shelves.none { it.id == id } }) {
            MiruLog.event("library", "filters-wait-prune", "shelves" to selShelves.size)
            return@LaunchedEffect
        }
        // New filter/shelf/query = new list: start it at the top. Return visits
        // and provider/meta refreshes keep the visible rows and scroll position.
        val firstPass = !scrollResetPrimed
        val filterChanged = scrollSignature.filterKey != lastFilterKey
        scrollResetPrimed = true
        lastFilterKey = scrollSignature.filterKey
        if (filterChanged) {
            // A new filter/shelf/query owns a fresh list: a pending restore
            // from the previous one must not jump back into it.
            scrollRestoreDone = true
            LibraryScrollMemory.clear()
            LibraryViewCache.clear()
            listState.scrollToItem(0)
            pager = pager.beginFirst()
            loadPages(pager.generation, 1, filters)
        } else if (seededFromCache || !firstPass) {
            val targetPages = pager.pagesLoaded.coerceIn(1, MaxReloadPages)
            loadPages(pager.generation, targetPages, filters, silent = true)
        } else {
            val targetPages = restorePageCount(LibraryScrollMemory.indexIfMatches(scrollSignature), effectiveColumns)
            pager = pager.beginFirst()
            loadPages(pager.generation, targetPages, filters)
        }
    }

    // FULL-mode titles: one batch per identical config, warmed before a card
    // leaves the original title. The state map is shared with the book page;
    // the resume block reads the same live map with the provider value as the
    // fallback (it can paint before the pager has rows).
    val titleItems = remember(pager.books, lastRead) {
        (pager.books + listOfNotNull(lastRead)).map { TitleItem(it.bookKey, it.title) }
    }
    val titles = rememberTranslatedTitles(
        controller = readerGraph.metadataTranslations,
        items = titleItems,
        surface = TitleSurface.Library,
    )
    // Pages are already deduped by the pager; the overlay is page-local.
    val fixCover: (LibraryBook) -> LibraryBook = { book ->
        coverFixes[book.bookKey]?.let { book.copy(coverUrl = it) } ?: book
    }
    val shown = remember(pager.books, titles) {
        pager.books.map { book ->
            titles[book.bookKey]?.let { book.copy(translatedTitle = it) } ?: book
        }
    }
    // One shot per visit: scroll back to the row the user left. Keyed on the
    // pager so a deep index waits for the pages re-read above instead of
    // clamping to the bottom of the first page.
    LaunchedEffect(pager.pagesLoaded, pager.hasMore, pager.moreError, shown.size, pager.loadingFirst) {
        if (scrollRestoreDone) return@LaunchedEffect
        val savedIndex = LibraryScrollMemory.indexIfMatches(scrollSignature)
        if (savedIndex == null) {
            if (LibraryScrollMemory.index != null) {
                MiruLog.d("library", "event=scroll-restore skip=signature-mismatch")
                LibraryScrollMemory.clear()
            }
            scrollRestoreDone = true
            return@LaunchedEffect
        }
        if (listState.isScrollInProgress) {
            MiruLog.d("library", "event=scroll-restore skip=user-scroll")
            scrollRestoreDone = true
            LibraryScrollMemory.clear()
            return@LaunchedEffect
        }
        if (pager.loadingFirst) return@LaunchedEffect
        if (!scrollRestoreReady(savedIndex, shown.size, pager.pagesLoaded, pager.hasMore, effectiveColumns, pager.moreError)) {
            return@LaunchedEffect
        }
        val savedOffset = LibraryScrollMemory.offset
        // Wait for the restored rows to be laid out (never match the single-item
        // skeleton frame, and never hang past MaxReloadPages).
        val continueSlot = if (lastRead != null &&
            AppSettings.libraryShowContinue &&
            (selShelves.isEmpty() || "reading" in selShelves)
        ) 1 else 0
        val expectedRows = ((shown.size + effectiveColumns - 1) / effectiveColumns).coerceAtLeast(1) + continueSlot
        val total = snapshotFlow { listState.layoutInfo.totalItemsCount }
            .first { it >= expectedRows && it > 0 }
        if (listState.isScrollInProgress) {
            MiruLog.d("library", "event=scroll-restore skip=user-scroll-after-layout")
            scrollRestoreDone = true
            LibraryScrollMemory.clear()
            return@LaunchedEffect
        }
        val clamped = clampRestoreIndex(savedIndex, total)
        MiruLog.event(
            "library",
            "scroll-restore",
            "index" to savedIndex,
            "clamped" to clamped,
            "pages" to pager.pagesLoaded,
            "items" to total,
        )
        listState.scrollToItem(clamped, savedOffset)
        scrollRestoreDone = true
        LibraryScrollMemory.clear()
    }
    // Near-end prefetch: one page ahead of the last visible row.
    LaunchedEffect(
        listState,
        pager.hasMore,
        pager.loadingFirst,
        pager.loadingMore,
        pager.silentRefreshing,
        pager.moreError,
        shown.size,
    ) {
        if (!pager.hasMore || pager.loadMoreBlocked) {
            return@LaunchedEffect
        }
        snapshotFlow {
            val info = listState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: -1) to info.totalItemsCount
        }
            .distinctUntilChanged()
            .collect { (last, total) ->
                if (shouldLoadMore(last, total, pager.hasMore, pager.loadMoreBlocked)) {
                    requestMore()
                }
            }
    }

    fun toggleSelection(bookKey: String) {
        selection = reduceLibrarySelection(
            selection,
            LibrarySelectionAction.Toggle(bookKey),
        )
    }

    fun openBook(bookKey: String) {
        captureScroll("open-book")
        leaving = true
        onBookOpen(bookKey)
    }

    fun openOrToggle(bookKey: String) {
        if (selection.active) {
            toggleSelection(bookKey)
        } else {
            openBook(bookKey)
        }
    }

    fun longPressSelection(bookKey: String) {
        val next = reduceLibrarySelection(
            selection,
            LibrarySelectionAction.LongPress(bookKey, shown.map { it.bookKey }),
        )
        logRangeSelect("library", selection.count, next.count)
        selection = next
    }

    fun bulkMessage(action: BulkAction, result: BulkActionResult): String {
        val done = result.succeeded.size
        val failed = result.failed.size
        if (done == 0) return resources.getString(R.string.lib_bulk_none_fmt, failed)
        val doneText = when (action) {
            BulkAction.Delete -> resources.getQuantityString(
                R.plurals.plural_bulk_deleted,
                done,
                done,
            )
            BulkAction.Move -> resources.getQuantityString(R.plurals.plural_bulk_moved, done, done)
            BulkAction.Read -> resources.getQuantityString(R.plurals.plural_bulk_read, done, done)
            BulkAction.Unread -> resources.getQuantityString(
                R.plurals.plural_bulk_unread,
                done,
                done,
            )
        }
        return if (failed == 0) {
            doneText
        } else {
            resources.getString(R.string.lib_bulk_partial_fmt, doneText, failed)
        }
    }

    fun runBulk(
        action: BulkAction,
        block: suspend (Set<String>) -> BulkActionResult,
    ) {
        if (bulkBusy || selection.isEmpty) return
        val urls = selection.selected
        // Flip immediately, before the coroutine starts: a second tap on the
        // same frame sees the pending flag and does nothing.
        bulkBusy = true
        ioScope.launch {
            MiruLog.event("library", "bulk-start", "action" to action.name, "books" to urls.size)
            val result = try {
                block(urls)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MiruLog.w("library", "Bulk $action failed", e)
                BulkActionResult(emptySet(), urls)
            }
            MiruLog.event(
                "library",
                "bulk-result",
                "action" to action.name,
                "ok" to result.succeeded.size,
                "failed" to result.failed.size,
            )
            if (action == BulkAction.Delete && result.succeeded.isNotEmpty()) {
                onLibraryChanged()
            }
            // Refresh metadata and the pages already on screen with the
            // filters active at completion time.
            reloadMeta()
            refreshPages()
            selection = if (result.failed.isEmpty()) {
                LibrarySelection()
            } else {
                LibrarySelection(active = true, selected = result.failed)
            }
            bulkBusy = false
            android.widget.Toast.makeText(
                context,
                bulkMessage(action, result),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val gridRows = remember(shown, columns) { shown.chunked(columns) }
    // Scaffold's bottom inset reaches past the tab pill: it also carries the
    // shell's decorative fade strip and plate top padding. Drop those (owned by
    // MiruShell) so the bar keeps an 8dp gap above the pill.
    val selectionBarBottom = contentPadding.calculateBottomPadding() -
        TabBarDecoration + MiruSpace.S
    // Measured, never a constant: the bar grows with the font scale, and the
    // grid must still scroll its last row clear of it.
    var selectionBarHeightPx by remember { mutableIntStateOf(0) }
    val selectionBarInset = if (selection.active) {
        selectionBarBottom + with(LocalDensity.current) { selectionBarHeightPx.toDp() } +
            MiruSpace.S
    } else {
        contentPadding.calculateBottomPadding() + MiruSpace.Xl
    }

    val activeFilterCount = libraryActiveFilterCount(
        sources = selSources,
        genres = genres,
        type = type,
        sort = sort,
        sortDir = sortDir,
        sortEnabled = sortEnabled,
    )

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = contentPadding.calculateTopPadding()),
        ) {
            // Pinned header (mirrors ManageExtensionsScreen): search + 3 icons,
            // plus optional shelves and quick-filters rows when toggled on.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = MiruSize.ScreenPad,
                        end = MiruSize.ScreenPad,
                        top = MiruSpace.Xs,
                        bottom = MiruSpace.Xxs,
                    ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                ) {
                    val focusManager = LocalFocusManager.current
                    MiruSearchBar(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = stringResource(R.string.lib_search_hint),
                        onClear = { query = "" },
                        onSearch = { focusManager.clearFocus() },
                        modifier = Modifier.weight(1f),
                    )
                    MiruRoundIconButton(
                        icon = Icons.Filled.Tune,
                        contentDescription = stringResource(R.string.lib_cd_filters),
                        badgeCount = activeFilterCount,
                        onClick = { filterOpen = true },
                    )
                    MiruRoundIconButton(
                        icon = Icons.Filled.FilterList,
                        contentDescription = stringResource(R.string.lib_cd_quick_filters),
                        selected = showQuickFilters,
                        onClick = { showQuickFilters = !showQuickFilters },
                    )
                    MiruRoundIconButton(
                        icon = Icons.Filled.Bookmarks,
                        contentDescription = stringResource(R.string.lib_cd_shelves),
                        selected = showShelves,
                        badgeCount = if (!showShelves) selShelves.size else 0,
                        onClick = { showShelves = !showShelves },
                    )
                }

                if (showShelves) {
                    Spacer(modifier = Modifier.height(MiruSpace.Xxs))
                    ShelfTabsRow(
                        shelves = shelves,
                        selectedIds = selShelves,
                        counts = shelfCounts,
                        countsLoaded = shelfCountsLoaded,
                        // Counts ignore the shelf pick, so All keeps one number
                        // while tabs switch; zero stays a number once loaded.
                        allCount = if (shelfCountsLoaded) shelfCounts.values.sum() else null,
                        onToggle = { id ->
                            selShelves = if (id in selShelves) selShelves - id else selShelves + id
                        },
                        onSelectAll = { selShelves = emptySet() },
                        onManage = { shelfManagerOpen = true },
                        onTabLongPress = { shelfManagerOpen = true },
                        modifier = Modifier,
                    )
                }

                if (showQuickFilters) {
                    // A tight gap below the shelf plate: chip rows already carry
                    // their own touch-target padding around the visual chip faces.
                    // Import rides this line as an icon: the words cost a row and
                    // the rail still scrolls on its own.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                        modifier = Modifier.padding(top = MiruSpace.Xxs, bottom = MiruSpace.Xxs),
                    ) {
                        MiniFilters(
                            sources = selSources,
                            genres = genres,
                            layout = layout,
                            sort = sort,
                            sortDir = sortDir,
                            sortEnabled = sortEnabled,
                            onSource = { sourceSheetOpen = true },
                            onGenres = { genresSheetOpen = true },
                            onLayout = {
                                AppSettings.listLayout =
                                    if (layout == LayoutMode.Grid) "list" else "grid"
                            },
                            onSort = { sortSheetOpen = true },
                            modifier = Modifier.weight(1f),
                        )
                        MiruIconButton(
                            icon = Icons.Filled.UploadFile,
                            contentDescription = stringResource(R.string.lib_cd_import),
                            onClick = { importOpen = true },
                            style = MiruIconButtonStyle.Bare,
                            compact = true,
                            tint = miruPhotoInk(MiruPhotoZone.Top),
                        )
                    }
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    start = MiruSize.ScreenPad,
                    end = MiruSize.ScreenPad,
                    top = MiruSpace.Xs,
                    bottom = selectionBarInset,
                ),
            ) {

            if (
                shown.isEmpty() &&
                !pager.firstError &&
                (searchPending || !metaLoaded || pager.pagesLoaded == 0)
            ) {
                // Skeleton in the final slots: same resume bar (while that card
                // is on) + cover grid geometry, so first paint never jumps.
                item {
                    LibrarySkeleton(
                        columns = columns,
                        showResume = AppSettings.libraryShowContinue,
                    )
                }
            } else if (pager.firstError && shown.isEmpty()) {
                item(key = "library-first-error") {
                    LibraryPageError(
                        message = stringResource(R.string.lib_page_error),
                        onRetry = { requestFirstPage() },
                    )
                }
            } else {
                if (lastRead != null &&
                    AppSettings.libraryShowContinue &&
                    (selShelves.isEmpty() || "reading" in selShelves)
                ) {
                    item(key = "library-continue") {
                        lastRead?.let { book ->
                            val shown = fixCover(book)
                            val total = shown.totalChapters.coerceAtLeast(0)
                            val read = shown.readChapters.coerceIn(0, total)
                            val fraction = if (total > 0) read.toFloat() / total else 0f
                            val title = titles[book.bookKey] ?: shown.translatedTitle ?: shown.title
                            Box(modifier = Modifier.padding(top = MiruSpace.Xxs)) {
                                MiruContinueCard(
                                    title = title,
                                    meta = if (shown.progressChapter > 0) {
                                        stringResource(
                                            R.string.lib_resume_meta_chapter_fmt,
                                            read,
                                            total,
                                            shown.progressChapter,
                                            shown.sourceLabel,
                                            shown.lastReadLabel,
                                        )
                                    } else {
                                        stringResource(
                                            R.string.lib_resume_meta_fmt,
                                            read,
                                            total,
                                            shown.sourceLabel,
                                            shown.lastReadLabel,
                                        )
                                    },
                                    progressFraction = fraction,
                                    progressLabel = stringResource(
                                        R.string.lib_resume_complete_fmt,
                                        (fraction * 100).roundToInt(),
                                    ),
                                    continueDescription = stringResource(
                                        R.string.lib_continue_desc_fmt,
                                        shown.continueLabel,
                                    ),
                                    onClick = { openBook(book.bookKey) },
                                    cover = {
                                        BookCover(
                                            title = title,
                                            coverUrl = shown.coverUrl,
                                            hasUpdateDot = shown.hasUpdate,
                                            modifier = Modifier.fillMaxSize(),
                                            corner = MiruRadius.Cover,
                                            onRetry = {
                                                provider.refreshCover(book.bookKey).getOrNull()?.also { fresh ->
                                                    coverFixes[book.bookKey] = fresh
                                                }
                                            },
                                            onForceRetry = {
                                                provider.refreshCover(book.bookKey, force = true).getOrNull()?.also { fresh ->
                                                    coverFixes[book.bookKey] = fresh
                                                }
                                            },
                                            reloadKey = coverReloadTick,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }

                // Stale-while-revalidate: the previous page stays visible and a
                // slim spinner says the next page/query is still running.
                if (pager.refreshing || (searchPending && shown.isNotEmpty())) {
                    item(key = "library-page-progress") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = MiruSpace.S),
                        ) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = LocalMiruExtraColors.current.accent,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(MiruSpace.S))
                            Text(
                                text = stringResource(
                                    if (appliedQuery.isBlank()) {
                                        R.string.loading_value
                                    } else {
                                        R.string.loading_searching
                                    },
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = LocalMiruExtraColors.current.muted,
                            )
                        }
                    }
                }
                if (pager.firstError && shown.isNotEmpty()) {
                    item(key = "library-refresh-error") {
                        LibraryPageError(
                            message = stringResource(R.string.lib_page_error),
                            onRetry = { requestFirstPage() },
                        )
                    }
                }
                if (shown.isEmpty()) {
                    item {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = miruCardSurface(),
                            shadowElevation = miruCardElevation(),
                            border = miruCardBorder(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = MiruSpace.M),
                        ) {
                            Column(
                                modifier = Modifier.padding(MiruSpace.Xl),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = stringResource(R.string.lib_empty_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(MiruSpace.Xs))
                                Text(
                                    text = stringResource(R.string.lib_empty_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = LocalMiruExtraColors.current.muted,
                                )
                            }
                        }
                    }
                } else if (layout == LayoutMode.Grid && cardStyle != CardStyle.Horizontal) {
                    gridRows.forEach { row ->
                        item(key = libraryRowKey(row.first().bookKey)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = MiruSpace.CardGap),
                                // Minimal approved gutter: 4dp on both axes;
                                // the cover frame adds the visual separation.
                                horizontalArrangement = Arrangement.spacedBy(MiruSpace.CardGap),
                            ) {
                                row.forEach { book ->
                                    LibraryCard(
                                        book = fixCover(book),
                                        style = cardStyle,
                                        selected = selection.isSelected(book.bookKey),
                                        selectionMode = selection.active,
                                        // Tap opens normally; in selection mode it toggles.
                                        onOpen = { openOrToggle(book.bookKey) },
                                        onLongPress = { longPressSelection(book.bookKey) },
                                        onRetry = {
                                            provider.refreshCover(book.bookKey).getOrNull()?.also { fresh ->
                                                coverFixes[book.bookKey] = fresh
                                            }
                                        },
                                        onForceRetry = {
                                            provider.refreshCover(book.bookKey, force = true).getOrNull()?.also { fresh ->
                                                coverFixes[book.bookKey] = fresh
                                            }
                                        },
                                        reloadKey = coverReloadTick,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                repeat(columns - row.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                } else {
                    // Horizontal C cards: full-width rows in grid, and the List
                    // layout always (C is the file's horizontal variant).
                    items(shown, key = { libraryListKey(it.bookKey) }) { book ->
                        LibraryCard(
                            book = fixCover(book),
                            style = CardStyle.Horizontal,
                            selected = selection.isSelected(book.bookKey),
                            selectionMode = selection.active,
                            onOpen = { openOrToggle(book.bookKey) },
                            onLongPress = { longPressSelection(book.bookKey) },
                            onRetry = {
                                provider.refreshCover(book.bookKey).getOrNull()?.also { fresh ->
                                    coverFixes[book.bookKey] = fresh
                                }
                            },
                            onForceRetry = {
                                provider.refreshCover(book.bookKey, force = true).getOrNull()?.also { fresh ->
                                    coverFixes[book.bookKey] = fresh
                                }
                            },
                            reloadKey = coverReloadTick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = MiruSpace.CardGap),
                        )
                    }
                }
                if (showsLoadMoreFooter(pager.hasMore, pager.loadingMore, pager.moreError)) {
                    item(key = "library-pager-footer") {
                        LibraryPagerFooter(
                            loading = pager.loadingMore,
                            error = pager.moreError,
                            onRetry = { retryMore() },
                        )
                    }
                }
            }
        }
        }

        if (selection.active) {
            // Overlay, not a sticky header: pinned at y=0 it sat behind the
            // app bar and no scroll position ever showed it. Bottom float, so
            // it matches the chapter-list bar; the plate keeps grid rows from
            // bleeding through.
            LibrarySelectionBar(
                selectedCount = selection.count,
                // SQL total when known; search has no count query.
                visibleCount = pager.total ?: shown.size,
                busy = bulkBusy || selectAllBusy,
                onClose = { selection = LibrarySelection() },
                onSelectAll = {
                    if (!selectAllBusy) {
                        selectAllBusy = true
                        val requestQuery = appliedQuery
                        val requestFilters = filters
                        ioScope.launch {
                            var failed = false
                            val keys = try {
                                val sources = try {
                                    provider.matchingLibrarySources(requestQuery, requestFilters)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    MiruLog.w("library", "Select-all sources failed", e)
                                    failed = true
                                    emptyMap()
                                }
                                if (failed) {
                                    emptySet()
                                } else if (sources.isNotEmpty()) {
                                    sources.flatMap { (url, installs) ->
                                        if (installs.isEmpty()) {
                                            listOf(url)
                                        } else {
                                            installs.map { libraryBookKey(it, url) }
                                        }
                                    }.toSet()
                                } else {
                                    try {
                                        val urls = provider
                                            .matchingLibraryUrls(requestQuery, requestFilters)
                                            .toSet()
                                        shown.filter { it.bookUrl in urls }
                                            .map { it.bookKey }
                                            .toSet()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        MiruLog.w("library", "Select-all failed", e)
                                        failed = true
                                        emptySet()
                                    }
                                }
                            } finally {
                                selectAllBusy = false
                            }
                            if (failed) {
                                android.widget.Toast.makeText(
                                    context,
                                    R.string.lib_select_all_failed,
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            } else if (selection.active &&
                                appliedQuery == requestQuery &&
                                filters == requestFilters
                            ) {
                                selection = reduceLibrarySelection(
                                    selection,
                                    LibrarySelectionAction.SelectAll(keys),
                                )
                            }
                        }
                    }
                },
                onClear = {
                    selection = reduceLibrarySelection(selection, LibrarySelectionAction.Clear)
                },
                onMove = { bulkMoveOpen = true },
                onMarkRead = {
                    runBulk(BulkAction.Read) { provider.markBooksRead(it, read = true) }
                },
                onMarkUnread = {
                    runBulk(BulkAction.Unread) { provider.markBooksRead(it, read = false) }
                },
                onDelete = { bulkDeleteOpen = true },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = MiruSize.ScreenPad,
                        end = MiruSize.ScreenPad,
                        bottom = selectionBarBottom,
                    )
                    .onSizeChanged { selectionBarHeightPx = it.height },
            )
        }

        AnimatedVisibility(
            visible = showScrollToTop && !selection.active,
            enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.9f, animationSpec = tween(150)),
            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.9f, animationSpec = tween(120)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(
                    end = MiruSize.ScreenPad,
                    // Float above the shell's nav plate, not under it.
                    bottom = contentPadding.calculateBottomPadding() + MiruSpace.L,
                ),
        ) {
            ScrollToTopButton(
                onClick = {
                    // Walking the pager one item at a time composes every
                    // intermediate page (covers + a fetch per page), which
                    // stutters and fires a burst of loads. Jump when the
                    // distance is long, animate only the last screenful.
                    val from = listState.firstVisibleItemIndex
                    val visible = scrollingItemCount(
                        visibleIndices = listState.layoutInfo.visibleItemsInfo.map { it.index },
                        firstVisibleItemIndex = from,
                    )
                    val animated = shouldAnimateScrollToTop(from, visible)
                    MiruLog.d("library", "scroll-to-top from=$from visible=$visible animated=$animated")
                    ioScope.launch {
                        if (animated) {
                            listState.animateScrollToItem(0)
                        } else {
                            listState.scrollToItem(0)
                        }
                    }
                },
            )
        }
    }

    if (filterOpen) {
        FilterSheet(
            sort = sort,
            sortDir = sortDir,
            sortEnabled = sortEnabled,
            selSources = selSources,
            sources = sources,
            genres = genres,
            allGenres = allGenres,
            type = type,
            layout = layout,
            columns = AppSettings.gridColumns.coerceIn(2, 6),
            cardStyle = cardStyle,
            sourceLabel = provider::sourceLabel,
            onClose = { filterOpen = false },
            onSort = { newSort, newDir ->
                sort = newSort
                sortDir = newDir
            },
            onSources = { selSources = it },
            onGenres = { genres = it },
            onType = { type = it },
            onLayout = { newLayout ->
                AppSettings.listLayout =
                    if (newLayout == LayoutMode.Grid) "grid" else "list"
            },
            onColumns = { AppSettings.gridColumns = it.coerceIn(2, 6) },
            onCardStyle = { AppSettings.cardStyle = it },
        )
    }
    if (sourceSheetOpen) {
        AppBottomSheet(
            title = stringResource(R.string.lib_source_title),
            description = stringResource(R.string.lib_source_desc),
            onClose = { sourceSheetOpen = false },
            headerAction = {
                SheetHeaderAction(
                    label = stringResource(R.string.lib_filter_reset),
                    enabled = selSources.isNotEmpty(),
                    onClick = { selSources = emptySet() },
                )
            },
        ) {
            SheetSection(title = stringResource(R.string.lib_source_title), collapsible = false) {
                SourcesOptions(
                    selected = selSources,
                    all = sources,
                    onToggle = {
                        selSources = if (it in selSources) selSources - it else selSources + it
                    },
                    onClearAll = { selSources = emptySet() },
                    sourceLabel = provider::sourceLabel,
                )
            }
        }
    }
    if (genresSheetOpen) {
        AppBottomSheet(
            title = stringResource(R.string.lib_genres_title),
            description = stringResource(R.string.lib_genres_desc),
            onClose = { genresSheetOpen = false },
            headerAction = {
                SheetHeaderAction(
                    label = stringResource(R.string.lib_filter_reset),
                    enabled = genres.isNotEmpty(),
                    onClick = { genres = emptySet() },
                )
            },
        ) {
            SheetSection(title = stringResource(R.string.lib_genres_title), collapsible = false) {
                GenresOptions(
                    selected = genres,
                    all = allGenres,
                    onToggle = {
                        genres = if (it in genres) genres - it else genres + it
                    },
                    onClearAll = { genres = emptySet() },
                )
            }
        }
    }
    if (sortSheetOpen && sortEnabled) {
        AppBottomSheet(
            title = stringResource(R.string.lib_sort_title),
            description = stringResource(R.string.lib_sort_desc),
            onClose = { sortSheetOpen = false },
            headerAction = {
                SheetHeaderAction(
                    label = stringResource(R.string.lib_filter_reset),
                    enabled = sort != LibrarySort.LastRead || sortDir != SortDirection.Desc,
                    onClick = {
                        sort = LibrarySort.LastRead
                        sortDir = SortDirection.Desc
                    },
                )
            },
        ) {
            SheetSection(title = stringResource(R.string.lib_section_sort), collapsible = false) {
                SortOptions(sort = sort, sortDir = sortDir) { option ->
                    if (option == sort) {
                        sortDir = sortDir.flip()
                    } else {
                        sort = option
                        sortDir = option.defaultDirection()
                    }
                }
            }
        }
    }
    if (importOpen) {
        fun performImport(files: List<dev.mirutime.app.features.library.data.PickedImportFile>) {
            if (files.isEmpty() || importing) return
            importing = true
            MiruLog.event("library", "import-start", "files" to files.size)
            val wasReading = selShelves.isEmpty() || "reading" in selShelves
            ioScope.launch {
                try {
                    val summary = try {
                        provider.importFiles(files)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        MiruLog.w("library", "Import failed", e)
                        null
                    }
                    if (summary == null) {
                        MiruLog.event("library", "import-result", "ok" to false)
                        android.widget.Toast.makeText(
                            context,
                            resources.getString(R.string.toast_import_failed),
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    } else {
                        MiruLog.event(
                            "library",
                            "import-result",
                            "ok" to true,
                            "imported" to summary.imported,
                            "duplicates" to summary.duplicates,
                            "failures" to summary.failures,
                        )
                        lastRead = provider.lastRead()
                        // New books land on Reading; make sure they are visible.
                        if (selShelves.isNotEmpty() && "reading" !in selShelves) {
                            selShelves = selShelves + "reading"
                        }
                        reloadMeta()
                        // A shelf change already starts its own page load.
                        if (wasReading) refreshPages()
                        val count = summary.accepted
                        val reason = summary.failureToReport
                        val message = if (reason != null) {
                            importFailureText(resources, reason)
                        } else if (count > 0 && summary.failures > 0) {
                            mixedImportText(resources, count, summary.failures)
                        } else if (count > 0) {
                            if (count == 1) {
                                resources.getString(R.string.toast_imported_one)
                            } else {
                                resources.getQuantityString(R.plurals.plural_local_books, count, count)
                            }
                        } else {
                            resources.getString(R.string.toast_import_failed)
                        }
                        android.widget.Toast.makeText(
                            context,
                            message,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                } finally {
                    importing = false
                    // Close only after the import + reload finish: the sheet
                    // owns the blocking progress state.
                    importOpen = false
                }
            }
        }
        ImportSheet(
            busy = importing,
            onClose = { if (!importing) importOpen = false },
            onImport = { file -> performImport(listOf(file)) },
            onImportUris = { files -> performImport(files) },
        )
    }
    if (shelfManagerOpen) {
        ShelfManagerSheet(
            shelves = shelves,
            summaries = shelfSummaries,
            onClose = { shelfManagerOpen = false },
            onCreateShelf = { label, skip ->
                val base = label.trim().lowercase().replace(Regex("\\s+"), "-")
                var id = base
                var n = 2
                while (shelves.any { it.id == id }) {
                    id = "$base-$n"
                    n++
                }
                val shelf = Shelf(id = id, label = label.trim(), excludeFromUpdates = skip)
                shelves = shelves + shelf
                selShelves = setOf(shelf.id)
                MiruLog.event("library", "shelf", "action" to "create", "shelf" to id)
                ioScope.launch {
                    provider.saveShelf(shelf)
                    reloadMeta()
                }
            },
            onRenameShelf = { shelf, label, skip ->
                val updated = shelf.copy(label = label.trim(), excludeFromUpdates = skip)
                shelves = shelves.map { if (it.id == shelf.id) updated else it }
                MiruLog.event("library", "shelf", "action" to "rename", "shelf" to shelf.id)
                ioScope.launch {
                    provider.saveShelf(updated)
                    reloadMeta()
                }
            },
            onDeleteShelf = { shelf ->
                val wasCurrent = shelf.id in selShelves
                shelves = shelves - shelf
                if (wasCurrent) selShelves = selShelves - shelf.id
                MiruLog.event("library", "shelf", "action" to "delete", "shelf" to shelf.id)
                ioScope.launch {
                    provider.deleteShelf(shelf.id)
                    reloadMeta()
                    if (!wasCurrent) refreshPages()
                }
            },
            onMoveShelf = { shelf, dir ->
                val head = shelves.filter { it.isSystemShelf() }
                val tail = shelves.filterNot { it.isSystemShelf() }.toMutableList()
                val from = tail.indexOf(shelf)
                val to = from + dir
                if (from >= 0 && to in tail.indices) {
                    tail.add(to, tail.removeAt(from))
                    val reordered = head + tail
                    shelves = reordered
                    ioScope.launch {
                        provider.reorderShelves(reordered)
                        reloadMeta()
                    }
                }
            },
        )
    }
    if (bulkDeleteOpen) {
        BulkDeleteSheet(
            selectedCount = selection.count,
            onClose = { bulkDeleteOpen = false },
            onConfirm = {
                bulkDeleteOpen = false
                runBulk(BulkAction.Delete) { urls ->
                    provider.deleteBooks(urls)
                }
            },
        )
    }
    if (bulkMoveOpen) {
        BulkMoveShelfSheet(
            shelves = shelves,
            selectedCount = selection.count,
            onClose = { bulkMoveOpen = false },
            onPick = { target ->
                bulkMoveOpen = false
                runBulk(BulkAction.Move) { provider.moveBooks(it, target) }
            },
        )
    }
}

// Loading skeleton in the final geometry: resume bar + cover grid slots, so
// first paint never jumps when the single data commit lands. The resume slot
// is drawn only while that card is actually on, or the grid would shift up.
@Composable
private fun LibrarySkeleton(columns: Int, showResume: Boolean) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (showResume) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = miruCardSurface(),
                border = miruCardBorder(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(MiruSpace.M),
                ) {
                    SkeletonBox(width = 48.dp, height = 68.dp, corner = MiruRadius.Cover)
                    Spacer(modifier = Modifier.width(MiruSpace.M))
                    Column(modifier = Modifier.weight(1f)) {
                        SkeletonBar(modifier = Modifier.fillMaxWidth(0.6f))
                        Spacer(modifier = Modifier.height(MiruSpace.S))
                        SkeletonBar(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
        SkeletonCoverGrid(columns = columns)
    }
}

@Composable
private fun LibraryPageError(message: String, onRetry: () -> Unit) {
    MiruCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = MiruSpace.M),
        contentPadding = PaddingValues(MiruSpace.Xl),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            MiruButton(
                onClick = onRetry,
                style = MiruButtonStyle.Secondary,
                modifier = Modifier.padding(top = MiruSpace.M),
            ) {
                Text(text = stringResource(R.string.lib_retry))
            }
        }
    }
}

@Composable
private fun LibraryPagerFooter(loading: Boolean, error: Boolean, onRetry: () -> Unit) {
    val largeText = isLargeText()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = MiruSpace.M),
    ) {
        when {
            loading -> CircularProgressIndicator(
                strokeWidth = 2.dp,
                color = LocalMiruExtraColors.current.accent,
                modifier = Modifier.size(18.dp),
            )
            error -> MiruCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(
                    horizontal = MiruSpace.L,
                    vertical = MiruSpace.S,
                ),
            ) {
                if (largeText) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(MiruSpace.S),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.lib_page_more_error),
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalMiruExtraColors.current.muted,
                        )
                        MiruButton(
                            onClick = onRetry,
                            style = MiruButtonStyle.Secondary,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.lib_retry))
                        }
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.lib_page_more_error),
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalMiruExtraColors.current.muted,
                            modifier = Modifier.weight(1f),
                        )
                        Box(modifier = Modifier.width(IntrinsicSize.Max)) {
                            MiruCompactButton(
                                label = stringResource(R.string.lib_retry),
                                onClick = onRetry,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SkeletonCoverGrid(columns: Int) {
    repeat(2) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = MiruSpace.Xs),
            horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
        ) {
            repeat(columns) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .aspectRatio(1 / 1.45f)
                        .clip(RoundedCornerShape(MiruRadius.Cover))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                )
            }
        }
    }
}

private data class MiniChip(
    val id: String,
    val label: String,
    val selected: Boolean,
    val onClick: () -> Unit,
)

// One chip language with the shelf strip above (FilterChip everywhere).
@Composable
private fun MiniFilters(
    sources: Set<String>,
    genres: Set<String>,
    layout: LayoutMode,
    sort: LibrarySort,
    sortDir: SortDirection,
    sortEnabled: Boolean,
    onSource: () -> Unit,
    onGenres: () -> Unit,
    onLayout: () -> Unit,
    onSort: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val allLabel = stringResource(R.string.lib_all)
    val sourceLabel = if (sources.isEmpty()) {
        allLabel
    } else {
        stringResource(R.string.lib_picked_fmt, sources.size)
    }
    val genresLabel = if (genres.isEmpty()) {
        allLabel
    } else {
        stringResource(R.string.lib_picked_fmt, genres.size)
    }
    val sortLabel = sort.label()
    val layoutLabel = if (layout == LayoutMode.Grid) {
        stringResource(R.string.lib_layout_grid)
    } else {
        stringResource(R.string.lib_layout_list)
    }
    val minis = listOfNotNull(
        MiniChip(
            id = "source",
            label = stringResource(R.string.lib_chip_source_fmt, sourceLabel),
            selected = sources.isNotEmpty(),
            onClick = onSource,
        ),
        MiniChip(
            id = "genres",
            label = stringResource(R.string.lib_chip_genres_fmt, genresLabel),
            selected = genres.isNotEmpty(),
            onClick = onGenres,
        ),
        MiniChip(
            id = "layout",
            label = layoutLabel,
            selected = false,
            onClick = onLayout,
        ),
        if (sortEnabled) {
            MiniChip(
                id = "sort",
                label = stringResource(
                    R.string.lib_chip_sort_fmt,
                    sortLabel,
                    sortDir.arrow(),
                ),
                selected = false,
                onClick = onSort,
            )
        } else {
            null
        },
    )
    // Four separate pills straight on the photo — each chip draws its own
    // ghost backing, no shared box; classic chips keep their look. The row
    // itself adds NO horizontal padding: the LazyColumn item inset (16dp)
    // already puts chips on the same left grid line as the cards/resume bar,
    // giving a symmetric start→end rhythm. Side inset follows the same rule.
    ChipRail(modifier = modifier) {
        items(minis, key = { it.id }) { item ->
            MiruFilterChip(
                selected = item.selected,
                onClick = item.onClick,
                label = item.label,
            )
        }
    }
}

@Composable
private fun LibrarySort.label(): String = stringResource(
    when (this) {
        LibrarySort.LastRead -> R.string.lib_sort_last_read
        LibrarySort.Title -> R.string.lib_sort_name
        LibrarySort.Unread -> R.string.lib_sort_unread
        LibrarySort.LastUpdate -> R.string.lib_sort_updated
        LibrarySort.Added -> R.string.lib_sort_added
    },
)

private fun SortDirection.arrow(): String = when (this) {
    SortDirection.Asc -> "↑"
    SortDirection.Desc -> "↓"
}

private fun SortDirection.flip(): SortDirection = when (this) {
    SortDirection.Asc -> SortDirection.Desc
    SortDirection.Desc -> SortDirection.Asc
}

// Big filter sheet. Filters (sort, sources, genres, type) stay a draft until
// Apply; appearance settings (layout, columns, card style) apply immediately
// (FR-035 / 6.3). Close discards the filter draft.
@Composable
private fun FilterSheet(
    sort: LibrarySort,
    sortDir: SortDirection,
    sortEnabled: Boolean,
    selSources: Set<String>,
    sources: List<String>,
    genres: Set<String>,
    allGenres: List<LibraryGenreFacet>,
    type: ContentType?,
    layout: LayoutMode,
    columns: Int,
    cardStyle: CardStyle,
    sourceLabel: (String) -> String,
    onClose: () -> Unit,
    onSort: (LibrarySort, SortDirection) -> Unit,
    onSources: (Set<String>) -> Unit,
    onGenres: (Set<String>) -> Unit,
    onType: (ContentType?) -> Unit,
    onLayout: (LayoutMode) -> Unit,
    onColumns: (Int) -> Unit,
    onCardStyle: (CardStyle) -> Unit,
) {
    var draftSort by remember { mutableStateOf(sort) }
    var draftSortDir by remember { mutableStateOf(sortDir) }
    var draftSources by remember { mutableStateOf(selSources) }
    var draftGenres by remember { mutableStateOf(genres) }
    var draftType by remember { mutableStateOf(type) }
    AppBottomSheet(
        title = stringResource(R.string.lib_filter_title),
        description = stringResource(R.string.lib_filter_desc),
        onClose = onClose,
        headerAction = {
            SheetHeaderAction(
                label = stringResource(R.string.lib_filter_reset),
                enabled = draftSources.isNotEmpty() || draftGenres.isNotEmpty() ||
                    draftType != null ||
                    draftSort != LibrarySort.LastRead ||
                    draftSortDir != SortDirection.Desc,
                onClick = {
                    draftSort = LibrarySort.LastRead
                    draftSortDir = SortDirection.Desc
                    draftSources = emptySet()
                    draftGenres = emptySet()
                    draftType = null
                },
            )
        },
        doneLabel = stringResource(R.string.finder_apply),
        onDone = {
            onSort(draftSort, draftSortDir)
            onSources(draftSources)
            onGenres(draftGenres)
            onType(draftType)
            onClose()
        },
        // 55% body keeps the visible surface (handle + margins + 200% footer)
        // at/under 70%; content still scrolls.
        maxHeightFraction = 0.55f,
    ) {
        if (sortEnabled) {
            SheetSection(title = stringResource(R.string.lib_section_sort)) {
                SortOptions(sort = draftSort, sortDir = draftSortDir) { option ->
                    if (option == draftSort) {
                        draftSortDir = draftSortDir.flip()
                    } else {
                        draftSort = option
                        draftSortDir = option.defaultDirection()
                    }
                }
            }
        }
        SheetSection(title = stringResource(R.string.lib_section_source), initiallyExpanded = false) {
            SourcesOptions(
                selected = draftSources,
                all = sources,
                onToggle = {
                    draftSources = if (it in draftSources) draftSources - it else draftSources + it
                },
                onClearAll = { draftSources = emptySet() },
                sourceLabel = sourceLabel,
            )
        }
        SheetSection(title = stringResource(R.string.lib_section_genres), initiallyExpanded = false) {
            GenresOptions(
                selected = draftGenres,
                all = allGenres,
                onToggle = {
                    draftGenres = if (it in draftGenres) draftGenres - it else draftGenres + it
                },
                onClearAll = { draftGenres = emptySet() },
            )
        }
        SheetSection(title = stringResource(R.string.lib_section_type), initiallyExpanded = false) {
            TypeOptions(type = draftType) { draftType = it }
        }
        SheetSection(title = stringResource(R.string.lib_section_grid), initiallyExpanded = false) {
            Text(
                text = stringResource(R.string.lib_columns_fmt, columns),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            MiruSlider(
                value = columns.toFloat(),
                onValueChange = { onColumns(it.roundToInt().coerceIn(2, 6)) },
                valueRange = 2f..6f,
                steps = 3,
                contentDescription = stringResource(R.string.lib_columns_fmt, columns),
            )
            LayoutOptions(layout = layout) {
                onLayout(it)
                // C lives in list mode only: entering List pins C, leaving
                // List restores a grid card (never C as a grid card).
                onCardStyle(
                    if (it == LayoutMode.List) {
                        CardStyle.Horizontal
                    } else if (cardStyle == CardStyle.Horizontal) {
                        CardStyle.Mat
                    } else {
                        cardStyle
                    },
                )
            }
        }
        // Appearance, so it applies at once like Grid/Cards and stays outside
        // the filter draft Reset. Before Cards on purpose: the card style is
        // the rarest control here and may sit below the fold, this one may not.
        SheetSection(title = stringResource(R.string.lib_section_continue), initiallyExpanded = false) {
            SettingsSwitchRow(
                title = stringResource(R.string.lib_continue_card_show),
                subtitle = stringResource(R.string.lib_continue_card_hint),
                checked = AppSettings.libraryShowContinue,
                onChange = { AppSettings.libraryShowContinue = it },
                horizontalPadding = 0.dp,
            )
        }
        SheetSection(title = stringResource(R.string.lib_section_cards), initiallyExpanded = false) {
            if (layout == LayoutMode.Grid) {
                CardStylePicker(
                    current = if (cardStyle == CardStyle.Horizontal) CardStyle.Mat else cardStyle,
                    onSelect = onCardStyle,
                )
            } else {
                Text(
                    text = stringResource(R.string.lib_list_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalMiruExtraColors.current.muted,
                )
            }
        }
    }
}

// Sort options use the same selected chip language as Grid/CARDS: the
// chosen chip is accent-filled and carries the direction arrow; tapping it
// again flips direction. No separate check mark or lookalike rows.
@Composable
private fun SortOptions(
    sort: LibrarySort,
    sortDir: SortDirection,
    onSort: (LibrarySort) -> Unit,
) {
    Column {
        MiruChipFlow {
            LibrarySort.entries.forEach { option ->
                val selected = sort == option
                MiruFilterChip(
                    selected = selected,
                    onClick = { onSort(option) },
                    label = option.label() + if (selected) " ${sortDir.arrow()}" else "",
                )
            }
        }
        Text(
            text = stringResource(R.string.lib_tap_flip),
            style = MaterialTheme.typography.bodySmall,
            color = LocalMiruExtraColors.current.muted,
            modifier = Modifier.padding(top = MiruSpace.S),
        )
    }
}

@Composable
private fun GenresOptions(
    selected: Set<String>,
    all: List<LibraryGenreFacet>,
    onToggle: (String) -> Unit,
    onClearAll: () -> Unit,
) {
    // The list is long (hundreds of facet names), so it keeps the shared
    // searchable group instead of a wall of chips. The chip id is the
    // genre key, the label the chosen spelling. "All" is not a genre: it rides
    // the group's leading slot, so it stays first and survives the search.
    FilterChipGroup(
        options = all.map { ChipOption(id = it.key, label = it.label) },
        selected = selected,
        onToggle = onToggle,
        leading = {
            MiruFilterChip(
                selected = selected.isEmpty(),
                onClick = onClearAll,
                label = stringResource(R.string.lib_all),
            )
        },
    )
}

@Composable
private fun SourcesOptions(
    selected: Set<String>,
    all: List<String>,
    onToggle: (String) -> Unit,
    onClearAll: () -> Unit,
    sourceLabel: (String) -> String,
) {
    MiruChipFlow {
        MiruFilterChip(
            selected = selected.isEmpty(),
            onClick = onClearAll,
            label = stringResource(R.string.lib_all),
        )
        all.forEach { source ->
            MiruFilterChip(
                selected = source in selected,
                onClick = { onToggle(source) },
                label = sourceLabel(source),
            )
        }
    }
}

// Single-select sets speak chips (the app's one chip language), not boxes.
@Composable
private fun TypeOptions(type: ContentType?, onType: (ContentType?) -> Unit) {
    val options = listOf(null) + ContentType.entries
    MiruChipFlow {
        options.forEach { option ->
            MiruFilterChip(
                selected = type == option,
                onClick = { onType(option) },
                label = option?.typeLabel() ?: stringResource(R.string.lib_all_types),
            )
        }
    }
}

@Composable
private fun LayoutOptions(layout: LayoutMode, onLayout: (LayoutMode) -> Unit) {
    MiruChipFlow {
        LayoutMode.entries.forEach { option ->
            MiruFilterChip(
                selected = layout == option,
                onClick = { onLayout(option) },
                label = option.layoutLabel(),
            )
        }
    }
}

@Composable
private fun ContentType.typeLabel(): String = stringResource(
    when (this) {
        ContentType.Novel -> R.string.type_novel
        ContentType.Manga -> R.string.type_manga
        ContentType.Video -> R.string.type_video
        ContentType.Audio -> R.string.type_audio
    },
)

@Composable
private fun LayoutMode.layoutLabel(): String = stringResource(
    when (this) {
        LayoutMode.Grid -> R.string.lib_layout_grid
        LayoutMode.List -> R.string.lib_layout_list
    },
)

// Floating "back to top" control: the shared 48dp hit box / 40dp plate.
@Composable
private fun ScrollToTopButton(onClick: () -> Unit) {
    MiruRoundIconButton(
        icon = Icons.Filled.KeyboardArrowUp,
        contentDescription = stringResource(R.string.lib_cd_scroll_top),
        onClick = onClick,
    )
}

// shortcut: LazyListState exposes no pixel scroll position, so "more than one
// viewport" is approximated by the number of items that fit on screen.
internal fun shouldShowScrollToTop(
    firstVisibleItemIndex: Int,
    visibleItemCount: Int,
): Boolean = visibleItemCount > 0 && firstVisibleItemIndex >= visibleItemCount

// The rows that were on screen before a book page must be re-read before the
// saved index exists again: the pager holds one book per grid line, and the
// saved index also counts the header items above the grid.
internal fun restorePageCount(
    firstVisibleIndex: Int?,
    columns: Int,
    pageSize: Int = LibraryPageSize,
    maxPages: Int = MaxReloadPages,
): Int {
    if (firstVisibleIndex == null || firstVisibleIndex <= 0) return 1
    val books = firstVisibleIndex.toLong() * columns.coerceAtLeast(1)
    return ((books + pageSize - 1) / pageSize).toInt().coerceIn(1, maxPages)
}

// A restore needs the saved row back on screen: rows exist now, and either the
// pages under the row are loaded or the pager has nothing more to give (a
// shrunken library then restores as close as its last row).
internal fun scrollRestoreReady(
    savedIndex: Int,
    rows: Int,
    pagesLoaded: Int,
    hasMore: Boolean,
    columns: Int,
    moreError: Boolean = false,
): Boolean = rows > 0 &&
    (pagesLoaded >= restorePageCount(savedIndex, columns) || !hasMore || moreError)

internal fun libraryActiveFilterCount(
    sources: Set<String>,
    genres: Set<String>,
    type: ContentType?,
    sort: LibrarySort,
    sortDir: SortDirection,
    sortEnabled: Boolean,
): Int = sources.size +
    genres.size +
    (if (type != null) 1 else 0) +
    (if (sortEnabled && (sort != LibrarySort.LastRead || sortDir != SortDirection.Desc)) 1 else 0)

internal fun clampRestoreIndex(savedIndex: Int, totalItems: Int): Int =
    if (totalItems <= 0) 0 else savedIndex.coerceIn(0, totalItems - 1)

internal data class LibraryScrollSignature(
    val listShape: String,
    val filterKey: String,
)

// Smooth only while the whole trip is about one viewport: any longer and the
// animation would compose every intermediate pager page instead of snapping.
internal fun shouldAnimateScrollToTop(
    firstVisibleItemIndex: Int,
    visibleItemCount: Int,
): Boolean = visibleItemCount > 0 && firstVisibleItemIndex <= visibleItemCount

// A pinned sticky header is prepended to visibleItemsInfo. Count only rows
// from firstVisibleItemIndex on, otherwise the header row inflates the
// viewport size and the threshold is never reached.
internal fun scrollingItemCount(
    visibleIndices: List<Int>,
    firstVisibleItemIndex: Int,
): Int = visibleIndices.count { it >= firstVisibleItemIndex }

