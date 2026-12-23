package dev.mirutime.app.features.finder.ui

import org.junit.Assert.assertEquals
import org.junit.Test

// Search is pinned outside the grid, so non-OPDS books start at index 0.
// OPDS feeds pass the number of section/facet/sort rows rendered above books.
class CatalogScrollIndexTest {

    @Test
    fun `non-OPDS books start at grid index 0`() {
        assertEquals(0, bookIndexFromGridIndex(0))
        assertEquals(1, bookIndexFromGridIndex(1))
        assertEquals(2, bookIndexFromGridIndex(2))
    }

    @Test
    fun `OPDS headers are subtracted when mapping to book index`() {
        assertEquals(0, bookIndexFromGridIndex(0, headerCount = 2))
        assertEquals(0, bookIndexFromGridIndex(2, headerCount = 2))
        assertEquals(1, bookIndexFromGridIndex(3, headerCount = 2))
    }

    @Test
    fun `a book index maps back to its grid slot`() {
        assertEquals(0, gridIndexForBookIndex(0))
        assertEquals(2, gridIndexForBookIndex(2))
        assertEquals(4, gridIndexForBookIndex(2, headerCount = 2))
    }
}
