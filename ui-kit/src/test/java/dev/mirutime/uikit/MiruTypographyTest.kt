package dev.mirutime.uikit

import androidx.compose.ui.text.font.FontFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MiruTypographyTest {
    @Test
    fun `custom font family is applied to every defined style`() {
        val custom = FontFamily.Monospace
        val typography = miruTypography(custom)
        val defined = listOf(
            "displaySmall" to typography.displaySmall,
            "headlineSmall" to typography.headlineSmall,
            "titleLarge" to typography.titleLarge,
            "titleMedium" to typography.titleMedium,
            "titleSmall" to typography.titleSmall,
            "bodyLarge" to typography.bodyLarge,
            "bodyMedium" to typography.bodyMedium,
            "bodySmall" to typography.bodySmall,
            "labelLarge" to typography.labelLarge,
            "labelMedium" to typography.labelMedium,
            "labelSmall" to typography.labelSmall,
        )

        defined.forEach { (name, style) ->
            assertEquals("$name family", custom, style.fontFamily)
        }
        assertEquals(24f, typography.headlineSmall.fontSize.value)
        assertEquals(32f, typography.headlineSmall.lineHeight.value)
    }

    @Test
    fun `default typography keeps the bundled Noto family`() {
        assertEquals(MiruDefaultFontFamily, MiruTypography.bodyLarge.fontFamily)
        assertEquals(MiruDefaultFontFamily, MiruTypography.headlineSmall.fontFamily)
        assertNotEquals(FontFamily.Default, MiruDefaultFontFamily)
    }
}
