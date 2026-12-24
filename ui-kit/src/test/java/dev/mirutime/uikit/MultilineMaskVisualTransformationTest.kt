package dev.mirutime.uikit

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class MultilineMaskVisualTransformationTest {
    @Test
    fun `preserves line breaks and identity offset mapping across UTF-16 chars`() {
        val input = "sk-one\r\nsk-two\n😀"
        val transformed = MultilineMaskVisualTransformation.filter(AnnotatedString(input))
        assertEquals(input.length, transformed.text.text.length)
        assertEquals("••••••\r\n••••••\n••", transformed.text.text)
        assertSame(OffsetMapping.Identity, transformed.offsetMapping)
    }
}
