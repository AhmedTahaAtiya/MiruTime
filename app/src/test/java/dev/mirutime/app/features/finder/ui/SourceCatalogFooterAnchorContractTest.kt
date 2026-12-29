package dev.mirutime.app.features.finder.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Regression: the footer is the only grid item before the first page lands.
// A stable key makes LazyGrid keep it as the scroll anchor when books are
// inserted above, so a fresh catalogue opens at the bottom instead of the top.
class SourceCatalogFooterAnchorContractTest {

    private fun screen(): String = sequenceOf(
        File("src/main/java/dev/mirutime/app/features/finder/ui/SourceCatalogScreen.kt"),
        File("app/src/main/java/dev/mirutime/app/features/finder/ui/SourceCatalogScreen.kt"),
        File("../app/src/main/java/dev/mirutime/app/features/finder/ui/SourceCatalogScreen.kt"),
    ).firstOrNull { it.isFile }?.readText()
        ?: error("source not found: SourceCatalogScreen.kt")

    @Test
    fun `catalogue footer item is unkeyed so it cannot become the scroll anchor`() {
        val catalog = screen()
        assertFalse(catalog.contains("key = \"footer\""))
        assertTrue(catalog.contains("item(span = { GridItemSpan(maxLineSpan) }) {"))
    }
}
