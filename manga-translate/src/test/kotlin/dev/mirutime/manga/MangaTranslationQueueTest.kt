package dev.mirutime.manga

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test

class MangaTranslationQueueTest {

    @Test
    fun `request forwards chapter context into page translation`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val file = kotlin.io.path.createTempFile("manga-page", ".png").toFile()
        try {
            val expected = MangaTranslateContext(
                bookTitle = "My Manga",
                chapterIndex = 3,
                chapterTitle = "Chapter 3",
            )
            var captured: MangaTranslateContext? = null
            val queue = MangaTranslationQueue(
                translatePage = { _, _, _, _, context ->
                    captured = context
                    MangaPageOutcome.Cached
                },
                scope = scope,
                pageFile = { file },
            )
            queue.request(
                urls = listOf("https://x/p1"),
                currentIndex = 0,
                ahead = 0,
                bookUrl = "https://x/book",
                context = expected,
            )
            assertEquals(expected.copy(pageIndex = 0), captured)
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun `queue maps page url to the original chapter index in the window`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val file = kotlin.io.path.createTempFile("manga-page", ".png").toFile()
        try {
            val captured = mutableListOf<Pair<String, MangaTranslateContext>>()
            val queue = MangaTranslationQueue(
                translatePage = { url, _, _, _, context ->
                    captured += url to context
                    MangaPageOutcome.Cached
                },
                scope = scope,
                pageFile = { file },
            )
            val urls = listOf("u0", "u1", "u2", "u3", "u4")
            queue.request(
                urls = urls,
                currentIndex = 2,
                ahead = 1,
                bookUrl = "https://x/book",
                context = MangaTranslateContext(bookTitle = "Manga", chapterIndex = 4, chapterTitle = "Ch 4"),
            )
            // Unconfined runs the worker synchronously until the window is complete.
            assertEquals(listOf("u2", "u3"), captured.map { it.first })
            assertEquals(2, captured[0].second.pageIndex)
            assertEquals(3, captured[1].second.pageIndex)
            assertEquals("Ch 4", captured[1].second.chapterTitle)
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun `bumpRevisions increments non-blank urls monotonically for reader reload on toggle`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val queue = MangaTranslationQueue(
                translatePage = { _, _, _, _, _ -> MangaPageOutcome.Cached },
                scope = scope,
                pageFile = { null },
            )
            queue.markReady("https://x/p1")
            queue.markReady("https://x/p2")
            queue.forget(listOf("https://x/p1", "https://x/p2"))
            assertEquals(emptySet<String>(), queue.ready.value)

            queue.bumpRevisions(listOf("https://x/p1", "", "https://x/p2"))
            assertEquals(mapOf("https://x/p1" to 1, "https://x/p2" to 1), queue.revisions.value)

            queue.bumpRevisions(listOf("https://x/p1", "https://x/p3"))
            assertEquals(
                mapOf("https://x/p1" to 2, "https://x/p2" to 1, "https://x/p3" to 1),
                queue.revisions.value,
            )
        } finally {
            scope.cancel()
        }
    }
}
