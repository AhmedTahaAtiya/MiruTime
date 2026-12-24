package dev.mirutime.app.features.glossary.ui

import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import dev.mirutime.app.features.library.data.resolveStoredCover
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.GlossaryEntity
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruButton
import dev.mirutime.uikit.MiruCard
import dev.mirutime.uikit.MiruCardType
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruPad
import dev.mirutime.uikit.MiruRoundIconButton
import dev.mirutime.uikit.MiruSize
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.MiruTabPill
import dev.mirutime.uikit.MiruTag
import dev.mirutime.uikit.SettingsSwitchRow
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class HubRow(
    val glossary: GlossaryEntity,
    val termCount: Int,
    val bookUrl: String? = null,
    /** The linked book's title, or blank when the glossary has no book. */
    val title: String = "",
    val coverUrl: String? = null,
    /** The pack name, only when it says something the title does not. */
    val subtitle: String? = null,
) {
    fun displayTitle(): String = title.ifBlank { glossary.name }
}

private suspend fun loadHubRows(app: MiruApp): Pair<List<HubRow>, List<HubRow>> {
    val repo = app.glossaryRepository
    val all = repo.glossaries()
    // A shared glossary borrows its linked book's title and cover; without a
    // link the pack name and its initial carry the row.
    val global = all.filter { it.scope == GlossaryScope.GLOBAL.name }
        .map { glossary ->
            val book = glossary.linkedBookUrl?.let { url -> app.libraryRepository.book(url) }
            HubRow(
                glossary = glossary,
                termCount = repo.termCount(glossary.glossaryId),
                title = book?.title.orEmpty(),
                coverUrl = book?.let { bookRow ->
                    resolveStoredCover(app.coverStore, bookRow.bookId, bookRow.coverUrl)
                },
                subtitle = glossary.name.takeIf { name -> book != null && name != book.title },
            )
        }
    val books = all.filter { it.scope == GlossaryScope.BOOK.name }
        .mapNotNull { glossary ->
            val bookId = glossary.bookId ?: return@mapNotNull null
            val book = app.libraryRepository.book(bookId) ?: return@mapNotNull null
            HubRow(
                glossary = glossary,
                termCount = repo.termCount(glossary.glossaryId),
                bookUrl = book.url,
                title = book.title,
                coverUrl = resolveStoredCover(app.coverStore, book.bookId, book.coverUrl),
                subtitle = glossary.name.takeIf { it != book.title },
            )
        }
    return global to books
}

/** The hub's two lists, one tab each: one book's terms, or a pair-wide pack. */
internal enum class HubTab { BOOK, GLOBAL }

/**
 * One entry point to every glossary: shared ones that follow a language pair,
 * one per book, pack import and the settings sheet.
 * Book and shared terms are tabs, not two stacks on one endless page.
 */
@Composable
internal fun GlossaryHubScreen(
    contentPadding: PaddingValues,
    onOpenBookGlossary: (String) -> Unit,
    onOpenGlobalGlossary: (Long) -> Unit,
    underline: Boolean,
    onUnderlineChange: (Boolean) -> Unit,
    /** A book glossary's "Shared" chip opens the hub straight on that tab. */
    startTab: HubTab = HubTab.BOOK,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val app = remember(context) { context.applicationContext as MiruApp }
    val repo = app.glossaryRepository
    val uiScope = rememberCoroutineScope()

    val revision by repo.revisionFlow.collectAsState()
    var tab by rememberSaveable { mutableStateOf(startTab) }
    var nonce by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var globalRows by remember { mutableStateOf<List<HubRow>>(emptyList()) }
    var bookRows by remember { mutableStateOf<List<HubRow>>(emptyList()) }
    var importRaw by remember { mutableStateOf<String?>(null) }
    var optionsOpen by remember { mutableStateOf(false) }
    var createOpen by remember { mutableStateOf(false) }

    LaunchedEffect(revision, nonce) {
        loading = globalRows.isEmpty() && bookRows.isEmpty()
        failed = false
        try {
            val (globals, books) = withContext(Dispatchers.IO) { loadHubRows(app) }
            globalRows = globals
            bookRows = books
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            MiruLog.w("glossary", "event=hub-load-failed error=${err::class.simpleName}")
            failed = true
        } finally {
            loading = false
        }
    }

    val pickPack = rememberPackFilePicker { raw ->
        if (raw == null) {
            Toast.makeText(context, resources.getString(R.string.gl_io_failed), Toast.LENGTH_SHORT).show()
        } else {
            importRaw = raw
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
                item(key = "toolbar") {
                    MiruCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xxs),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = MiruSpace.S, vertical = MiruSpace.Xxs)
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            MiruTabPill(
                                label = stringResource(R.string.gl_hub_tab_book),
                                selected = tab == HubTab.BOOK,
                                onClick = { tab = HubTab.BOOK },
                                count = if (loading) null else bookRows.size,
                            )
                            MiruTabPill(
                                label = stringResource(R.string.gl_hub_tab_global),
                                selected = tab == HubTab.GLOBAL,
                                onClick = { tab = HubTab.GLOBAL },
                                count = if (loading) null else globalRows.size,
                            )
                        }
                        HorizontalDivider(
                            thickness = MiruSize.Stroke,
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                        )
                        // One scrollable strip: a second chip never wraps to a new
                        // line and steals space from the lists.
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = MiruSpace.S, vertical = MiruSpace.Xs)
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            // A pack is a shared glossary, so it lands on the global tab.
                            MiruFilterChip(
                                selected = false,
                                onClick = pickPack,
                                label = stringResource(R.string.gl_import_pack),
                                leadingIcon = Icons.Filled.FileDownload,
                                touchTarget = CompactChipTouch,
                            )
                            MiruFilterChip(
                                selected = optionsOpen,
                                onClick = { optionsOpen = true },
                                label = stringResource(R.string.gl_options),
                                leadingIcon = Icons.Filled.Tune,
                                touchTarget = CompactChipTouch,
                            )
                        }
                    }
                }

                when {
                    loading -> item(key = "loading") {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(MiruSpace.Xl),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                    failed -> item(key = "failed") {
                        MiruCard(contentPadding = PaddingValues(MiruSpace.L)) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(MiruSpace.S),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.gl_load_failed),
                                    color = MaterialTheme.colorScheme.error,
                                )
                                MiruButton(onClick = { nonce++ }) {
                                    Text(stringResource(R.string.gl_retry))
                                }
                            }
                        }
                    }
                    tab == HubTab.GLOBAL -> {
                        if (globalRows.isEmpty()) {
                            item(key = "global-empty") {
                                MiruCard(contentPadding = PaddingValues(MiruSpace.M)) {
                                    GlossaryHint(stringResource(R.string.gl_hub_global_empty))
                                }
                            }
                        } else {
                            items(globalRows, key = { "global-${it.glossary.glossaryId}" }) { row ->                            GlossaryHubRow(
                                    row = row,
                                    tag = stringResource(R.string.gl_shared_badge),
                                    onOpen = { onOpenGlobalGlossary(row.glossary.glossaryId) },
                                    onToggle = { enabled ->
                                        uiScope.launch(Dispatchers.IO) {
                                            runCatching {
                                                repo.setGlossaryEnabled(row.glossary.glossaryId, enabled)
                                            }.onFailure {
                                                MiruLog.w(
                                                    "glossary",
                                                    "event=hub-toggle-failed error=${it::class.simpleName}",
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                    else -> {
                        if (bookRows.isEmpty()) {
                            item(key = "books-empty") {
                                MiruCard(contentPadding = PaddingValues(MiruSpace.M)) {
                                    GlossaryHint(stringResource(R.string.gl_hub_books_empty))
                                }
                            }
                        } else {
                            items(bookRows, key = { "book-${it.glossary.glossaryId}" }) { row ->
                                GlossaryHubRow(
                                    row = row,
                                    tag = null,
                                    onOpen = { row.bookUrl?.let(onOpenBookGlossary) },
                                    onToggle = null,
                                )
                            }
                        }
                    }
                }
            }

            // A shared glossary has no book to be created from, so the hub is
            // the only place it can start: same corner and offset as the
            // add-term button of a glossary screen.
            if (tab == HubTab.GLOBAL) {
                MiruRoundIconButton(
                    icon = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.gl_new_shared),
                    onClick = { createOpen = true },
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

    if (createOpen) {
        NewSharedGlossarySheet(
            onClose = { createOpen = false },
            onCreated = { glossaryId ->
                createOpen = false
                onOpenGlobalGlossary(glossaryId)
            },
        )
    }

    if (optionsOpen) {
        // Learning costs the user tokens, so the sheet says when it cannot
        // run at all rather than leaving a switch that does nothing.
        val llmReady = llmLearningAvailable(
            global = AppSettings.provider,
            overrides = AppSettings.novelTranslation.values + AppSettings.pluginTranslation.values,
            hasKey = app.translationGraph::isProviderConfigured,
        )
        AppBottomSheet(
            title = stringResource(R.string.gl_options),
            description = stringResource(R.string.gl_hub_settings),
            onClose = { optionsOpen = false },
            compact = true,
        ) {
            SettingsSwitchRow(
                title = stringResource(R.string.gl_hub_master),
                subtitle = stringResource(R.string.gl_hub_master_desc),
                checked = AppSettings.glossaryEnabled,
                onChange = { AppSettings.setGlossaryEnabledValue(it) },
                horizontalPadding = 0.dp,
            )
            SettingsSwitchRow(
                title = stringResource(R.string.gl_hub_llm),
                subtitle = stringResource(R.string.gl_hub_llm_desc),
                checked = AppSettings.llmGlossaryLearning,
                enabled = AppSettings.glossaryEnabled && llmReady,
                onChange = { AppSettings.setLlmGlossaryLearningValue(it) },
                horizontalPadding = 0.dp,
            )
            // A disabled switch with no reason is a dead end; the row stays
            // visible so the setting is still findable.
            if (!llmReady) {
                Text(
                    text = stringResource(R.string.gl_hub_llm_need),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = MiruSpace.S),
                )
            }
            SettingsSwitchRow(
                title = stringResource(R.string.gl_hub_underline),
                subtitle = stringResource(R.string.gl_hub_underline_desc),
                checked = underline,
                enabled = AppSettings.glossaryEnabled,
                onChange = onUnderlineChange,
                horizontalPadding = 0.dp,
            )
        }
    }

    importRaw?.let { raw ->
        ImportPackSheet(
            raw = raw,
            bookId = null,
            bookGlossaryId = null,
            bookTargetLang = null,
            onClose = { importRaw = null },
            onImported = { text -> Toast.makeText(context, text, Toast.LENGTH_LONG).show() },
        )
    }
}

/** Shared or book glossary: cover, name, pair and count open the list; a
 *  global row carries its own On/Off chip instead of a full-size switch. */
@Composable
private fun GlossaryHubRow(
    row: HubRow,
    tag: String?,
    onOpen: () -> Unit,
    onToggle: ((Boolean) -> Unit)?,
) {
    val extra = LocalMiruExtraColors.current
    val title = row.displayTitle()
    MiruCard(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = MiruPad.CardH, vertical = MiruSpace.S),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
            modifier = Modifier.fillMaxWidth(),
        ) {
            GlossaryCover(
                title = title,
                coverUrl = row.coverUrl,
                modifier = Modifier.size(RowCoverSize),
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(MiruSpace.Xxs),
                modifier = Modifier.weight(1f),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (tag != null) {
                        MiruTag(label = tag)
                    }
                }
                row.subtitle?.let { subtitle ->
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = listOfNotNull(
                        pairLabel(row.glossary.sourceLanguage, row.glossary.targetLanguage)
                            .takeIf { it.isNotEmpty() },
                        pluralStringResource(R.plurals.gl_terms, row.termCount, row.termCount),
                    ).joinToString(" · "),
                    style = MiruCardType.Meta,
                    color = extra.muted,
                )
            }
            if (onToggle != null) {
                MiruFilterChip(
                    selected = row.glossary.enabled,
                    onClick = { onToggle(!row.glossary.enabled) },
                    label = stringResource(if (row.glossary.enabled) R.string.gl_on else R.string.gl_off),
                    touchTarget = CompactChipTouch,
                )
            }
        }
    }
}
