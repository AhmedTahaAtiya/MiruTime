package dev.mirutime.app.features.reader.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.mirutime.app.features.glossary.ui.TermCardSheet
import dev.mirutime.app.features.reader.data.EditTermSheetRequest
import dev.mirutime.app.features.reader.data.resolveUniqueBookId
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.glossary.normalizeLanguageTag
import dev.mirutime.translator.LanguageCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reader entry point into the one term card. A tap carries only the term uid
 * and the book, so the book id and the target language are resolved here.
 */
@Composable
internal fun EditTermSheet(
    request: EditTermSheetRequest,
    libraryRepository: LibraryRepository?,
    targetLanguageForBook: (String) -> String,
    onDismiss: () -> Unit,
) {
    val tap = request as? EditTermSheetRequest.FromTap ?: return
    val rawTarget = targetLanguageForBook(tap.bookUrl)
    val targetLang = remember(rawTarget) {
        normalizeLanguageTag(
            runCatching { LanguageCode.parse(rawTarget).value }.getOrDefault(rawTarget),
        )
    }
    var bookId by remember(request) { mutableStateOf<Long?>(null) }
    var resolved by remember(request) { mutableStateOf(false) }

    LaunchedEffect(request, libraryRepository) {
        bookId = withContext(Dispatchers.IO) {
            resolveUniqueBookId(libraryRepository, tap.bookUrl)
        }
        if (bookId == null) {
            MiruLog.w("glossary", "event=term-card-no-book")
            onDismiss()
        }
        resolved = true
    }

    if (!resolved) return
    val resolvedBookId = bookId ?: return
    TermCardSheet(
        bookId = resolvedBookId,
        targetLang = targetLang,
        termUid = tap.termUid,
        glossaryId = null,
        onDismiss = onDismiss,
    )
}
