package dev.mirutime.app.features.book.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ExtractHtmlImageUrlsTest {
    @Test
    fun `extracts primary, lazy fallback skipping svg placeholder, data-actualsrc, and unquoted src`() {
        val html = """
            <p><img src="https://cdn.site/a.jpg?x=1&amp;y=2"/></p>
            <p><img src="data:image/svg+xml;base64,abc" data-src="https://cdn.site/lazy.webp"/></p>
            <p><img data-actualsrc="/images/rel.png"/></p>
            <p><img src=https://cdn.site/unquoted.png></p>
            <p><img src="data:image/svg+xml;base64,only-placeholder"/></p>
        """.trimIndent()
        val urls = extractHtmlImageUrls(html, "https://novel.site/book/1/ch-2")
        assertEquals(
            listOf(
                "https://cdn.site/a.jpg?x=1&y=2",
                "https://cdn.site/lazy.webp",
                "https://novel.site/images/rel.png",
                "https://cdn.site/unquoted.png",
            ),
            urls,
        )
    }
}
