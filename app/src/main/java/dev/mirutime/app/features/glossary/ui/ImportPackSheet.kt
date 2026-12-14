package dev.mirutime.app.features.glossary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.app.features.glossary.data.GlossaryImportExport
import dev.mirutime.app.features.glossary.data.PackError
import dev.mirutime.app.features.glossary.data.PackParseResult
import dev.mirutime.core.log.MiruLog
import dev.mirutime.glossary.GlossaryPack
import dev.mirutime.glossary.normalizeLanguageTag
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.MiruChipFlow
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruSpace
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PackPreviewUi(
    val new: Int,
    val updated: Int,
    val conflicts: Int,
    val skipped: Int,
)

private enum class PackTarget { BOOK, SHARED }

/**
 * Pack preview: what the file is, how many terms it adds, changes or loses,
 * and where it lands — one book or every book with the pair. Nothing is
 * written before the confirm.
 */
@Composable
internal fun ImportPackSheet(
    raw: String,
    bookId: Long?,
    bookGlossaryId: Long?,
    bookTargetLang: String?,
    onClose: () -> Unit,
    onImported: (String) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val app = remember(context) { context.applicationContext as MiruApp }
    val repo = app.glossaryRepository
    val uiScope = rememberCoroutineScope()

    var loading by remember(raw) { mutableStateOf(true) }
    var parseError by remember(raw) { mutableStateOf<Int?>(null) }
    var pack by remember(raw) { mutableStateOf<GlossaryPack?>(null) }
    var bookPair by remember(bookGlossaryId) { mutableStateOf<String?>(null) }
    var bookSourceLang by remember(bookGlossaryId) { mutableStateOf<String?>(null) }
    var bookResolvedTarget by remember(bookGlossaryId) { mutableStateOf<String?>(null) }
    var target by remember(raw) { mutableStateOf(PackTarget.SHARED) }
    var preview by remember(raw) { mutableStateOf<PackPreviewUi?>(null) }
    var previewFailed by remember(raw) { mutableStateOf(false) }
    var busy by remember(raw) { mutableStateOf(false) }
    var failed by remember(raw) { mutableStateOf(false) }

    LaunchedEffect(raw, bookGlossaryId) {
        loading = true
        val result = withContext(Dispatchers.IO) {
            runCatching { GlossaryImportExport.parse(raw) }
                .onFailure { MiruLog.w("glossary", "event=pack-parse-failed error=${it::class.simpleName}") }
                .getOrNull()
        }
        when (result) {
            is PackParseResult.Ok -> {
                pack = result.pack
                parseError = null
                MiruLog.event("glossary", "pack-parse", "warnings" to result.warnings.size)
            }
            is PackParseResult.Err -> {
                pack = null
                parseError = when (result.reason) {
                    PackError.EMPTY, PackError.INVALID_JSON -> R.string.gl_pack_invalid
                    PackError.MISSING_FROM, PackError.MISSING_TO -> R.string.gl_pack_missing_lang
                    PackError.NO_TERMS -> R.string.gl_pack_no_terms
                }
            }
            null -> {
                pack = null
                parseError = R.string.gl_pack_invalid
            }
        }
        bookPair = bookGlossaryId?.let { id ->
            withContext(Dispatchers.IO) {
                repo.glossaries().firstOrNull { it.glossaryId == id }
            }?.let {
                bookSourceLang = it.sourceLanguage
                bookResolvedTarget = bookTargetLang ?: it.targetLanguage
                pairLabel(it.sourceLanguage, bookTargetLang ?: it.targetLanguage)
            }
        }
        target = PackTarget.SHARED
        loading = false
    }

    val packPair = pack?.let { pairLabel(it.from, it.to) }
    val bookFits = pack?.let { loaded ->
        bookGlossaryId != null &&
            normalizeLanguageTag(loaded.from).isNotEmpty() &&
            normalizeLanguageTag(loaded.from) == normalizeLanguageTag(bookSourceLang) &&
            normalizeLanguageTag(loaded.to) == normalizeLanguageTag(bookResolvedTarget)
    } == true

    LaunchedEffect(pack, target) {
        val loaded = pack ?: return@LaunchedEffect
        previewFailed = false
        preview = withContext(Dispatchers.IO) {
            val glossaryId = when (target) {
                PackTarget.BOOK -> bookGlossaryId
                PackTarget.SHARED -> repo.globalForPair(loaded.from, loaded.to)?.glossaryId
            }
            if (glossaryId == null) {
                PackPreviewUi(loaded.terms.size, 0, 0, 0)
            } else {
                runCatching { repo.previewPack(glossaryId, loaded) }
                    .map { PackPreviewUi(it.new, it.updated, it.conflicts, it.skipped) }
                    .getOrElse {
                        MiruLog.w("glossary", "event=pack-preview-failed error=${it::class.simpleName}")
                        // Never show invented counts: an unreadable preview
                        // disables Import instead of pretending the pack is safe.
                        previewFailed = true
                        null
                    }
            }
        }
    }

    val counts = preview
    val hasWork = counts != null && counts.new + counts.updated + counts.conflicts > 0

    fun confirm() {
        val loaded = pack ?: return
        if (busy || !hasWork) return
        busy = true
        failed = false
        uiScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val glossaryId = when (target) {
                        PackTarget.BOOK -> bookGlossaryId
                        PackTarget.SHARED -> repo.globalForPair(loaded.from, loaded.to)?.glossaryId
                            ?: repo.createGlobalGlossary(loaded.name, loaded.from, loaded.to).glossaryId
                    } ?: return@withContext null
                    repo.mergePack(glossaryId, loaded)
                }
                if (result == null) {
                    failed = true
                    return@launch
                }
                MiruLog.event(
                    "glossary",
                    "pack-import",
                    "shared" to (target == PackTarget.SHARED),
                    "new" to result.new,
                    "updated" to result.updated,
                    "conflicts" to result.conflicts,
                    "skipped" to result.skipped,
                )
                onImported(
                    resources.getString(
                        R.string.gl_pack_counts_fmt,
                        loaded.terms.size,
                        result.new,
                        result.updated,
                        result.conflicts,
                        result.skipped,
                    ),
                )
                onClose()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                MiruLog.w("glossary", "event=pack-import-failed error=${err::class.simpleName}")
                failed = true
            } finally {
                busy = false
            }
        }
    }

    val errorText = parseError
    AppBottomSheet(
        title = stringResource(R.string.gl_pack_title),
        description = if (errorText != null) {
            stringResource(errorText)
        } else {
            stringResource(R.string.gl_pack_desc)
        },
        onClose = { if (!busy) onClose() },
        doneLabel = stringResource(R.string.gl_pack_import),
        doneEnabled = hasWork && errorText == null && !busy,
        doneBusy = busy,
        closeEnabled = !busy,
        closeLabel = stringResource(R.string.gl_cancel),
        onDone = { confirm() },
        compact = true,
    ) {
        when {
            loading -> Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = MiruSpace.L),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }

            errorText != null -> Unit

            else -> {
                val loaded = pack ?: return@AppBottomSheet
                Column(verticalArrangement = Arrangement.spacedBy(MiruSpace.Xs)) {
                    Text(
                        text = loaded.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    GlossaryHint(packPair.orEmpty())
                }
                if (failed) {
                    Text(
                        text = stringResource(R.string.gl_save_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    text = stringResource(R.string.gl_scope_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                MiruChipFlow(modifier = Modifier.fillMaxWidth()) {
                    if (bookFits) {
                        MiruFilterChip(
                            selected = target == PackTarget.BOOK,
                            onClick = { target = PackTarget.BOOK },
                            label = stringResource(R.string.gl_pack_target_book),
                            enabled = !busy,
                        )
                    }
                    MiruFilterChip(
                        selected = target == PackTarget.SHARED,
                        onClick = { target = PackTarget.SHARED },
                        label = stringResource(
                            R.string.gl_pack_target_global_fmt,
                            packPair.orEmpty(),
                        ),
                        enabled = !busy,
                    )
                }
                if (!bookFits && bookPair != null) {
                    GlossaryHint(
                        stringResource(
                            R.string.gl_pack_pair_mismatch_fmt,
                            packPair.orEmpty(),
                            bookPair.orEmpty(),
                        ),
                    )
                }
                if (previewFailed) {
                    GlossaryHint(stringResource(R.string.gl_load_failed))
                }
                if (counts != null) {
                    GlossaryHint(
                        stringResource(
                            R.string.gl_pack_counts_fmt,
                            loaded.terms.size,
                            counts.new,
                            counts.updated,
                            counts.conflicts,
                            counts.skipped,
                        ),
                    )
                }
                if (counts != null && !hasWork) {
                    GlossaryHint(stringResource(R.string.gl_pack_nothing))
                }
            }
        }
    }
}
