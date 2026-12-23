package dev.mirutime.data.library

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.mirutime.glossary.GlossaryPack
import dev.mirutime.glossary.GlossaryPackTerm
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.TranslationOrigin
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import dev.mirutime.data.library.ChapterSeed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest

class GlossaryRepositoryTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun tempDb(): Pair<File, LibraryDatabase> {
        val dir = Files.createTempDirectory("mirutime-glossary-repo").toFile().also { tempDirs += it }
        val file = File(dir, "glossary.db")
        return file to buildLibraryDatabase(libraryDatabaseBuilder(file))
    }

    private fun testBook(url: String, title: String = "Novel", originLanguage: String? = null) = BookEntity(
        installId = "src",
        url = url,
        title = title,
        author = "Author",
        coverUrl = null,
        contentType = "Novel",
        rating = 4.5,
        shelfId = "reading",
        totalChapters = 10,
        inLibrary = true,
        addedAt = 1L,
        updatedAt = 1L,
        lastReadAt = null,
        lastChapterId = null,
        lastChapterIndex = null,
        chapterListHash = null,
        lastUpdateAt = null,
        genresJson = "[]",
        originLanguage = originLanguage,
    )

    @Test
    fun crudKeepsOneTermPerNormalizedSource() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/crud"))
            val glossary = repo.ensureBookGlossary(bookId, "en")

            val first = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "Spirit Core",
                category = TermCategory.ITEM,
                origin = TranslationOrigin.USER,
            )
            val second = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "spirit core",
                category = TermCategory.CONCEPT,
                origin = TranslationOrigin.IMPORT,
            )
            assertEquals(first, second)
            assertEquals(1, repo.termsForGlossary(glossary.glossaryId, "ru").size)

            repo.setPreferred(first, "ru", "Ядро Духа", TranslationOrigin.USER)
            repo.addVariant(first, "ru", "Сердечник", TranslationOrigin.IMPORT)
            val item = repo.termsForGlossary(glossary.glossaryId, "ru").single()
            assertEquals("Ядро Духа", item.preferred)
            assertEquals(listOf("Сердечник"), item.variants)

            repo.setIgnored(first, true)
            assertTrue(repo.termsForGlossary(glossary.glossaryId, "ru").single().term.ignored)
            repo.setIgnored(first, false)
            assertTrue(!repo.termsForGlossary(glossary.glossaryId, "ru").single().term.ignored)

            repo.deleteTerm(first)
            assertTrue(repo.termsForGlossary(glossary.glossaryId, "ru").isEmpty())
            assertNotNull(repo.glossaryForBook(bookId))
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun bookLayerOverridesGlobalAndIgnoredShadowHidesIt() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)

            val global = repo.createGlobalGlossary("Cultivation", "zh", "ru")
            val globalTerm = repo.upsertTerm(
                glossaryId = global.glossaryId,
                source = "云韵",
                origin = TranslationOrigin.IMPORT,
            )
            repo.setPreferred(globalTerm, "ru", "Юньюнь", TranslationOrigin.IMPORT)
            val globalOnly = repo.upsertTerm(
                glossaryId = global.glossaryId,
                source = "药老",
                origin = TranslationOrigin.IMPORT,
            )
            repo.setPreferred(globalOnly, "ru", "Старейшина Яо", TranslationOrigin.IMPORT)
            repo.setGlossaryEnabled(global.glossaryId, true)

            val bookId = lib.saveBook(testBook("https://ex.test/layers", originLanguage = "zh"))
            val book = repo.ensureBookGlossary(bookId, "zh")
            val bookTerm = repo.upsertTerm(
                glossaryId = book.glossaryId,
                source = "云韵",
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(bookTerm, "ru", "Личная Юнь", TranslationOrigin.USER)

            val snapshot = repo.buildEffectiveSnapshot(bookId, "ru")
            val names = snapshot.entries.associate { it.canonicalOriginal to it.translation }
            assertEquals("Личная Юнь", names["云韵"])
            assertEquals("Старейшина Яо", names["药老"])
            assertEquals(GlossaryScope.BOOK, snapshot.byUid.getValue(bookTerm).scope)

            // Ignoring the global term only in this book hides it here.
            val shadow = repo.upsertTerm(
                glossaryId = book.glossaryId,
                source = "药老",
                origin = TranslationOrigin.USER,
                ignored = true,
            )
            val shadowed = repo.buildEffectiveSnapshot(bookId, "ru")
            assertNull(shadowed.byUid[globalOnly])
            assertTrue(shadowed.byUid[shadow]?.translation.isNullOrBlank())

            // A disabled global glossary drops out of the effective list.
            repo.setGlossaryEnabled(global.glossaryId, false)
            val disabled = repo.buildEffectiveSnapshot(bookId, "ru")
            assertTrue(disabled.entries.none { it.termUid == globalOnly })
            assertEquals("Личная Юнь", disabled.byUid.getValue(bookTerm).translation)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun bookTermAwaitingTranslationFallsBackToGlobal() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)

            val global = repo.createGlobalGlossary("Shared", "zh", "ru")
            val globalTerm = repo.upsertTerm(global.glossaryId, "云韵", origin = TranslationOrigin.IMPORT)
            repo.setPreferred(globalTerm, "ru", "Юньюнь", TranslationOrigin.IMPORT)

            val bookId = lib.saveBook(testBook("https://ex.test/await", originLanguage = "zh"))
            val book = repo.ensureBookGlossary(bookId, "zh")
            // Added to the book but not translated yet: the global row still applies.
            repo.upsertTerm(book.glossaryId, "云韵", origin = TranslationOrigin.USER)

            val snapshot = repo.buildEffectiveSnapshot(bookId, "ru")
            assertEquals("Юньюнь", snapshot.byUid[globalTerm]?.translation)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun userTranslationInSecondGlobalBeatsImportedFirst() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)

            val first = repo.createGlobalGlossary("A imported", "zh", "ru")
            val imported = repo.upsertTerm(first.glossaryId, "萧炎", origin = TranslationOrigin.IMPORT)
            repo.setPreferred(imported, "ru", "Сяо", TranslationOrigin.IMPORT)

            val second = repo.createGlobalGlossary("B user", "zh", "ru")
            val user = repo.upsertTerm(second.glossaryId, "萧炎", origin = TranslationOrigin.USER)
            repo.setPreferred(user, "ru", "Сяо Янь", TranslationOrigin.USER)

            val bookId = lib.saveBook(testBook("https://ex.test/globals", originLanguage = "zh"))
            val snapshot = repo.buildEffectiveSnapshot(bookId, "ru")
            assertEquals("Сяо Янь", snapshot.byUid[user]?.translation)
            assertNull(snapshot.byUid[imported])
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun effectiveSnapshotFiltersByTargetLanguageAndBookSwitch() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)

            val global = repo.createGlobalGlossary("Ru only", "zh", "ru")
            val term = repo.upsertTerm(
                glossaryId = global.glossaryId,
                source = "萧炎",
                origin = TranslationOrigin.IMPORT,
            )
            repo.setPreferred(term, "ru", "Сяо Янь", TranslationOrigin.IMPORT)
            val bookId = lib.saveBook(testBook("https://ex.test/lang", originLanguage = "zh"))
            repo.ensureBookGlossary(bookId, "zh")

            assertEquals("Сяо Янь", repo.buildEffectiveSnapshot(bookId, "ru").byUid[term]?.translation)
            assertTrue(repo.buildEffectiveSnapshot(bookId, "en").entries.isEmpty())

            repo.setEnabledOverride(bookId, false)
            assertTrue(repo.buildEffectiveSnapshot(bookId, "ru").entries.isEmpty())
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun packMergeKeepsUserPreferredAndUnionsVariants() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/pack"))
            val glossary = repo.ensureBookGlossary(bookId, "zh")

            val existing = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "萧炎",
                category = TermCategory.CHARACTER,
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(existing, "ru", "Сяо Янь", TranslationOrigin.USER)

            val pack = GlossaryPack(
                name = "Pack",
                from = "zh",
                to = "ru",
                terms = listOf(
                    GlossaryPackTerm("萧炎", "Шао Ян", variants = listOf("Сяо Янь", "Сяо Янь-младший")),
                    GlossaryPackTerm("云岚宗", "Секта Юньлань", category = TermCategory.ORGANIZATION),
                    GlossaryPackTerm("", "Пусто"),
                ),
            )
            val result = repo.mergePack(glossary.glossaryId, pack)
            assertEquals(1, result.new)
            assertEquals(1, result.conflicts)
            assertEquals(1, result.skipped)

            val terms = repo.termsForGlossary(glossary.glossaryId, "ru").associateBy { it.term.canonicalOriginal }
            assertEquals("Сяо Янь", terms.getValue("萧炎").preferred)
            assertTrue("Сяо Янь-младший" in terms.getValue("萧炎").variants)
            assertEquals("Секта Юньлань", terms.getValue("云岚宗").preferred)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun genderReachesTheSnapshotAndPackMergeOnlyFillsIt() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/gender"))
            val glossary = repo.ensureBookGlossary(bookId, "zh")

            val set = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "萧炎",
                category = TermCategory.CHARACTER,
                gender = "m",
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(set, "ru", "Сяо Янь", TranslationOrigin.USER)
            val empty = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "云韵",
                category = TermCategory.CHARACTER,
                origin = TranslationOrigin.IMPORT,
            )
            repo.setPreferred(empty, "ru", "Юньюнь", TranslationOrigin.IMPORT)

            val snapshot = repo.buildEffectiveSnapshot(bookId, "ru")
            assertEquals("m", snapshot.byUid.getValue(set).gender)
            assertNull(snapshot.byUid.getValue(empty).gender)

            // A pack-derived term keeps its gender through merge + snapshot.
            val pack = GlossaryPack(
                name = "Pack",
                from = "zh",
                to = "ru",
                terms = listOf(
                    GlossaryPackTerm("萧炎", "Сяо Янь", gender = "f"),
                    GlossaryPackTerm("云韵", "Юньюнь", gender = "f"),
                ),
            )
            repo.mergePack(glossary.glossaryId, pack)

            val terms = repo.termsForGlossary(glossary.glossaryId, "ru").associateBy { it.term.canonicalOriginal }
            // A set gender is never overwritten; an empty one is filled.
            assertEquals("m", terms.getValue("萧炎").term.gender)
            assertEquals("f", terms.getValue("云韵").term.gender)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun recordExtractedTermsNeverOverwritesAUserPreferred() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/llm", originLanguage = "zh"))
            val glossary = repo.ensureBookGlossary(bookId, "zh")
            val userTerm = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "萧炎",
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(userTerm, "ru", "Сяо Янь", TranslationOrigin.USER)

            val writes = repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "ru",
                terms = listOf(
                    GlossaryPackTerm("萧炎", "Шао Ян", category = TermCategory.CHARACTER),
                    GlossaryPackTerm("云韵", "Юньюнь", category = TermCategory.CHARACTER),
                ),
            )

            // One created term; the user's term kept its preferred, which is a
            // variant-only change and still a learned write.
            assertEquals(1, writes.newTerms)
            assertEquals(1, writes.updatedTerms)

            val terms = repo.termsForGlossary(glossary.glossaryId, "ru").associateBy { it.term.canonicalOriginal }
            assertEquals("Сяо Янь", terms.getValue("萧炎").preferred)
            // An LLM observation lands in the observed list, never in the curated one.
            assertTrue("Шао Ян" in terms.getValue("萧炎").observedVariants)
            assertEquals(TranslationOrigin.LLM.name, terms.getValue("云韵").term.origin)
            assertEquals("Юньюнь", terms.getValue("云韵").preferred)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun ensureBookGlossaryIsIdempotentUnderConcurrency() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/concurrent"))
            val ensured = (1..8).map { async { repo.ensureBookGlossary(bookId, "en") } }.awaitAll()
            assertEquals(1, ensured.map { it.glossaryId }.distinct().size)
            assertEquals(GlossaryScope.BOOK.name, ensured.first().scope)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun previewPackCountsLikeMergeAndWritesNothing() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/preview"))
            val glossary = repo.ensureBookGlossary(bookId, "zh")

            val userTerm = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "萧炎",
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(userTerm, "ru", "Сяо Янь", TranslationOrigin.USER)
            val importedTerm = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "云岚宗",
                origin = TranslationOrigin.IMPORT,
            )
            repo.setPreferred(importedTerm, "ru", "Старая секта", TranslationOrigin.IMPORT)

            val pack = GlossaryPack(
                name = "Pack",
                from = "zh",
                to = "ru",
                terms = listOf(
                    // USER preferred wins -> conflict, nothing written.
                    GlossaryPackTerm("萧炎", "Шао Ян"),
                    // IMPORT preferred differs -> update.
                    GlossaryPackTerm("云岚宗", "Секта Юньлань"),
                    // New term: counts as one creation and one translation write.
                    GlossaryPackTerm("药老", "Старейшина Яо"),
                    // Skipped: no translation.
                    GlossaryPackTerm("", "Пусто"),
                ),
            )

            val preview = repo.previewPack(glossary.glossaryId, pack)
            assertEquals(1, preview.new)
            assertEquals(2, preview.updated)
            assertEquals(1, preview.conflicts)
            assertEquals(1, preview.skipped)

            // The preview wrote nothing: merge now reports the same numbers.
            val termsBefore = repo.termsForGlossary(glossary.glossaryId, "ru")
            assertEquals(2, termsBefore.size)
            assertEquals("Сяо Янь", repo.buildEffectiveSnapshot(bookId, "ru").entries
                .first { it.canonicalOriginal == "萧炎" }.translation)

            val merged = repo.mergePack(glossary.glossaryId, pack)
            assertEquals(preview.new, merged.new)
            assertEquals(preview.updated, merged.updated)
            assertEquals(preview.conflicts, merged.conflicts)
            assertEquals(preview.skipped, merged.skipped)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun linkedBookBelongsToTheGlobalLayerAndClearsWithNull() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)

            val global = repo.createGlobalGlossary(
                "Cultivation",
                "zh",
                "ru",
                linkedBookUrl = "https://ex.test/book",
            )
            assertEquals("https://ex.test/book", global.linkedBookUrl)

            repo.setLinkedBook(global.glossaryId, "https://ex.test/other")
            assertEquals(
                "https://ex.test/other",
                repo.glossaries().single { it.glossaryId == global.glossaryId }.linkedBookUrl,
            )

            repo.setLinkedBook(global.glossaryId, null)
            assertNull(repo.glossaries().single { it.glossaryId == global.glossaryId }.linkedBookUrl)

            // A BOOK glossary is owned by its book; the link is ignored there.
            val bookId = lib.saveBook(testBook("https://ex.test/book", originLanguage = "zh"))
            val bookGlossary = repo.ensureBookGlossary(bookId, "zh")
            repo.setLinkedBook(bookGlossary.glossaryId, "https://ex.test/book")
            assertNull(repo.glossaryForBook(bookId)?.linkedBookUrl)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun mergePackLinksANullGlobalGlossaryButKeepsAnExistingLink() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)

            val pack = GlossaryPack(
                name = "Pack",
                from = "zh",
                to = "ru",
                terms = listOf(GlossaryPackTerm("萧炎", "Сяо Янь")),
                book = "https://ex.test/book",
            )

            val global = repo.createGlobalGlossary("Cultivation", "zh", "ru")
            repo.mergePack(global.glossaryId, pack)
            assertEquals(
                "https://ex.test/book",
                repo.glossaries().single { it.glossaryId == global.glossaryId }.linkedBookUrl,
            )

            // A different pack book never overwrites the stored link.
            repo.mergePack(global.glossaryId, pack.copy(book = "https://ex.test/other"))
            assertEquals(
                "https://ex.test/book",
                repo.glossaries().single { it.glossaryId == global.glossaryId }.linkedBookUrl,
            )

            // A BOOK glossary keeps its own book and ignores the pack book.
            val bookId = lib.saveBook(testBook("https://ex.test/book", originLanguage = "zh"))
            val bookGlossary = repo.ensureBookGlossary(bookId, "zh")
            repo.mergePack(bookGlossary.glossaryId, pack)
            assertNull(repo.glossaryForBook(bookId)?.linkedBookUrl)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun activeTermCountForBookIgnoresGlobalAndIgnoredTerms() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/active-count", originLanguage = "zh"))

            assertEquals(0, repo.activeTermCountForBook(bookId))

            val global = repo.createGlobalGlossary("Shared", "zh", "ru")
            val globalTerm = repo.upsertTerm(
                glossaryId = global.glossaryId,
                source = "药老",
                origin = TranslationOrigin.IMPORT,
            )
            repo.setPreferred(globalTerm, "ru", "Старейшина Яо", TranslationOrigin.IMPORT)
            // Globals never count towards the book badge.
            assertEquals(0, repo.activeTermCountForBook(bookId))

            val book = repo.ensureBookGlossary(bookId, "zh")
            val first = repo.upsertTerm(
                glossaryId = book.glossaryId,
                source = "萧炎",
                origin = TranslationOrigin.USER,
            )
            repo.upsertTerm(
                glossaryId = book.glossaryId,
                source = "云韵",
                origin = TranslationOrigin.IMPORT,
            )
            assertEquals(2, repo.activeTermCountForBook(bookId))

            repo.setIgnored(first, true)
            assertEquals(1, repo.activeTermCountForBook(bookId))
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun isGlossaryEnabledForBookFollowsTheBookOverride() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/enabled-for-book"))

            // No settings row yet: the book follows the global switch.
            assertTrue(repo.isGlossaryEnabledForBook(bookId))
            repo.setEnabledOverride(bookId, false)
            assertTrue(!repo.isGlossaryEnabledForBook(bookId))
            repo.setEnabledOverride(bookId, null)
            assertTrue(repo.isGlossaryEnabledForBook(bookId))

            assertNull(repo.bookGlossary(bookId))
            val created = repo.ensureBookGlossary(bookId)
            assertEquals(created.glossaryId, repo.bookGlossary(bookId)?.glossaryId)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun aStampIsAnExtractionOnlyForASuccessfulOutcome() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/stamp"))
            val chapterId = 7L

            assertTrue(!repo.isExtracted(chapterId, "sha-zero", "GEMINI", "gemini-test", "ru"))
            // An unclassified row (migrated zero-term stamp) stays retryable.
            repo.markExtracted(
                chapterId, "sha-zero", "GEMINI", "gemini-test", "ru",
                termsCount = 0, outcome = ExtractionOutcome.UNKNOWN,
            )
            assertTrue(!repo.isExtracted(chapterId, "sha-zero", "GEMINI", "gemini-test", "ru"))

            // An intentionally empty extraction is done and must not repeat.
            repo.markExtracted(
                chapterId, "sha-zero", "GEMINI", "gemini-test", "ru",
                termsCount = 0, outcome = ExtractionOutcome.SUCCESS_EMPTY,
            )
            assertTrue(repo.isExtracted(chapterId, "sha-zero", "GEMINI", "gemini-test", "ru"))

            // A successful extraction whose terms were all already known also counts.
            repo.markExtracted(
                chapterId, "sha-zero", "GEMINI", "gemini-test", "ru",
                termsCount = 0, outcome = ExtractionOutcome.SUCCESS_TERMS,
            )
            assertTrue(repo.isExtracted(chapterId, "sha-zero", "GEMINI", "gemini-test", "ru"))

            repo.markExtracted(chapterId, "sha-zero", "GEMINI", "gemini-test", "ru", termsCount = 4, outcome = ExtractionOutcome.SUCCESS_TERMS)
            assertTrue(repo.isExtracted(chapterId, "sha-zero", "GEMINI", "gemini-test", "ru"))
            // Another model, body or target is a different stamp.
            assertTrue(!repo.isExtracted(chapterId, "sha-zero", "GEMINI", "other-model", "ru"))
            assertTrue(!repo.isExtracted(chapterId, "sha-other", "GEMINI", "gemini-test", "ru"))
            assertTrue(!repo.isExtracted(chapterId, "sha-zero", "GEMINI", "gemini-test", "de"))
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun aPackThatOnlyAddsASpellingIsCountedByPreviewAndMerge() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val glossary = repo.createGlobalGlossary("Shared", "en", "pl")
            // A Latin term is case-sensitive by default, exactly as mergePack reads it.
            val term = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "cat",
                caseSensitive = true,
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(term, "pl", "kot", TranslationOrigin.USER)
            val pack = GlossaryPack(
                name = "Shared",
                from = "en",
                to = "pl",
                terms = listOf(GlossaryPackTerm("cat", "kot", variants = listOf("kota"))),
            )

            val preview = repo.previewPack(glossary.glossaryId, pack)
            assertEquals(1, preview.updated)

            val merged = repo.mergePack(glossary.glossaryId, pack)
            assertEquals(1, merged.updated)
            assertEquals("kota", repo.termsForGlossary(glossary.glossaryId, "pl").single().variants.single())

            // The same pack again adds nothing, and the preview agrees.
            assertEquals(0, repo.previewPack(glossary.glossaryId, pack).updated)
            assertEquals(0, repo.mergePack(glossary.glossaryId, pack).updated)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun observedSurfacesAreStoredForBothNewAndExistingTerms() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/surfaces", originLanguage = "en"))
            val glossary = repo.ensureBookGlossary(bookId, "en")

            // Chapter 1: the term is new, so the dictionary form and the surfaces
            // arrive together. A repeated surface is stored once.
            val first = repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "pl",
                terms = listOf(
                    GlossaryPackTerm("cat", "kot", variants = listOf("kota", "kotu", "kota")),
                ),
            )
            assertEquals(1, first.newTerms)
            val created = repo.termsForGlossary(glossary.glossaryId, "pl").single()
            assertEquals("kot", created.preferred)
            assertEquals(listOf("kota", "kotu"), created.observedVariants)
            assertTrue(created.variants.isEmpty())

            // Chapter 2: the term exists, one new surface arrives.
            val second = repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "pl",
                terms = listOf(GlossaryPackTerm("cat", "kot", variants = listOf("kotem"))),
            )
            assertEquals(1, second.updatedTerms)
            assertEquals(
                listOf("kota", "kotem", "kotu"),
                repo.termsForGlossary(glossary.glossaryId, "pl").single().observedVariants.sorted(),
            )

            // Chapter 3: the same surface again is a read, not a change.
            val third = repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "pl",
                terms = listOf(GlossaryPackTerm("cat", "kot", variants = listOf("kotem"))),
            )
            assertEquals(0, third.updatedTerms)
            assertEquals(0, third.newTerms)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun anIgnoredTermGainsNoObservedSurfaces() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/ignored", originLanguage = "en"))
            val glossary = repo.ensureBookGlossary(bookId, "en")
            repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "cat",
                origin = TranslationOrigin.USER,
                ignored = true,
            )

            val writes = repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "pl",
                terms = listOf(GlossaryPackTerm("cat", "kot", variants = listOf("kota"))),
            )

            assertEquals(0, writes.newTerms)
            assertEquals(0, writes.updatedTerms)
            assertTrue(repo.termsForGlossary(glossary.glossaryId, "pl").single().observedVariants.isEmpty())
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun observedSurfacesAreCappedAndNeverRepeatThePreferred() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/cap", originLanguage = "en"))
            val glossary = repo.ensureBookGlossary(bookId, "en")

            repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "pl",
                terms = listOf(
                    GlossaryPackTerm(
                        "cat",
                        "kot",
                        variants = listOf("kot", "kota", "kotu", "kotem", "kotami"),
                    ),
                ),
            )

            val item = repo.termsForGlossary(glossary.glossaryId, "pl").single()
            assertEquals(3, item.observedVariants.size)
            assertFalse("kot" in item.observedVariants)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun llmObservedSurfacesAreKeptApartFromCuratedVariants() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/origin", originLanguage = "en"))
            val glossary = repo.ensureBookGlossary(bookId, "en")
            val term = repo.upsertTerm(glossary.glossaryId, "Cat", origin = TranslationOrigin.USER)
            repo.setPreferred(term, "pl", "kot", TranslationOrigin.USER)
            repo.addVariant(term, "pl", "kotek", TranslationOrigin.USER)
            repo.addVariant(term, "pl", "kota", TranslationOrigin.LLM)

            val entry = repo.buildEffectiveSnapshot(bookId, "pl").entries.single()

            assertEquals(listOf("kotek"), entry.targetVariants)
            assertEquals(listOf("kota"), entry.observedVariants)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun anLlmPreferredIsCorrectedToTheDictionaryFormAndTheOldSurfaceKept() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/lemma", originLanguage = "en"))
            val glossary = repo.ensureBookGlossary(bookId, "en")

            // The first extraction stored the surface the MT happened to write.
            repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "ru",
                terms = listOf(GlossaryPackTerm("Espada", "Эспады", category = TermCategory.CONCEPT)),
            )
            assertEquals(
                "Эспады",
                repo.termsForGlossary(glossary.glossaryId, "ru").single().preferred,
            )

            // The dictionary-form contract re-learns the same term.
            val writes = repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "ru",
                terms = listOf(GlossaryPackTerm("Espada", "Эспада", category = TermCategory.CONCEPT)),
            )

            assertEquals(1, writes.updatedTerms)
            val item = repo.termsForGlossary(glossary.glossaryId, "ru").single()
            assertEquals("Эспада", item.preferred)
            assertEquals(listOf("Эспады"), item.observedVariants)
            assertTrue(item.variants.isEmpty())
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun llmObservationMatchesATermStoredCaseInsensitively() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/case", originLanguage = "en"))
            val glossary = repo.ensureBookGlossary(bookId, "en")
            val userTerm = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "Aizen",
                category = TermCategory.CHARACTER,
                caseSensitive = false,
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(userTerm, "ru", "Айзен", TranslationOrigin.USER)

            val writes = repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "ru",
                terms = listOf(GlossaryPackTerm("Aizen", "Айзен-сан", category = TermCategory.CHARACTER)),
            )

            assertEquals(0, writes.newTerms)
            assertEquals(1, writes.updatedTerms)

            val terms = repo.termsForGlossary(glossary.glossaryId, "ru")
            assertEquals(1, terms.size)
            assertEquals(userTerm, terms.single().term.termUid)
            assertEquals("Айзен", terms.single().preferred)
            assertTrue("Айзен-сан" in terms.single().observedVariants)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun extractedTermsCarryGenderWithoutOverwritingAUserGender() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/llm-gender", originLanguage = "zh"))
            val glossary = repo.ensureBookGlossary(bookId, "zh")
            val set = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "萧炎",
                category = TermCategory.CHARACTER,
                gender = "m",
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(set, "ru", "Сяо Янь", TranslationOrigin.USER)
            val empty = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "云韵",
                category = TermCategory.CHARACTER,
                origin = TranslationOrigin.IMPORT,
            )
            repo.setPreferred(empty, "ru", "Юньюнь", TranslationOrigin.IMPORT)

            val writes = repo.recordExtractedTerms(
                bookId = bookId,
                targetLang = "ru",
                terms = listOf(
                    GlossaryPackTerm("萧炎", "Шао Ян", category = TermCategory.CHARACTER, gender = "f"),
                    GlossaryPackTerm("云韵", "Юньюнь", category = TermCategory.CHARACTER, gender = " f "),
                    GlossaryPackTerm("蓝染", "Айзен", category = TermCategory.CHARACTER, gender = "m"),
                    GlossaryPackTerm("空座町", "Каракура", gender = "  "),
                ),
            )

            // Two existing terms changed: a variant on the first, a filled
            // gender on the second. The other two were created.
            assertEquals(2, writes.newTerms)
            assertEquals(2, writes.updatedTerms)

            val terms = repo.termsForGlossary(glossary.glossaryId, "ru").associateBy { it.term.canonicalOriginal }
            assertEquals("m", terms.getValue("萧炎").term.gender)
            assertEquals("f", terms.getValue("云韵").term.gender)
            assertEquals(TranslationOrigin.LLM.name, terms.getValue("蓝染").term.origin)
            assertEquals("m", terms.getValue("蓝染").term.gender)
            assertNull(terms.getValue("空座町").term.gender)
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun aStampFromAnOlderExtractionContractDoesNotCountAsExtracted() = runTest {
        val (file, db) = tempDb()
        try {
            val lib = LibraryRepository(db.libraryDao())
            val repo = GlossaryRepository(db)
            val bookId = lib.saveBook(testBook("https://ex.test/contract", originLanguage = "en"))
            val chapterId = lib.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://ex.test/contract/1", "1")),
                at = 1L,
            ).single().chapterId
            db.glossaryDao().markExtracted(
                GlossaryExtractionEntity(
                    chapterId = chapterId,
                    bodySha256 = "sha-old",
                    provider = "GEMINI",
                    model = "model",
                    targetLang = "ru",
                    termsCount = 3,
                    extractedAt = 1L,
                    contractVersion = 0,
                ),
            )

            // The terms were learned under another prompt and must be re-learned.
            assertFalse(repo.isExtracted(chapterId, "sha-old", "GEMINI", "model", "ru"))

            repo.markExtracted(chapterId, "sha-new", "GEMINI", "model", "ru", termsCount = 3, outcome = ExtractionOutcome.SUCCESS_TERMS)
            assertTrue(repo.isExtracted(chapterId, "sha-new", "GEMINI", "model", "ru"))
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun deletingABookRemovesItsExtractionStamps() = runTest {
        val (file, db) = tempDb()
        try {
            val lib = LibraryRepository(db.libraryDao())
            val repo = GlossaryRepository(db)
            val bookId = lib.saveBook(testBook("https://ex.test/stamps", originLanguage = "en"))
            val chapterId = lib.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://ex.test/stamps/1", "1")),
                at = 1L,
            ).single().chapterId
            repo.markExtracted(chapterId, "sha-stamp", "GEMINI", "model", "ru", termsCount = 2, outcome = ExtractionOutcome.SUCCESS_TERMS)
            assertTrue(repo.isExtracted(chapterId, "sha-stamp", "GEMINI", "model", "ru"))

            lib.deleteBook(bookId)

            assertFalse(repo.isExtracted(chapterId, "sha-stamp", "GEMINI", "model", "ru"))
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun deletingABookCascadesGlossaryRows() = runTest {
        val (file, db) = tempDb()
        try {
            val locks = BookWriteLocks()
            val lib = LibraryRepository(db.libraryDao(), bookLocks = locks)
            val repo = GlossaryRepository(db, bookLocks = locks)
            val bookId = lib.saveBook(testBook("https://ex.test/cascade", originLanguage = "zh"))
            val glossary = repo.ensureBookGlossary(bookId, "zh")
            val term = repo.upsertTerm(
                glossaryId = glossary.glossaryId,
                source = "萧炎",
                origin = TranslationOrigin.USER,
            )
            repo.setPreferred(term, "ru", "Сяо Янь", TranslationOrigin.USER)
            repo.addVariant(term, "ru", "Сяо Янь-младший", TranslationOrigin.IMPORT)
            repo.replaceCandidates(
                bookId,
                listOf(
                    GlossaryCandidateEntity(
                        bookId = bookId,
                        source = "药老",
                        count = 5,
                        chapters = 2,
                        scannedAt = 1L,
                    ),
                ),
            )
            lib.deleteBook(bookId)
        } finally {
            db.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { conn ->
            listOf(
                "glossaries",
                "glossary_terms",
                "glossary_translations",
                "glossary_variants",
                "glossary_candidates",
                "glossary_book_settings",
            ).forEach { table ->
                val count = conn.prepare("SELECT COUNT(*) FROM $table").use { st ->
                    check(st.step())
                    st.getLong(0)
                }
                assertEquals(0L, count, "Expected 0 orphan rows in $table after book delete")
            }
        }
    }
}
