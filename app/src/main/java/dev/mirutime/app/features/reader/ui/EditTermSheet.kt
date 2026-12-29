package dev.mirutime.app.features.reader.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.mirutime.app.features.glossary.ui.TermCardSheet
import dev.mirutime.app.features.reader.data.EditTermSheetRequest
import dev.mirutime.app.features.reader.data.glossaryTargetLanguage
import dev.mirutime.app.features.reader.data.resolveUniqueBookId
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.glossary.normalizeLanguageTag
import dev.mirutime.translator.LanguageCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reader entry point into the one term card: a tap or a selection carries the
 * book, so the book id and languages are resolved here. A book glossary is
 * created only when the new term is actually saved.
 */
@Composable
internal fun EditTermSheet(
    request: EditTermSheetRequest,
    libraryRepository: LibraryRepository?,
    targetLanguageForBook: (String) -> String,
    sourceLanguageForBook: (String) -> String? = { null },
    onDismiss: () -> Unit,
) {
    val rawTarget = glossaryTargetLanguage(
        bookUrl = request.bookUrl,
        activeTarget = targetLanguageForBook(request.bookUrl),
    )
    val targetLang = remember(rawTarget) {
        normalizeLanguageTag(
            runCatching { LanguageCode.parse(rawTarget).value }.getOrDefault(rawTarget),
        )
    }
    val sourceLang = sourceLanguageForBook(request.bookUrl)
    var bookId by remember(request) { mutableStateOf<Long?>(null) }
    var resolved by remember(request) { mutableStateOf(false) }

    LaunchedEffect(request, libraryRepository) {
        val id = withContext(Dispatchers.IO) {
            resolveUniqueBookId(libraryRepository, request.bookUrl)
        }
        if (id == null) {
            MiruLog.w("glossary", "event=term-card-no-book")
            onDismiss()
            return@LaunchedEffect
        }
        bookId = id
        resolved = true
    }

    if (!resolved) return
    val resolvedBookId = bookId ?: return
    when (request) {
        is EditTermSheetRequest.FromTap -> TermCardSheet(
            bookId = resolvedBookId,
            targetLang = targetLang,
            termUid = request.termUid,
            glossaryId = null,
            onDismiss = onDismiss,
        )
        is EditTermSheetRequest.FromSelection -> TermCardSheet(
            bookId = resolvedBookId,
            targetLang = targetLang,
            termUid = null,
            glossaryId = null,
            initialSource = request.selectedText.takeUnless { request.isTranslated },
            initialTranslation = request.selectedText.takeIf { request.isTranslated },
            originalBlockText = request.originalBlockText.takeIf { request.isTranslated },
            sourceLanguage = sourceLang,
            onDismiss = onDismiss,
        )
    }
}
