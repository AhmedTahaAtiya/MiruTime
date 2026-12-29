package dev.mirutime.core.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookIdentityTest {

    @Test
    fun `library key round-trips install id and url`() {
        val rawUrl = "https://site.example/book?q=1&x=2"
        val key = libraryBookKey("install-a", rawUrl)

        assertEquals(DecodedBookKey("install-a", rawUrl), decodeBookKey(key))
        assertEquals(rawUrl, bookKeyUrl(key))
        assertEquals("install-a", bookKeyInstallId(key))
    }

    @Test
    fun `plain url stays plain and blank install keeps url`() {
        assertNull(decodeBookKey("https://site.example/book"))
        assertEquals("https://site.example/book", bookKeyUrl("https://site.example/book"))
        assertNull(bookKeyInstallId("https://site.example/book"))
        assertEquals("https://site.example/book", libraryBookKey("", "https://site.example/book"))
        assertEquals("https://site.example/book", libraryBookKey("  ", "https://site.example/book"))
    }

    @Test
    fun `library key never double-encodes`() {
        val key = libraryBookKey("install-a", "https://site.example/book")
        assertEquals(key, libraryBookKey("install-b", key))
    }

    @Test
    fun `malformed keys decode to null and are left untouched`() {
        val malformed = listOf(
            "miru-book:v1:",
            "miru-book:v1:abc:1234",
            "miru-book:v1:zz:61",
            "miru-book:v1:61:zz",
        )
        malformed.forEach { key ->
            assertNull(key, decodeBookKey(key))
            assertEquals(key, bookKeyUrl(key))
            assertNull(bookKeyInstallId(key))
        }
    }

    @Test
    fun `sameBookKey matches route key and raw url`() {
        val raw = "https://site.example/book/1"
        val keyA = libraryBookKey("install-a", raw)
        val keyB = libraryBookKey("install-b", raw)

        assertTrue(sameBookKey(keyA, raw))
        assertTrue(sameBookKey(raw, keyA))
        assertTrue(sameBookKey(keyB, raw))
        assertTrue(sameBookKey(keyA, keyA))
        assertFalse(sameBookKey(keyA, keyB))
        assertFalse(sameBookKey(keyA, "https://site.example/book/2"))
    }

    @Test
    fun `sameBookKey rejects blank malformed and different urls`() {
        assertFalse(sameBookKey(null, "book"))
        assertFalse(sameBookKey("book", null))
        assertFalse(sameBookKey("", ""))
        assertFalse(sameBookKey("  ", "  "))
        assertFalse(sameBookKey("miru-book:v1:bad", "https://site.example/book"))
        assertFalse(sameBookKey("book-a", "book-b"))
        assertTrue(sameBookKey("book-a", "book-a"))
    }
}
