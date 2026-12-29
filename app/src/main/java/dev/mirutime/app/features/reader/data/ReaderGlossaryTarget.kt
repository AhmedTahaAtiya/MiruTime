package dev.mirutime.app.features.reader.data

import dev.mirutime.app.features.settings.data.AppSettings

/**
 * Target language a book's glossary renders in. Mirrors the reader's glossary
 * snapshot: enabled mode, else the book's saved pair, else the global pair.
 */
internal fun glossaryTargetLanguage(bookUrl: String, activeTarget: String?): String =
    glossaryTargetLanguage(
        activeTarget = activeTarget,
        bookTarget = AppSettings.novelTranslationFor(bookUrl)?.target,
        globalTarget = AppSettings.globalTarget,
    )

internal fun glossaryTargetLanguage(
    activeTarget: String?,
    bookTarget: String?,
    globalTarget: String,
): String = listOf(activeTarget, bookTarget, globalTarget)
    .firstOrNull { !it.isNullOrBlank() }
    .orEmpty()
