package dev.mirutime.app.features.reader.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FontArchivePlannerTest {
    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun tempDir(): File =
        Files.createTempDirectory("font-archive").toFile().also { tempDirs += it }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun zipText(vararg entries: Pair<String, String>): ByteArray =
        zip(*entries.map { (name, text) -> name to text.encodeToByteArray() }.toTypedArray())

    @Test
    fun `entry names are filtered normalized and kept as safe labels`() {
        val nested = FontArchivePlanner.entryFromName(
            rawName = "static/Regular.TTF",
            entryIndex = 3,
            isDirectory = false,
        )
        assertEquals(3, nested?.entryIndex)
        assertEquals("3:static/Regular.TTF", nested?.key)
        assertEquals("static/Regular.TTF", nested?.displayName)
        assertEquals("Regular.TTF", nested?.fileName)
        assertEquals("static", nested?.relativeDirectory)
        assertEquals("ttf", nested?.extension)

        val windows = FontArchivePlanner.entryFromName(
            rawName = "static\\Font.otf",
            entryIndex = 4,
        )
        assertEquals("4:static/Font.otf", windows?.key)
        assertEquals("Font.otf", windows?.fileName)
        assertEquals("static", windows?.relativeDirectory)

        val root = FontArchivePlanner.entryFromName("Regular.ttf", entryIndex = 0)
        assertEquals("", root?.relativeDirectory)
        assertEquals("0:Regular.ttf", root?.key)

        listOf(
            "__MACOSX/Inter.ttf",
            "static/__MACOSX/Inter.ttf",
            ".hidden/Inter.ttf",
            "static/._Inter.ttf",
            "static/",
            "static/README.txt",
            "static/image.png",
            "../escape.ttf",
            "static/../escape.ttf",
            "static/.ttf",
            "/",
        ).forEach { raw ->
            assertEquals(
                "should ignore '$raw'",
                null,
                FontArchivePlanner.entryFromName(
                    rawName = raw,
                    entryIndex = 0,
                    isDirectory = raw.endsWith("/") && raw != "/",
                ),
            )
        }
        assertEquals(
            null,
            FontArchivePlanner.entryFromName(
                rawName = "static/Inter.ttf",
                entryIndex = 0,
                isDirectory = true,
            ),
        )
    }

    @Test
    fun `classify picks explicit regular or returns a choice`() {
        val regular = entry("static/Inter-Regular.ttf")
        val weight400 = entry("Inter-400.otf")
        val bold = entry("Inter-Bold.ttf")
        val italic = entry("Inter-Italic.ttf")
        val light = entry("Inter-Light.ttf")
        val medium = entry("Inter-Medium.ttf")

        assertEquals(FontArchivePlanner.Plan.Auto(regular), FontArchivePlanner.classify(listOf(regular)))
        assertEquals(
            FontArchivePlanner.Plan.Auto(regular),
            FontArchivePlanner.classify(listOf(bold, italic, regular)),
        )
        assertEquals(
            FontArchivePlanner.Plan.Auto(weight400),
            FontArchivePlanner.classify(listOf(light, weight400, italic)),
        )
        assertEquals(
            FontArchivePlanner.Plan.Choice(listOf(bold, italic)),
            FontArchivePlanner.classify(listOf(bold, italic)),
        )
        assertEquals(
            FontArchivePlanner.Plan.Choice(listOf(regular, entry("Inter-Regular.otf", index = 1))),
            FontArchivePlanner.classify(listOf(regular, entry("Inter-Regular.otf", index = 1))),
        )
        assertEquals(
            FontArchivePlanner.Plan.Choice(listOf(light, medium)),
            FontArchivePlanner.classify(listOf(light, medium)),
        )
        assertEquals(
            FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.NoFonts),
            FontArchivePlanner.classify(emptyList()),
        )
    }

    @Test
    fun `scan auto imports single explicit regular and ignores mac metadata`() {
        val dir = tempDir()
        val archive = zipText(
            "__MACOSX/._Inter-Regular.ttf" to "junk",
            "static/Inter-Regular.ttf" to "regular",
            "static/Inter-Bold.ttf" to "bold",
            "static/Inter-Italic.ttf" to "italic",
            "OFL.txt" to "license",
        )
        val plan = FontArchivePlanner.scan(ByteArrayInputStream(archive), dir) { true }

        assertEquals(
            FontArchivePlanner.Plan.Auto(
                FontArchivePlanner.entryFromName("static/Inter-Regular.ttf", entryIndex = 1)!!,
            ),
            plan,
        )
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `scan auto imports the only valid font`() {
        val dir = tempDir()
        val archive = zipText(
            "static/Broken.ttf" to "bad",
            "static/Real.ttf" to "good",
        )
        val plan = FontArchivePlanner.scan(ByteArrayInputStream(archive), dir) { file ->
            file.readText() == "good"
        }

        assertEquals(
            FontArchivePlanner.Plan.Auto(
                FontArchivePlanner.entryFromName("static/Real.ttf", entryIndex = 1)!!,
            ),
            plan,
        )
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `scan returns choice for ambiguous archives`() {
        val dir = tempDir()
        val archive = zipText(
            "A.ttf" to "a",
            "B.otf" to "b",
        )
        val plan = FontArchivePlanner.scan(ByteArrayInputStream(archive), dir) { true }

        assertEquals(
            FontArchivePlanner.Plan.Choice(
                listOf(
                    FontArchivePlanner.entryFromName("A.ttf", entryIndex = 0)!!,
                    FontArchivePlanner.entryFromName("B.otf", entryIndex = 1)!!,
                ),
            ),
            plan,
        )
    }

    @Test
    fun `scan fails for empty corrupt or unvalidated archives`() {
        val dir = tempDir()
        assertEquals(
            FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.NoFonts),
            FontArchivePlanner.scan(ByteArrayInputStream(zipText("readme.txt" to "x")), dir) { true },
        )
        assertTrue(
            FontArchivePlanner.scan(ByteArrayInputStream("not a zip".encodeToByteArray()), dir) { true }
                is FontArchivePlanner.Plan.Failed,
        )
        assertEquals(
            FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.NoFonts),
            FontArchivePlanner.scan(ByteArrayInputStream(zipText("Bad.ttf" to "bad")), dir) { false },
        )
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `scan enforces entry count, entry size and total size limits`() {
        val dir = tempDir()
        val twoEntries = zipText("A.ttf" to "12345", "B.ttf" to "67890")

        assertEquals(
            FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.TooManyEntries),
            FontArchivePlanner.scan(ByteArrayInputStream(twoEntries), dir, maxEntries = 1) { true },
        )
        assertEquals(
            FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.TooLarge),
            FontArchivePlanner.scan(
                ByteArrayInputStream(twoEntries),
                dir,
                maxEntryBytes = 4,
            ) { true },
        )
        assertEquals(
            FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.TooLarge),
            FontArchivePlanner.scan(
                ByteArrayInputStream(twoEntries),
                dir,
                maxTotalBytes = 8,
            ) { true },
        )
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `duplicate normalized paths keep distinct keys and extract their own bytes`() {
        val dir = tempDir()
        val out = File(dir, "out.tmp")
        val archive = zipText(
            "static/Font.ttf" to "first",
            "static\\Font.ttf" to "second",
        )

        val plan = FontArchivePlanner.scan(ByteArrayInputStream(archive), dir) { true }
        assertTrue(plan is FontArchivePlanner.Plan.Choice)
        val candidates = (plan as FontArchivePlanner.Plan.Choice).candidates
        assertEquals(2, candidates.size)
        assertEquals(0, candidates[0].entryIndex)
        assertEquals(1, candidates[1].entryIndex)
        assertEquals("0:static/Font.ttf", candidates[0].key)
        assertEquals("1:static/Font.ttf", candidates[1].key)
        assertEquals("Font.ttf", candidates[0].fileName)
        assertEquals("static", candidates[0].relativeDirectory)
        assertTrue(candidates[0].displayName != candidates[1].displayName)
        assertTrue(candidates[0].displayName.contains("(entry 0)"))
        assertTrue(candidates[1].displayName.contains("(entry 1)"))

        val first = FontArchivePlanner.extract(
            ByteArrayInputStream(archive),
            key = candidates[0].key,
            out = out,
        )
        assertTrue(first is FontArchivePlanner.ExtractResult.Extracted)
        assertEquals("first", out.readText())

        val second = FontArchivePlanner.extract(
            ByteArrayInputStream(archive),
            key = candidates[1].key,
            out = out,
        )
        assertTrue(second is FontArchivePlanner.ExtractResult.Extracted)
        assertEquals("second", out.readText())

        assertEquals(
            FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.TooManyEntries),
            FontArchivePlanner.scan(ByteArrayInputStream(archive), dir, maxEntries = 1) { true },
        )
        assertTrue(
            FontArchivePlanner.scan(ByteArrayInputStream(archive), dir, maxEntries = 2) { true }
                is FontArchivePlanner.Plan.Choice,
        )
    }

    @Test
    fun `scan cancellation throws and cleans temporary files`() {
        val dir = tempDir()
        val archive = zipText("A.ttf" to "data")
        var checks = 0

        assertThrows(CancellationException::class.java) {
            FontArchivePlanner.scan(
                input = ByteArrayInputStream(archive),
                tempDir = dir,
                checkCancelled = { checks++ < 3 },
            ) { true }
        }
        assertTrue(dir.listFiles().orEmpty().isEmpty())

        assertThrows(CancellationException::class.java) {
            FontArchivePlanner.scan(
                input = ByteArrayInputStream(archive),
                tempDir = dir,
                checkCancelled = { false },
            ) { true }
        }
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `extract cancellation throws and removes partial output`() {
        val dir = tempDir()
        val out = File(dir, "out.tmp")
        val archive = zipText("A.ttf" to "data")
        var checks = 0

        assertThrows(CancellationException::class.java) {
            FontArchivePlanner.extract(
                input = ByteArrayInputStream(archive),
                key = "0:A.ttf",
                out = out,
                checkCancelled = { checks++ < 3 },
            )
        }
        assertFalse(out.exists())

        assertThrows(CancellationException::class.java) {
            FontArchivePlanner.extract(
                input = ByteArrayInputStream(archive),
                key = "0:A.ttf",
                out = out,
                checkCancelled = { false },
            )
        }
        assertFalse(out.exists())
    }

    @Test
    fun `extract writes only the selected entry under the generated output file`() {
        val dir = tempDir()
        val out = File(dir, "generated.tmp")
        val archive = zipText(
            "static/Inter-Bold.ttf" to "bold-data",
            "static/Inter-Regular.ttf" to "regular-data",
        )
        val regularEntry = FontArchivePlanner.entryFromName("static/Inter-Regular.ttf", entryIndex = 1)!!

        val result = FontArchivePlanner.extract(
            ByteArrayInputStream(archive),
            key = regularEntry.key,
            out = out,
        )

        assertTrue(result is FontArchivePlanner.ExtractResult.Extracted)
        assertEquals(regularEntry.key, (result as FontArchivePlanner.ExtractResult.Extracted).entry.key)
        assertEquals("regular-data", out.readText())
        assertEquals(
            FontArchivePlanner.ExtractResult.Failed(FontArchivePlanner.Failure.Missing),
            FontArchivePlanner.extract(ByteArrayInputStream(archive), "9:missing.ttf", out),
        )
        assertEquals(
            FontArchivePlanner.ExtractResult.Failed(FontArchivePlanner.Failure.TooLarge),
            FontArchivePlanner.extract(
                ByteArrayInputStream(archive),
                regularEntry.key,
                out,
                maxEntryBytes = 4,
            ),
        )
    }

    private fun entry(name: String, index: Int = 0): FontArchivePlanner.Entry =
        requireNotNull(FontArchivePlanner.entryFromName(name, index, false))
}
