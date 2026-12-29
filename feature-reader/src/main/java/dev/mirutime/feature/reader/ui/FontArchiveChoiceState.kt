package dev.mirutime.feature.reader.ui

import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.mirutime.feature.reader.api.ReaderAssetPort

const val FontArchiveInitialVisible = 30
const val FontArchiveVisibleStep = 30

data class PendingFontArchive(
    val uri: Uri,
    val candidates: List<ReaderAssetPort.FontCandidate>,
    val previousPath: String? = null,
)

/**
 * Reader style-sheet state for a ZIP candidate list: it survives switching to
 * the family picker or reset confirmation and is cleared whenever the chosen
 * candidate would be applied against a stale previous font path.
 */
@Stable
class FontArchiveChoiceState<T : Any> {
    var pending: T? by mutableStateOf(null)
        private set
    var inFlight: Boolean by mutableStateOf(false)
        private set

    fun offerPending(value: T) {
        pending = value
    }

    fun clearPending() {
        pending = null
    }

    fun tryBeginImport(): Boolean {
        if (inFlight) return false
        inFlight = true
        return true
    }

    fun endImport() {
        inFlight = false
    }
}

internal fun filterFontArchiveCandidates(
    candidates: List<ReaderAssetPort.FontCandidate>,
    query: String,
): List<ReaderAssetPort.FontCandidate> {
    val needle = query.trim()
    if (needle.isEmpty()) return candidates
    return candidates.filter { candidate ->
        candidate.fileName.contains(needle, ignoreCase = true) ||
            candidate.relativeDirectory.contains(needle, ignoreCase = true) ||
            candidate.displayName.contains(needle, ignoreCase = true)
    }
}
