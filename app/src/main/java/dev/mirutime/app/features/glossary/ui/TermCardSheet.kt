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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.glossary.CandidateExtractor
import dev.mirutime.glossary.ExtractedCandidate
import dev.mirutime.glossary.sanitizeTermText
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.MiruButton
import dev.mirutime.uikit.MiruChipFlow
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruSpace

/**
 * Extracts distinct original-script terminology candidate phrases from a
 * single paragraph when adding a glossary term from translated text selection.
 */
internal fun extractBlockCandidatePhrases(
    originalBlockText: String,
    sourceLanguage: String?,
    limit: Int = 8,
): List<String> {
    if (originalBlockText.isBlank()) return emptyList()
    return CandidateExtractor.extractFromBlocks(
        blocks = listOf(originalBlockText),
        sourceLanguage = sourceLanguage,
    )
        .sortedWith(
            compareByDescending<ExtractedCandidate> { it.midSentenceCount > 0 }
                .thenByDescending { it.wordCount }
                .thenByDescending { it.count }
                .thenByDescending { it.canonicalOriginal.length },
        )
        .map { it.canonicalOriginal }
        .distinct()
        .take(limit)
}

/**
 * The reader's container for one term: a sheet over the same editor the
 * glossary list expands in place. The list no longer opens this — a tap on a
 * row expands it — but a tap on an underlined term in the text has nowhere to
 * expand to, so the sheet stays as the reader's shape of the same editor.
 */
@Composable
internal fun TermCardSheet(
    bookId: Long?,
    targetLang: String,
    termUid: String?,
    glossaryId: Long?,
    /** A candidate's source to start a new term with; ignored when editing. */
    initialSource: String? = null,
    /** The translation the candidate already carries; ignored when editing. */
    initialTranslation: String? = null,
    /** The candidate's other spellings, already known variants of a new term. */
    initialVariants: List<String> = emptyList(),
    /** Original paragraph of the selected translation, shown for candidates. */
    originalBlockText: String? = null,
    /** Source language of the book, used to extract original candidates. */
    sourceLanguage: String? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val repo = remember(context) { (context.applicationContext as MiruApp).glossaryRepository }
    val uiScope = rememberCoroutineScope()
    val creating = termUid == null
    var reloadToken by remember(termUid) { mutableIntStateOf(0) }

    val state = remember(termUid, targetLang, initialSource, initialTranslation, initialVariants, sourceLanguage, reloadToken) {
        TermEditorState(
            repo = repo,
            scope = uiScope,
            bookId = bookId,
            targetLang = targetLang,
            termUid = termUid,
            createGlossaryId = glossaryId,
            initial = null,
            initialSource = initialSource,
            initialTranslation = initialTranslation,
            initialVariants = initialVariants,
            createSourceLanguage = sourceLanguage,
            onClose = onDismiss,
        )
    }

    LaunchedEffect(state) { state.load() }

    AppBottomSheet(
        title = stringResource(if (creating) R.string.gl_card_new else R.string.gl_card_title),
        description = stringResource(R.string.gl_card_desc),
        onClose = { if (!state.busy) onDismiss() },
        doneLabel = stringResource(R.string.gl_save),
        doneEnabled = state.canSave,
        doneBusy = state.busy,
        closeEnabled = !state.busy,
        onDone = { state.save() },
        compact = true,
    ) {
        when {
            state.loading -> Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = MiruSpace.L),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }

            state.loadFailed -> Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = MiruSpace.M),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(MiruSpace.S),
            ) {
                Text(
                    text = stringResource(R.string.gl_load_failed),
                    color = MaterialTheme.colorScheme.error,
                )
                MiruButton(onClick = { reloadToken += 1 }) {
                    Text(stringResource(R.string.gl_retry))
                }
            }

            else -> Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
            ) {
                if (targetLang.isBlank()) {
                    GlossaryHint(stringResource(R.string.gl_no_target))
                }
                if (state.isCreating && !originalBlockText.isNullOrBlank()) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                    ) {
                        Text(
                            text = stringResource(R.string.gl_original_block),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            text = originalBlockText,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val candidates = remember(originalBlockText, sourceLanguage) {
                            extractBlockCandidatePhrases(originalBlockText, sourceLanguage)
                        }
                        if (candidates.isNotEmpty()) {
                            GlossaryHint(stringResource(R.string.gl_candidates_hint))
                            MiruChipFlow(modifier = Modifier.fillMaxWidth()) {
                                candidates.forEach { candidate ->
                                    MiruFilterChip(
                                        selected = candidate == sanitizeTermText(state.source),
                                        onClick = {
                                            state.source = candidate
                                            state.failed = false
                                        },
                                        label = candidate,
                                        touchTarget = CompactChipTouch,
                                    )
                                }
                            }
                        }
                    }
                }
                TermEditorBody(state)
            }
        }
    }
}
