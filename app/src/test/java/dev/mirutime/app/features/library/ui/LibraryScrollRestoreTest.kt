package dev.mirutime.app.features.library.ui

import dev.mirutime.app.features.library.domain.ContentType
import dev.mirutime.app.features.library.domain.LibrarySort
import dev.mirutime.app.features.library.domain.SortDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryScrollRestoreTest {

    @Test
    fun `no saved position loads one page`() {
        assertEquals(1, restorePageCount(firstVisibleIndex = null, columns = 3))
        assertEquals(1, restorePageCount(firstVisibleIndex = 0, columns = 3))
    }

    @Test
    fun `rows above a page size stay on the first page`() {
        assertEquals(1, restorePageCount(firstVisibleIndex = 59, columns = 1))
        assertEquals(1, restorePageCount(firstVisibleIndex = 13, columns = 3))
    }

    @Test
    fun `grid rows map to the books under them`() {
        // 60 rows of one book each: exactly one page.
        assertEquals(1, restorePageCount(firstVisibleIndex = 60, columns = 1))
        // 21 grid rows at three columns are 63 books: the second page is needed.
        assertEquals(2, restorePageCount(firstVisibleIndex = 21, columns = 3))
    }

    @Test
    fun `list mode uses effective column count of 1`() {
        // Index 21 in list mode is only 21 books (page 1), not 63 (page 2).
        assertEquals(1, restorePageCount(firstVisibleIndex = 21, columns = 1))
        // Index 100 in list mode needs 2 pages (100 / 60), not 5.
        assertEquals(2, restorePageCount(firstVisibleIndex = 100, columns = 1))
    }

    @Test
    fun `a deep position is capped at max reload pages`() {
        assertEquals(5, restorePageCount(firstVisibleIndex = 100, columns = 3))
        assertEquals(15, restorePageCount(firstVisibleIndex = 10_000, columns = 6))
    }

    @Test
    fun `clamp restore index handles deep index beyond loaded items cleanly`() {
        assertEquals(0, clampRestoreIndex(savedIndex = 50, totalItems = 0))
        assertEquals(99, clampRestoreIndex(savedIndex = 120, totalItems = 100))
        assertEquals(42, clampRestoreIndex(savedIndex = 42, totalItems = 100))
        assertEquals(0, clampRestoreIndex(savedIndex = -3, totalItems = 10))
    }

    @Test
    fun `a broken column count never divides by zero`() {
        assertEquals(1, restorePageCount(firstVisibleIndex = 5, columns = 0))
    }

    @Test
    fun `a restore waits for the rows and the pages under them`() {
        // Skeleton frame: nothing to scroll.
        assertFalse(
            scrollRestoreReady(savedIndex = 40, rows = 0, pagesLoaded = 3, hasMore = true, columns = 3),
        )
        // Rows are back but the pages under row 40 are still loading.
        assertFalse(
            scrollRestoreReady(savedIndex = 40, rows = 60, pagesLoaded = 1, hasMore = true, columns = 3),
        )
        assertTrue(
            scrollRestoreReady(savedIndex = 40, rows = 60, pagesLoaded = 3, hasMore = true, columns = 3),
        )
        // A library that shrank restores as close as its last row.
        assertTrue(
            scrollRestoreReady(savedIndex = 40, rows = 12, pagesLoaded = 1, hasMore = false, columns = 3),
        )
        // A partial reload failure unblocks restore instead of stalling forever.
        assertTrue(
            scrollRestoreReady(savedIndex = 40, rows = 60, pagesLoaded = 1, hasMore = true, columns = 3, moreError = true),
        )
    }

    @Test
    fun `library active filter count counts sources genres type and non-default sort`() {
        assertEquals(
            0,
            libraryActiveFilterCount(
                sources = emptySet(),
                genres = emptySet(),
                type = null,
                sort = LibrarySort.LastRead,
                sortDir = SortDirection.Desc,
                sortEnabled = true,
            ),
        )
        assertEquals(
            4,
            libraryActiveFilterCount(
                sources = setOf("src1", "src2"),
                genres = setOf("fantasy"),
                type = ContentType.Novel,
                sort = LibrarySort.LastRead,
                sortDir = SortDirection.Desc,
                sortEnabled = true,
            ),
        )
        assertEquals(
            1,
            libraryActiveFilterCount(
                sources = emptySet(),
                genres = emptySet(),
                type = null,
                sort = LibrarySort.Title,
                sortDir = SortDirection.Desc,
                sortEnabled = true,
            ),
        )
        // Sort does not apply while searching (bm25).
        assertEquals(
            0,
            libraryActiveFilterCount(
                sources = emptySet(),
                genres = emptySet(),
                type = null,
                sort = LibrarySort.Title,
                sortDir = SortDirection.Asc,
                sortEnabled = false,
            ),
        )
    }

    @Test
    fun `view cache matches filterKey updates scroll only for same signature and ignores loading`() {
        LibraryViewCache.clear()
        val sig = LibraryScrollSignature(listShape = "Grid:3:Overlay", filterKey = "filters-a")
        val otherShape = sig.copy(listShape = "List:1:Horizontal")
        val loadingSnapshot = LibraryViewSnapshot(
            signature = sig,
            pager = LibraryPagerState(loadingFirst = true, pagesLoaded = 1),
            shelves = emptyList(),
            lastRead = null,
            facets = dev.mirutime.data.library.LibraryFacets(emptyList(), emptyList()),
            facetsLoaded = true,
            shelfSummaries = emptyList(),
            shelfCounts = emptyMap(),
            shelfCountsLoaded = true,
            scrollIndex = 5,
            scrollOffset = 42,
        )
        LibraryViewCache.save(loadingSnapshot)
        assertEquals(null, LibraryViewCache.snapshotFor("filters-a"))

        val readySnapshot = loadingSnapshot.copy(
            pager = LibraryPagerState(loadingFirst = false, pagesLoaded = 2),
        )
        LibraryViewCache.save(readySnapshot)
        assertEquals(readySnapshot, LibraryViewCache.snapshotFor("filters-a"))
        assertEquals(null, LibraryViewCache.snapshotFor("filters-b"))

        // Mismatched listShape must not overwrite saved scroll index.
        LibraryViewCache.updateScroll(otherShape, index = 99, offset = 0)
        assertEquals(5, LibraryViewCache.snapshotFor("filters-a")?.scrollIndex)

        LibraryViewCache.updateScroll(sig, index = 12, offset = 88)
        assertEquals(12, LibraryViewCache.snapshotFor("filters-a")?.scrollIndex)
        assertEquals(88, LibraryViewCache.snapshotFor("filters-a")?.scrollOffset)

        LibraryScrollMemory.save(index = 12, offset = 88, signature = sig)
        assertEquals(12, LibraryScrollMemory.indexIfMatches(sig))

        LibraryViewCache.clear()
        assertEquals(null, LibraryViewCache.snapshotFor("filters-a"))
        assertEquals(null, LibraryScrollMemory.indexIfMatches(sig))
    }
}
