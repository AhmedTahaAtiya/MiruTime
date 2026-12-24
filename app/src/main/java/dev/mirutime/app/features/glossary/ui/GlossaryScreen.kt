package dev.mirutime.app.features.glossary.ui

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.app.features.glossary.data.GlossaryCandidateScanner
import dev.mirutime.app.features.glossary.data.GlossaryImportExport
import dev.mirutime.app.features.library.data.resolveStoredCover
import dev.mirutime.app.features.reader.data.resolveUniqueBookId
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.translation.data.AndroidTermSegmenter
import dev.mirutime.app.features.translation.data.activeTranslationMode
import dev.mirutime.app.features.translation.ui.TitleItem
import dev.mirutime.app.features.translation.ui.rememberStoredBookTitles
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.GlossaryCandidateEntity
import dev.mirutime.data.library.GlossaryEntity
import dev.mirutime.data.library.GlossaryTermItem
import dev.mirutime.data.library.libraryBookKey
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.glossary.ShowOriginalMode
import dev.mirutime.glossary.TermCategory
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.isLlm
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruActionRow
import dev.mirutime.uikit.MiruButton
import dev.mirutime.uikit.MiruCard
import dev.mirutime.uikit.MiruCardType
import dev.mirutime.uikit.MiruChipFlow
import dev.mirutime.uikit.MiruCompactButton
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruIconButton
import dev.mirutime.uikit.MiruPad
import dev.mirutime.uikit.MiruRoundIconButton
import dev.mirutime.uikit.MiruRowDivider
import dev.mirutime.uikit.MiruSearchBar
import dev.mirutime.uikit.MiruSize
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.MiruTabPill
import dev.mirutime.uikit.MiruTag
import dev.mirutime.uikit.SettingsSwitchRow
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the screen draws, loaded in one pass on every glossary revision. */
private sealed interface GlossaryScreenState {
    data object Loading : GlossaryScreenState
    data object Failed : GlossaryScreenState
    data object Unavailable : GlossaryScreenState

    data class Ready(
        val glossary: GlossaryEntity,
        val targetLang: String,
        val own: List<GlossaryTermItem>,
        /** Terms the shared glossaries add to this book; only the count is shown. */
        val sharedCount: Int,
        val bookId: Long?,
        val enabledOverride: Boolean?,
        val showOriginal: ShowOriginalMode,
        /** Statistical queue of this book; empty for a shared glossary. */
        val candidates: List<GlossaryCandidateEntity> = emptyList(),
        /** A shared glossary names itself after its linked book when it has one. */
        val linkedBookTitle: String? = null,
        /** Library key of that book: the identity its stored titles are filed under. */
        val linkedBookKey: String? = null,
        val coverUrl: String? = null,
    ) : GlossaryScreenState
}

/**
 * The book glossary's two lists: terms the text already replaces, and the
 * queue a chapter scan leaves for review.
 */
private enum class GlossaryTab { TERMS, CANDIDATES }

private suspend fun loadGlossaryScreen(
    app: MiruApp,
    scope: GlossaryScope,
    bookUrl: String?,
    glossaryId: Long?,
    targetLanguage: String?,
    sourceLanguage: String?,
): GlossaryScreenState {
    val repo = app.glossaryRepository
    val requestedTarget = normalizedLanguage(targetLanguage)
        .ifEmpty { normalizedLanguage(AppSettings.globalTarget) }
    if (scope == GlossaryScope.GLOBAL) {
        val glossary = glossaryId?.let { id ->
            repo.glossaries().firstOrNull { it.glossaryId == id }
        } ?: return GlossaryScreenState.Unavailable
        val lang = normalizedLanguage(glossary.targetLanguage).ifEmpty { requestedTarget }
        val book = glossary.linkedBookUrl?.let { url -> app.libraryRepository.book(url) }
        return GlossaryScreenState.Ready(
            glossary = glossary,
            targetLang = lang,
            own = repo.termsForGlossary(glossary.glossaryId, lang),
            sharedCount = 0,
            bookId = null,
            enabledOverride = null,
            showOriginal = ShowOriginalMode.OFF,
            linkedBookTitle = book?.title,
            linkedBookKey = book?.let { libraryBookKey(it.installId, it.url) },
            coverUrl = book?.let { row -> resolveStoredCover(app.coverStore, row.bookId, row.coverUrl) },
        )
    }
    val bookId = resolveUniqueBookId(app.libraryRepository, bookUrl.orEmpty())
        ?: return GlossaryScreenState.Unavailable
    val glossary = repo.glossaryForBook(bookId) ?: repo.ensureBookGlossary(bookId, sourceLanguage)
    val settings = repo.bookSettings(bookId)
    return GlossaryScreenState.Ready(
        glossary = glossary,
        targetLang = requestedTarget,
        own = repo.termsForGlossary(glossary.glossaryId, requestedTarget),
        sharedCount = repo.buildEffectiveEntries(bookId, requestedTarget)
            .count { it.scope == GlossaryScope.GLOBAL },
        bookId = bookId,
        enabledOverride = settings?.enabledOverride,
        showOriginal = showOriginalModeOf(settings?.showOriginalMode),
        candidates = repo.candidates(bookId),
    )
}

/**
 * One term list for both scopes: a book's own terms, or a shared glossary's.
 * A tap on a row expands its editor in place, so reading the list and editing a
 * term stay on one screen; shared terms live on the hub's other tab and only
 * their count is reported here.
 */
@Composable
internal fun GlossaryScreen(
    scope: GlossaryScope,
    contentPadding: PaddingValues,
    bookUrl: String? = null,
    glossaryId: Long? = null,
    targetLanguage: String? = null,
    sourceLanguage: String? = null,
    underline: Boolean = true,
    onUnderlineChange: (Boolean) -> Unit = {},
    /** Only a book glossary offers the jump to the shared list. */
    onOpenShared: () -> Unit = {},
    /** A deleted glossary leaves nothing to show: the caller closes the screen. */
    onDeleted: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val app = remember(context) { context.applicationContext as MiruApp }
    val repo = app.glossaryRepository
    val uiScope = rememberCoroutineScope()

    val revision by repo.revisionFlow.collectAsState()
    var nonce by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf<GlossaryScreenState>(GlossaryScreenState.Loading) }
    var query by remember { mutableStateOf("") }
    var candidateQuery by remember { mutableStateOf("") }
    var categoryFilter by remember { mutableStateOf<Set<TermCategory>>(emptySet()) }
    var statusFilter by remember { mutableStateOf(TermStatus.ALL) }
    var expandedUid by remember { mutableStateOf<String?>(null) }
    var optionsOpen by remember { mutableStateOf(false) }
    var linkOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var importRaw by remember { mutableStateOf<String?>(null) }
    // A book's page has one list at a time: the terms it replaces the text
    // with, or the queue a scan leaves for review.
    var tab by rememberSaveable { mutableStateOf(GlossaryTab.TERMS) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var scanProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var scanOpen by remember { mutableStateOf(false) }
    var scanFailed by remember { mutableStateOf(false) }
    var createSource by remember { mutableStateOf<String?>(null) }
    var createTranslation by remember { mutableStateOf<String?>(null) }
    var createVariants by remember { mutableStateOf<List<String>>(emptyList()) }
    var analyzeOpen by remember { mutableStateOf(false) }

    LaunchedEffect(revision, nonce, scope, bookUrl, glossaryId, targetLanguage, sourceLanguage) {
        if (state !is GlossaryScreenState.Ready) state = GlossaryScreenState.Loading
        try {
            state = withContext(Dispatchers.IO) {
                loadGlossaryScreen(app, scope, bookUrl, glossaryId, targetLanguage, sourceLanguage)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            MiruLog.w("glossary", "event=screen-load-failed error=${err::class.simpleName}")
            state = GlossaryScreenState.Failed
        }
    }

    val ready = state as? GlossaryScreenState.Ready
    val pickPack = rememberPackFilePicker { raw ->
        if (raw == null) {
            Toast.makeText(context, resources.getString(R.string.gl_io_failed), Toast.LENGTH_SHORT).show()
        } else {
            importRaw = raw
        }
    }

    val own = ready?.own.orEmpty()
    val visible = remember(own, statusFilter, categoryFilter, query) {
        visibleTerms(own, statusFilter, categoryFilter, query)
    }
    val candidates = remember(ready?.candidates, own, candidateQuery) {
        visibleCandidates(ready?.candidates.orEmpty(), own, candidateQuery)
    }
    val categories = own.mapNotNull { categoryOf(it.term.category) }.distinct()

    val exportName = (ready?.glossary?.name ?: "glossary") + ".json"
    val exportPack = rememberPackSaver(
        fileName = exportName,
        produce = {
            val loaded = ready ?: return@rememberPackSaver null
            withContext(Dispatchers.IO) {
                val pack = buildPack(loaded.glossary, loaded.own, loaded.targetLang)
                if (pack.terms.isEmpty()) null else GlossaryImportExport.encode(pack)
            }
        },
        onResult = { ok ->
            val text = if (ok) R.string.gl_export_done else R.string.gl_io_failed
            Toast.makeText(context, resources.getString(text), Toast.LENGTH_SHORT).show()
        },
    )

    if (state is GlossaryScreenState.Loading || state is GlossaryScreenState.Failed ||
        state is GlossaryScreenState.Unavailable
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(contentPadding).padding(MiruSpace.Xl),
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                GlossaryScreenState.Loading -> CircularProgressIndicator()
                GlossaryScreenState.Failed -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MiruSpace.M),
                ) {
                    Text(stringResource(R.string.gl_load_failed), color = MaterialTheme.colorScheme.error)
                    MiruButton(onClick = { nonce++ }) {
                        Text(stringResource(R.string.gl_retry))
                    }
                }
                else -> Text(
                    text = stringResource(R.string.gl_book_missing),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        return
    }
    if (ready == null) return

    val loaded = ready
    val bookEnabled = loaded.enabledOverride != false && AppSettings.glossaryEnabled
    val scanBusy = scanJob != null
    // Analyze book spends a provider request per chapter. The chip opens the
    // sheet even while something is missing, so the sheet can name the one
    // setting that blocks it instead of leaving a dead chip.
    val analysis = app.readerGraph.glossaryAnalysis
    val analysisMode = activeTranslationMode(bookUrl.orEmpty())
    val analysisProvider = analysisMode?.provider?.let(ProviderId::from)
    val analysisBlocker = analysisBlockReason(
        glossaryEnabled = AppSettings.glossaryEnabled,
        bookEnabled = bookEnabled,
        learningEnabled = AppSettings.llmGlossaryLearning,
        mode = analysisMode,
        provider = analysisProvider,
        hasKey = analysisProvider != null && app.translationGraph.isProviderConfigured(analysisProvider),
    )
    LaunchedEffect(bookUrl, analysisBlocker) {
        MiruLog.event(
            "glossary",
            "analyze-gate",
            "runner" to (analysis != null),
            "provider" to analysisProvider?.name,
            "canAnalyze" to (analysis != null && analysisBlocker == null),
        )
    }

    // A linked book's translated title paints only while its stored entry still
    // matches the current FULL config; the pack name stays the subtitle.
    val linkedKey = loaded.linkedBookKey
    val headerTitles = rememberStoredBookTitles(
        controller = app.readerGraph.metadataTranslations,
        items = remember(linkedKey, loaded.linkedBookTitle) {
            listOfNotNull(
                linkedKey?.let { key -> loaded.linkedBookTitle?.let { TitleItem(key, it) } },
            )
        },
    )
    val linkedTitle = linkedKey?.let { headerTitles[it] } ?: loaded.linkedBookTitle

    // One action, two states: start the scan from the sheet (landing on its own
    // queue) or stop it there. Nothing is applied without a translation, one
    // row at a time.
    val startScan: () -> Unit = {
        val bookId = loaded.bookId
        if (scanJob == null && bookId != null) {
            scanFailed = false
            scanJob = uiScope.launch {
                scanProgress = 0 to 0
                try {
                    val rows = withContext(Dispatchers.IO) {
                        GlossaryCandidateScanner(
                            library = app.libraryRepository,
                            filesDir = context.filesDir.absolutePath,
                            segmenter = AndroidTermSegmenter(),
                        ).scan(bookId) { done, total -> scanProgress = done to total }
                    }
                    withContext(Dispatchers.IO) {
                        repo.replaceCandidates(bookId, rows)
                    }
                    MiruLog.event(
                        "glossary",
                        "candidate-scan",
                        "bookId" to bookId,
                        "rows" to rows.size,
                    )
                    tab = GlossaryTab.CANDIDATES
                    scanOpen = false
                    nonce++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    MiruLog.w(
                        "glossary",
                        "event=candidate-scan-failed error=${err::class.simpleName}",
                    )
                    // The failure stays on the sheet that started the run.
                    scanFailed = true
                } finally {
                    scanJob = null
                    scanProgress = null
                }
            }
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = MiruSize.ContentMaxWidth).fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(MiruSize.Gap),
                contentPadding = PaddingValues(
                    start = MiruSize.ScreenPad,
                    end = MiruSize.ScreenPad,
                    top = contentPadding.calculateTopPadding() + MiruSpace.Xs,
                    bottom = contentPadding.calculateBottomPadding() + MiruSize.Touch + MiruSpace.Xl,
                ),
            ) {
                if (scope == GlossaryScope.GLOBAL) {
                    item(key = "header") {
                        val title = linkedTitle ?: loaded.glossary.name
                        GlossaryScreenHeader(
                            title = title,
                            // The pack name only when the linked book's title
                            // already carries the row: otherwise it repeats.
                            subtitle = loaded.glossary.name
                                .takeIf { loaded.linkedBookTitle != null && it != title },
                            coverUrl = loaded.coverUrl,
                        )
                    }
                }
                item(key = "toolbar") {
                    MiruCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                        if (scope == GlossaryScope.BOOK) {
                            // The scan action is pinned to the right edge, so
                            // the row never moves it under the thumb; the tabs
                            // and the progress keep the rest and scroll when
                            // they run out of room. Nothing wraps to a second
                            // line and the list never shifts down.
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MiruSpace.S, vertical = MiruSpace.Xxs),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                                    modifier = Modifier
                                        .weight(1f)
                                        .horizontalScroll(rememberScrollState()),
                                ) {
                                    MiruTabPill(
                                        label = stringResource(R.string.gl_tab_terms),
                                        selected = tab == GlossaryTab.TERMS,
                                        onClick = { tab = GlossaryTab.TERMS },
                                        count = visible.size,
                                    )
                                    MiruTabPill(
                                        label = stringResource(R.string.gl_tab_candidates),
                                        selected = tab == GlossaryTab.CANDIDATES,
                                        onClick = { tab = GlossaryTab.CANDIDATES },
                                        count = candidates.size,
                                    )
                                    scanProgress?.let { (done, total) ->
                                        Text(
                                            text = stringResource(R.string.gl_cand_progress, done, total),
                                            style = MiruCardType.Meta,
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                // The scan belongs to the queue it fills, so it
                                // sits at the end of the tab row, never in the
                                // list that is being filled. A label, not a bare
                                // magnifier: the icon alone never said what it
                                // reads. It opens its own sheet, which explains
                                // the run before it starts.
                                MiruFilterChip(
                                    selected = false,
                                    onClick = { analyzeOpen = true },
                                    label = stringResource(R.string.gl_analyze),
                                    leadingIcon = Icons.Filled.AutoAwesome,
                                    enabled = analysis != null && !scanBusy,
                                    touchTarget = CompactChipTouch,
                                )
                                MiruFilterChip(
                                    selected = scanOpen,
                                    onClick = {
                                        scanFailed = false
                                        scanOpen = true
                                    },
                                    label = stringResource(R.string.gl_cand_scan),
                                    leadingIcon = Icons.Filled.Search,
                                    touchTarget = CompactChipTouch,
                                )
                            }
                            HorizontalDivider(
                                thickness = MiruSize.Stroke,
                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                            )
                        }
                        // One scrollable strip: the last chip never wraps to a
                        // second line and steals height from the list.
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = MiruSpace.S, vertical = MiruSpace.Xs)
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            MiruFilterChip(
                                selected = if (scope == GlossaryScope.BOOK) bookEnabled else loaded.glossary.enabled,
                                onClick = {
                                    if (scope == GlossaryScope.BOOK) {
                                        val next = !bookEnabled
                                        val bookId = loaded.bookId ?: return@MiruFilterChip
                                        uiScope.launch(Dispatchers.IO) {
                                            runCatching {
                                                repo.setEnabledOverride(bookId, if (next) null else false)
                                            }.onFailure {
                                                MiruLog.w("glossary", "event=book-toggle-failed error=${it::class.simpleName}")
                                            }
                                        }
                                    } else {
                                        val next = !loaded.glossary.enabled
                                        uiScope.launch(Dispatchers.IO) {
                                            runCatching { repo.setGlossaryEnabled(loaded.glossary.glossaryId, next) }
                                                .onFailure {
                                                    MiruLog.w("glossary", "event=pack-toggle-failed error=${it::class.simpleName}")
                                                }
                                        }
                                    }
                                },
                                label = stringResource(
                                    if (if (scope == GlossaryScope.BOOK) bookEnabled else loaded.glossary.enabled) {
                                        R.string.gl_on
                                    } else {
                                        R.string.gl_off
                                    },
                                ),
                                leadingIcon = Icons.Filled.PowerSettingsNew,
                                touchTarget = CompactChipTouch,
                            )
                            MiruFilterChip(
                                selected = optionsOpen,
                                onClick = { optionsOpen = true },
                                label = stringResource(R.string.gl_options),
                                leadingIcon = Icons.Filled.Tune,
                                touchTarget = CompactChipTouch,
                            )
                            MiruFilterChip(
                                selected = false,
                                onClick = pickPack,
                                label = stringResource(R.string.gl_import_pack),
                                leadingIcon = Icons.Filled.FileDownload,
                                touchTarget = CompactChipTouch,
                            )
                            MiruFilterChip(
                                selected = false,
                                onClick = {
                                    if (own.none { !it.preferred.isNullOrBlank() }) {
                                        Toast.makeText(
                                            context,
                                            resources.getString(R.string.gl_export_empty),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        exportPack()
                                    }
                                },
                                label = stringResource(R.string.gl_export_pack),
                                leadingIcon = Icons.Filled.FileUpload,
                                touchTarget = CompactChipTouch,
                            )
                            if (scope == GlossaryScope.BOOK) {
                                MiruFilterChip(
                                    selected = false,
                                    onClick = onOpenShared,
                                    label = stringResource(R.string.gl_hub_tab_global),
                                    leadingIcon = Icons.Filled.Public,
                                    touchTarget = CompactChipTouch,
                                )
                            }
                        }

                        HorizontalDivider(
                            thickness = MiruSize.Stroke,
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                        )

                        if (scope == GlossaryScope.BOOK && tab == GlossaryTab.CANDIDATES) {
                            // The queue is longer than one screen after a scan:
                            // the search narrows it by name.
                            MiruSearchBar(
                                value = candidateQuery,
                                onValueChange = { candidateQuery = it },
                                placeholder = stringResource(R.string.gl_cand_search),
                                onClear = { candidateQuery = "" },
                                plate = false,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MiruSpace.S, vertical = MiruSpace.Xxs),
                            )

                            HorizontalDivider(
                                thickness = MiruSize.Stroke,
                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                            )
                        } else {
                            MiruSearchBar(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = stringResource(R.string.gl_search_hint),
                                onClear = { query = "" },
                                plate = false,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MiruSpace.S, vertical = MiruSpace.Xxs),
                            )

                            HorizontalDivider(
                                thickness = MiruSize.Stroke,
                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                            )

                            // One rail for both axes: what the term is doing (single
                            // choice, "All" clears) and which kind of term it is
                            // (several at once, like the library's genre chips).
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MiruSpace.S, vertical = MiruSpace.Xs)
                                    .horizontalScroll(rememberScrollState()),
                            ) {
                                TermStatus.entries.forEach { status ->
                                    MiruFilterChip(
                                        selected = statusFilter == status,
                                        onClick = {
                                            statusFilter = status
                                            if (status == TermStatus.ALL) categoryFilter = emptySet()
                                        },
                                        label = stringResource(statusLabel(status)),
                                        touchTarget = CompactChipTouch,
                                    )
                                }
                                if (categories.isNotEmpty()) {
                                    VerticalDivider(
                                        modifier = Modifier.height(MiruSize.RowCompact),
                                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                    )
                                }
                                categories.forEach { category ->
                                    MiruFilterChip(
                                        selected = category in categoryFilter,
                                        onClick = {
                                            categoryFilter = if (category in categoryFilter) {
                                                categoryFilter - category
                                            } else {
                                                categoryFilter + category
                                            }
                                        },
                                        label = stringResource(categoryLabel(category)),
                                        touchTarget = CompactChipTouch,
                                    )
                                }
                            }

                            Text(
                                text = listOfNotNull(
                                    pluralStringResource(R.plurals.gl_terms, visible.size, visible.size),
                                    pairLabel(loaded.glossary.sourceLanguage, loaded.targetLang)
                                        .takeIf { it.isNotEmpty() },
                                    if (loaded.sharedCount > 0) {
                                        stringResource(R.string.gl_header_global_fmt, loaded.sharedCount)
                                    } else {
                                        null
                                    },
                                ).joinToString(" · "),
                                style = MiruCardType.Meta,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(
                                    start = MiruSpace.S,
                                    end = MiruSpace.S,
                                    top = MiruSpace.Xxs,
                                    bottom = MiruSpace.Xs,
                                ),
                            )
                            if (loaded.targetLang.isBlank()) {
                                GlossaryHint(
                                    text = stringResource(R.string.gl_no_target),
                                    modifier = Modifier.padding(
                                        start = MiruSpace.S,
                                        end = MiruSpace.S,
                                        bottom = MiruSpace.Xs,
                                    ),
                                )
                            }
                        }
                    }
                }

                if (scope == GlossaryScope.BOOK && tab == GlossaryTab.CANDIDATES) {
                    if (candidates.isEmpty()) {
                        item(key = "candidates-empty") {
                            MiruCard(contentPadding = PaddingValues(MiruSpace.L)) {
                                GlossaryHint(
                                    stringResource(
                                        when {
                                            candidateQuery.isNotBlank() -> R.string.gl_empty_filter
                                            loaded.candidates.isEmpty() -> R.string.gl_cand_empty
                                            else -> R.string.gl_cand_all_added
                                        },
                                    ),
                                )
                            }
                        }
                    } else {
                        items(candidates, key = { "candidate-${it.source}" }) { row ->
                            CandidateRow(
                                row = row,
                                onAdd = {
                                    createSource = row.source
                                    createTranslation = row.translation
                                    createVariants = candidateVariants(row)
                                    creating = true
                                },
                            )
                        }
                    }
                } else if (visible.isEmpty()) {
                    item(key = "empty") {
                        MiruCard(contentPadding = PaddingValues(MiruSpace.L)) {
                            GlossaryHint(
                                stringResource(
                                    when {
                                        query.isNotBlank() || categoryFilter.isNotEmpty() -> R.string.gl_empty_filter
                                        statusFilter != TermStatus.ALL -> statusEmptyLabel(statusFilter)
                                        scope == GlossaryScope.BOOK -> R.string.gl_empty_own
                                        else -> R.string.gl_empty_global
                                    },
                                ),
                            )
                        }
                    }
                } else {
                    items(visible, key = { "term-${it.term.termUid}" }) { item ->
                        TermRow(
                            item = item,
                            glossary = loaded.glossary,
                            targetLang = loaded.targetLang,
                            expanded = expandedUid == item.term.termUid,
                            onToggleExpand = {
                                expandedUid = if (expandedUid == item.term.termUid) {
                                    null
                                } else {
                                    item.term.termUid
                                }
                            },
                        )
                    }
                }
            }

            // The one always-visible way to add a term: same corner and offset
            // as the catalogue's scroll-to-top button. The candidate list adds
            // through its own rows instead.
            if (scope != GlossaryScope.BOOK || tab == GlossaryTab.TERMS) {
                MiruRoundIconButton(
                    icon = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.gl_add_term),
                    onClick = { creating = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(
                            end = MiruSize.ScreenPad,
                            bottom = contentPadding.calculateBottomPadding() + MiruSpace.L,
                        ),
                )
            }
        }
    }

    if (optionsOpen) {
        AppBottomSheet(
            title = stringResource(R.string.gl_options),
            description = "",
            onClose = { optionsOpen = false },
            compact = true,
        ) {
            if (scope == GlossaryScope.BOOK) {
                val bookId = loaded.bookId
                SettingsSwitchRow(
                    title = stringResource(R.string.gl_toggle_book),
                    subtitle = stringResource(R.string.gl_toggle_book_desc),
                    checked = bookEnabled,
                    onChange = { enabled ->
                        if (bookId == null) return@SettingsSwitchRow
                        uiScope.launch(Dispatchers.IO) {
                            runCatching { repo.setEnabledOverride(bookId, if (enabled) null else false) }
                                .onFailure {
                                    MiruLog.w("glossary", "event=book-toggle-failed error=${it::class.simpleName}")
                                }
                        }
                    },
                    horizontalPadding = 0.dp,
                )
            } else {
                // The pack has its own On/Off chip in the toolbar; the sheet
                // holds the master switch that the chip cannot override.
                SettingsSwitchRow(
                    title = stringResource(R.string.gl_hub_master),
                    subtitle = stringResource(R.string.gl_hub_master_desc),
                    checked = AppSettings.glossaryEnabled,
                    onChange = { AppSettings.setGlossaryEnabledValue(it) },
                    horizontalPadding = 0.dp,
                )
                // A shared pack is a shelf on its own: the linked book gives it
                // a title and a cover the reader already recognises.
                MiruRowDivider()
                MiruActionRow(
                    icon = Icons.Filled.Link,
                    title = stringResource(R.string.gl_link_book),
                    subtitle = loaded.linkedBookTitle ?: stringResource(R.string.gl_link_book_desc),
                    onClick = {
                        optionsOpen = false
                        linkOpen = true
                    },
                )
                if (loaded.linkedBookTitle != null) {
                    MiruActionRow(
                        icon = Icons.Filled.LinkOff,
                        title = stringResource(R.string.gl_unlink_book),
                        subtitle = loaded.linkedBookTitle,
                        onClick = {
                            optionsOpen = false
                            uiScope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        repo.setLinkedBook(loaded.glossary.glossaryId, null)
                                    }
                                    nonce++
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    MiruLog.w("glossary", "event=link-book-failed error=${err::class.simpleName}")
                                    Toast.makeText(
                                        context,
                                        resources.getString(R.string.gl_save_failed),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        },
                    )
                }
            }
            SettingsSwitchRow(
                title = stringResource(R.string.gl_toggle_underline),
                subtitle = stringResource(R.string.gl_toggle_underline_desc),
                checked = underline,
                onChange = onUnderlineChange,
                horizontalPadding = 0.dp,
            )
            if (scope == GlossaryScope.BOOK) {
                Text(
                    text = stringResource(R.string.gl_show_original),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                GlossaryHint(stringResource(R.string.gl_show_original_desc))
                MiruChipFlow(modifier = Modifier.fillMaxWidth()) {
                    ShowOriginalMode.entries.forEach { mode ->
                        MiruFilterChip(
                            selected = loaded.showOriginal == mode,
                            onClick = {
                                val bookId = loaded.bookId ?: return@MiruFilterChip
                                uiScope.launch(Dispatchers.IO) {
                                    runCatching { repo.setShowOriginalMode(bookId, mode) }
                                        .onFailure {
                                            MiruLog.w(
                                                "glossary",
                                                "event=show-original-save-failed error=${it::class.simpleName}",
                                            )
                                        }
                                }
                            },
                            label = stringResource(showOriginalLabel(mode)),
                            touchTarget = CompactChipTouch,
                        )
                    }
                }
            }
            // Per-glossary delete: the only destructive action, and it names
            // its scope on the confirm before it runs.
            MiruCompactButton(
                label = stringResource(R.string.gl_delete_glossary),
                onClick = {
                    optionsOpen = false
                    confirmDelete = true
                },
                ink = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = MiruSpace.S),
            )
        }
    }

    if (linkOpen) {
        BookPickerSheet(
            title = stringResource(R.string.gl_link_choose),
            selectedUrl = loaded.glossary.linkedBookUrl,
            onClose = { linkOpen = false },
            onPick = { pick ->
                uiScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            repo.setLinkedBook(loaded.glossary.glossaryId, pick.url)
                        }
                        linkOpen = false
                        nonce++
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Exception) {
                        MiruLog.w("glossary", "event=link-book-failed error=${err::class.simpleName}")
                        Toast.makeText(
                            context,
                            resources.getString(R.string.gl_save_failed),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
        )
    }

    if (confirmDelete) {
        AppBottomSheet(
            title = stringResource(R.string.gl_delete_glossary),
            description = stringResource(
                if (scope == GlossaryScope.BOOK) {
                    R.string.gl_delete_glossary_book_desc
                } else {
                    R.string.gl_delete_glossary_global_desc
                },
            ),
            onClose = { if (!deleting) confirmDelete = false },
            doneLabel = stringResource(R.string.gl_delete_glossary),
            doneDanger = true,
            doneBusy = deleting,
            closeEnabled = !deleting,
            closeLabel = stringResource(R.string.gl_cancel),
            onDone = {
                deleting = true
                uiScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            repo.deleteGlossary(loaded.glossary.glossaryId)
                        }
                        MiruLog.event("glossary", "glossary-delete", "scope" to scope.name)
                        onDeleted()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Exception) {
                        MiruLog.w("glossary", "event=glossary-delete-failed error=${err::class.simpleName}")
                        Toast.makeText(context, resources.getString(R.string.gl_save_failed), Toast.LENGTH_SHORT).show()
                    } finally {
                        deleting = false
                        confirmDelete = false
                    }
                }
            },
        ) {}
    }

    // A new term keeps the sheet: it starts empty, needs the keyboard, and has
    // no row to expand yet. A candidate's row hands it the source and the
    // translation the book's chapters already use; the user still confirms.
    if (creating) {
        TermCardSheet(
            bookId = loaded.bookId,
            targetLang = loaded.targetLang,
            termUid = null,
            glossaryId = loaded.glossary.glossaryId,
            initialSource = createSource,
            initialTranslation = createTranslation,
            initialVariants = createVariants,
            onDismiss = {
                creating = false
                createSource = null
                createTranslation = null
                createVariants = emptyList()
            },
        )
    }
    if (analyzeOpen) {
        val analysisBookId = loaded.bookId
        if (analysisBookId != null) {
            AnalyzeBookSheet(
                bookId = analysisBookId,
                bookUrl = bookUrl.orEmpty(),
                blocker = analysisBlocker,
                onClose = { analyzeOpen = false },
                // Learned terms are rows in the terms list this screen draws.
                onFinished = { nonce++ },
            )
        }
    }
    if (scanOpen) {
        ScanBookSheet(
            scanning = scanBusy,
            progress = scanProgress,
            failed = scanFailed,
            onStart = startScan,
            onCancel = {
                // Cancelling stops the run; a scan left behind would keep
                // writing a queue nobody is waiting for.
                scanJob?.cancel()
                scanOpen = false
            },
            onClose = { scanOpen = false },
        )
    }
    importRaw?.let { raw ->
        ImportPackSheet(
            raw = raw,
            bookId = loaded.bookId,
            bookGlossaryId = if (scope == GlossaryScope.BOOK) loaded.glossary.glossaryId else null,
            bookTargetLang = loaded.targetLang.takeIf { scope == GlossaryScope.BOOK },
            onClose = { importRaw = null },
            onImported = { text -> Toast.makeText(context, text, Toast.LENGTH_LONG).show() },
        )
    }
}

/**
 * One candidate as the list draws it: the source, the translation the book's
 * chapters already use, how often it repeats, and the one action that turns it
 * into a term. No tap on the row itself — nothing here is applied without a
 * translation.
 */
@Composable
private fun CandidateRow(
    row: GlossaryCandidateEntity,
    onAdd: () -> Unit,
) {
    val extra = LocalMiruExtraColors.current
    val category = categoryOf(row.category)
    val translation = row.translation?.takeIf { it.isNotBlank() }
    val variants = candidateVariants(row)
    MiruCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = MiruPad.CardH, vertical = MiruSpace.S),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(MiruSpace.Xxs),
                modifier = Modifier.weight(1f),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                ) {
                    Text(
                        text = row.source,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (category != null) {
                        MiruTag(label = stringResource(categoryLabel(category)))
                    }
                }
                Text(
                    text = translation ?: stringResource(R.string.gl_filter_no_translation),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (translation != null) MaterialTheme.colorScheme.primary else extra.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (variants.isNotEmpty()) {
                    // The spellings the book also uses, as labels: one strip, so
                    // five of them never make the row taller than one.
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xxs),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                    ) {
                        variants.forEach { variant -> MiruTag(label = variant) }
                    }
                }
                Text(
                    text = listOf(
                        pluralStringResource(R.plurals.gl_cand_hits, row.count, row.count),
                        pluralStringResource(R.plurals.gl_cand_chapters, row.chapters, row.chapters),
                    ).joinToString(" · "),
                    style = MiruCardType.Meta,
                    color = extra.muted,
                )
            }
            MiruIconButton(
                icon = Icons.Filled.Add,
                contentDescription = stringResource(R.string.gl_add_term),
                onClick = onAdd,
                compact = true,
            )
        }
    }
}

@StringRes
private fun statusLabel(status: TermStatus): Int = when (status) {
    TermStatus.ALL -> R.string.gl_filter_all
    TermStatus.ACTIVE -> R.string.gl_filter_active
    TermStatus.NO_TRANSLATION -> R.string.gl_filter_no_translation
    TermStatus.IGNORED -> R.string.gl_filter_ignored
}

@StringRes
private fun statusEmptyLabel(status: TermStatus): Int = when (status) {
    TermStatus.ALL -> R.string.gl_empty_filter
    TermStatus.ACTIVE -> R.string.gl_empty_active
    TermStatus.NO_TRANSLATION -> R.string.gl_empty_no_translation
    TermStatus.IGNORED -> R.string.gl_empty_ignored
}

/**
 * A shared glossary's name plate: the linked book's cover and title, or the
 * pack's own initial when nothing is linked.
 */
@Composable
private fun GlossaryScreenHeader(title: String, subtitle: String?, coverUrl: String?) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MiruSpace.M),
        modifier = Modifier.fillMaxWidth().padding(horizontal = MiruSpace.Xxs),
    ) {
        GlossaryCover(
            title = title,
            coverUrl = coverUrl,
            modifier = Modifier.size(HeaderCoverSize),
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(MiruSpace.Xxs),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalMiruExtraColors.current.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
