package dev.mirutime.app.features.glossary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.R
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruCardType
import dev.mirutime.uikit.MiruSpace

/**
 * Scan: what the run reads and where its finds go, so the chip never starts a
 * minute of work without saying what it does. The run itself belongs to the
 * screen; this sheet only shows it and offers the one way out.
 */
@Composable
internal fun ScanBookSheet(
    scanning: Boolean,
    /** Chapters done and total; null before the scanner reports its first one. */
    progress: Pair<Int, Int>?,
    failed: Boolean,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
) {
    AppBottomSheet(
        title = stringResource(R.string.gl_cand_scan),
        description = "",
        onClose = { if (scanning) onCancel() else onClose() },
        // A running scan is cancelled, never abandoned: dismiss is the cancel.
        onDismissAttempt = { scanning.also { if (it) onCancel() } },
        doneLabel = stringResource(R.string.gl_cand_scan),
        onDone = onStart,
        doneEnabled = !scanning,
        doneBusy = scanning,
        closeLabel = stringResource(R.string.gl_cancel),
        compact = true,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(MiruSpace.Xs)) {
            Text(
                text = stringResource(R.string.gl_scan_desc),
                style = MaterialTheme.typography.bodySmall,
                color = LocalMiruExtraColors.current.muted,
            )
            Text(
                text = stringResource(R.string.gl_scan_scope),
                style = MiruCardType.Meta,
                color = MaterialTheme.colorScheme.primary,
            )
            if (scanning) {
                progress?.let { (done, total) ->
                    Text(
                        text = stringResource(R.string.gl_cand_progress, done, total),
                        style = MiruCardType.Meta,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (failed) {
                Text(
                    text = stringResource(R.string.gl_cand_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
