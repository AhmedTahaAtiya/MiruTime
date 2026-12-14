package dev.mirutime.app.features.glossary.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.app.design.components.BookCover
import dev.mirutime.app.features.library.data.resolveStoredCover
import dev.mirutime.app.features.settings.data.TranslationConfig
import dev.mirutime.app.features.translation.data.TranslationMode
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.GlossaryCandidateEntity
import dev.mirutime.data.library.GlossaryEntity
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.GlossaryTermEntity
import dev.mirutime.data.library.GlossaryTermItem
import dev.mirutime.glossary.ShowOriginalMode
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.normalizeLanguageTag
import dev.mirutime.glossary.normalizePhrase
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.isLlm
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruCard
import dev.mirutime.uikit.MiruCompactButton
import dev.mirutime.uikit.MiruPad
import dev.mirutime.uikit.MiruPickerRow
import dev.mirutime.uikit.MiruRadius
import dev.mirutime.uikit.MiruSearchBar
import dev.mirutime.uikit.MiruSize
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.MiruTag
import dev.mirutime.uikit.compactTouchTarget
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Chip hit box for every glossary strip: compact face plus its 8dp slot. */
internal val CompactChipTouch = compactTouchTarget(MiruSize.RowCompact)

/** One language tag as the repository stores it, or an empty string. */
internal fun normalizedLanguage(raw: String?): String =
    normalizeLanguageTag(
        runCatching { LanguageCode.parse(raw.orEmpty()).value }.getOrDefault(raw.orEmpty()),
    )

/** "ZH → RU" for a language pair; a missing side is simply left out. */
internal fun pairLabel(from: String?, to: String?): String {
    val codes = listOfNotNull(
        from?.takeIf { it.isNotBlank() }?.uppercase(),
        to?.takeIf { it.isNotBlank() }?.uppercase(),
    )
    return if (codes.isEmpty()) "" else codes.joinToString(" → ")
}

internal fun categoryOf(raw: String?): TermCategory? =
    raw?.let { name -> TermCategory.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }

@StringRes
internal fun categoryLabel(category: TermCategory): Int = when (category) {
    TermCategory.CHARACTER -> R.string.gl_cat_character
    TermCategory.PLACE -> R.string.gl_cat_place
    TermCategory.ORGANIZATION -> R.string.gl_cat_organization
    TermCategory.RANK -> R.string.gl_cat_rank
    TermCategory.ITEM -> R.string.gl_cat_item
    TermCategory.TECHNIQUE -> R.string.gl_cat_technique
    TermCategory.CONCEPT -> R.string.gl_cat_concept
    TermCategory.OTHER -> R.string.gl_cat_other
}

@StringRes
internal fun showOriginalLabel(mode: ShowOriginalMode): Int = when (mode) {
    ShowOriginalMode.OFF -> R.string.gl_original_off
    ShowOriginalMode.FIRST_IN_CHAPTER -> R.string.gl_original_first
    ShowOriginalMode.EVERY_OCCURRENCE -> R.string.gl_original_every
}

internal fun showOriginalModeOf(raw: String?): ShowOriginalMode =
    ShowOriginalMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        ?: ShowOriginalMode.OFF

/**
 * CJK and Korean have no letter case. Mirrors the repository rule because
 * `upsertTerm` takes the flag from the caller.
 */
internal fun caseSensitiveFor(source: String): Boolean =
    source.none { it.code in 0x4E00..0x9FFF || it.code in 0x3040..0x30FF || it.code in 0xAC00..0xD7AF }

/** One term with the glossary that owns it, as the card needs it. */
internal data class TermRecord(
    val term: GlossaryTermEntity,
    val glossary: GlossaryEntity,
    val preferred: String?,
    val variants: List<String>,
)

/**
 * Looks a tapped term up across every glossary: a reader tap only knows the
 * `termUid`, and a book may pull terms from several shared glossaries.
 */
internal suspend fun GlossaryRepository.findTerm(termUid: String, targetLang: String): TermRecord? {
    for (glossary in glossaries()) {
        val item = termsForGlossary(glossary.glossaryId, targetLang)
            .firstOrNull { it.term.termUid == termUid }
        if (item != null) {
            return TermRecord(item.term, glossary, item.preferred, item.variants)
        }
    }
    return null
}

/** Term count of a glossary: an empty target language skips the translations. */
internal suspend fun GlossaryRepository.termCount(glossaryId: Long): Int =
    termsForGlossary(glossaryId, targetLang = "").size

/**
 * The status rail's axis: one term is doing its job, waiting for a
 * translation, or deliberately left out of the text. A filter, not a section
 * header — the list stays one list.
 */
internal enum class TermStatus { ALL, ACTIVE, NO_TRANSLATION, IGNORED }

internal fun TermStatus.matches(preferred: String?, ignored: Boolean): Boolean = when (this) {
    TermStatus.ALL -> true
    TermStatus.ACTIVE -> !ignored && !preferred.isNullOrBlank()
    TermStatus.NO_TRANSLATION -> !ignored && preferred.isNullOrBlank()
    TermStatus.IGNORED -> ignored
}

/** Terms still waiting for a translation come first: they are the work. */
internal fun GlossaryTermItem.statusRank(): Int = when {
    term.ignored -> 2
    preferred.isNullOrBlank() -> 0
    else -> 1
}

/**
 * The one place the term list is narrowed and ordered: search over original and
 * translation, the status rail, the category rail, then missing translations
 * first. Pure, so the rails cannot drift from what the list shows.
 *
 * Categories are a set: a term matches when its own category is one of the
 * chosen ones, and an empty set means every category. The two rails combine
 * with AND.
 */
internal fun visibleTerms(
    terms: List<GlossaryTermItem>,
    status: TermStatus,
    categories: Set<TermCategory>,
    needle: String,
): List<GlossaryTermItem> {
    val query = needle.trim()
    return terms
        .filter { item ->
            query.isEmpty() ||
                item.term.canonicalOriginal.contains(query, ignoreCase = true) ||
                item.preferred?.contains(query, ignoreCase = true) == true
        }
        .filter { categories.isEmpty() || categoryOf(it.term.category) in categories }
        .filter { status.matches(it.preferred, it.term.ignored) }
        .sortedWith(compareBy({ it.statusRank() }, { it.term.canonicalOriginal.lowercase() }))
}

/**
 * The candidate queue, minus what the list already knows: a source that has a
 * term is no longer a candidate, whatever its case or spacing. [needle] narrows
 * the queue by source, so the search box cannot disagree with the list.
 */
internal fun visibleCandidates(
    candidates: List<GlossaryCandidateEntity>,
    terms: List<GlossaryTermItem>,
    needle: String,
): List<GlossaryCandidateEntity> {
    if (candidates.isEmpty()) return emptyList()
    val query = needle.trim()
    val known = terms.mapTo(HashSet()) { normalizePhrase(it.term.canonicalOriginal, caseSensitive = false) }
    return candidates.filter { candidate ->
        normalizePhrase(candidate.source, caseSensitive = false) !in known &&
            (query.isEmpty() || candidate.source.contains(query, ignoreCase = true))
    }
}

/**
 * The one setting that keeps Analyze book from running, or null when it can.
 * One line in the sheet names it: a disabled Start with no reason is a dead end.
 */
@StringRes
internal fun analysisBlockReason(
    glossaryEnabled: Boolean,
    bookEnabled: Boolean,
    learningEnabled: Boolean,
    mode: TranslationMode?,
    provider: ProviderId?,
    hasKey: Boolean,
): Int? = when {
    !glossaryEnabled || !bookEnabled -> R.string.gl_analyze_off_glossary
    !learningEnabled -> R.string.gl_analyze_off_learning
    mode == null || provider?.isLlm != true -> R.string.gl_analyze_off_llm
    !mode.hasPair -> R.string.gl_analyze_off_pair
    !hasKey -> R.string.gl_analyze_off_key
    else -> null
}

/**
 * Whether learning from translations can do anything at all: some translation
 * service the settings resolve to is an LLM and holds a key. The global
 * provider counts, and so does an enabled per-book/per-plugin override — a
 * disabled or blank override falls back to the global one, as it does for
 * translation itself. Learning never runs on a non-LLM service.
 */
internal fun llmLearningAvailable(
    global: String,
    overrides: Collection<TranslationConfig>,
    hasKey: (ProviderId) -> Boolean,
): Boolean = (listOf(global) + overrides.filter { it.enabled }.map { it.provider.ifBlank { global } })
    .mapNotNull(ProviderId::from)
    .distinct()
    .any { it.isLlm && hasKey(it) }

/**
 * What [blocker] asks for, in the sheet's own words: the LLM service or the
 * pair. A glossary switched off asks for neither, so it adds no line.
 */
@StringRes
internal fun analysisNeedLabel(@StringRes blocker: Int?): Int? = when (blocker) {
    R.string.gl_analyze_off_pair -> R.string.gl_analyze_need_pair
    R.string.gl_analyze_off_learning,
    R.string.gl_analyze_off_llm,
    R.string.gl_analyze_off_key -> R.string.gl_analyze_need_llm
    else -> null
}

/**
 * The other spellings a candidate recorded, most frequent first. The column is
 * a JSON array written by the scanner; anything else shows no chips rather than
 * failing the list.
 */
internal fun candidateVariants(row: GlossaryCandidateEntity): List<String> {
    val raw = row.variantsJson ?: return emptyList()
    val parsed = runCatching { Json.decodeFromString<List<String>>(raw) }.getOrNull()
        ?: return emptyList()
    return parsed.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}

/** Cover slots: a hub row thumb, and the shared glossary header's plate. */
internal val RowCoverSize = DpSize(36.dp, 48.dp)
internal val HeaderCoverSize = DpSize(48.dp, 64.dp)

/**
 * One cover of a glossary: a linked book's art, or the first letter of what
 * the row calls it. An unlinked pack never leaves an empty plate.
 */
@Composable
internal fun GlossaryCover(title: String, coverUrl: String?, modifier: Modifier) {
    BookCover(
        title = title,
        coverUrl = coverUrl,
        showInitial = true,
        corner = MiruRadius.Cover,
        modifier = modifier,
    )
}

/** One library book as the link and the create-glossary pickers list it. */
internal data class BookPick(
    val title: String,
    val url: String,
    val coverUrl: String?,
    /** The book's own original language: a new shared glossary starts from it. */
    val originLanguage: String? = null,
)

/**
 * The one book picker of the glossary screens: the shared glossary's link and
 * the new-glossary form both list the library here.
 */
@Composable
internal fun BookPickerSheet(
    title: String,
    selectedUrl: String?,
    onPick: (BookPick) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext as MiruApp }
    var picks by remember { mutableStateOf<List<BookPick>?>(null) }
    var query by remember { mutableStateOf("") }
    val needle = query.trim()
    val shown = remember(picks, needle) {
        picks.orEmpty().filter {
            needle.isEmpty() || it.title.contains(needle, ignoreCase = true)
        }
    }

    // The library is read once per open; the filter stays local.
    LaunchedEffect(Unit) {
        picks = try {
            withContext(Dispatchers.IO) {
                app.libraryRepository.libraryBooks().map { book ->
                    BookPick(
                        title = book.title,
                        url = book.url,
                        coverUrl = resolveStoredCover(app.coverStore, book.bookId, book.coverUrl),
                        originLanguage = book.originLanguage,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            MiruLog.w("glossary", "event=link-books-failed error=${err::class.simpleName}")
            emptyList()
        }
    }

    AppBottomSheet(
        title = title,
        description = stringResource(R.string.gl_link_book_desc),
        onClose = onClose,
        compact = true,
        contentScrollable = false,
        stickyHeader = {
            MiruSearchBar(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.lib_search_hint),
                onClear = { query = "" },
                plate = false,
            )
        },
    ) {
        when {
            picks == null -> Box(
                modifier = Modifier.fillMaxWidth().padding(MiruSpace.Xl),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            shown.isEmpty() -> Box(Modifier.fillMaxWidth().padding(MiruSpace.M)) {
                GlossaryHint(
                    stringResource(
                        if (needle.isEmpty()) R.string.gl_link_empty else R.string.gl_empty_filter,
                    ),
                )
            }
            else -> LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(shown, key = { it.url }) { pick ->
                    MiruPickerRow(
                        title = pick.title,
                        selected = pick.url == selectedUrl,
                        onClick = { onPick(pick) },
                        leading = {
                            GlossaryCover(
                                title = pick.title,
                                coverUrl = pick.coverUrl,
                                modifier = Modifier
                                    .width(MiruSize.ControlCompact)
                                    .aspectRatio(1f / 1.45f),
                            )
                        },
                    )
                }
            }
        }
    }
}

/**
 * One term as the list draws it: a scan line with its original, its category
 * and its translation, which opens into the editor in place. The line is the
 * affordance — no empty card, no sheet on tap.
 */
@Composable
internal fun TermRow(
    item: GlossaryTermItem,
    glossary: GlossaryEntity,
    targetLang: String,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    val extra = LocalMiruExtraColors.current
    val context = LocalContext.current
    val repo = remember(context) { (context.applicationContext as MiruApp).glossaryRepository }
    val uiScope = rememberCoroutineScope()
    val category = categoryOf(item.term.category)
    val translation = item.preferred?.takeIf { it.isNotBlank() }

    MiruCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(0.dp),
    ) {
        // Only the line toggles: inside the expanded body every tap belongs to
        // a field or a chip, and collapsing on one would throw the edit away.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onToggleExpand)
                .padding(horizontal = MiruPad.CardH, vertical = MiruSpace.S),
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
                        text = item.term.canonicalOriginal,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (item.term.ignored) {
                        MiruTag(label = stringResource(R.string.gl_ignored_badge), emphasized = true)
                    }
                    if (category != null) {
                        MiruTag(label = stringResource(categoryLabel(category)))
                    }
                }
                Text(
                    text = translation ?: stringResource(R.string.gl_fill_translation),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (translation != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        extra.muted
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = stringResource(
                    if (expanded) R.string.gl_collapse else R.string.gl_expand,
                ),
                tint = extra.muted,
                modifier = Modifier.size(MiruSize.IconCompact),
            )
        }

        if (expanded) {
            val state = remember(item.term.termUid) {
                TermEditorState(
                    repo = repo,
                    scope = uiScope,
                    bookId = null,
                    targetLang = targetLang,
                    termUid = item.term.termUid,
                    createGlossaryId = null,
                    initial = TermRecord(item.term, glossary, item.preferred, item.variants),
                    onClose = onToggleExpand,
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = MiruPad.CardH, end = MiruPad.CardH, bottom = MiruSpace.S),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(MiruSize.Stroke)
                        .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                )
                TermEditorBody(state, modifier = Modifier.padding(top = MiruSpace.S))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = MiruSpace.Xs),
                ) {
                    MiruCompactButton(
                        label = stringResource(R.string.gl_cancel),
                        onClick = onToggleExpand,
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f),
                    )
                    MiruCompactButton(
                        label = stringResource(R.string.gl_save),
                        onClick = { state.save() },
                        enabled = state.canSave,
                        busy = state.busy,
                        selected = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** Quiet inline explanation used under controls and above empty lists. */
@Composable
internal fun GlossaryHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = LocalMiruExtraColors.current.muted,
        modifier = modifier,
    )
}
