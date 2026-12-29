package dev.mirutime.translator.internal

import kotlin.test.Test
import kotlin.test.assertEquals

class HtmlSupportTest {
    @Test
    fun `decodes named decimal and hex entities`() {
        assertEquals(
            "\"<>&' \nA",
            htmlUnescape("&quot;&lt;&gt;&amp;&apos;&nbsp;&#10;&#x41;"),
        )
        assertEquals("'</", htmlUnescape("&#39;&#X3C;&#x2F;"))
    }

    @Test
    fun `decodes supplementary planes as surrogate pairs`() {
        // U+1F600 GRINNING FACE; toChar() alone would truncate to a private-use box.
        assertEquals("\uD83D\uDE00", htmlUnescape("&#128512;"))
        assertEquals("\uD83D\uDE00", htmlUnescape("&#x1F600;"))
    }

    @Test
    fun `leaves invalid numeric entities untouched`() {
        assertEquals("&#0; &#xD800; &#x110000; &#999999999999999999999;", htmlUnescape("&#0; &#xD800; &#x110000; &#999999999999999999999;"))
    }

    @Test
    fun `unnamed ampersands and double-escaped entities stay single pass`() {
        assertEquals("A & B &unknown;", htmlUnescape("A & B &unknown;"))
        assertEquals("&lt; &#39;", htmlUnescape("&amp;lt; &amp;#39;"))
        assertEquals("plain text", htmlUnescape("plain text"))
    }

    @Test
    fun `escape and unescape round-trip special characters`() {
        val original = "Skill <Supercharge> & Power"
        assertEquals(original, htmlUnescape(htmlEscape(original)))
    }
}
