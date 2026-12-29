package dev.mirutime.feature.reader.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import dev.mirutime.feature.reader.PagedTapLayout
import org.junit.Assert.assertEquals
import org.junit.Test

class PagedTapLayoutTest {
    private val size = IntSize(width = 1000, height = 2000)

    @Test
    fun `horizontal layout splits 25-50-25 and flips in RTL`() {
        assertEquals(PagedTapAction.Prev, resolvePagedTapAction(Offset(249f, 500f), size, PagedTapLayout.Horizontal, rtl = false))
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(250f, 500f), size, PagedTapLayout.Horizontal, rtl = false))
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(750f, 500f), size, PagedTapLayout.Horizontal, rtl = false))
        assertEquals(PagedTapAction.Next, resolvePagedTapAction(Offset(751f, 500f), size, PagedTapLayout.Horizontal, rtl = false))

        assertEquals(PagedTapAction.Next, resolvePagedTapAction(Offset(249f, 500f), size, PagedTapLayout.Horizontal, rtl = true))
        assertEquals(PagedTapAction.Prev, resolvePagedTapAction(Offset(751f, 500f), size, PagedTapLayout.Horizontal, rtl = true))
    }

    @Test
    fun `vertical layout splits top 25 percent prev middle 50 percent menu bottom 25 percent next`() {
        assertEquals(PagedTapAction.Prev, resolvePagedTapAction(Offset(500f, 499f), size, PagedTapLayout.Vertical))
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(500f, 500f), size, PagedTapLayout.Vertical))
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(500f, 1000f), size, PagedTapLayout.Vertical))
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(500f, 1500f), size, PagedTapLayout.Vertical))
        assertEquals(PagedTapAction.Next, resolvePagedTapAction(Offset(500f, 1501f), size, PagedTapLayout.Vertical))
        assertEquals(PagedTapAction.Next, resolvePagedTapAction(Offset(100f, 1900f), size, PagedTapLayout.Vertical))
    }

    @Test
    fun `one-handed layout turns forward on both left and right edges`() {
        assertEquals(PagedTapAction.Next, resolvePagedTapAction(Offset(100f, 1000f), size, PagedTapLayout.OneHanded))
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(500f, 1000f), size, PagedTapLayout.OneHanded))
        assertEquals(PagedTapAction.Next, resolvePagedTapAction(Offset(900f, 1000f), size, PagedTapLayout.OneHanded))
    }

    @Test
    fun `zero size safely resolves to menu`() {
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(0f, 0f), IntSize.Zero, PagedTapLayout.Vertical))
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(10f, 10f), IntSize(0, 100), PagedTapLayout.Horizontal))
        assertEquals(PagedTapAction.Menu, resolvePagedTapAction(Offset(50f, 0f), IntSize(100, 0), PagedTapLayout.Vertical))
    }
}
