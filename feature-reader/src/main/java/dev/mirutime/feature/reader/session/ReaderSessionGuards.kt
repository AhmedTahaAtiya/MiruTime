package dev.mirutime.feature.reader.session

import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.core.reader.sameBookKey

/**
 * True when the session state belongs to [routeBookUrl]. The session store is
 * app-scoped and survives route switches; effects must not read or extend the
 * previous book's documents and chapter list while the new open is loading.
 */
internal fun sessionBelongsToRoute(state: ReaderSessionState, routeBookUrl: String): Boolean {
    if (routeBookUrl.isBlank()) return false
    val book = state.book ?: return false
    if (!sameBookKey(book.bookUrl, routeBookUrl)) return false
    return state.documents.values.all { sameBookKey(it.bookUrl, routeBookUrl) }
}

/**
 * Loose check for a single document/route pair. Used by ports that only see
 * one document without the whole session state.
 */
internal fun documentBelongsToBook(document: ReaderDocument, bookUrl: String): Boolean =
    sameBookKey(document.bookUrl, bookUrl)
