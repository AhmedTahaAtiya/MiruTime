package dev.mirutime.uikit

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookCardBadgesTest {
    @Test
    fun `same source is filled and count is at least one`() {
        assertEquals(MiruMembershipBadge(true, 1), memberBadge(true, 0))
        assertEquals(MiruMembershipBadge(false, 3), memberBadge(false, 3))
    }

    @Test
    fun `rating text is one decimal with no trailing zero`() {
        assertEquals("4.5", ratingText(4.5f, Locale.US))
        assertEquals("4", ratingText(4.0f, Locale.US))
        assertNull(ratingText(0f, Locale.US))
        assertNull(ratingText(5.5f, Locale.US))
    }

    @Test
    fun `top-right badge overrides the rating`() {
        val withBadge = resolveCoverBadges(
            topRightBadge = "Rank: 3",
            bottomRightBadge = null,
            bottomLeftBadge = null,
            rating = "4.5",
            selected = false,
            selectionMode = false,
            titleOnCover = false,
            bottomLeftOccupied = false,
        )
        assertEquals("Rank: 3", withBadge.topRight)
        assertNull(withBadge.topRightRating)

        val noBadge = resolveCoverBadges(
            topRightBadge = null,
            bottomRightBadge = null,
            bottomLeftBadge = null,
            rating = "4.5",
            selected = false,
            selectionMode = false,
            titleOnCover = false,
            bottomLeftOccupied = false,
        )
        assertNull(noBadge.topRight)
        assertEquals("4.5", noBadge.topRightRating)
    }

    @Test
    fun `selection hides the top-right badge`() {
        val selected = resolveCoverBadges(
            topRightBadge = "Rank: 3",
            bottomRightBadge = "12 ch",
            bottomLeftBadge = "New",
            rating = "4.5",
            selected = true,
            selectionMode = true,
            titleOnCover = false,
            bottomLeftOccupied = false,
        )
        assertNull(selected.topRight)
        assertNull(selected.topRightRating)

        val selectedOnly = resolveCoverBadges(
            topRightBadge = "Rank: 3",
            bottomRightBadge = null,
            bottomLeftBadge = null,
            rating = "4.5",
            selected = true,
            selectionMode = false,
            titleOnCover = false,
            bottomLeftOccupied = false,
        )
        assertNull(selectedOnly.topRight)
        assertNull(selectedOnly.topRightRating)

        val selectionModeOnly = resolveCoverBadges(
            topRightBadge = "Rank: 3",
            bottomRightBadge = null,
            bottomLeftBadge = null,
            rating = "4.5",
            selected = false,
            selectionMode = true,
            titleOnCover = false,
            bottomLeftOccupied = false,
        )
        assertNull(selectionModeOnly.topRight)
        assertNull(selectionModeOnly.topRightRating)
    }

    @Test
    fun `blank badge and rating strings are hidden`() {
        val badges = resolveCoverBadges(
            topRightBadge = "  ",
            bottomRightBadge = "",
            bottomLeftBadge = "\n\t",
            rating = "  ",
            selected = false,
            selectionMode = false,
            titleOnCover = false,
            bottomLeftOccupied = false,
        )
        assertNull(badges.topRight)
        assertNull(badges.topRightRating)
        assertNull(badges.bottomRight)
        assertNull(badges.bottomLeft)
    }

    @Test
    fun `title on cover hides both bottom badges`() {
        val badges = resolveCoverBadges(
            topRightBadge = "Rank: 3",
            bottomRightBadge = "12 ch",
            bottomLeftBadge = "New",
            rating = "4.5",
            selected = false,
            selectionMode = false,
            titleOnCover = true,
            bottomLeftOccupied = false,
        )
        assertEquals("Rank: 3", badges.topRight)
        assertNull(badges.bottomRight)
        assertNull(badges.bottomLeft)
    }

    @Test
    fun `occupied bottom-left hides the bottom-left badge but keeps the bottom-right one`() {
        val badges = resolveCoverBadges(
            topRightBadge = "Rank: 3",
            bottomRightBadge = "12 ch",
            bottomLeftBadge = "New",
            rating = "4.5",
            selected = false,
            selectionMode = false,
            titleOnCover = false,
            bottomLeftOccupied = true,
        )
        assertEquals("12 ch", badges.bottomRight)
        assertNull(badges.bottomLeft)

        val free = resolveCoverBadges(
            topRightBadge = null,
            bottomRightBadge = "12 ch",
            bottomLeftBadge = "New",
            rating = null,
            selected = false,
            selectionMode = false,
            titleOnCover = false,
            bottomLeftOccupied = false,
        )
        assertEquals("12 ch", free.bottomRight)
        assertEquals("New", free.bottomLeft)
    }
}
