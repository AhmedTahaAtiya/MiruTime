@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.mirutime.app.features.finder.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mirutime.app.R
import dev.mirutime.app.core.catalogBookKey
import dev.mirutime.app.core.buildPluginErrorReport
import dev.mirutime.app.core.PluginRequestException
import dev.mirutime.uikit.CoverInset
import dev.mirutime.uikit.ChipOption
import dev.mirutime.uikit.ChipRow
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.LocalMiruOnImage
import dev.mirutime.uikit.MiruActionRow
import dev.mirutime.uikit.MiruButton
import dev.mirutime.uikit.MiruButtonStyle
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruSize
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.app.design.components.BookCover
import dev.mirutime.app.design.components.PluginErrorState
import dev.mirutime.app.design.components.toMiruBadge
import dev.mirutime.uikit.MiruCard
import dev.mirutime.uikit.MiruContentKind
import dev.mirutime.uikit.MiruRoundIconButton
import dev.mirutime.uikit.MiruSearchBar
import dev.mirutime.app.features.book.data.MembershipResult
import dev.mirutime.app.features.finder.data.CatalogSessionRegistry
import dev.mirutime.app.features.finder.data.FinderDataProvider
import dev.mirutime.app.features.finder.data.FinderSearchCache
import dev.mirutime.app.features.finder.data.OpdsCatalogSession
import dev.mirutime.app.features.finder.data.CatalogCoverMemory
import dev.mirutime.app.features.finder.domain.CatalogBook
import dev.mirutime.app.features.finder.domain.CatalogFilters
import dev.mirutime.app.features.finder.domain.LocalSources
import dev.mirutime.app.features.finder.domain.OpdsSources
import dev.mirutime.app.features.finder.domain.PluginFilter
import dev.mirutime.app.features.finder.domain.shouldShowSearchLanguageHint
import dev.mirutime.app.features.finder.domain.isWebUrl
import dev.mirutime.app.features.finder.domain.pluginActiveFilterCount
import dev.mirutime.app.features.finder.domain.SearchHistoryRules
import dev.mirutime.app.di.ReaderGraph
import dev.mirutime.app.features.library.domain.CardStyle
import dev.mirutime.app.features.library.domain.ContentType
import dev.mirutime.app.features.library.domain.LibraryBook
import dev.mirutime.app.features.library.ui.LibraryCard
import dev.mirutime.app.features.translation.data.TitleTranslationJob
import dev.mirutime.app.features.translation.data.TitleSurface
import dev.mirutime.app.features.translation.data.metadataConfigFor
import dev.mirutime.app.features.translation.data.translationPresentationFor
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.core.api.MiruError
import dev.mirutime.core.api.Outcome
import dev.mirutime.core.api.PluginError
import dev.mirutime.core.log.MiruLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.random.Random

// Catalogue of ONE source: a 2-column grid with
// auto-pagination, a search bar on top that opens the single search+filters
// sheet, and the three footers (spinner / no results / no more) plus the
// error state (Reload / Copy). Long-press on a tile adds or removes the book
// from the library with a toast; the cover badge shows what is already there.
@Composable
internal fun SourceCatalogScreen(
    sourceId: String,
    contentPadding: PaddingValues,
    provider: FinderDataProvider,
    // Process-wide paging sessions; a visit keeps loading after the screen goes
    // away, which is what makes "open a book and come back" instant.
    sessions: CatalogSessionRegistry,
    readerGraph: ReaderGraph,
    // Installed plugin display name for the report; null means id only.
    sourceName: String? = null,
    onBookOpen: (String) -> Unit = {},
    // Opens the installed plugin's website in the in-app browser.
    onSiteOpen: (String) -> Unit = {},
    // Fired once per committed membership write so the shell can drop cached
    // snapshots and bump its data revision (library counts/badges).
    onLibraryChanged: () -> Unit = {},
    // Exposes the screen's internal back (OPDS feed stack) to the shell header.
    onBackAction: ((() -> Unit)?) -> Unit = {},
    // Exposes the catalogue reload to the shell header.
    onRefreshAction: ((() -> Unit)?) -> Unit = {},
    // Query carried over from the global search ("open this catalogue").
    initialQuery: String = "",
    // Solve a CF challenge for the request that failed, then retry. Supplied
    // by the shell (it owns the solver); null hides the action.
    onSolveCf: (suspend (PluginError.CfChallengeRequired) -> Boolean)? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val isLocal = LocalSources.isLocal(sourceId)
    // OPDS catalogs ride the same screen as plugins but are not plugins: they
    // navigate feeds (sections/facets/sort/search) instead of filtering one
    // listing, and the server order is authoritative.
    val isOpds = OpdsSources.catalogIdOf(sourceId) != null
    val siteUrl = if (isLocal) "" else provider.baseUrl(sourceId).trim()
    // Plugin genres are meaningless for a folder scan: a local source offers
    // its real formats only. Plugin sources have no app-owned genre list at
    // all — their filter chips come from the plugin schema.
    val genreOptions = remember(sourceId) {
        if (isLocal) localCatalogFormats(sourceId) else emptyList()
    }

    // The text field stays instant (`input`); `filters.query` is the APPLIED
    // query and only moves after the debounce window.
    // Applied filters survive the book round-trip (rememberSaveable is restored
    // per back-stack entry), so returning keeps the filtered results instead of
    // resetting to the default listing (FR-077). OPDS persists nothing here: a
    // query never becomes a filter, the open feed lives in the session.
    val filtersState = if (isOpds) {
        remember(sourceId, initialQuery) { mutableStateOf(CatalogFilters(query = initialQuery)) }
    } else {
        rememberSaveable(sourceId, initialQuery, stateSaver = CatalogFiltersSaver) {
            mutableStateOf(CatalogFilters(query = initialQuery))
        }
    }
    var filters by filtersState
    // The field follows the applied/restored query, so returning from a book
    // shows the typed query that produced the results, not just the route query.
    var input by rememberSaveable(sourceId, initialQuery) { mutableStateOf(filters.query) }
    // Which filters this back-stack entry last showed: null on a fresh open,
    // restored equal to [filters] on a return from a book. A different value
    // means the user changed the list, so it starts from the top.
    var visitedFilters by rememberSaveable(
        sourceId,
        initialQuery,
        stateSaver = CatalogFiltersVisitSaver,
    ) { mutableStateOf<CatalogFilters?>(null) }
    val debouncer = remember(sourceId, initialQuery) {
        CatalogQueryDebouncer(
            scope = scope,
            onApply = { text ->
                if (filters.query != text) filters = filters.copy(query = text)
            },
        )
    }
    // Leaving the screen drops a pending typed query: no late provider call.
    DisposableEffect(debouncer) {
        onDispose { debouncer.cancel() }
    }
    // The session owns paging beyond the composition: opening a book does not
    // cancel the page that is already in flight.
    val session = remember(sourceId, filters) { sessions.get(sourceId, filters) }
    // Feed navigation is the only thing an OPDS session adds to the contract.
    val opdsSession = session as? OpdsCatalogSession
    // True while the visible layer is a search result, so clearing the field
    // returns to the feed the search was run from instead of popping a section.
    var opdsSearchLayer by remember(sourceId) { mutableStateOf(false) }
    val pageState by session.state.collectAsState()
    val books = pageState.books
    val loading = pageState.loading
    val hasMore = pageState.hasMore
    val error = pageState.error
    val pluginFailure = pageState.failure
    val gridState = rememberLazyGridState()
    var reloadTick by remember(sourceId) { mutableIntStateOf(0) }
    var scrollRestored by remember(sourceId, filters) { mutableStateOf(false) }
    var lastFeedDepth by remember(sourceId, filters) {
        mutableIntStateOf(pageState.feedDepth)
    }
    var sheetOpen by remember(sourceId) { mutableStateOf(false) }
    var foldersOpen by remember(sourceId) { mutableStateOf(false) }
    var history by remember(sourceId) { mutableStateOf(AppSettings.searchHistoryFor(sourceId)) }
    var presets by remember(sourceId) { mutableStateOf(provider.presets(sourceId)) }
    // Plugin-declared filters are loaded ONCE per source (the provider caches
    // and invalidates on install/reset); a source change resets all of this.
    var schema by remember(sourceId) { mutableStateOf(emptyList<PluginFilter>()) }
    var schemaLoading by remember(sourceId) { mutableStateOf(!isLocal) }
    var schemaError by remember(sourceId) { mutableStateOf<String?>(null) }
    var schemaTick by remember(sourceId) { mutableIntStateOf(0) }
    // Plugin-declared search_filters capability + language for the sheet hint.
    var searchFiltersSupported by remember(sourceId) { mutableStateOf(false) }
    var sourceLanguage by remember(sourceId) { mutableStateOf<String?>(null) }
    // Per-URL in-flight guard: a second long-press while the write runs would
    // race the same row, so it is ignored until the first one settles.
    var membershipPending by remember(sourceId) { mutableStateOf<Set<String>>(emptySet()) }
    // Catalogue rows are not persisted: a repaired cover URL lives here so a
    // disposed tile reopens with the fixed art instead of the failed one.
    val coverFixes = remember(sourceId) { mutableStateMapOf<String, String>() }
    // The session survives navigation; only the screen's activation changes.
    LaunchedEffect(session) {
        session.activate()
        session.ensureLoaded()
    }
    val opdsHeaderCount = if (isOpds) {
        pageState.sections.size +
            pageState.facets.count { it.options.isNotEmpty() } +
            (if (pageState.sortOptions.isNotEmpty()) 1 else 0)
    } else {
        0
    }
    val currentOpdsHeaderCount by rememberUpdatedState(opdsHeaderCount)
    // Current grid anchor, saved before a list replacement, an OPDS feed step
    // or leaving the screen, so the same book comes back into view.
    val saveCurrentScroll: () -> Unit = {
        val loaded = session.state.value.books
        session.saveScroll(
            loaded.getOrNull(bookIndexFromGridIndex(gridState.firstVisibleItemIndex, currentOpdsHeaderCount))?.bookUrl,
            gridState.firstVisibleItemScrollOffset,
        )
    }
    DisposableEffect(session) {
        onDispose {
            saveCurrentScroll()
            session.deactivate()
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(session, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> session.activate()
                Lifecycle.Event.ON_STOP -> session.deactivate()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Restore the position that belonged to this visit before a return, or
    // start a fresh visit / changed list at the top. An OPDS push or back step
    // restores the target layer's own saved anchor.
    LaunchedEffect(
        session,
        books.size,
        scrollRestored,
        loading,
        opdsHeaderCount,
        pageState.feedDepth,
        pageState.sectionsOnly,
    ) {
        if (!scrollRestored) {
            if (visitedFilters != filters) {
                session.clearScroll()
                gridState.scrollToItem(0)
                visitedFilters = filters
                lastFeedDepth = pageState.feedDepth
                scrollRestored = true
            } else if (books.isNotEmpty() || !loading) {
                val index = session.scrollIndex(books)
                if (index > 0) {
                    gridState.scrollToItem(
                        gridIndexForBookIndex(index, opdsHeaderCount),
                        session.scrollOffset(),
                    )
                }
                lastFeedDepth = pageState.feedDepth
                scrollRestored = true
            }
        } else if (isOpds && pageState.feedDepth != lastFeedDepth) {
            val index = session.scrollIndex(books)
            if (index > 0) {
                gridState.scrollToItem(
                    gridIndexForBookIndex(index, opdsHeaderCount),
                    session.scrollOffset(),
                )
            } else {
                gridState.scrollToItem(0)
            }
            lastFeedDepth = pageState.feedDepth
        }
    }

    // Membership is DB truth, not feed data: re-read it for the cards already
    // loaded whenever this screen is entered, so a write made elsewhere (book
    // page, another catalogue, a library delete) is never shown stale. One
    // batch read, in place, no page refetch. OPDS membership is feed-scoped
    // and stays with its own loader.
    LaunchedEffect(session) {
        if (isOpds) return@LaunchedEffect
        val loaded = session.state.value.books
        if (loaded.isEmpty()) return@LaunchedEffect
        // A page that lands during the read carries its own badges from the
        // provider: only the cards in this snapshot are rewritten.
        val keys = loaded.mapTo(HashSet()) { it.bookKey }
        val refreshed = provider.withMembership(loaded).associateBy { it.bookKey }
        session.updateBooks { books ->
            books.map { book -> if (book.bookKey in keys) refreshed[book.bookKey] ?: book else book }
        }
        MiruLog.d("finder", "event=catalog-badges books=${loaded.size}")
    }

    LaunchedEffect(sourceId) {
        searchFiltersSupported = provider.supportsSearchFilters(sourceId)
        sourceLanguage = provider.sourceLanguage(sourceId)
    }

    LaunchedEffect(sourceId, schemaTick) {
        if (isLocal) {
            schema = emptyList()
            schemaLoading = false
            schemaError = null
            return@LaunchedEffect
        }
        schemaLoading = true
        schemaError = null
        try {
            when (val result = provider.filterSchema(sourceId)) {
                is Outcome.Ok -> {
                    schema = result.value
                    // The schema is known now: re-read presets so a stale key
                    // is dropped and the summary counts plugin filters honestly.
                    presets = provider.presets(sourceId)
                }
                is Outcome.Err -> schemaError = pluginSchemaErrorMessage(
                    result.error,
                    sourceId,
                    sourceName,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            schemaError = e.message ?: e.toString()
        }
        schemaLoading = false
    }

    // A plugin may save the pick while it serves a filtered page and build the
    // defaults of getFilterList from it; the provider drops its cached schema
    // after such a page. Read it again once the page and the first schema read
    // are both in, so the sheet and its "changed from the default" check use
    // what the plugin reports now. A cache hit costs nothing, so this may run
    // after every finished load. A failed read keeps the schema on screen; the
    // first read owns the loading and error state.
    LaunchedEffect(sourceId, loading, schemaLoading) {
        if (isLocal || loading || schemaLoading || schemaError != null) return@LaunchedEffect
        val fresh = try {
            (provider.filterSchema(sourceId) as? Outcome.Ok)?.value
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (fresh != null && fresh != schema) schema = fresh
    }

    // Browser-style reload of a plugin source. It forgets what search and
    // filters left in memory (the other lists of this source, the filter
    // schema, the global-search snapshot) and asks the site again for the page
    // on screen, with its search and filters kept. Cookies, logins and plugin
    // preferences live in other stores and are not touched.
    val reloadSource: () -> Unit = {
        // One reload at a time: a second tap would queue another request on the
        // plugin, which serves a single call at a time. Read the live state, so a
        // second tap in the same frame cannot slip past the composed value.
        if (!session.state.value.loading) {
            MiruLog.event(
                "finder",
                "catalog-refresh",
                "source" to MiruLog.idHash(sourceId),
                "kind" to "plugin",
                "filters" to filters.pluginActiveFilterCount(schema),
            )
            FinderSearchCache.clear()
            sessions.invalidateSource(sourceId, keep = filters)
            provider.refreshSource(sourceId)
            schemaTick++
            reloadTick++
            session.refresh(force = true)
            session.clearScroll()
            // Page 1 replaces the list: the old offset would point into books
            // that no longer exist and clamp to the bottom of the new page.
            scope.launch { gridState.scrollToItem(0) }
        }
    }

    // OPDS and local catalogues reload the feed/folder they already show; no
    // caches and no filter schema sit behind them. Guarded the same way so a
    // tap during a load cannot stack a second call.
    val reloadOpds: () -> Unit = {
        if (!session.state.value.loading) {
            MiruLog.event(
                "finder",
                "catalog-refresh",
                "source" to MiruLog.idHash(sourceId),
                "kind" to "opds",
            )
            opdsSession?.refresh(force = true)
        }
    }
    val reloadLocal: () -> Unit = {
        if (!session.state.value.loading) {
            MiruLog.event(
                "finder",
                "catalog-refresh",
                "source" to MiruLog.idHash(sourceId),
                "kind" to "local",
            )
            reloadTick++
            session.refresh(force = true)
        }
    }

    // The screen owns no Scaffold: the shell header renders this reload for
    // every catalogue type, like it renders the OPDS back step. The updated
    // state keeps the hoisted lambda on the live one; the dispose clears it so
    // a stale screen cannot fire from another route.
    val headerReload = rememberUpdatedState(
        when {
            isOpds -> reloadOpds
            isLocal -> reloadLocal
            else -> reloadSource
        },
    )
    LaunchedEffect(isLocal, isOpds, sourceId) {
        onRefreshAction { headerReload.value() }
    }
    DisposableEffect(Unit) { onDispose { onRefreshAction(null) } }

    // Lazy backfill for entries the listing returned without any cover, the
    // NoveLA pattern: one source call per item, one at a time and staggered,
    // with the result landing in the reactive map read inside the tile. The
    // workers belong to the query generation, not to the list object: paging
    // and membership flips must not cancel them.
    val coverDone = remember(sourceId, filters, reloadTick) { mutableSetOf<String>() }
    val coverInflight = remember(sourceId, filters, reloadTick) { mutableSetOf<String>() }
    // One toast per page, not one per card.
    val coverToastPages = remember(sourceId, filters, reloadTick) { mutableSetOf<Int>() }
    LaunchedEffect(sourceId, filters, reloadTick) {
        // OPDS and local catalogues have no plugin call behind a card, so the
        // backfill would only produce nulls and a misleading toast.
        if (isLocal || isOpds) return@LaunchedEffect
        // One request at a time: the plugin serializes all calls on a single
        // Lua mutex, so two cover workers would starve paging and book opens.
        val gate = Semaphore(1)
        snapshotFlow {
            pageState.books to (pageState.active && !pageState.loading) to
                AppSettings.catalogCoverBackfill
        }.collect { (page, backfillEnabled) ->
            val (list, allowed) = page
            val urls = list.mapTo(HashSet()) { it.bookUrl }
            // A query change must forget both the repairs and the "already
            // asked" marks of URLs that left the result set.
            coverDone.retainAll(urls)
            coverFixes.keys.retainAll(urls)
            if (!allowed) return@collect
            // A cover resolved on an earlier visit comes back from the process
            // memory: the session keeps the coverless rows across navigation,
            // so the screen must not ask again for what it already knows.
            for (book in list) {
                if (book.coverUrl.isNullOrBlank() && book.bookUrl !in coverFixes) {
                    CatalogCoverMemory.cover(sourceId, book.bookUrl)
                        ?.let { coverFixes[book.bookUrl] = it }
                }
            }
            // Settings → Network: a source that lists no covers costs one
            // details call per card, so the switch stops the backfill entirely.
            if (!backfillEnabled) return@collect
            val pending = catalogBackfillPending(list) { url ->
                url in coverFixes ||
                    url in coverDone ||
                    CatalogCoverMemory.isMiss(sourceId, url)
            }
            if (pending == 0) return@collect
            if (coverToastPages.add(pageState.pagesLoaded)) {
                Toast.makeText(
                    context,
                    resources.getString(R.string.finder_cover_backfill_toast),
                    // LENGTH_LONG: the message names the switch that turns the
                    // backfill off, and LENGTH_SHORT is gone before it is read.
                    Toast.LENGTH_LONG,
                ).show()
            }
            list.forEach { book ->
                val url = book.bookUrl
                if (!book.coverUrl.isNullOrBlank()) return@forEach
                if (url in coverFixes || CatalogCoverMemory.isMiss(sourceId, url)) return@forEach
                if (url in coverDone || !coverInflight.add(url)) return@forEach
                launch {
                    try {
                        gate.withPermit {
                            delay(Random.nextLong(300L, 501L))
                            when (val fresh = provider.refreshCatalogCover(sourceId, url)) {
                                // Could not ask now (cooldown, source error):
                                // leave it unstored so a later visit retries.
                                null -> Unit
                                // The book exists and has no cover. Caching the
                                // miss is what stops a coverless source from
                                // re-asking its whole page on every visit.
                                "" -> CatalogCoverMemory.putMiss(sourceId, url)
                                else -> {
                                    CatalogCoverMemory.putCover(sourceId, url, fresh)
                                    coverFixes[url] = fresh
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A source hiccup is not a reason to kill the batch, but
                        // it must not vanish: type only, never the URL.
                        MiruLog.w(
                            "finder",
                            "catalog cover backfill failed source=${MiruLog.idHash(sourceId)} " +
                                "error=${e.javaClass.simpleName}",
                        )
                    } finally {
                        coverInflight.remove(url)
                        // Success and failure both count as done: a URL that
                        // yields no cover must not be re-fetched on every page.
                        coverDone.add(url)
                    }
                }
            }
        }
    }

    // Explicit target, optimistic flag, no page reload: the card flips now and
    // is reverted only when the data layer reports a real failure.
    fun toggleMembership(book: CatalogBook) {
        val key = book.bookKey
        val url = book.bookUrl
        if (key in membershipPending) return
        val target = !book.inLibrary
        membershipPending = membershipPending + key
        session.updateBook(url) { it.copy(inLibrary = target) }
        scope.launch {
            val result = try {
                provider.setInLibrary(key, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MembershipResult(success = false)
            }
            membershipPending = membershipPending - key
            if (result.success) {
                // The optimistic flip already carries the committed state; a
                // local add only clears the "not imported" mark.
                session.updateBook(url) {
                    it.copy(
                        inLibrary = target,
                        notImported = if (isLocal && target) false else it.notImported,
                    )
                }
                val message = when {
                    result.fileCleanupFailed -> R.string.book_library_cleanup_failed
                    target -> R.string.book_added_toast
                    else -> R.string.book_removed_toast
                }
                onLibraryChanged()
                Toast.makeText(context, resources.getString(message), Toast.LENGTH_SHORT).show()
            } else {
                session.updateBook(url) { it.copy(inLibrary = !target) }
                Toast.makeText(
                    context,
                    resources.getString(R.string.book_library_update_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // A plugin card opens its book page by URL. An OPDS card opens what the
    // entry already is: its library row when the provider says it is there,
    // otherwise the detail page, which owns the format pick and the add. No
    // download or import ever starts from the grid.
    fun openBook(book: CatalogBook) {
        session.deactivate()
        onBookOpen(book.libraryBookKey ?: book.bookKey)
    }

    val loadMore: () -> Unit = { session.requestNext() }

    // One retry path for both a typed plugin failure and a generic error.
    fun retryList() {
        // OPDS: the failed request is a feed of the current stack, not a query.
        if (isOpds) {
            session.retry()
            return
        }
        debouncer.cancel()
        if (input != filters.query) {
            // Flush a typed query: restart the list on it.
            filters = filters.copy(query = input)
        } else {
            session.retry()
        }
    }

    // OPDS navigation: every link the server sends is opened as the next feed.
    fun opdsGoBack() {
        saveCurrentScroll()
        // Leaving a search layer also drops the text that produced it, so the
        // field never looks like an active filter on a plain feed.
        if (opdsSearchLayer) input = ""
        opdsSearchLayer = false
        opdsSession?.goBack()
    }

    // System back walks the OPDS feed stack first; only the root leaves the screen.
    BackHandler(enabled = isOpds && pageState.canGoBack) { opdsGoBack() }
    // The shell header uses the same step, so there is one back affordance.
    val internalBack: (() -> Unit)? = if (isOpds && pageState.canGoBack) ::opdsGoBack else null
    LaunchedEffect(internalBack) { onBackAction(internalBack) }
    DisposableEffect(Unit) { onDispose { onBackAction(null) } }

    // Enter runs the typed text as a server search; an empty submit just closes
    // the search layer it opened.
    fun opdsSearch() {
        val text = input.trim()
        if (text.isEmpty()) {
            if (opdsSearchLayer) opdsGoBack()
            return
        }
        saveCurrentScroll()
        opdsSession?.search(text)
        opdsSearchLayer = true
    }

    // Auto-pagination: close to the end of the grid -> next page.
    val nearEnd by remember {
        derivedStateOf {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= info.totalItemsCount - 4
        }
    }
    LaunchedEffect(nearEnd, books.size, loading, error, pluginFailure) {
        if (nearEnd && books.isNotEmpty()) loadMore()
    }

    // One shared card style with the library/dashboard; C is list-only.
    val catalogStyle = AppSettings.cardStyle
        .takeIf { it != CardStyle.Horizontal } ?: CardStyle.Mat
    // Translated titles: the catalogue is where a NEW book is judged, so it
    // warms the same metadata cache as the library instead of leaving every
    // card in the source language. Same batch-per-config contract.
    val metadata by readerGraph.metadataTranslations.state.collectAsState()
    val metadataJobs by remember(books, isLocal) {
        derivedStateOf {
            if (isLocal) return@derivedStateOf emptyList()
            books.mapNotNull { book ->
                if (book.title.isBlank()) return@mapNotNull null
                val key = book.libraryBookKey ?: book.bookKey
                if (!translationPresentationFor(key).showsTitle(TitleSurface.Catalog)) {
                    return@mapNotNull null
                }
                metadataConfigFor(key)?.let { config ->
                    TitleTranslationJob(key, book.title, config)
                }
            }.distinctBy { it.bookKey }
        }
    }
    LaunchedEffect(metadataJobs) {
        readerGraph.metadataTranslations.hydrateTitles(metadataJobs)
        readerGraph.metadataTranslations.submitTitles(metadataJobs)
    }
    val metadataConfigs = remember(metadataJobs) {
        metadataJobs.associate { it.bookKey to it.config }
    }
    val translatedTitles = remember(books, metadata, metadataConfigs) {
        books.mapNotNull { book ->
            val key = book.libraryBookKey ?: book.bookKey
            metadata[key]
                ?.takeIf { it.config == metadataConfigs[key] }
                ?.title
                ?.let { key to it }
        }.toMap()
    }
    val fontScale = LocalDensity.current.fontScale
    val columns = if (fontScale >= 1.3f) 2 else AppSettings.gridColumns.coerceIn(2, 6)
    // Pinned search bar mirrors ManageExtensionsScreen: stays above the grid
    // while books scroll underneath.
    val showSearch = !isOpds || pageState.searchAvailable
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = contentPadding.calculateTopPadding()),
    ) {
        if (showSearch) {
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
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                ) {
                    MiruSearchBar(
                        value = input,
                        onValueChange = { text ->
                            if (isOpds) {
                                // OPDS: the field is a command, run on submit.
                                input = text
                            } else if (text.isEmpty()) {
                                // Clear button (and backspace-to-empty): apply now.
                                input = ""
                                debouncer.applyNow("")
                            } else {
                                input = text
                                debouncer.onInput(text, filters.query)
                            }
                        },
                        onClear = {
                            input = ""
                            if (isOpds) {
                                if (opdsSearchLayer) opdsGoBack()
                            } else {
                                debouncer.applyNow("")
                            }
                        },
                        placeholder = stringResource(R.string.finder_search_hint),
                        // IME Search is an explicit submit: apply now, drop timer.
                        onSearch = { if (isOpds) opdsSearch() else debouncer.applyNow(input) },
                        modifier = Modifier.weight(1f),
                    )
                    // OPDS keeps no app filters: the feed's own facets and
                    // sort links are the only controls it offers.
                    if (!isOpds) {
                        MiruRoundIconButton(
                            icon = Icons.Filled.Tune,
                            contentDescription = stringResource(R.string.finder_cd_filters),
                            onClick = { sheetOpen = true },
                            badgeCount = if (isLocal) {
                                filters.activeFilterCount
                            } else {
                                filters.pluginActiveFilterCount(schema)
                            },
                        )
                        // Local: open folder management; a folder change and
                        // the header reload both rescan the same catalogue.
                        if (isLocal) {
                            MiruRoundIconButton(
                                icon = Icons.Filled.Folder,
                                contentDescription = stringResource(R.string.finder_local_manage),
                                onClick = { foldersOpen = true },
                            )
                        } else if (siteUrl.isNotBlank()) {
                            // The plugin reload is in the shell header (see reloadSource).
                            MiruRoundIconButton(
                                icon = Icons.Outlined.Public,
                                contentDescription = stringResource(R.string.webview_open_site),
                                onClick = { onSiteOpen(siteUrl) },
                            )
                        }
                    }
                }
                // 69shuba searches GBK: the user must type Chinese.
                if (!isOpds && shouldShowSearchLanguageHint(sourceLanguage, input)) {
                    CatalogNotePlate(
                        contentPadding = PaddingValues(
                            horizontal = MiruSpace.M,
                            vertical = MiruSpace.Xs,
                        ),
                        modifier = Modifier.padding(top = MiruSpace.Xs),
                    ) {
                        Text(
                            text = stringResource(R.string.finder_search_language_hint_zh),
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalMiruExtraColors.current.muted,
                        )
                    }
                }
            }
        }
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(columns),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(
                start = MiruSize.ScreenPad,
                end = MiruSize.ScreenPad,
                top = MiruSpace.Xs,
                bottom = contentPadding.calculateBottomPadding() + MiruSpace.L,
            ),
            horizontalArrangement = Arrangement.spacedBy(MiruSpace.CardGap),
            verticalArrangement = Arrangement.spacedBy(MiruSpace.CardGap),
        ) {
        if (isOpds) {
            pageState.sections.forEachIndexed { index, section ->
                item(key = "section:$index", span = { GridItemSpan(maxLineSpan) }) {
                    MiruCard(contentPadding = PaddingValues(0.dp)) {
                        MiruActionRow(
                            icon = Icons.Filled.MenuBook,
                            title = section.title,
                            subtitle = section.subtitle.orEmpty(),
                            onClick = {
                                saveCurrentScroll()
                                opdsSearchLayer = false
                                opdsSession?.openSection(section.url)
                            },
                        )
                    }
                }
            }
            pageState.facets.forEachIndexed { index, group ->
                if (group.options.isNotEmpty()) {
                    item(key = "facet:$index", span = { GridItemSpan(maxLineSpan) }) {
                        CatalogNotePlate(
                            contentPadding = if (LocalMiruOnImage.current) {
                                PaddingValues(MiruSpace.M)
                            } else {
                                PaddingValues(0.dp)
                            },
                        ) {
                            Column {
                                Text(
                                    text = group.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = LocalMiruExtraColors.current.muted,
                                )
                                ChipRow(
                                    options = group.options.map { option ->
                                        ChipOption(
                                            id = option.href,
                                            label = option.count?.let { "${option.label} ($it)" }
                                                ?: option.label,
                                        )
                                    },
                                    selectedIds = group.options.filter { it.active }.map { it.href }.toSet(),
                                    onToggle = { href ->
                                        saveCurrentScroll()
                                        opdsSearchLayer = false
                                        opdsSession?.openFacet(href)
                                    },
                                    contentPadding = PaddingValues(0.dp),
                                    modifier = Modifier.padding(top = MiruSpace.Xs),
                                )
                            }
                        }
                    }
                }
            }
            if (pageState.sortOptions.isNotEmpty()) {
                item(key = "sort", span = { GridItemSpan(maxLineSpan) }) {
                    CatalogNotePlate(
                        contentPadding = if (LocalMiruOnImage.current) {
                            PaddingValues(MiruSpace.M)
                        } else {
                            PaddingValues(0.dp)
                        },
                    ) {
                        Column {
                            Text(
                                text = stringResource(R.string.opds_sort_label),
                                style = MaterialTheme.typography.bodySmall,
                                color = LocalMiruExtraColors.current.muted,
                            )
                            ChipRow(
                                options = pageState.sortOptions.map { ChipOption(it.href, it.label) },
                                selectedIds = pageState.sortOptions
                                    .filter { it.active }
                                    .map { it.href }
                                    .toSet(),
                                onToggle = { href ->
                                    saveCurrentScroll()
                                    opdsSearchLayer = false
                                    opdsSession?.openSort(href)
                                },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.padding(top = MiruSpace.Xs),
                            )
                        }
                    }
                }
            }
        }
        items(books, key = { catalogBookKey(it.bookUrl) }) { book ->
            val shown = coverFixes[book.bookUrl]?.let { book.copy(coverUrl = it) } ?: book
            if (isLocal) {
                LocalCatalogCard(
                    book = shown,
                    importing = false,
                    error = null,
                    onClick = { openBook(book) },
                    onLongClick = { toggleMembership(book) },
                    inLibrary = book.inLibrary,
                    kind = if (LocalSources.kindOf(sourceId) == "manga") {
                        MiruContentKind.Manga
                    } else {
                        MiruContentKind.Novel
                    },
                )
            } else {
                LibraryCard(
                    book = shown.toLibraryBook(
                        source = sourceId,
                        translatedTitle = translatedTitles[book.libraryBookKey ?: book.bookKey],
                    ),
                    style = catalogStyle,
                    compactInfo = true,
                    showTypeChip = false,
                    onOpen = { openBook(book) },
                    // A catalogue entry has no membership write: a long-press
                    // does exactly what a tap does.
                    onLongPress = { if (isOpds) openBook(book) else toggleMembership(book) },
                    membership = book.badge?.toMiruBadge(),
                    topRightBadge = shown.topRightBadge,
                    bottomRightBadge = shown.bottomRightBadge,
                    bottomLeftBadge = shown.bottomLeftBadge,
                    onRetry = {
                        provider.refreshCatalogCover(sourceId, book.bookUrl)?.also { fresh ->
                            if (fresh.isEmpty()) {
                                CatalogCoverMemory.putMiss(sourceId, book.bookUrl)
                            } else {
                                CatalogCoverMemory.putCover(sourceId, book.bookUrl, fresh)
                                coverFixes[book.bookUrl] = fresh
                            }
                        }
                    },
                    onForceRetry = {
                        provider.refreshCatalogCover(sourceId, book.bookUrl, force = true)?.also { fresh ->
                            if (fresh.isEmpty()) {
                                CatalogCoverMemory.putMiss(sourceId, book.bookUrl)
                            } else {
                                CatalogCoverMemory.putCover(sourceId, book.bookUrl, fresh)
                                coverFixes[book.bookUrl] = fresh
                            }
                        }
                    },
                    reloadKey = reloadTick,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        // Deliberately unkeyed: while the first page loads this is the only
        // item, so a stable key would become the LazyGrid scroll anchor and
        // pull the grid down to the footer once books are inserted above it.
        item(span = { GridItemSpan(maxLineSpan) }) {
            val failure = pluginFailure
            val message = error
            when {
                failure != null -> {
                    val report = failure.toReport(identity = siteUrl.ifBlank { sourceId })
                    val challenge = failure.error as? PluginError.CfChallengeRequired
                    val solve = onSolveCf
                    PluginErrorState(
                        title = report.title ?: stringResource(R.string.finder_error_title),
                        message = report.message.orEmpty(),
                        detailText = report.detailText,
                        reportText = report.reportText,
                        authUrl = report.authUrl,
                        authLabel = report.text.authHostPath,
                        onRetry = ::retryList,
                        onOpenAuth = report.authUrl
                            ?.takeIf(::isWebUrl)
                            ?.let { url -> { _: String -> onSiteOpen(url) } },
                        onSolveCf = if (challenge != null && solve != null) {
                            {
                                scope.launch {
                                    if (solve(challenge)) retryList()
                                }
                            }
                        } else {
                            null
                        },
                    )
                }
                message != null -> ErrorCard(
                    message = message,
                    onReload = ::retryList,
                    onCopy = {
                        clipboard.setText(AnnotatedString(message))
                        Toast.makeText(
                            context,
                            resources.getString(R.string.finder_error_copied),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
                loading -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (books.isEmpty()) 240.dp else 56.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        color = LocalMiruExtraColors.current.accent,
                        modifier = Modifier.size(28.dp),
                    )
                }
                books.isEmpty() -> when {
                    // A navigation feed: the sections above ARE the content, and
                    // there is no filter to reset.
                    pageState.sectionsOnly -> CatalogNotePlate(
                        contentPadding = PaddingValues(MiruSpace.M),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.opds_sections_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalMiruExtraColors.current.muted,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    isLocal && filters == CatalogFilters() && input.isBlank() ->
                        LocalCatalogEmptyState(onManageFolders = { foldersOpen = true })
                    else -> EmptyState(
                        canReset = filters != CatalogFilters(),
                        onReset = {
                            debouncer.cancel()
                            input = ""
                            filters = CatalogFilters()
                        },
                    )
                }
                !hasMore -> CatalogNotePlate(
                    contentPadding = PaddingValues(MiruSpace.M),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.finder_no_more),
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalMiruExtraColors.current.muted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
    }

    if (sheetOpen) {
        CatalogFilterSheet(
            // Seed the draft with the live text, not the not-yet-applied query,
            // so opening the sheet inside the debounce window keeps the typing.
            applied = filters.copy(query = input),
            // Local files have no plugin genres: offer the real formats only.
            genres = genreOptions,
            local = isLocal,
            schema = schema,
            schemaLoading = schemaLoading,
            schemaError = schemaError,
            searchFiltersSupported = searchFiltersSupported,
            language = sourceLanguage,
            onRetrySchema = { schemaTick++ },
            history = history,
            onRemoveHistory = { entry ->
                history = SearchHistoryRules.remove(history, entry)
                AppSettings.setSearchHistory(sourceId, history)
            },
            onClearHistory = {
                history = emptyList()
                AppSettings.setSearchHistory(sourceId, history)
            },
            presets = presets,
            onSavePreset = { preset ->
                provider.savePreset(sourceId, preset)
                presets = provider.presets(sourceId)
            },
            onDeletePreset = { name ->
                provider.deletePreset(sourceId, name)
                presets = provider.presets(sourceId)
            },
            onApply = { draft ->
                // Called by the sheet's Apply and by IME Search, which then close
                // it; the sheet's draft is local until this point.
                // A local source only understands format values; a preset or
                // an old plugin genre must not survive into an empty result.
                val applied = if (isLocal) {
                    draft.copy(genres = draft.genres.filter { it in genreOptions }.toSet())
                } else {
                    // Plugin sources have no fixed app genres/status; the sheet
                    // already wrote only schema-declared plugin values. A
                    // schema that finished loading empty clears stale preset
                    // values; while it is still loading they are preserved.
                    draft.copy(
                        genres = emptySet(),
                        ongoingOnly = false,
                        pluginValues = if (!schemaLoading && schemaError == null && schema.isEmpty()) {
                            emptyMap()
                        } else {
                            draft.pluginValues
                        },
                    )
                }
                if (applied.query != filters.query) {
                    history = SearchHistoryRules.push(history, applied.query)
                    AppSettings.setSearchHistory(sourceId, history)
                }
                // Apply is explicit: no debounce, even for the sheet's query.
                debouncer.cancel()
                input = applied.query
                if (filters != applied) filters = applied
            },
            onClose = { sheetOpen = false },
        )
    }

    if (isLocal && foldersOpen) {
        LocalFoldersSheet(
            kind = LocalSources.kindOf(sourceId),
            provider = provider,
            onClose = { foldersOpen = false },
            // Every folder change is a scan change: reload the live catalogue.
            onCatalogChanged = { reloadTick++; session.refresh(force = true) },
        )
    }
}

// Catalogue tile: 2:3 cover with an "In library" badge, 2-line title, one
// meta line (gold star + rating when the plugin has one, chapter count).
// Catalog entries carry only the listing fields; the shared library card
// takes the rest as neutral defaults (shelfId = "catalog", no reading state).
private fun CatalogBook.toLibraryBook(
    source: String,
    translatedTitle: String? = null,
): LibraryBook = LibraryBook(
    bookUrl = bookUrl,
    title = title,
    translatedTitle = translatedTitle,
    source = source,
    author = source,
    rating = rating,
    contentType = ContentType.Novel,
    totalChapters = chapters,
    readChapters = 0,
    hasUpdate = false,
    shelfId = "catalog",
    genres = genres,
    lastReadRank = 0,
    lastUpdateRank = 0,
    addedRank = 0,
    lastReadLabel = "",
    continueLabel = "",
    coverUrl = coverUrl,
)

@Composable
private fun CatalogNotePlate(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (LocalMiruOnImage.current) {
        MiruCard(contentPadding = contentPadding, modifier = modifier) { content() }
    } else {
        Box(modifier = modifier.padding(contentPadding)) { content() }
    }
}

@Composable
private fun EmptyState(canReset: Boolean, onReset: () -> Unit) {
    MiruCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.finder_no_results),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (canReset) {
            Spacer(modifier = Modifier.height(MiruSpace.M))
            MiruButton(
                onClick = onReset,
                style = MiruButtonStyle.Primary,
            ) {
                Text(text = stringResource(R.string.finder_reset_filters))
            }
        }
    }
}

@Composable
private fun ErrorCard(message: String, onReload: () -> Unit, onCopy: () -> Unit) {
    MiruCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.finder_error_title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = LocalMiruExtraColors.current.muted,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = MiruSpace.Xs),
        )
        Spacer(modifier = Modifier.height(MiruSpace.M))
        Row(horizontalArrangement = Arrangement.spacedBy(MiruSpace.S)) {
            MiruButton(
                onClick = onReload,
                style = MiruButtonStyle.Primary,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = stringResource(R.string.finder_error_reload),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            MiruButton(
                onClick = onCopy,
                style = MiruButtonStyle.Secondary,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = stringResource(R.string.finder_error_copy),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// Plugin-schema failures are technical diagnostics shown inside a sheet under
// a localized "could not load ..." title; the shared builder names the source,
// the operation and scheme+host+path, never the query. Used by the catalogue
// filter sheet (filters) and the plugin settings sheet (settings).
internal fun pluginSchemaErrorMessage(
    error: MiruError,
    sourceId: String,
    sourceName: String? = null,
    operation: String = "filters",
): String =
    buildPluginErrorReport(
        error = error as? PluginError,
        sourceId = sourceId,
        sourceName = sourceName,
        operation = operation,
    ).detailText

// Search is pinned outside the grid, so non-OPDS books start at index 0.
// OPDS feeds may still render sections, facets and sort rows above books.
internal fun bookIndexFromGridIndex(gridIndex: Int, headerCount: Int = 0): Int =
    (gridIndex - headerCount.coerceAtLeast(0)).coerceAtLeast(0)

internal fun gridIndexForBookIndex(bookIndex: Int, headerCount: Int = 0): Int =
    bookIndex.coerceAtLeast(0) + headerCount.coerceAtLeast(0)

// Cards the backfill still has to fetch: the listing gave no cover and nothing
// has resolved the URL yet (this screen's map or the process memory).
internal fun catalogBackfillPending(
    books: List<CatalogBook>,
    isResolved: (String) -> Boolean,
): Int = books.count { it.coverUrl.isNullOrBlank() && !isResolved(it.bookUrl) }
