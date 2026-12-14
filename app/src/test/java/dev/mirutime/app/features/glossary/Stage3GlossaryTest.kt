package dev.mirutime.app.features.glossary

import dev.mirutime.app.features.book.ui.bookToolCount
import dev.mirutime.app.features.glossary.data.GlossaryImportExport
import dev.mirutime.app.features.glossary.data.PackError
import dev.mirutime.app.features.glossary.data.PackParseResult
import dev.mirutime.glossary.GlossaryPack
import dev.mirutime.glossary.GlossaryPackTerm
import dev.mirutime.glossary.TermCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage3GlossaryTest {

    @Test
    fun `pack JSON round-trips a compact plain term and an extended term`() {
        val pack = GlossaryPack(
            name = "Battle Through the Heavens",
            from = "zh",
            to = "ru",
            terms = listOf(
                GlossaryPackTerm(source = "萧炎", translation = "Сяо Янь"),
                GlossaryPackTerm(
                    source = "药老",
                    translation = "Старейшина Яо",
                    variants = listOf("Яо Лао"),
                    category = TermCategory.CHARACTER,
                    gender = "m",
                    note = "наставник Сяо Яня",
                ),
            ),
        )

        val encoded = GlossaryImportExport.encode(pack)
        // A plain term stays one `source: translation` pair; the extended one
        // carries object fields only where they exist.
        assertTrue(encoded.contains("\"萧炎\":\"Сяо Янь\""))
        assertTrue(encoded.contains("\"c\":\"char\""))
        assertTrue(encoded.contains("\"v\":[\"Яо Лао\"]"))
        assertTrue(encoded.contains("\"g\":\"m\""))

        val parsed = GlossaryImportExport.parse(encoded)
        assertTrue(parsed is PackParseResult.Ok)
        val result = parsed as PackParseResult.Ok
        assertTrue(result.warnings.isEmpty())
        assertEquals("Battle Through the Heavens", result.pack.name)
        assertEquals("zh", result.pack.from)
        assertEquals("ru", result.pack.to)
        assertEquals(pack.terms, result.pack.terms)
    }

    @Test
    fun `pack parse accepts mixed string and object terms and reports skipped rows`() {
        val raw = """
            {
              "glossary": 1,
              "name": "Mixed",
              "from": "ZH_CN",
              "to": "RU",
              "terms": {
                "云岚宗": "Секта Юньлань",
                "药老": {"t": "Старейшина Яо", "c": "nope", "v": ["Яо Лао", "Старейшина Яо"]},
                "": "пустой источник",
                "Пусто": "   ",
                "НетПеревода": {"v": ["только вариант"]},
                "Число": 42
              }
            }
        """.trimIndent()

        val result = GlossaryImportExport.parse(raw) as PackParseResult.Ok
        // Language tags are normalized and both are required.
        assertEquals("zh-cn", result.pack.from)
        assertEquals("ru", result.pack.to)

        val terms = result.pack.terms.associateBy { it.source }
        assertEquals(setOf("云岚宗", "药老"), terms.keys)
        assertEquals("Секта Юньлань", terms.getValue("云岚宗").translation)
        // An unknown category is not fatal: null category plus a warning.
        assertNull(terms.getValue("药老").category)
        assertEquals(listOf("Яо Лао"), terms.getValue("药老").variants)
        assertTrue(result.warnings.any { "unknown category 'nope'" in it })
        assertTrue(result.warnings.size >= 4)
    }

    @Test
    fun `pack parse rejects empty files, invalid JSON and missing languages`() {
        assertEquals(PackError.EMPTY, (GlossaryImportExport.parse("   ") as PackParseResult.Err).reason)
        assertEquals(
            PackError.INVALID_JSON,
            (GlossaryImportExport.parse("not json") as PackParseResult.Err).reason,
        )
        assertEquals(
            PackError.INVALID_JSON,
            (GlossaryImportExport.parse("[1,2,3]") as PackParseResult.Err).reason,
        )
        assertEquals(
            PackError.MISSING_FROM,
            (GlossaryImportExport.parse("""{"to":"ru","terms":{"a":"b"}}""") as PackParseResult.Err).reason,
        )
        assertEquals(
            PackError.MISSING_TO,
            (GlossaryImportExport.parse("""{"from":"zh","terms":{"a":"b"}}""") as PackParseResult.Err).reason,
        )
        assertEquals(
            PackError.NO_TERMS,
            (GlossaryImportExport.parse("""{"from":"zh","to":"ru","terms":{}}""") as PackParseResult.Err).reason,
        )
        assertEquals(
            PackError.NO_TERMS,
            (GlossaryImportExport.parse("""{"from":"zh","to":"ru","terms":[]}""") as PackParseResult.Err).reason,
        )
        assertEquals(
            PackError.NO_TERMS,
            (GlossaryImportExport.parse("""{"from":"zh","to":"ru","terms":{"a":""}}""") as PackParseResult.Err).reason,
        )
    }

    @Test
    fun `pack JSON round-trips the linked book and ignores a malformed one`() {
        val pack = GlossaryPack(
            name = "Battle Through the Heavens",
            from = "zh",
            to = "ru",
            terms = listOf(GlossaryPackTerm(source = "萧炎", translation = "Сяо Янь")),
            book = "https://ex.test/book",
        )

        val encoded = GlossaryImportExport.encode(pack)
        assertTrue(encoded.contains("\"book\":\"https://ex.test/book\""))
        assertEquals(pack, (GlossaryImportExport.parse(encoded) as PackParseResult.Ok).pack)

        // A missing, blank or non-string book is simply no link.
        assertNull(
            (GlossaryImportExport.parse(
                """{"from":"zh","to":"ru","terms":{"a":"b"}}""",
            ) as PackParseResult.Ok).pack.book,
        )
        assertNull(
            (GlossaryImportExport.parse(
                """{"from":"zh","to":"ru","book":"  ","terms":{"a":"b"}}""",
            ) as PackParseResult.Ok).pack.book,
        )
        assertNull(
            (GlossaryImportExport.parse(
                """{"from":"zh","to":"ru","book":42,"terms":{"a":"b"}}""",
            ) as PackParseResult.Ok).pack.book,
        )
        // A pack without a link encodes no key at all.
        assertTrue(
            !GlossaryImportExport.encode(pack.copy(book = null)).contains("\"book\""),
        )
    }

    @Test
    fun `bookToolCount exposes 5th Glossary tile only for text books when Glossary is enabled`() {
        assertEquals(5, bookToolCount(isVideoBook = false, isMangaBook = false, mangaTranslationAvailable = true, glossaryEnabled = true))
        assertEquals(4, bookToolCount(isVideoBook = false, isMangaBook = false, mangaTranslationAvailable = true, glossaryEnabled = false))
        assertEquals(3, bookToolCount(isVideoBook = false, isMangaBook = true, mangaTranslationAvailable = true, glossaryEnabled = true))
        assertEquals(2, bookToolCount(isVideoBook = false, isMangaBook = true, mangaTranslationAvailable = false, glossaryEnabled = true))
        assertEquals(2, bookToolCount(isVideoBook = true, isMangaBook = false, mangaTranslationAvailable = false, glossaryEnabled = true))
    }
}
