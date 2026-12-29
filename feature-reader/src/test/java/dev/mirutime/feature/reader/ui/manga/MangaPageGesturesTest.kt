package dev.mirutime.feature.reader.ui.manga

import dev.mirutime.feature.reader.MangaTapSide
import dev.mirutime.feature.reader.mangaTapSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaPageGesturesTest {

    @Test
    fun tapZonesMatchQuarterBoundaries() {
        assertEquals(MangaTapSide.Left, mangaTapSide(99.9f, 400f))
        assertEquals(MangaTapSide.Center, mangaTapSide(100f, 400f))
        assertEquals(MangaTapSide.Center, mangaTapSide(300f, 400f))
        assertEquals(MangaTapSide.Right, mangaTapSide(300.1f, 400f))
        assertEquals(MangaTapSide.Center, mangaTapSide(10f, 0f))
    }

    @Test
    fun tapFractionClampsToCenterForZeroWidth() {
        assertEquals(0.5f, mangaTapFraction(200f, 400), 0f)
        assertEquals(0f, mangaTapFraction(0f, 400), 0f)
        assertEquals(1f, mangaTapFraction(400f, 400), 0f)
        assertEquals(0.5f, mangaTapFraction(50f, 0), 0f)
    }

    @Test
    fun tapSlopIsInclusive() {
        assertTrue(isWithinTapSlop(10f, -10f, 10f))
        assertFalse(isWithinTapSlop(10.1f, 0f, 10f))
        assertFalse(isWithinTapSlop(0f, -10.1f, 10f))
    }

    @Test
    fun secondTapNeedsSinglePointerInWindow() {
        assertTrue(isSecondTapWithinTimeout(1, lastTapUpTime = 1000L, eventTime = 1299L, doubleTapTimeout = 300L))
        assertFalse(isSecondTapWithinTimeout(1, lastTapUpTime = 1000L, eventTime = 1300L, doubleTapTimeout = 300L))
        assertFalse(isSecondTapWithinTimeout(1, lastTapUpTime = 0L, eventTime = 100L, doubleTapTimeout = 300L))
        assertFalse(isSecondTapWithinTimeout(2, lastTapUpTime = 1000L, eventTime = 1100L, doubleTapTimeout = 300L))
    }

    @Test
    fun swipeNeedsThresholdAndHorizontalSlope() {
        // 18% of 1000 px = 180 px; strictly greater.
        assertEquals(1, mangaSwipeDirection(dx = -181f, dy = 0f, width = 1000, zoomed = false, multiTouch = false))
        assertEquals(-1, mangaSwipeDirection(dx = 181f, dy = 0f, width = 1000, zoomed = false, multiTouch = false))
        assertNull(mangaSwipeDirection(dx = -180f, dy = 0f, width = 1000, zoomed = false, multiTouch = false))
        assertNull(mangaSwipeDirection(dx = 180f, dy = 0f, width = 1000, zoomed = false, multiTouch = false))
        assertNull(mangaSwipeDirection(dx = -179f, dy = 0f, width = 1000, zoomed = false, multiTouch = false))
    }

    @Test
    fun swipeRejectsDiagonalVerticalAndBlockedGestures() {
        // |dx| must exceed |dy| * 1.4: 200 vs 150 -> 200 <= 210 so rejected; 200 vs 100 accepted.
        assertNull(mangaSwipeDirection(dx = -200f, dy = 150f, width = 1000, zoomed = false, multiTouch = false))
        assertEquals(1, mangaSwipeDirection(dx = -200f, dy = 100f, width = 1000, zoomed = false, multiTouch = false))
        assertEquals(-1, mangaSwipeDirection(dx = 200f, dy = -100f, width = 1000, zoomed = false, multiTouch = false))
        assertNull(mangaSwipeDirection(dx = -300f, dy = 0f, width = 1000, zoomed = true, multiTouch = false))
        assertNull(mangaSwipeDirection(dx = -300f, dy = 0f, width = 1000, zoomed = false, multiTouch = true))
        assertNull(mangaSwipeDirection(dx = -300f, dy = 0f, width = 0, zoomed = false, multiTouch = false))
        assertNull(mangaSwipeDirection(dx = 0f, dy = 0f, width = 1000, zoomed = false, multiTouch = false))
    }
}
