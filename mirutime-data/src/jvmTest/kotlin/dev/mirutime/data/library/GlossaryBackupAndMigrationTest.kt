package dev.mirutime.data.library

import dev.mirutime.data.library.migration.BookMigrationChapter
import dev.mirutime.data.library.migration.BookMigrationCoordinator
import dev.mirutime.data.library.migration.BookMigrationFileStore
import dev.mirutime.data.library.migration.BookMigrationOptions
import dev.mirutime.data.library.migration.BookMigrationOutcome
import dev.mirutime.data.library.migration.BookMigrationSettingsStore
import dev.mirutime.data.library.migration.BookMigrationTarget
import dev.mirutime.data.library.migration.MigrationStoredText
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.glossary.ShowOriginalMode
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.TranslationOrigin
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class GlossaryBackupAndMigrationTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newDb(name: String): Pair<File, LibraryDatabase> {
        val dir = Files.createTempDirectory("mirutime-glossary-backup").toFile().also { tempDirs += it }
        val file = File(dir, name)
        return file to buildLibraryDatabase(libraryDatabaseBuilder(file))
    }

    private fun testBook(installId: String, url: String, title: String = "Novel") = BookEntity(
        installId = installId,
        url = url,
        title = title,
        author = "Author",
        coverUrl = null,
        contentType = "Novel",
        rating = 4.5,
        shelfId = "reading",
        totalChapters = 2,
        inLibrary = true,
        addedAt = 1L,
        updatedAt = 1L,
        lastReadAt = null,
        lastChapterId = null,
        lastChapterIndex = null,
        chapterListHash = null,
        lastUpdateAt = null,
        genresJson = "[]",
        originLanguage = "zh",
    )

    @Test
    fun backupRestoreMergesGlossaryWithoutDuplicatesOrOverwritingUserPreferred() = runTest {
        val (_, sourceDb) = newDb("source.db")
        val (_, targetDb) = newDb("target.db")
        try {
            val sLib = LibraryRepository(sourceDb.libraryDao())
            val tLib = LibraryRepository(targetDb.libraryDao())
            val sGlossary = GlossaryRepository(sourceDb, now = { 2_000L })
            val tGlossary = GlossaryRepository(targetDb, now = { 1_000L })

            // Create a dummy book first so ids differ between the databases.
            tLib.saveBook(testBook("other", "https://other.test/0"))

            val tBookId = tLib.saveBook(testBook("src", "https://ex.test/book"))
            val tGlossaryRow = tGlossary.ensureBookGlossary(tBookId, "zh")
            val tTerm = tGlossary.upsertTerm(
                tGlossaryRow.glossaryId,
                "萧炎",
                category = TermCategory.CHARACTER,
                origin = TranslationOrigin.USER,
            )
            tGlossary.setPreferred(tTerm, "ru", "Сяо Янь", TranslationOrigin.USER)

            val sBookId = sLib.saveBook(testBook("src", "https://ex.test/book"))
            val sGlossaryRow = sGlossary.ensureBookGlossary(sBookId, "zh")
            val sTerm = sGlossary.upsertTerm(
                sGlossaryRow.glossaryId,
                "萧炎",
                category = TermCategory.CHARACTER,
                origin = TranslationOrigin.IMPORT,
            )
            sGlossary.setPreferred(sTerm, "ru", "Шао Ян", TranslationOrigin.IMPORT)
            sGlossary.addVariant(sTerm, "ru", "Сяо Янь-младший", TranslationOrigin.IMPORT)
            val sOther = sGlossary.upsertTerm(
                sGlossaryRow.glossaryId,
                "云韵",
                origin = TranslationOrigin.IMPORT,
            )
            sGlossary.setPreferred(sOther, "ru", "Юньюнь", TranslationOrigin.IMPORT)

            targetDb.importLibraryBackup(
                source = sourceDb.libraryDao(),
                sourceGlossary = sourceDb.glossaryDao(),
            )

            val targetGlossaryId = targetDb.glossaryDao().glossaryByBookId(tBookId)!!.glossaryId
            val terms = targetDb.glossaryDao().termsForGlossary(targetGlossaryId)
            assertEquals(2, terms.size, "duplicate terms must not be created")

            // The live user preferred translation wins over the incoming import.
            assertEquals(
                "Сяо Янь",
                targetDb.glossaryDao().translation(targetGlossaryId, tTerm, "ru")?.preferredText,
            )
            assertEquals(
                1,
                targetDb.glossaryDao().variantsForTerm(targetGlossaryId, tTerm, "ru").size,
            )
            val other = targetDb.glossaryDao().termByNormalized(targetGlossaryId, "云韵", false)
            assertNotNull(other)
            assertEquals(
                "Юньюнь",
                targetDb.glossaryDao().translation(targetGlossaryId, other.termUid, "ru")?.preferredText,
            )
        } finally {
            sourceDb.close()
            targetDb.close()
        }
    }

    @Test
    fun backupRestoreKeepsPerBookGlossarySettings() = runTest {
        val (_, sourceDb) = newDb("settings-source.db")
        val (_, targetDb) = newDb("settings-target.db")
        try {
            val sLib = LibraryRepository(sourceDb.libraryDao())
            val sGlossary = GlossaryRepository(sourceDb, now = { 2_000L })
            val sBookId = sLib.saveBook(testBook("src", "https://ex.test/settings"))
            sGlossary.ensureBookGlossary(sBookId, "zh")
            sGlossary.setEnabledOverride(sBookId, false)
            sGlossary.setShowOriginalMode(sBookId, ShowOriginalMode.EVERY_OCCURRENCE)

            targetDb.importLibraryBackup(
                source = sourceDb.libraryDao(),
                sourceGlossary = sourceDb.glossaryDao(),
            )

            val targetBookId = targetDb.libraryDao().bookByUrl("https://ex.test/settings")!!.bookId
            val settings = targetDb.glossaryDao().bookSettings(targetBookId)
            assertNotNull(settings)
            assertEquals(false, settings.enabledOverride)
            assertEquals(ShowOriginalMode.EVERY_OCCURRENCE.name, settings.showOriginalMode)
        } finally {
            sourceDb.close()
            targetDb.close()
        }
    }

    @Test
    fun globalGlossaryRestoreMergesByUidAndKeepsTheLivePreferred() = runTest {
        val (_, sourceDb) = newDb("global-source.db")
        val (_, targetDb) = newDb("global-target.db")
        try {
            val sLib = LibraryRepository(sourceDb.libraryDao())
            val sGlossary = GlossaryRepository(sourceDb, now = { 2_000L })
            val sLibTarget = LibraryRepository(targetDb.libraryDao())
            val tGlossary = GlossaryRepository(targetDb, now = { 1_000L })

            sLib.saveBook(testBook("src", "https://ex.test/global"))
            val shared = sGlossary.createGlobalGlossary("Shared", "zh", "ru")
            val sharedTerm = sGlossary.upsertTerm(shared.glossaryId, "萧炎", origin = TranslationOrigin.IMPORT)
            sGlossary.setPreferred(sharedTerm, "ru", "Шао Ян", TranslationOrigin.IMPORT)
            sGlossary.addVariant(sharedTerm, "ru", "Сяо Янь-младший", TranslationOrigin.IMPORT)

            // The target already holds the same shared glossary (same uid) with a
            // user translation, which must survive the merge.
            sLibTarget.saveBook(testBook("src", "https://ex.test/global"))
            val targetRow = sourceDb.glossaryDao().glossary(shared.glossaryId)!!
            targetDb.glossaryDao().upsertGlossary(targetRow.copy(glossaryId = 0, bookId = null))
            val targetShared = targetDb.glossaryDao().glossaryByUid(shared.uid)!!
            val targetTerm = tGlossary.upsertTerm(
                targetShared.glossaryId,
                "萧炎",
                origin = TranslationOrigin.USER,
            )
            tGlossary.setPreferred(targetTerm, "ru", "Сяо Янь", TranslationOrigin.USER)

            targetDb.importLibraryBackup(
                source = sourceDb.libraryDao(),
                sourceGlossary = sourceDb.glossaryDao(),
            )

            val glossaries = targetDb.glossaryDao().glossaries()
                .filter { it.scope == GlossaryScope.GLOBAL.name }
            assertEquals(1, glossaries.size, "a shared glossary must not be duplicated")
            assertEquals(
                "Сяо Янь",
                targetDb.glossaryDao().translation(glossaries.single().glossaryId, targetTerm, "ru")
                    ?.preferredText,
            )
        } finally {
            sourceDb.close()
            targetDb.close()
        }
    }

    @Test
    fun bookMigrationCopiesGlossaryTermsAndTranslationsWithoutSpans() = runTest {
        val (_, db) = newDb("migrate-glossary.db")
        try {
            val lib = LibraryRepository(db.libraryDao())
            val gRepo = GlossaryRepository(db)
            val files = object : BookMigrationFileStore {
                override suspend fun readText(path: String): String? = null
                override suspend fun writeText(bookId: Long, chapterId: Long, text: String) =
                    MigrationStoredText("p", 1L, "h")
                override suspend fun readBytes(path: String): ByteArray? = null
                override suspend fun writePage(bookId: Long, chapterId: Long, index: Int, sourcePath: String, bytes: ByteArray) = ""
                override suspend fun pagePaths(pagePathsJson: String) = emptyList<String>()
                override suspend fun encodePagePaths(paths: List<String>) = "[]"
                override suspend fun deleteText(bookId: Long, chapterId: Long) {}
                override suspend fun deletePages(bookId: Long, chapterId: Long) {}
                override suspend fun deleteBookFiles(bookId: Long) {}
            }
            val settings = object : BookMigrationSettingsStore {
                override suspend fun copyNovelSettings(oldBookUrl: String, newBookUrl: String) {}
                override suspend fun deleteNovelSettings(bookUrl: String) {}
            }
            val coordinator = BookMigrationCoordinator(
                dao = db.libraryDao(),
                repository = lib,
                files = files,
                settings = settings,
                now = { 5_000L },
                glossaryDao = db.glossaryDao(),
            )

            val oldBookId = lib.saveBook(testBook("src1", "https://src1/b"))
            val oldCh = lib.replaceChapters(oldBookId, listOf(ChapterSeed(1, "https://src1/b/1", "1")), 1L).single()
            val oldGlossary = gRepo.ensureBookGlossary(oldBookId, "zh")
            val oldTerm = gRepo.upsertTerm(oldGlossary.glossaryId, "萧炎", origin = TranslationOrigin.USER)
            gRepo.setPreferred(oldTerm, "ru", "Сяо Янь", TranslationOrigin.USER)
            lib.saveChapterTranslationWithBlocks(
                ChapterTranslationEntity(0L, oldCh.chapterId, "en", "ru", "GEMINI", null, "p", "sh", "reader-1", "COMPLETE", 10L),
                listOf(TranslationBlockEntity(0L, 0, "bh", "Сяо Янь.")),
            )

            // The target already has the same term with a different termUid.
            val targetBookId = lib.saveBook(testBook("src2", "https://src2/b"))
            val targetGlossary = gRepo.ensureBookGlossary(targetBookId, "zh")
            val targetTerm = gRepo.upsertTerm(
                targetGlossary.glossaryId,
                "萧炎",
                origin = TranslationOrigin.USER,
            )
            gRepo.setPreferred(targetTerm, "ru", "Старое Янь", TranslationOrigin.USER)

            // A global glossary linked to this book must follow the new key.
            val linked = gRepo.createGlobalGlossary(
                name = "Shared",
                sourceLang = "zh",
                targetLang = "ru",
                linkedBookUrl = "https://src1/b",
            )

            val outcome = coordinator.migrate(
                oldBookId = oldBookId,
                target = BookMigrationTarget(
                    book = testBook("src2", "https://src2/b").copy(bookId = targetBookId),
                    chapters = listOf(BookMigrationChapter(1, "https://src2/b/1", "1")),
                ),
                options = BookMigrationOptions(transferBodies = false, transferTranslations = true, deleteOldBook = false),
            )
            assertTrue(outcome is BookMigrationOutcome.Success)

            val newCh = lib.chapterByUrl(targetBookId, "https://src2/b/1")!!
            val copiedTr = lib.chapterTranslation(newCh.chapterId, "en", "ru", "GEMINI", "p", "sh", "reader-1")!!
            val copiedBlock = lib.translationBlocks(copiedTr.translationId).single()

            val targetGlossaryId = db.glossaryDao().glossaryByBookId(targetBookId)!!.glossaryId
            assertEquals(
                "Старое Янь",
                db.glossaryDao().translation(targetGlossaryId, targetTerm, "ru")?.preferredText,
            )
            assertNotNull(db.glossaryDao().glossaryByBookId(oldBookId))
            assertEquals(
                "https://src2/b",
                db.glossaryDao().glossary(linked.glossaryId)?.linkedBookUrl,
            )
        } finally {
            db.close()
        }
    }
}
