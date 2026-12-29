package dev.mirutime.feature.reader.session

import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.app.features.reader.document.ReaderBook
import dev.mirutime.app.features.reader.document.ReaderChapter
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.core.reader.libraryBookKey
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderSessionGuardsTest {

    private fun doc(bookUrl: String, chapterUrl: String = "$bookUrl#chapter=1") = ReaderDocument(
        bookUrl = bookUrl,
        chapterUrl = chapterUrl,
        chapterIndex = 1,
        title = "Chapter 1",
        blocks = listOf(ReaderBlock(BlockId(chapterUrl, 0), BlockKind.Paragraph, "text")),
    )

    private fun state(bookUrl: String?, documents: Map<Int, ReaderDocument>) = ReaderSessionState(
        book = bookUrl?.let { ReaderBook(it, "Book", listOf(ReaderChapter("$it#chapter=1", 1, "Chapter 1", false))) },
        chapters = bookUrl?.let { listOf(ReaderChapter("$it#chapter=1", 1, "Chapter 1", false)) }.orEmpty(),
        documents = documents,
    )

    @Test
    fun `session belongs to route with canonical key and raw url`() {
        val raw = "https://site.example/book"
        val key = libraryBookKey("install-a", raw)

        assertTrue(sessionBelongsToRoute(state(key, mapOf(1 to doc(raw))), key))
        assertTrue(sessionBelongsToRoute(state(raw, mapOf(1 to doc(key))), key))
        assertTrue(sessionBelongsToRoute(state(key, mapOf(1 to doc(key))), raw))
    }

    @Test
    fun `session rejects other install same url and stale documents`() {
        val raw = "https://site.example/book"
        val keyA = libraryBookKey("install-a", raw)
        val keyB = libraryBookKey("install-b", raw)

        assertFalse(sessionBelongsToRoute(state(keyB, mapOf(1 to doc(raw))), keyA))
        assertFalse(sessionBelongsToRoute(state(keyA, mapOf(1 to doc(keyA), 2 to doc(keyB))), keyA))
        assertFalse(sessionBelongsToRoute(state(null, emptyMap()), keyA))
        assertFalse(sessionBelongsToRoute(state(keyA, emptyMap()), ""))
        assertFalse(sessionBelongsToRoute(state(keyA, emptyMap()), "   "))
    }

    @Test
    fun `document guard accepts same canonical book and rejects another install`() {
        val raw = "https://site.example/book"
        val keyA = libraryBookKey("install-a", raw)

        assertTrue(documentBelongsToBook(doc(raw), keyA))
        assertTrue(documentBelongsToBook(doc(keyA), raw))
        assertFalse(documentBelongsToBook(doc(libraryBookKey("install-b", raw)), keyA))
        assertFalse(documentBelongsToBook(doc("https://site.example/other"), keyA))
        assertFalse(documentBelongsToBook(doc(""), keyA))
    }
}
