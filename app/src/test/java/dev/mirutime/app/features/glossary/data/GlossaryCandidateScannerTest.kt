package dev.mirutime.app.features.glossary.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.core.reader.html.ReaderHtmlParser
import dev.mirutime.data.library.BookEntity
import dev.mirutime.data.library.BookWriteLocks
import dev.mirutime.data.library.ChapterBodyEntity
import dev.mirutime.data.library.ChapterSeed
import dev.mirutime.data.library.ChapterTranslationEntity
import dev.mirutime.data.library.GlossaryCandidateEntity
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryDatabase
import dev.mirutime.data.library.LibraryDatabaseConstructor
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.TranslationBlockEntity
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlossaryCandidateScannerTest {

    private val db: LibraryDatabase = Room.inMemoryDatabaseBuilder<LibraryDatabase>(
        factory = LibraryDatabaseConstructor::initialize,
    )
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()

    private val bookLocks = BookWriteLocks()
    private val library = LibraryRepository(
        dao = db.libraryDao(),
        bookLocks = bookLocks,
    )
    private val glossary = GlossaryRepository(
        db = db,
        libraryDao = db.libraryDao(),
        glossaryDao = db.glossaryDao(),
        bookLocks = bookLocks,
    )
    private val filesDir: File = Files.createTempDirectory("candidate-scan").toFile()
    private val scanner = GlossaryCandidateScanner(library, filesDir.path)

    @After
    fun tearDown() {
        db.close()
        filesDir.deleteRecursively()
    }

    @Test
    fun `name repeated across two chapters is a candidate`() = runTest {
        val bookId = seed(
            listOf(
                "<p>Lin Dong entered.</p><p>Lin Dong left.</p>",
                "<p>Then he saw Lin Dong return.</p>",
            ),
        )

        val row = scan(bookId).single { it.source == "Lin Dong" }

        assertEquals(3, row.count)
        assertEquals(2, row.chapters)
    }

    @Test
    fun `one-chapter candidate and low count are dropped`() = runTest {
        val bookId = seed(
            listOf(
                "<p>Zhao Ming waved.</p><p>Zhao Ming slept.</p>",
                "<p>Wang Li stood alone.</p>",
            ),
        )

        val sources = scan(bookId).map { it.source }

        assertFalse("Zhao Ming" in sources)
        assertFalse("Wang Li" in sources)
    }

    @Test
    fun `stoplist function word is never a candidate`() = runTest {
        val bookId = seed(
            listOf(
                "<p>he saw She standing.</p><p>he saw She waiting.</p>",
                "<p>he saw She again.</p>",
            ),
        )

        assertFalse(scan(bookId).any { it.source == "She" })
    }

    @Test
    fun `sub-chunk of a frequent longer candidate is dropped`() = runTest {
        val bookId = seed(
            listOf(
                "<p>Silver Fang Guild rose.</p><p>Silver Fang Guild fell.</p>" +
                    "<p>Silver Fang attacked.</p><p>Silver Fang fled.</p>",
                "<p>Silver Fang Guild again.</p><p>Silver Fang Guild won.</p>" +
                    "<p>Silver Fang Guild lost.</p><p>Silver Fang retreated.</p>",
            ),
        )

        val rows = scan(bookId)

        assertTrue(rows.any { it.source == "Silver Fang Guild" })
        assertFalse(rows.any { it.source == "Silver Fang" })
    }

    @Test
    fun `candidate carries the target surface its chapters already use`() = runTest {
        val chapters = listOf(
            "<p>He asked Kōe about it.</p><p>She told Kōe the news.</p>",
            "<p>Then he saw Kōe return.</p>",
        )
        val bookId = seed(chapters)
        translate(
            bookId,
            chapterIndex = 0,
            html = chapters[0],
            texts = listOf("Он спросил Коэ об этом.", "Она рассказала Коэ новости."),
        )
        translate(
            bookId,
            chapterIndex = 1,
            html = chapters[1],
            texts = listOf("Потом он увидел Коэ."),
        )

        val row = scan(bookId).single { it.source == "Kōe" }

        assertEquals("Коэ", row.translation)
        assertEquals("ru", row.targetLang)
    }

    @Test
    fun `candidate variants keep the other target spellings in frequency order`() = runTest {
        val first = listOf(
            "<p>He asked Kōe about it.</p>",
            "<p>She told Kōe the news.</p>",
            "<p>Then he saw Kōe return.</p>",
            "<p>He called Kōe again.</p>",
            "<p>Kōe waited outside.</p>",
            "<p>She met Kōe there.</p>",
            "<p>He followed Kōe home.</p>",
            "<p>Kōe said nothing.</p>",
            "<p>They feared Kōe now.</p>",
        ).joinToString("")
        val second = listOf(
            "<p>Kōe entered the hall.</p>",
            "<p>He watched Kōe leave.</p>",
            "<p>She found Kōe later.</p>",
            "<p>Kōe nodded once.</p>",
            "<p>He trusted Kōe fully.</p>",
            "<p>Kōe spoke softly.</p>",
            "<p>She missed Kōe already.</p>",
            "<p>Kōe never returned.</p>",
            "<p>He mourned Kōe daily.</p>",
            "<p>Kōe became a legend.</p>",
            "<p>They remembered Kōe always.</p>",
        ).joinToString("")
        val chapters = listOf(first, second)
        val bookId = seed(chapters)
        translate(
            bookId,
            chapterIndex = 0,
            html = first,
            texts = listOf(
                "Он спросил Коэ об этом.",
                "Она рассказала Коэ новости.",
                "Он увидел Коэ.",
                "Он позвал Кое снова.",
                "Кое ждал снаружи.",
                "Она встретила Кэо там.",
                "Он шёл за Кэо домой.",
                "Коэ-сан ничего не сказал.",
                "Они боялись Коэ-сан теперь.",
            ),
        )
        translate(
            bookId,
            chapterIndex = 1,
            html = second,
            texts = listOf(
                "Коэ вошёл в зал.",
                "Он смотрел, как Коэ уходит.",
                "Она нашла Кое позже.",
                "Кое кивнул один раз.",
                "Он доверял Кэо полностью.",
                "Кэо говорил тихо.",
                "Она скучала по Куо уже.",
                "Куо так и не вернулся.",
                "Он оплакивал Куэ каждый день.",
                "Куэ стала легендой.",
                "Они помнили Къэ всегда.",
            ),
        )

        val row = scan(bookId).single { it.source == "Kōe" }

        assertEquals("Коэ", row.translation)
        assertEquals("ru", row.targetLang)
        // Most frequent spelling is the translation; the rest keep frequency
        // order and stop at five.
        val variantsJson = requireNotNull(row.variantsJson)
        assertEquals(
            listOf("Кое", "Кэо", "Коэ-сан", "Куо", "Куэ"),
            Json.decodeFromString<List<String>>(variantsJson),
        )
    }

    @Test
    fun `a name from another character's block is not a variant`() = runTest {
        // Aizen and Kōe share scenes, so both names appear in Aizen's translated
        // blocks. Only the spelling Aizen's own blocks use is his variant.
        val chapters = listOf(
            "<p>She watched Aizen meet Kōe.</p>",
            "<p>She watched Aizen leave.</p>",
            "<p>She saw Kōe train.</p>",
            "<p>She saw Kōe rest.</p>",
            "<p>She watched Aizen call Kōe.</p>",
            "<p>She saw Aizen sleep.</p>",
        )
        val texts = listOf(
            "Она видела, как Айзен встретил Коэ.",
            "Она видела, как Айзен ушёл.",
            "Она видела, как Коэ тренировался.",
            "Она видела, как Коэ отдыхал.",
            "Она видела, как Айзену звал Коэ.",
            "Она видела, как Айзену спал.",
        )
        val bookId = seed(chapters)
        chapters.forEachIndexed { index, html ->
            translate(bookId, chapterIndex = index, html = html, texts = listOf(texts[index]))
        }

        val rows = scan(bookId)
        val aizen = rows.single { it.source == "Aizen" }

        assertEquals("Коэ", rows.single { it.source == "Kōe" }.translation)
        assertTrue(aizen.translation.orEmpty().startsWith("Айзен"))
        val variants = Json.decodeFromString<List<String>>(requireNotNull(aizen.variantsJson))
        assertEquals(listOf("Айзен"), variants)
        assertFalse("Коэ" in variants)
    }

    @Test
    fun `a variant must look like the primary spelling`() {
        assertTrue(isSpellingOf("Айзена", "Айзен"))
        assertTrue(isSpellingOf("Айзен-сама", "Айзен"))
        assertTrue(isSpellingOf("Сэйрэйтэй", "Сейрейтей"))
        assertFalse(isSpellingOf("Орихиме", "Ичиго"))
        assertFalse(isSpellingOf("Ничего", "Ичиго"))
        assertFalse(isSpellingOf("Чего", "Ичиго"))
        assertFalse(isSpellingOf("Внезапно", "Урахара"))
        assertFalse(isSpellingOf("Больше", "Айзен"))
    }

    @Test
    fun `a sentence-initial adverb is not a translation variant`() = runTest {
        val chapters = listOf(
            "<p>She saw Kōe run.</p>",
            "<p>She found Kōe again.</p>",
            "<p>She heard Kōe sing.</p>",
        )
        val texts = listOf(
            "Поэтому Коэ бежал.",
            "Услышав Коэ, она ушла.",
            "Потом Коэ пел.",
        )
        val bookId = seed(chapters)
        chapters.forEachIndexed { index, html ->
            translate(bookId, chapterIndex = index, html = html, texts = listOf(texts[index]))
        }

        val row = scan(bookId).single { it.source == "Kōe" }

        assertEquals("Коэ", row.translation)
        assertNull(row.variantsJson)
    }

    @Test
    fun `candidate without a translated occurrence keeps a null translation`() = runTest {
        val bookId = seed(
            listOf(
                "<p>He asked Kōe about it.</p><p>She told Kōe the news.</p>",
                "<p>Then he saw Kōe return.</p>",
            ),
        )

        val row = scan(bookId).single { it.source == "Kōe" }

        assertNull(row.translation)
        assertNull(row.targetLang)
    }

    @Test
    fun `a stray target phrase below coverage does not become the translation`() = runTest {
        val chapters = listOf(
            "<p>He asked Zigg about it.</p><p>She told Zigg the news.</p>",
            "<p>Then he saw Zigg return.</p><p>He left Zigg behind.</p>",
        )
        val bookId = seed(chapters)
        translate(
            bookId,
            chapterIndex = 0,
            html = chapters[0],
            texts = listOf("Спрашивал он зиг об этом.", "Рассказала она зиг новости."),
        )
        translate(
            bookId,
            chapterIndex = 1,
            html = chapters[1],
            texts = listOf("Потом он увидел Зиг.", "Оставил он зиг позади."),
        )

        val row = scan(bookId).single { it.source == "Zigg" }

        assertEquals(4, row.count)
        assertNull(row.translation)
        assertNull(row.targetLang)
    }

    @Test
    fun `a repeated function word is not a candidate translation`() = runTest {
        val chapters = listOf(
            "<p>He asked Kōe about it.</p><p>She told Kōe the news.</p>",
            "<p>Then he saw Kōe return.</p>",
        )
        val bookId = seed(chapters)
        translate(
            bookId,
            chapterIndex = 0,
            html = chapters[0],
            texts = listOf("Он спросил об этом.", "Он рассказал новости."),
        )
        translate(
            bookId,
            chapterIndex = 1,
            html = chapters[1],
            texts = listOf("Он увидел его."),
        )

        val row = scan(bookId).single { it.source == "Kōe" }

        assertNull(row.translation)
        assertNull(row.targetLang)
    }

    @Test
    fun `common latin nouns are not candidates`() = runTest {
        val bookId = seed(
            listOf(
                "<p>The Squad moved.</p><p>The Squad waited.</p>",
                "<p>The Squad left.</p>",
            ),
        )

        val rows = scan(bookId)

        assertTrue(rows.none { it.source == "Squad" })
    }

    @Test
    fun `scan only returns rows and never writes candidates`() = runTest {
        val bookId = seed(
            listOf(
                "<p>Lin Dong entered.</p><p>Lin Dong left.</p>",
                "<p>Then he saw Lin Dong return.</p>",
            ),
        )

        val rows = scan(bookId)

        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it.bookId == bookId })
        assertTrue(glossary.candidates(bookId).isEmpty())
    }

    @Test
    fun `progress reaches total and bad chapters do not fail the scan`() = runTest {
        val bookId = seed(
            listOf(
                "<p>Lin Dong entered.</p><p>Lin Dong left.</p>",
                null,
                "<p>Lin Dong returned.</p>",
                "<p>   </p>",
                "<div><p>unclosed <b>garbage",
            ),
        )
        val progress = mutableListOf<Pair<Int, Int>>()

        val rows = scanner.scan(bookId) { done, total -> progress += done to total }

        assertEquals(listOf(1 to 5, 2 to 5, 3 to 5, 4 to 5, 5 to 5), progress)
        assertTrue(rows.any { it.source == "Lin Dong" })
    }

    private suspend fun scan(bookId: Long): List<GlossaryCandidateEntity> = scanner.scan(bookId)

    /**
     * Stores a COMPLETE translation for one seeded chapter: `texts` are the
     * target strings of the chapter's heading/paragraph blocks, in order.
     */
    private suspend fun translate(
        bookId: Long,
        chapterIndex: Int,
        html: String,
        texts: List<String>,
        target: String = "ru",
    ) {
        val chapter = library.chapters(bookId)[chapterIndex]
        val blocks = ReaderHtmlParser.parseDocument(html, chapter.url)
            .filter { it.kind == BlockKind.Heading || it.kind == BlockKind.Paragraph }
        library.saveChapterTranslationWithBlocks(
            ChapterTranslationEntity(
                chapterId = chapter.chapterId,
                source = "en",
                target = target,
                provider = "GEMINI",
                model = null,
                promptHash = "p",
                sourceHash = "s",
                pipelineVersion = "reader-1",
                status = "COMPLETE",
                updatedAt = 1L,
            ),
            blocks.mapIndexed { index, block ->
                TranslationBlockEntity(
                    translationId = 0L,
                    blockIndex = block.id.index,
                    sourceTextHash = sha256(block.original.trim()),
                    translatedText = texts[index],
                )
            },
        )
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** One book whose chapters are the given HTML; `null` = no downloaded body. */
    private suspend fun seed(chapters: List<String?>): Long {
        val bookId = library.saveBook(
            BookEntity(
                installId = "src",
                url = "https://ex.test/novel",
                title = "Test Novel",
                author = "Author",
                coverUrl = null,
                contentType = "Novel",
                rating = 4.5,
                shelfId = "reading",
                totalChapters = chapters.size,
                inLibrary = true,
                addedAt = 1L,
                updatedAt = 1L,
                lastReadAt = null,
                lastChapterId = null,
                lastChapterIndex = null,
                chapterListHash = null,
                lastUpdateAt = null,
                genresJson = "[]",
                originLanguage = "en",
            ),
        )
        val chapterRows = library.replaceChapters(
            bookId,
            chapters.indices.map { index ->
                ChapterSeed(index + 1, "https://ex.test/novel/ch${index + 1}", "Chapter ${index + 1}")
            },
            1L,
        )
        chapters.forEachIndexed { index, html ->
            if (html == null) return@forEachIndexed
            val name = "ch${index + 1}.html"
            File(filesDir, name).writeText(html)
            library.saveChapterBody(
                ChapterBodyEntity(
                    chapterId = chapterRows[index].chapterId,
                    format = "html",
                    path = name,
                    bytes = html.toByteArray().size.toLong(),
                    sha256 = "sha-$index",
                    fetchedAt = 1L,
                ),
            )
        }
        return bookId
    }
}
