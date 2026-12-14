package dev.mirutime.app.features.glossary.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.app.features.glossary.data.AnalysisPreview
import dev.mirutime.app.features.glossary.data.AnalysisResult
import dev.mirutime.app.features.glossary.data.analysisChapterIndexes
import dev.mirutime.core.log.MiruLog
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.MiruCardType
import dev.mirutime.uikit.MiruChipFlow
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruInlineField
import dev.mirutime.uikit.MiruSpace
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AnalysisScope { ALL, RANGE }

/**
 * Analyze book: re-translates a selection so the glossary learns its terms.
 * Sizes the selection before anything is sent, then follows the run to its
 * result; nothing here writes terms itself — the translation pipeline does.
 */
@Composable
internal fun AnalyzeBookSheet(
    bookId: Long,
    bookUrl: String,
    /** Why the run cannot start here; null when the gate is open. */
    @StringRes blocker: Int?,
    onClose: () -> Unit,
    onFinished: () -> Unit,
) {
    val context = LocalContext.current
    // Group digits the way the UI locale does; the observable locale read keeps
    // lint quiet and the line correct after a locale change.
    val locale = LocalConfiguration.current.locales[0]
    val app = remember(context) { context.applicationContext as MiruApp }
    val analysis = remember(app) { app.readerGraph.glossaryAnalysis }
    val scope = rememberCoroutineScope()

    // The valid From/To bounds: the chapter numbers this book actually has.
    var numbers by remember(bookId) { mutableStateOf<List<Int>?>(null) }
    LaunchedEffect(bookId) {
        numbers = withContext(Dispatchers.IO) {
            app.libraryRepository.chapters(bookId).map { it.idx }.filter { it > 0 }.distinct().sorted()
        }
    }

    var mode by rememberSaveable(bookId) { mutableStateOf(AnalysisScope.ALL) }
    var from by rememberSaveable(bookId) { mutableStateOf("") }
    var to by rememberSaveable(bookId) { mutableStateOf("") }
    LaunchedEffect(numbers) {
        val loaded = numbers?.takeIf { it.isNotEmpty() } ?: return@LaunchedEffect
        if (from.isBlank()) from = loaded.first().toString()
        if (to.isBlank()) to = loaded.last().toString()
    }

    val range = if (mode == AnalysisScope.ALL) {
        null
    } else {
        val start = from.toIntOrNull()
        val end = to.toIntOrNull()
        if (start == null || end == null) IntRange.EMPTY else minOf(start, end)..maxOf(start, end)
    }
    val indexes = remember(numbers, range) { analysisChapterIndexes(numbers.orEmpty(), range) }

    // One estimate per distinct selection: body files are read once, and going
    // back to a range already sized does not read them again.
    val previews = remember(bookId) { mutableStateMapOf<IntRange?, AnalysisPreview>() }
    LaunchedEffect(analysis, bookId, range) {
        if (analysis == null || previews[range] != null) return@LaunchedEffect
        previews[range] = analysis.preview(bookId, range)
    }
    val preview = previews[range]

    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    // The selection the running job took, which the fields may no longer show.
    var runIndexes by remember { mutableStateOf<List<Int>>(emptyList()) }
    var progress by remember { mutableStateOf(0 to 0) }
    var result by remember { mutableStateOf<AnalysisResult?>(null) }
    var failed by remember { mutableStateOf(false) }

    // Cancel the job, then drop its chapters from the translation queue: a
    // cancelled wait alone would let them keep translating.
    fun cancel() {
        job?.cancel()
        job = null
        running = false
        val runner = analysis ?: return
        val picked = runIndexes
        scope.launch(Dispatchers.IO) { runner.cancel(bookId, picked) }
    }

    fun start() {
        val runner = analysis ?: return
        val picked = indexes
        if (blocker != null || running || picked.isEmpty()) return
        running = true
        failed = false
        result = null
        runIndexes = picked
        progress = 0 to picked.size
        job = scope.launch {
            try {
                result = runner.run(bookId, bookUrl, picked) { done, total -> progress = done to total }
                onFinished()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                MiruLog.w("glossary", "event=glossary-analysis-ui-failed error=${err::class.simpleName}")
                failed = true
            } finally {
                running = false
                job = null
            }
        }
    }

    AppBottomSheet(
        title = stringResource(R.string.gl_analyze),
        description = "",
        onClose = { if (!running) onClose() },
        onDismissAttempt = { running },
        doneLabel = stringResource(R.string.gl_analyze_start),
        onDone = { start() },
        doneEnabled = !running && blocker == null && indexes.isNotEmpty(),
        doneBusy = running,
        closeEnabled = !running,
        compact = true,
    ) {
        // What the run does and what it costs, before the selection: the same
        // block stays when a setting below blocks it.
        GlossaryHint(
            text = stringResource(R.string.gl_analyze_desc),
            modifier = Modifier.padding(bottom = MiruSpace.Xs),
        )
        analysisNeedLabel(blocker)?.let { need ->
            Text(
                text = stringResource(need),
                style = MiruCardType.Meta,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = MiruSpace.Xs),
            )
        }
        if (blocker == null) {
            MiruChipFlow(modifier = Modifier.fillMaxWidth()) {
                MiruFilterChip(
                    selected = mode == AnalysisScope.ALL,
                    onClick = { mode = AnalysisScope.ALL },
                    label = stringResource(R.string.gl_analyze_scope_all),
                    enabled = !running,
                    touchTarget = CompactChipTouch,
                )
                MiruFilterChip(
                    selected = mode == AnalysisScope.RANGE,
                    onClick = { mode = AnalysisScope.RANGE },
                    label = stringResource(R.string.gl_analyze_scope_range),
                    enabled = !running,
                    touchTarget = CompactChipTouch,
                )
            }
        }
        if (blocker == null && mode == AnalysisScope.RANGE) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                modifier = Modifier.fillMaxWidth(),
            ) {
                MiruInlineField(
                    value = from,
                    onValueChange = { from = it.filter(Char::isDigit).take(ChapterNumberDigits) },
                    placeholder = stringResource(R.string.gl_analyze_from),
                    contentDescription = stringResource(R.string.gl_analyze_from),
                    modifier = Modifier.weight(1f),
                )
                MiruInlineField(
                    value = to,
                    onValueChange = { to = it.filter(Char::isDigit).take(ChapterNumberDigits) },
                    placeholder = stringResource(R.string.gl_analyze_to),
                    contentDescription = stringResource(R.string.gl_analyze_to),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        val sized = preview
        when {
            blocker != null -> GlossaryHint(stringResource(blocker))
            indexes.isEmpty() -> GlossaryHint(stringResource(R.string.gl_analyze_none))
            sized == null -> GlossaryHint(stringResource(R.string.gl_analyze_checking))
            else -> Text(
                text = listOfNotNull(
                    pluralStringResource(R.plurals.gl_cand_chapters, sized.chapters, sized.chapters),
                    "~" + String.format(locale, "%,d", sized.characters) + " " +
                        stringResource(R.string.gl_analyze_chars),
                    if (sized.missingBody > 0) {
                        pluralStringResource(
                            R.plurals.gl_analyze_missing,
                            sized.missingBody,
                            sized.missingBody,
                        )
                    } else {
                        null
                    },
                ).joinToString(" · "),
                style = MiruCardType.Meta,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (blocker == null) GlossaryHint(stringResource(R.string.gl_analyze_warning))
        if (running) {
            // The chip wraps its label; a compact button fills the row and
            // would squeeze the progress line into a column of single letters.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.gl_analyze_progress, progress.first, progress.second),
                    style = MiruCardType.Meta,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                MiruFilterChip(
                    selected = false,
                    onClick = { cancel() },
                    label = stringResource(R.string.gl_cancel),
                    touchTarget = CompactChipTouch,
                )
            }
        }
        if (failed) {
            Text(
                text = stringResource(R.string.gl_analyze_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        result?.let { done ->
            // Created and re-observed terms both count as learned: reporting only
            // new ones reads as "0 terms" when every name was already stored. The
            // split stays visible, because "0 new" and "0 updated" are different
            // facts about the run.
            val learned = done.newTerms + done.updatedTerms
            // A provider failure is named, or "0 terms" would read as "nothing
            // in this selection" when the translation never arrived.
            Text(
                text = listOfNotNull(
                    stringResource(
                        R.string.gl_analyze_split,
                        pluralStringResource(R.plurals.gl_terms, learned, learned),
                        pluralStringResource(R.plurals.gl_analyze_new_terms, done.newTerms, done.newTerms),
                        pluralStringResource(
                            R.plurals.gl_analyze_updated_terms,
                            done.updatedTerms,
                            done.updatedTerms,
                        ),
                    ),
                    // Replacements ride on the produced text, so a count above
                    // zero is itself the proof that a block was translated.
                    if (done.replaced > 0) {
                        pluralStringResource(R.plurals.gl_analyze_replaced, done.replaced, done.replaced)
                    } else {
                        null
                    },
                    if (done.failed > 0) {
                        pluralStringResource(R.plurals.gl_analyze_failed_count, done.failed, done.failed)
                    } else {
                        null
                    },
                    // A chapter that could not be downloaded or had nothing to
                    // translate is not a failure but must not vanish either.
                    if (done.skipped > 0) {
                        pluralStringResource(
                            R.plurals.gl_analyze_skipped_count,
                            done.skipped,
                            done.skipped,
                        )
                    } else {
                        null
                    },
                ).joinToString(" · "),
                style = MiruCardType.Meta,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** Chapter numbers run to four digits; more is a typo, not a chapter. */
private const val ChapterNumberDigits = 4
