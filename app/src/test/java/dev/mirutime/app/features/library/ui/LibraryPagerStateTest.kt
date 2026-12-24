package dev.mirutime.app.features.library.ui

import dev.mirutime.app.features.library.data.LibraryPageCursor
import dev.mirutime.app.features.library.data.LibraryPageSlice
import dev.mirutime.app.features.library.domain.ContentType
import dev.mirutime.app.features.library.domain.LibraryBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryPagerStateTest {

    @Test
    fun `first page replaces rows and records the next cursor`() {
        val start = LibraryPagerState()
        val loading = start.beginFirst()
        assertTrue(loading.loadingFirst)
        assertEquals(1, loading.generation)

        val page = page("a", "b", cursor = LibraryPageCursor.Search(2), hasMore = true, total = 4)
        val applied = loading.applyFirst(loading.generation, page)

        assertEquals(listOf("a", "b"), applied.books.map { it.bookUrl })
        assertEquals(LibraryPageCursor.Search(2), applied.cursor)
        assertTrue(applied.hasMore)
        assertEquals(4, applied.total)
        assertFalse(applied.loadingFirst)
        assertEquals(1, applied.pagesLoaded)
    }

    @Test
    fun `more pages append and dedupe the same book url`() {
        val first = LibraryPagerState()
            .beginFirst()
            .let { it.applyFirst(it.generation, page("a", "b", cursor = LibraryPageCursor.Search(2), hasMore = true)) }
        val loading = first.beginMore()
        assertTrue(loading.loadingMore)
        val next = loading.applyMore(
            loading.generation,
            page("b", "c", cursor = null, hasMore = false, total = 3),
        )

        assertEquals(listOf("a", "b", "c"), next.books.map { it.bookUrl })
        assertFalse(next.hasMore)
        assertNull(next.cursor)
        assertEquals(2, next.pagesLoaded)
    }

    @Test
    fun `stale generation cannot apply first or more pages`() {
        val first = LibraryPagerState().beginFirst()
        val stale = first.generation
        val second = first.beginFirst()

        assertSame(second, second.applyFirst(stale, page("stale")))
        val more = second
            .applyFirst(second.generation, page("a", cursor = LibraryPageCursor.Search(1), hasMore = true))
            .beginMore()
        assertSame(more, more.applyMore(stale, page("stale")))
        assertEquals(listOf("a"), more.books.map { it.bookUrl })
    }

    @Test
    fun `load more waits for hasMore and is not re-entrant`() {
        val empty = LibraryPagerState()
        assertSame(empty, empty.beginMore())

        val first = LibraryPagerState()
            .beginFirst()
            .let { it.applyFirst(it.generation, page("a", cursor = LibraryPageCursor.Search(1), hasMore = true)) }
        val loading = first.beginMore()
        assertSame(loading, loading.beginMore())
        assertTrue(loading.loadingMore)
    }

    @Test
    fun `first and more failures expose retry and clear on a new load`() {
        val first = LibraryPagerState().beginFirst()
        val failed = first.failFirst(first.generation)
        assertTrue(failed.firstError)
        assertFalse(failed.loadingFirst)

        val retried = failed.beginFirst()
        assertFalse(retried.firstError)
        assertTrue(retried.loadingFirst)

        val loaded = retried.applyFirst(
            retried.generation,
            page("a", cursor = LibraryPageCursor.Search(1), hasMore = true),
        )
        val moreFail = loaded.beginMore().failMore(loaded.generation)
        assertTrue(moreFail.moreError)
        assertFalse(moreFail.loadingMore)

        val clearMore = moreFail.retryMore()
        assertFalse(clearMore.moreError)
        assertTrue(clearMore.beginMore().loadingMore)
    }

    @Test
    fun `keeping a page during refresh is exposed as refreshing`() {
        val first = LibraryPagerState()
            .beginFirst()
            .let { it.applyFirst(it.generation, page("a")) }
        val refreshing = first.beginFirst()

        assertEquals(listOf("a"), refreshing.books.map { it.bookUrl })
        assertTrue(refreshing.refreshing)
        assertTrue(refreshing.loadingFirst)
    }

    @Test
    fun `applySilentBatch preserves instance when unchanged and updates in place when changed`() {
        val initial = LibraryPagerState()
            .beginFirst()
            .let { it.applyFirst(it.generation, page("a", "b", cursor = null, hasMore = false, total = 2)) }

        val unchanged = initial.applySilentBatch(
            generation = initial.generation,
            books = initial.books,
            cursor = null,
            hasMore = false,
            total = 2,
            pagesLoaded = 1,
        )
        assertSame(initial, unchanged)

        val stale = initial.applySilentBatch(
            generation = initial.generation + 99,
            books = page("stale").books,
            cursor = null,
            hasMore = false,
            total = 1,
            pagesLoaded = 1,
        )
        assertSame(initial, stale)

        val updatedBooks = listOf(initial.books[0].copy(title = "Updated"), initial.books[1])
        val updated = initial.applySilentBatch(
            generation = initial.generation,
            books = updatedBooks,
            cursor = null,
            hasMore = false,
            total = 2,
            pagesLoaded = 1,
        )
        assertEquals("Updated", updated.books[0].title)
        assertEquals(initial.generation, updated.generation)
        assertFalse(updated.loadingFirst)
        assertFalse(updated.refreshing)
    }

    @Test
    fun `silent refresh blocks beginMore preserves concurrent append and surfaces failure`() {
        val page1 = LibraryPagerState()
            .beginFirst()
            .let { it.applyFirst(it.generation, page("a", cursor = LibraryPageCursor.Search(1), hasMore = true)) }

        val silent = page1.beginSilent()
        assertTrue(silent.silentRefreshing)
        assertTrue(silent.loadMoreBlocked)
        assertFalse(silent.beginMore().loadingMore)

        // While loadingMore is in flight, a stale silent batch must not clear loadingMore.
        val loadingMore = page1.beginMore()
        val preservedLoading = loadingMore.applySilentBatch(
            generation = loadingMore.generation,
            books = listOf(book("stale")),
            cursor = LibraryPageCursor.Search(1),
            hasMore = true,
            total = 5,
            pagesLoaded = 1,
        )
        assertTrue(preservedLoading.loadingMore)
        assertEquals(listOf("a"), preservedLoading.books.map { it.bookUrl })

        // Once page 2 is appended, a 1-page silent batch must not truncate pages 1..2.
        val page2 = loadingMore.applyMore(
            loadingMore.generation,
            page("b", cursor = LibraryPageCursor.Search(2), hasMore = false),
        )
        assertEquals(2, page2.pagesLoaded)
        val noTruncate = page2.applySilentBatch(
            generation = page2.generation,
            books = listOf(book("a-new")),
            cursor = LibraryPageCursor.Search(1),
            hasMore = true,
            total = 2,
            pagesLoaded = 1,
        )
        assertEquals(2, noTruncate.pagesLoaded)
        assertEquals(listOf("a", "b"), noTruncate.books.map { it.bookUrl })

        // Silent failure keeps visible rows, unblocks silentRefreshing, and sets firstError for retry.
        val failed = silent.failSilent(silent.generation)
        assertFalse(failed.silentRefreshing)
        assertTrue(failed.firstError)
        assertEquals(listOf("a"), failed.books.map { it.bookUrl })
    }

    @Test
    fun `load more triggers only near the end and not while blocked`() {
        assertFalse(shouldLoadMore(lastVisible = 5, total = 20, hasMore = true, loading = false))
        assertFalse(shouldLoadMore(lastVisible = 15, total = 20, hasMore = true, loading = false))
        assertTrue(shouldLoadMore(lastVisible = 16, total = 20, hasMore = true, loading = false))
        assertTrue(shouldLoadMore(lastVisible = 19, total = 20, hasMore = true, loading = false))
        // A second scroll tick while the page is in flight must not re-trigger.
        assertFalse(shouldLoadMore(lastVisible = 19, total = 20, hasMore = true, loading = true))
        assertFalse(shouldLoadMore(lastVisible = 19, total = 20, hasMore = false, loading = false))
        assertFalse(shouldLoadMore(lastVisible = 4, total = 0, hasMore = true, loading = false))
        assertTrue(
            shouldLoadMore(
                lastVisible = 19,
                total = 20,
                hasMore = true,
                loading = false,
                threshold = 1,
            ),
        )
        assertFalse(
            shouldLoadMore(
                lastVisible = 18,
                total = 20,
                hasMore = true,
                loading = false,
                threshold = 1,
            ),
        )
    }

    @Test
    fun `load more footer covers more loading and failed retry`() {
        assertTrue(showsLoadMoreFooter(hasMore = true, loading = false, error = false))
        assertTrue(showsLoadMoreFooter(hasMore = false, loading = true, error = false))
        assertTrue(showsLoadMoreFooter(hasMore = false, loading = false, error = true))
        assertFalse(showsLoadMoreFooter(hasMore = false, loading = false, error = false))

        val loaded = LibraryPagerState()
            .beginFirst()
            .let { it.applyFirst(it.generation, page("a", cursor = LibraryPageCursor.Search(1), hasMore = true)) }
        assertFalse(loaded.loadMoreBlocked)
        val loading = loaded.beginMore()
        assertTrue(loading.loadMoreBlocked)
        assertTrue(showsLoadMoreFooter(loading.hasMore, loading.loadingMore, loading.moreError))

        val failed = loading.failMore(loading.generation)
        assertTrue(failed.loadMoreBlocked)
        assertTrue(showsLoadMoreFooter(failed.hasMore, failed.loadingMore, failed.moreError))

        val retried = failed.retryMore()
        assertFalse(retried.loadMoreBlocked)
        assertTrue(retried.beginMore().loadingMore)
    }

    @Test
    fun `applyBatch replaces multiple pages atomically and blocks loadMore until committed`() {
        val initial = LibraryPagerState()
            .beginFirst()
            .let { it.applyBatch(it.generation, listOf(book("a"), book("b"), book("c")), null, false, 3, 2) }
        val refreshing = initial.beginFirst()
        assertTrue(refreshing.loadMoreBlocked)
        assertEquals(listOf("a", "b", "c"), refreshing.books.map { it.bookUrl })

        val reloaded = refreshing.applyBatch(
            generation = refreshing.generation,
            books = listOf(book("a"), book("b"), book("c"), book("d")),
            cursor = LibraryPageCursor.Search(4),
            hasMore = true,
            total = 10,
            pagesLoaded = 2,
        )
        assertEquals(listOf("a", "b", "c", "d"), reloaded.books.map { it.bookUrl })
        assertEquals(2, reloaded.pagesLoaded)
        assertFalse(reloaded.loadingFirst)
        assertFalse(reloaded.loadMoreBlocked)
        assertTrue(reloaded.hasMore)
    }

    @Test
    fun `applyBatch with moreError keeps partial pages blocks prefetch and allows retry`() {
        val refreshing = LibraryPagerState().beginFirst()
        val partial = refreshing.applyBatch(
            generation = refreshing.generation,
            books = listOf(book("a"), book("b")),
            cursor = LibraryPageCursor.Search(2),
            hasMore = true,
            total = 6,
            pagesLoaded = 1,
            moreError = true,
        )

        assertEquals(listOf("a", "b"), partial.books.map { it.bookUrl })
        assertEquals(1, partial.pagesLoaded)
        assertFalse(partial.loadingFirst)
        assertFalse(partial.firstError)
        assertTrue(partial.moreError)
        assertTrue(partial.loadMoreBlocked)
        assertTrue(showsLoadMoreFooter(partial.hasMore, partial.loadingMore, partial.moreError))

        val retried = partial.retryMore()
        assertFalse(retried.moreError)
        assertFalse(retried.loadMoreBlocked)
        val loadingNext = retried.beginMore()
        assertTrue(loadingNext.loadingMore)
        assertEquals(LibraryPageCursor.Search(2), loadingNext.cursor)
    }

    private fun page(
        vararg urls: String,
        cursor: LibraryPageCursor? = null,
        hasMore: Boolean = false,
        total: Int? = null,
    ) = LibraryPageSlice(
        books = urls.map { book(it) },
        nextCursor = cursor,
        hasMore = hasMore,
        total = total,
    )

    private fun book(url: String) = LibraryBook(
        bookUrl = url,
        title = url,
        source = "Source",
        author = "Author",
        rating = 0f,
        contentType = ContentType.Novel,
        totalChapters = 10,
        readChapters = 0,
        hasUpdate = false,
        shelfId = "reading",
        genres = emptyList(),
        lastReadRank = 0,
        lastUpdateRank = 0,
        addedRank = 0,
        lastReadLabel = "",
        continueLabel = "",
    )
}
