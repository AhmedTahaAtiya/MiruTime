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
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.MiruButton
import dev.mirutime.uikit.MiruSpace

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
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val repo = remember(context) { (context.applicationContext as MiruApp).glossaryRepository }
    val uiScope = rememberCoroutineScope()
    val creating = termUid == null
    var reloadToken by remember(termUid) { mutableIntStateOf(0) }

    val state = remember(termUid, targetLang, initialSource, initialTranslation, initialVariants, reloadToken) {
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

            else -> TermEditorBody(state)
        }
    }
}
