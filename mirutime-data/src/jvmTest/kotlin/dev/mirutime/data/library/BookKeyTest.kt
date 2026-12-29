package dev.mirutime.data.library

import dev.mirutime.core.reader.sameBookKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BookKeyTest {
    @Test
    fun `key round-trips install and url`() {
        val key = libraryBookKey("install-a", "https://site/book?q=1")

        assertEquals(
            BookIdentity("install-a", "https://site/book?q=1"),
            decodeLibraryBookKey(key),
        )
        assertEquals("https://site/book?q=1", bookKeyUrl(key))
        assertEquals("install-a", bookKeyInstallId(key))
    }

    @Test
    fun `plain urls stay plain and are not decoded`() {
        assertNull(decodeLibraryBookKey("https://site/book"))
        assertEquals("https://site/book", bookKeyUrl("https://site/book"))
        assertEquals("https://site/book", libraryBookKey("", "https://site/book"))
    }

    @Test
    fun `data key and core sameBookKey agree on route key and raw url`() {
        val raw = "https://site.example/book"
        val key = libraryBookKey("install-a", raw)

        assertEquals(key, libraryBookKey("install-a", raw))
        assertTrue(sameBookKey(key, raw))
        assertTrue(sameBookKey(raw, key))
        assertTrue(sameBookKey(libraryBookKey("install-b", raw), raw))
        assertFalse(sameBookKey(key, libraryBookKey("install-b", raw)))
    }
}
