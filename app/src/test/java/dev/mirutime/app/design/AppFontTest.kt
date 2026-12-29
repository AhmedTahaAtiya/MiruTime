package dev.mirutime.app.design

import androidx.compose.ui.text.font.FontFamily
import dev.mirutime.app.features.settings.ui.effectiveAppFontKey
import dev.mirutime.uikit.MiruDefaultFontFamily
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppFontTest {
    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun tempFilesDir(): File =
        Files.createTempDirectory("app-font").toFile().also { tempDirs += it }

    @Test
    fun `custom font file name must be a plain basename`() {
        assertEquals("font-abc.ttf", validAppFontFileName("font-abc.ttf"))
        assertEquals("font-abc.ttf", validAppFontFileName("  font-abc.ttf  "))

        listOf(
            null,
            "",
            "   ",
            ".",
            "..",
            "../escape.ttf",
            "nested/font.ttf",
            "/abs/font.ttf",
            "windows\\font.ttf",
            "bad..name.ttf",
        ).forEach { name ->
            assertNull("expected rejection for '$name'", validAppFontFileName(name))
        }
    }

    @Test
    fun `custom font path stays inside private font directory`() {
        val filesDir = tempFilesDir()
        val fontsDir = File(filesDir, "reader/fonts").apply { mkdirs() }
        val font = File(fontsDir, "font-abc.ttf").apply { writeText("font") }

        assertEquals(font.canonicalFile, appFontFile(filesDir, "font-abc.ttf"))
        assertNull(appFontFile(filesDir, "../escape.ttf"))
        assertNull(appFontFile(filesDir, "reader/fonts/nested.ttf"))
        assertNull(appFontFile(filesDir, "windows\\escape.ttf"))
        assertFalse(appFontFile(filesDir, "missing.ttf")?.isFile == true)
    }

    @Test
    fun `font kind never exposes the family key or file name`() {
        assertEquals("default", appFontKind("default", null))
        assertEquals("generic", appFontKind("serif", null))
        assertEquals("generic", appFontKind("sans-serif", null))
        assertEquals("generic", appFontKind("monospace", null))
        assertEquals("system", appFontKind("sys:Secret Family", null))
        assertEquals("custom", appFontKind("serif", "secret.ttf"))
        assertEquals("unknown", appFontKind("Secret Family", null))
    }

    @Test
    fun `resolve app font falls back when custom file is missing or invalid`() = runBlocking {
        val filesDir = tempFilesDir()

        val missing = resolveAppFont(filesDir, "serif", "missing.ttf")
        assertEquals(FontFamily.Serif, missing.fontFamily)
        assertTrue(missing.customUnavailable)

        val invalid = resolveAppFont(filesDir, "sans-serif", "../escape.ttf")
        assertEquals(FontFamily.SansSerif, invalid.fontFamily)
        assertTrue(invalid.customUnavailable)
    }

    @Test
    fun `resolve app font default uses bundled Noto family`() = runBlocking {
        val resolution = resolveAppFont(tempFilesDir(), "default", null)

        assertEquals(MiruDefaultFontFamily, resolution.fontFamily)
        assertFalse(resolution.customUnavailable)
    }

    @Test
    fun `stale system key selects default after catalog load`() {
        val loaded = listOf("default", "serif", "sans-serif", "monospace", "sys:Roboto")

        assertEquals("default", effectiveAppFontKey("sys:OldFont", loaded))
        assertEquals("sys:Roboto", effectiveAppFontKey("sys:Roboto", loaded))
        assertEquals("serif", effectiveAppFontKey("serif", loaded))
        assertEquals("sans-serif", effectiveAppFontKey("sans", null))
        assertEquals("default", effectiveAppFontKey("sys:OldFont", null))
    }
}
