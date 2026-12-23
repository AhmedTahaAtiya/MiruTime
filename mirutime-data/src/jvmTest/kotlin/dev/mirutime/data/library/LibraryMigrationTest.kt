package dev.mirutime.data.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.mirutime.glossary.TranslationOrigin
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Builds a real v6 file (all tables come from Room itself, then the two
 * changed tables are downgraded to their v6 shape), inserts duplicate legacy
 * rows and opens it with the v7 builder. That exercises the real migration
 * path including Room's post-migration schema validation.
 */
class LibraryMigrationTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun `migration 6 to 7 preserves data and collapses duplicate translation keys`() = runTest {
        val file = File(tempDir(), "migrate.db")
        var bookId: Long
        var chapterId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://migrate.test/book"))
            chapterId = repository.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://migrate.test/book/1", "One")),
                at = 1L,
            ).single().chapterId
        } finally {
            created.close()
        }

        downgradeToV6(file)

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec(
                """
                INSERT INTO chapter_translations
                    (chapterId, target, provider, model, promptHash, sourceHash,
                     pipelineVersion, status, updatedAt)
                VALUES
                    ($chapterId, 'ru', 'GEMINI', NULL, 'p', 'old', 'v', 'COMPLETE', 100),
                    ($chapterId, 'ru', 'GEMINI', NULL, 'p', 'failed-newer', 'v', 'FAILED', 200),
                    ($chapterId, 'ru', 'GEMINI', NULL, 'p', 'newest', 'v', 'COMPLETE', 300)
                """.trimIndent(),
            )
            val keptTranslationId = connection.long(
                "SELECT translationId FROM chapter_translations " +
                    "WHERE sourceHash = 'newest'",
            )
            val staleTranslationId = connection.long(
                "SELECT translationId FROM chapter_translations " +
                    "WHERE sourceHash = 'old'",
            )
            connection.exec(
                "INSERT INTO translation_blocks VALUES " +
                    "($keptTranslationId, 0, 'h', 'kept', NULL), " +
                    "($staleTranslationId, 0, 'h', 'stale', NULL)",
            )
            connection.exec(
                """
                INSERT INTO book_translations
                    (bookId, target, provider, model, promptHash, sourceHash,
                     pipelineVersion, title, description, altTitlesJson, status, updatedAt)
                VALUES
                    ($bookId, 'ru', 'GEMINI', NULL, 'p', 'old', 'v',
                     'Старое', 'Старое описание', '["old"]', 'COMPLETE', 100),
                    ($bookId, 'ru', 'GEMINI', NULL, 'p', 'new', 'v',
                     'Новое', 'Новое описание', '["new"]', 'COMPLETE', 300)
                """.trimIndent(),
            )
        }

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://migrate.test/book", repository.book(bookId)?.url)
            assertEquals(chapterId, repository.chapters(bookId).single().chapterId)

            val kept = repository.chapterTranslation(
                chapterId = chapterId,
                source = "",
                target = "ru",
                provider = "GEMINI",
                promptHash = "p",
                sourceHash = "newest",
                pipelineVersion = "v",
            )
            assertNotNull(kept)
            assertEquals(
                listOf("kept"),
                repository.translationBlocks(kept.translationId).map { it.translatedText },
            )

            val bookTranslation = repository.bookTranslation(
                bookId = bookId,
                source = "",
                target = "ru",
                provider = "GEMINI",
                promptHash = "p",
                pipelineVersion = "v",
            )
            assertNotNull(bookTranslation)
            assertEquals("Новое", bookTranslation.title)
            assertEquals("Новое описание", bookTranslation.description)
            assertEquals("{}", bookTranslation.chapterTitlesJson)
        } finally {
            migrated.close()
        }

        // Counts after Room closed: exactly one row per identity, and the
        // duplicate's blocks were removed.
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(
                1,
                connection.long("SELECT COUNT(*) FROM chapter_translations").toInt(),
            )
            assertEquals(
                1,
                connection.long("SELECT COUNT(*) FROM book_translations").toInt(),
            )
            assertEquals(
                1,
                connection.long("SELECT COUNT(*) FROM translation_blocks").toInt(),
            )
            assertEquals(
                LibrarySchemaVersion,
                connection.long("PRAGMA user_version").toInt(),
            )
        }
    }

    @Test
    fun `migration 7 to current preserves 5 books and 5003 chapters and adds indexes`() = runTest {
        val file = File(tempDir(), "migrate-v7.db")
        var firstBookId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            val ids = (1..5).map { index ->
                repository.saveBook(book("https://v7.test/book/$index"))
            }
            firstBookId = ids.first()
        } finally {
            created.close()
        }

        // Build the v7 shape from the current file: same rows, no v8 indexes.
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec("BEGIN")
            connection.prepare(
                "INSERT INTO chapters " +
                    "(bookId, idx, url, title, read, downloaded, updatedAt) " +
                    "VALUES (?, ?, ?, ?, ?, 0, 1)",
            ).use { statement ->
                (1..5).forEach { bookIndex ->
                    val bookId = firstBookId + bookIndex - 1
                    val chapterCount = if (bookIndex == 5) 1003 else 1000
                    for (index in 1..chapterCount) {
                        statement.bindLong(1, bookId)
                        statement.bindLong(2, index.toLong())
                        statement.bindText(3, "https://v7.test/book/$bookIndex/$index")
                        statement.bindText(4, "Chapter $index")
                        statement.bindLong(5, if (index <= 2) 1 else 0)
                        statement.step()
                        statement.reset()
                    }
                }
            }
            connection.exec(
                """
                INSERT INTO local_book_files
                    (bookId, uri, displayName, format, mime, sizeBytes, sha256,
                     copyPath, parserVersion, importedAt)
                VALUES ($firstBookId, 'content://v7/book', 'book.epub', 'EPUB',
                    NULL, 42, 'sha-v7', NULL, 1, 1)
                """.trimIndent(),
            )
            connection.exec("COMMIT")

            connection.exec("DROP INDEX index_chapters_read_removedAt_bookId_idx")
            connection.exec("DROP INDEX index_local_book_files_uri")
            connection.exec("DROP INDEX index_local_book_files_sha256")
            dropGlossaryTables(connection)
            connection.exec("PRAGMA user_version = 7")
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'0366896254e9012fc6321c1c2f8983ab' WHERE id = 42",
            )
        }

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://v7.test/book/1", repository.book(firstBookId)?.url)
            assertEquals(1000, repository.chapters(firstBookId).size)
            assertEquals(
                BookReadStats(readCount = 2, maxReadIndex = 2),
                repository.readChapterStats()[firstBookId],
            )
            assertEquals("content://v7/book", repository.localBookFileByUri("content://v7/book")?.uri)
            assertEquals("sha-v7", repository.localBookFileBySha("sha-v7")?.sha256)
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertEquals(5, connection.long("SELECT COUNT(*) FROM books").toInt())
            assertEquals(5003, connection.long("SELECT COUNT(*) FROM chapters").toInt())
            listOf(
                "index_chapters_read_removedAt_bookId_idx" to "chapters",
                "index_local_book_files_uri" to "local_book_files",
                "index_local_book_files_sha256" to "local_book_files",
            ).forEach { (index, table) ->
                assertTrue(connection.indexExists(index, table), "missing $index")
            }
        }
    }

    @Test
    fun `backup migrator upgrades a real v6 snapshot and preserves rows`() = runTest {
        val file = File(tempDir(), "backup-v6.db")
        var bookId: Long
        var chapterId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://backup.test/book"))
            chapterId = repository.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://backup.test/book/1", "One")),
                at = 1L,
            ).single().chapterId
        } finally {
            created.close()
        }

        downgradeToV6(file)
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec(
                """
                INSERT INTO chapter_translations
                    (chapterId, target, provider, model, promptHash, sourceHash,
                     pipelineVersion, status, updatedAt)
                VALUES
                    ($chapterId, 'ru', 'GEMINI', NULL, 'p', 'old', 'v', 'COMPLETE', 100),
                    ($chapterId, 'ru', 'GEMINI', NULL, 'p', 'new', 'v', 'COMPLETE', 300)
                """.trimIndent(),
            )
            connection.exec(
                """
                INSERT INTO book_translations
                    (bookId, target, provider, model, promptHash, sourceHash,
                     pipelineVersion, title, description, altTitlesJson, status, updatedAt)
                VALUES
                    ($bookId, 'ru', 'GEMINI', NULL, 'p', 'old', 'v',
                     'Старое', 'Описание', '["old"]', 'COMPLETE', 100),
                    ($bookId, 'ru', 'GEMINI', NULL, 'p', 'new', 'v',
                     'Новое', 'Описание', '["new"]', 'COMPLETE', 300)
                """.trimIndent(),
            )
        }

        migrateBackupDatabase(file.absolutePath, fromVersion = 6)

        // The live import opens the staged file through Room, so the migrator
        // must leave a valid v7 identity hash behind.
        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://backup.test/book", repository.book(bookId)?.url)
            assertEquals(chapterId, repository.chapters(bookId).single().chapterId)
            val translation = repository.chapterTranslation(
                chapterId = chapterId,
                source = "",
                target = "ru",
                provider = "GEMINI",
                promptHash = "p",
                sourceHash = "new",
                pipelineVersion = "v",
            )
            assertNotNull(translation)
            val bookTranslation = repository.bookTranslation(
                bookId = bookId,
                source = "",
                target = "ru",
                provider = "GEMINI",
                promptHash = "p",
                pipelineVersion = "v",
            )
            assertNotNull(bookTranslation)
            assertEquals("Новое", bookTranslation.title)
            assertEquals("{}", bookTranslation.chapterTitlesJson)
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(
                LibrarySchemaVersion,
                connection.long("PRAGMA user_version").toInt(),
            )
            assertEquals(1, connection.long("SELECT COUNT(*) FROM chapter_translations").toInt())
            assertEquals(1, connection.long("SELECT COUNT(*) FROM book_translations").toInt())
            assertTrue(connection.columns("chapter_translations").contains("source"))
            assertTrue(connection.columns("book_translations").contains("chapterTitlesJson"))
            assertTrue(connection.columns("book_translations").contains("statusText"))
            assertTrue(connection.columns("book_translations").contains("statusSource"))
            assertTrue(
                connection.uniqueIndexExists(
                    "index_chapter_translations_chapterId_source_target_provider_promptHash_pipelineVersion",
                    "chapter_translations",
                ),
            )
            assertTrue(
                connection.uniqueIndexExists(
                    "index_book_translations_bookId_source_target_provider_promptHash_pipelineVersion",
                    "book_translations",
                ),
            )
            assertTrue(connection.indexExists("index_chapters_read_removedAt_bookId_idx", "chapters"))
            assertTrue(connection.indexExists("index_local_book_files_uri", "local_book_files"))
            assertTrue(connection.indexExists("index_local_book_files_sha256", "local_book_files"))
        }
    }

    @Test
    fun `backup migrator rejects v5 without touching the file`() {
        val file = File(tempDir(), "backup-v5.db")
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec("PRAGMA user_version = 5")
            connection.exec("CREATE TABLE books (bookId INTEGER PRIMARY KEY)")
        }
        val before = file.readBytes()

        assertFailsWith<IllegalArgumentException> {
            migrateBackupDatabase(file.absolutePath, fromVersion = 5)
        }
        assertTrue(before.contentEquals(file.readBytes()))
    }

    @Test
    fun `backup migrator rolls back a failed v6 migration`() {
        val file = File(tempDir(), "backup-corrupt.db")
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec("PRAGMA user_version = 6")
            connection.exec("CREATE TABLE books (bookId INTEGER PRIMARY KEY)")
        }

        assertFailsWith<Exception> {
            migrateBackupDatabase(file.absolutePath, fromVersion = 6)
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(6, connection.long("PRAGMA user_version").toInt())
            assertFalse(connection.columns("books").contains("source"))
        }
    }

    @Test
    fun `migration 8 to 9 preserves rows and adds video progress`() = runTest {
        val file = File(tempDir(), "migrate-v8.db")
        var bookId: Long
        var chapterId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://v8.test/book"))
            chapterId = repository.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://v8.test/book/1", "One")),
                at = 1L,
            ).single().chapterId
            repository.saveProgress(
                ProgressEntity(bookId, chapterId, 3, 40, 2, 0, false, 7L, 8L),
            )
        } finally {
            created.close()
        }

        downgradeToV8(file)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://v8.test/book", repository.book(bookId)?.url)
            assertEquals(chapterId, repository.chapters(bookId).single().chapterId)
            assertEquals(40, repository.progress(bookId)?.charOffset)
            repository.saveVideoProgress(bookId, chapterId, 5_000, 10_000, 9L)
            assertEquals(
                5_000,
                repository.videoProgress(bookId, chapterId)?.positionMs,
            )
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertEquals(1, connection.long("SELECT COUNT(*) FROM video_progress").toInt())
            assertTrue(connection.indexExists("index_video_progress_bookId", "video_progress"))
        }
    }

    @Test
    fun `backup migrator upgrades a real v8 snapshot with empty video progress`() = runTest {
        val file = File(tempDir(), "backup-v8.db")
        var bookId: Long
        var chapterId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://backup-v8.test/book"))
            chapterId = repository.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://backup-v8.test/book/1", "One")),
                at = 1L,
            ).single().chapterId
        } finally {
            created.close()
        }

        downgradeToV8(file)

        migrateBackupDatabase(file.absolutePath, fromVersion = 8)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://backup-v8.test/book", repository.book(bookId)?.url)
            assertEquals(chapterId, repository.chapters(bookId).single().chapterId)
            assertNull(repository.videoProgress(bookId, chapterId))
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertEquals(0, connection.long("SELECT COUNT(*) FROM video_progress").toInt())
        }
    }

    @Test
    fun `migration 11 to 12 keeps files readable and adds catalogue identity`() = runTest {
        val file = File(tempDir(), "migrate-v11.db")
        var bookId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://v11.test/book"))
            repository.saveLocalBookFile(
                LocalBookFileEntity(
                    bookId = bookId,
                    uri = "content://v11/book.epub",
                    displayName = "book.epub",
                    format = "EPUB",
                    mime = null,
                    sizeBytes = 42,
                    sha256 = "sha-v11",
                    copyPath = "local_books/local-books/sha-v11.epub",
                    importedAt = 1L,
                ),
            )
        } finally {
            created.close()
        }

        downgradeToV11(file)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            val original = repository.localBookFile(bookId)
            assertNotNull(original)
            assertEquals("content://v11/book.epub", original?.uri)
            // A pre-v12 file has no provenance: empty, never invented.
            assertEquals("", original?.originCatalogUrl)
            assertEquals("", original?.originEntryUrl)
            assertEquals("", original?.originCatalogName)

            repository.upsertOpdsEntries(
                listOf(
                    OpdsEntryEntity(
                        catalogUrl = "https://opds.test/root",
                        entryUrl = "https://opds.test/book/1",
                        feedUrl = "https://opds.test/root?page=1",
                        title = "Catalogue Book",
                        author = "Jane",
                        description = "Blurb",
                        coverUrl = null,
                        formatsJson = "[]",
                        updatedAt = 1L,
                    ),
                ),
            )
            assertEquals(
                "Catalogue Book",
                repository.opdsEntry("https://opds.test/root", "https://opds.test/book/1")?.title,
            )
            // The row remembers the feed page it was seen in; an old cache row
            // (no feed) reads back as an empty URL.
            assertEquals(
                "https://opds.test/root?page=1",
                repository.opdsEntry("https://opds.test/root", "https://opds.test/book/1")?.feedUrl,
            )
            repository.deleteOpdsEntries("https://opds.test/root")
            assertNull(repository.opdsEntry("https://opds.test/root", "https://opds.test/book/1"))
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertTrue(connection.columns("local_book_files").contains("origin_catalog_url"))
            assertTrue(connection.columns("opds_entries").contains("feed_url"))
            assertTrue(connection.indexExists("index_opds_entries_catalogUrl_updatedAt", "opds_entries"))
            assertEquals(1, connection.long("SELECT COUNT(*) FROM books").toInt())
        }
    }

    @Test
    fun `backup migrator upgrades a real v11 snapshot and adds the entry cache`() = runTest {
        val file = File(tempDir(), "backup-v11.db")
        var bookId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://backup-v11.test/book"))
        } finally {
            created.close()
        }

        downgradeToV11(file)

        migrateBackupDatabase(file.absolutePath, fromVersion = 11)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://backup-v11.test/book", repository.book(bookId)?.url)
            assertEquals(emptyList<OpdsEntryEntity>(), repository.opdsEntries("https://x.test", emptyList()).toList())
            assertTrue(
                repository.originMembership(
                    "https://opds.test/root",
                    listOf("https://opds.test/book/1"),
                ).isEmpty(),
            )
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertEquals(0, connection.long("SELECT COUNT(*) FROM opds_entries").toInt())
        }
    }

    @Test
    fun `migration 12 to 13 adds a null chapter-list page`() = runTest {
        val file = File(tempDir(), "migrate-v12.db")
        var bookId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://v12.test/book"))
            repository.updateChaptersLastPage(bookId, page = 5, at = 10L)
        } finally {
            created.close()
        }

        downgradeToV12(file)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            // A legacy book has no known page: null, never an invented 0.
            assertNull(repository.book(bookId)?.chaptersLastPage)
            repository.updateChaptersLastPage(bookId, page = 6, at = 20L)
            assertEquals(6, repository.book(bookId)?.chaptersLastPage)
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertTrue(connection.columns("books").contains("chaptersLastPage"))
        }
    }

    @Test
    fun `backup migrator upgrades a real v12 snapshot and adds the page column`() = runTest {
        val file = File(tempDir(), "backup-v12.db")
        var bookId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://backup-v12.test/book"))
        } finally {
            created.close()
        }

        downgradeToV12(file)

        migrateBackupDatabase(file.absolutePath, fromVersion = 12)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://backup-v12.test/book", repository.book(bookId)?.url)
            assertNull(repository.book(bookId)?.chaptersLastPage)
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertTrue(connection.columns("books").contains("chaptersLastPage"))
            assertEquals(1, connection.long("SELECT COUNT(*) FROM books").toInt())
        }
    }


    @Test
    fun `migration 13 to 14 adds the status columns and keeps translations`() = runTest {
        val file = File(tempDir(), "migrate-v13.db")
        var bookId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://v13.test/book"))
            repository.saveBookTranslation(
                BookTranslationEntity(
                    bookId = bookId,
                    source = "",
                    target = "ru",
                    provider = "GEMINI",
                    model = null,
                    promptHash = "p",
                    sourceHash = "s",
                    pipelineVersion = "v",
                    title = "Старое",
                    description = "Описание",
                    chapterTitlesJson = "{}",
                    status = "COMPLETE",
                    updatedAt = 1,
                ),
            )
        } finally {
            created.close()
        }

        downgradeToV13(file)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            val row = repository.bookTranslation(
                bookId = bookId,
                source = "",
                target = "ru",
                provider = "GEMINI",
                promptHash = "p",
                pipelineVersion = "v",
            )
            assertEquals("Старое", row?.title)
            assertNull(row?.statusText)
            assertNull(row?.statusSource)
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertTrue(connection.columns("book_translations").contains("statusText"))
            assertTrue(connection.columns("book_translations").contains("statusSource"))
        }
    }

    @Test
    fun `migration 14 to 15 adds the genre columns and keeps translations`() = runTest {
        val file = File(tempDir(), "migrate-v14.db")
        var bookId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://v14.test/book"))
            repository.saveBookTranslation(
                BookTranslationEntity(
                    bookId = bookId,
                    source = "",
                    target = "ru",
                    provider = "GEMINI",
                    model = null,
                    promptHash = "p",
                    sourceHash = "s",
                    pipelineVersion = "v",
                    title = "Старое",
                    description = "Описание",
                    chapterTitlesJson = "{}",
                    genresJson = "[\"Фэнтези\"]",
                    genresSourceJson = "[\"Fantasy\"]",
                    status = "COMPLETE",
                    updatedAt = 1,
                ),
            )
        } finally {
            created.close()
        }

        downgradeToV14(file)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            val row = repository.bookTranslation(
                bookId = bookId,
                source = "",
                target = "ru",
                provider = "GEMINI",
                promptHash = "p",
                pipelineVersion = "v",
            )
            assertEquals("Старое", row?.title)
            assertEquals("[]", row?.genresJson)
            assertEquals("[]", row?.genresSourceJson)
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertTrue(connection.columns("book_translations").contains("genresJson"))
            assertTrue(connection.columns("book_translations").contains("genresSourceJson"))
        }
    }

    @Test
    fun `migration 15 to the current schema creates the glossary tables and keeps translation blocks`() = runTest {
        val file = File(tempDir(), "migrate-v15.db")
        var bookId: Long
        var chapterId: Long
        var translationId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://v15.test/book"))
            chapterId = repository.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://v15.test/book/1", "Ch1")),
                at = 1L,
            ).single().chapterId
            translationId = repository.saveChapterTranslationWithBlocks(
                ChapterTranslationEntity(
                    chapterId = chapterId,
                    source = "en",
                    target = "ru",
                    provider = "GEMINI",
                    model = null,
                    promptHash = "p",
                    sourceHash = "s",
                    pipelineVersion = "reader-1",
                    status = "COMPLETE",
                    updatedAt = 10L,
                ),
                listOf(TranslationBlockEntity(0L, 0, "h", "Перевод")),
            )
        } finally {
            created.close()
        }

        downgradeToV15(file)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://v15.test/book", repository.book(bookId)?.url)
            assertEquals(chapterId, repository.chapters(bookId).single().chapterId)
            val block = repository.translationBlocks(translationId).single()
            assertEquals("Перевод", block.translatedText)
            // v15 never carried glossary rows, so the new tables start empty.
            assertEquals(emptyList(), migrated.glossaryDao().glossaries())
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            GLOSSARY_TABLES.forEach { table ->
                assertTrue(connection.tableExists(table), "missing $table")
                assertEquals(
                    0,
                    connection.long("SELECT COUNT(*) FROM $table").toInt(),
                    "$table must start empty",
                )
            }
            assertTrue("linkedBookUrl" in connection.columns("glossaries"))
            assertEquals(1, connection.long("SELECT COUNT(*) FROM translation_blocks").toInt())
            assertEquals(1, connection.long("SELECT COUNT(*) FROM books").toInt())
            assertEquals(1, connection.long("SELECT COUNT(*) FROM chapter_translations").toInt())
        }
    }

    @Test
    fun `backup migrator upgrades a real v15 snapshot to the current schema`() = runTest {
        val file = File(tempDir(), "backup-v15.db")
        var bookId: Long
        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            bookId = LibraryRepository(created.libraryDao()).saveBook(book("https://backup-v15.test/book"))
        } finally {
            created.close()
        }

        downgradeToV15(file)
        migrateBackupDatabase(file.absolutePath, fromVersion = 15)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            assertEquals(
                "https://backup-v15.test/book",
                LibraryRepository(migrated.libraryDao()).book(bookId)?.url,
            )
            assertEquals(emptyList(), migrated.glossaryDao().glossaries())
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            GLOSSARY_TABLES.forEach { table ->
                assertEquals(0, connection.long("SELECT COUNT(*) FROM $table").toInt())
            }
            assertEquals(1, connection.long("SELECT COUNT(*) FROM books").toInt())
        }
    }

    @Test
    fun `migration 16 to 17 adds targetLang to extraction stamps and keeps them relearnable`() = runTest {
        val file = File(tempDir(), "migrate-v16-stamp.db")
        var chapterId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            val bookId = repository.saveBook(book("https://v16-stamp.test/book"))
            chapterId = repository.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://v16-stamp.test/book/1", "Ch1")),
                at = 1L,
            ).single().chapterId
        } finally {
            created.close()
        }

        downgradeToV16Stamp(file, chapterId)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val glossary = GlossaryRepository(migrated)
            // The v16 row carried no target, so it must not count as extracted.
            assertFalse(glossary.isExtracted(chapterId, "sha-v16", "GEMINI", "model", "ru"))
            glossary.markExtracted(chapterId, "sha-v16", "GEMINI", "model", "ru", termsCount = 3, outcome = ExtractionOutcome.SUCCESS_TERMS)
            assertTrue(glossary.isExtracted(chapterId, "sha-v16", "GEMINI", "model", "ru"))
            // A second target is its own stamp.
            assertFalse(glossary.isExtracted(chapterId, "sha-v16", "GEMINI", "model", "de"))
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertTrue("targetLang" in connection.columns("glossary_extractions"))
            assertTrue("outcome" in connection.columns("glossary_extractions"))
            assertEquals(
                1,
                connection.long(
                    "SELECT COUNT(*) FROM glossary_extractions WHERE targetLang = '' " +
                        "AND outcome = 'SUCCESS_TERMS'",
                ).toInt(),
            )
            // The old row is preserved with an empty target, plus the new one.
            assertEquals(2, connection.long("SELECT COUNT(*) FROM glossary_extractions").toInt())
            assertEquals(
                1,
                connection.long("SELECT COUNT(*) FROM glossary_extractions WHERE targetLang = ''").toInt(),
            )
        }
    }

    @Test
    fun `migration 17 to 18 adds the extraction outcome and backfills old stamps`() = runTest {
        val file = File(tempDir(), "migrate-v17-outcome.db")
        var withTerms: Long
        var withoutTerms: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            val bookId = repository.saveBook(book("https://v17-outcome.test/book"))
            val chapters = repository.replaceChapters(
                bookId,
                listOf(
                    ChapterSeed(1, "https://v17-outcome.test/book/1", "Ch1"),
                    ChapterSeed(2, "https://v17-outcome.test/book/2", "Ch2"),
                ),
                at = 1L,
            )
            withTerms = chapters[0].chapterId
            withoutTerms = chapters[1].chapterId
            val glossary = GlossaryRepository(created)
            glossary.markExtracted(
                withTerms, "sha-terms", "GEMINI", "model", "ru",
                termsCount = 4, outcome = ExtractionOutcome.SUCCESS_TERMS,
            )
            glossary.markExtracted(
                withoutTerms, "sha-empty", "GEMINI", "model", "ru",
                termsCount = 0, outcome = ExtractionOutcome.SUCCESS_EMPTY,
            )
        } finally {
            created.close()
        }

        downgradeToV17(file)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val glossary = GlossaryRepository(migrated)
            // Positive terms were a real extraction and stay done.
            assertTrue(glossary.isExtracted(withTerms, "sha-terms", "GEMINI", "model", "ru"))
            // A zero-term row cannot be trusted as a success and is retried once.
            assertFalse(glossary.isExtracted(withoutTerms, "sha-empty", "GEMINI", "model", "ru"))
            glossary.markExtracted(
                withoutTerms, "sha-empty", "GEMINI", "model", "ru",
                termsCount = 0, outcome = ExtractionOutcome.SUCCESS_EMPTY,
            )
            assertTrue(glossary.isExtracted(withoutTerms, "sha-empty", "GEMINI", "model", "ru"))
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertTrue("outcome" in connection.columns("glossary_extractions"))
            assertEquals(
                1,
                connection.long(
                    "SELECT COUNT(*) FROM glossary_extractions " +
                        "WHERE bodySha256 = 'sha-terms' AND outcome = 'SUCCESS_TERMS'",
                ).toInt(),
            )
            assertEquals(
                1,
                connection.long(
                    "SELECT COUNT(*) FROM glossary_extractions " +
                        "WHERE bodySha256 = 'sha-empty' AND outcome = 'SUCCESS_EMPTY'",
                ).toInt(),
            )
        }
    }

    @Test
    fun `backup migrator upgrades a real v17 snapshot and backfills outcomes`() = runTest {
        val file = File(tempDir(), "backup-v17-outcome.db")
        var withTerms: Long
        var withoutTerms: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            val bookId = repository.saveBook(book("https://backup-v17.test/book"))
            val chapters = repository.replaceChapters(
                bookId,
                listOf(
                    ChapterSeed(1, "https://backup-v17.test/book/1", "Ch1"),
                    ChapterSeed(2, "https://backup-v17.test/book/2", "Ch2"),
                ),
                at = 1L,
            )
            withTerms = chapters[0].chapterId
            withoutTerms = chapters[1].chapterId
            val glossary = GlossaryRepository(created)
            glossary.markExtracted(
                withTerms, "sha-terms", "GEMINI", "model", "ru",
                termsCount = 4, outcome = ExtractionOutcome.SUCCESS_TERMS,
            )
            glossary.markExtracted(
                withoutTerms, "sha-empty", "GEMINI", "model", "ru",
                termsCount = 0, outcome = ExtractionOutcome.SUCCESS_EMPTY,
            )
        } finally {
            created.close()
        }

        downgradeToV17(file)
        migrateBackupDatabase(file.absolutePath, fromVersion = 17)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val glossary = GlossaryRepository(migrated)
            assertTrue(glossary.isExtracted(withTerms, "sha-terms", "GEMINI", "model", "ru"))
            assertFalse(glossary.isExtracted(withoutTerms, "sha-empty", "GEMINI", "model", "ru"))
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertEquals(
                2,
                connection.long("SELECT COUNT(*) FROM glossary_extractions").toInt(),
            )
            assertEquals(
                1,
                connection.long(
                    "SELECT COUNT(*) FROM glossary_extractions " +
                        "WHERE bodySha256 = 'sha-terms' AND outcome = 'SUCCESS_TERMS'",
                ).toInt(),
            )
            assertEquals(
                1,
                connection.long(
                    "SELECT COUNT(*) FROM glossary_extractions " +
                        "WHERE bodySha256 = 'sha-empty' AND outcome = 'UNKNOWN'",
                ).toInt(),
            )
        }
    }

    @Test
    fun `backup migrator upgrades a real v13 snapshot and adds the status columns`() = runTest {
        val file = File(tempDir(), "backup-v13.db")
        var bookId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://backup-v13.test/book"))
            repository.saveBookTranslation(
                BookTranslationEntity(
                    bookId = bookId,
                    source = "",
                    target = "ru",
                    provider = "GEMINI",
                    model = null,
                    promptHash = "p",
                    sourceHash = "s",
                    pipelineVersion = "v",
                    title = "Старое",
                    description = "Описание",
                    chapterTitlesJson = "{}",
                    status = "COMPLETE",
                    updatedAt = 1,
                ),
            )
        } finally {
            created.close()
        }

        downgradeToV13(file)
        migrateBackupDatabase(file.absolutePath, fromVersion = 13)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            assertEquals("https://backup-v13.test/book", repository.book(bookId)?.url)
            val row = repository.bookTranslation(
                bookId = bookId,
                source = "",
                target = "ru",
                provider = "GEMINI",
                promptHash = "p",
                pipelineVersion = "v",
            )
            assertEquals("Старое", row?.title)
            assertNull(row?.statusText)
        } finally {
            migrated.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            assertTrue(connection.columns("book_translations").contains("statusText"))
            assertTrue(connection.columns("book_translations").contains("statusSource"))
            assertEquals(1, connection.long("SELECT COUNT(*) FROM book_translations").toInt())
        }
    }


    @Test
    fun `restore verification rejects a v13 database without the chapter-list page`() = runTest {
        val file = File(tempDir(), "verify-v13.db")
        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            // Touch the schema so the file exists, then remove the v13 column.
            created.libraryDao().shelfCount()
        } finally {
            created.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec("ALTER TABLE books DROP COLUMN chaptersLastPage")
            connection.exec("PRAGMA user_version = 13")

            val rejected = assertFailsWith<IllegalStateException> {
                verifyRestoredDatabase(connection, 13)
            }
            assertTrue(
                rejected.message.orEmpty().contains("books.chaptersLastPage"),
                "unexpected message: ${rejected.message}",
            )
        }
    }


    @Test
    fun `migration 9 to 10 backfills independent history and keeps book state`() = runTest {
        val file = File(tempDir(), "migrate-v9.db")
        var bookId: Long
        var chapterId: Long

        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(created.libraryDao())
            bookId = repository.saveBook(book("https://v9.test/book"))
            chapterId = repository.replaceChapters(
                bookId,
                listOf(ChapterSeed(1, "https://v9.test/book/1", "One")),
                at = 1L,
            ).single().chapterId
            repository.touchHistory(bookId, chapterId, 1, at = 5_000L)
            repository.saveProgress(ProgressEntity(bookId, chapterId, 3, 40, 2, 0, false, 7L, 8L))
            repository.markChapterRead(bookId, 1, true, at = 6_000L)
        } finally {
            created.close()
        }

        downgradeToV9(file)

        val migrated = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(migrated.libraryDao())
            // Backfilled from books.lastReadAt: exactly one row, before anything
            // is deleted.
            assertEquals(listOf(bookId), repository.history(10).map { it.bookId })
        } finally {
            migrated.close()
        }

        // The history row itself is not exposed as a BookEntity, so the carried
        // chapter is checked straight from the table.
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(5_000L, connection.long("SELECT readAt FROM history WHERE bookId = $bookId"))
            assertEquals(1L, connection.long("SELECT chapterIndex FROM history WHERE bookId = $bookId"))
            assertEquals(chapterId, connection.long("SELECT chapterId FROM history WHERE bookId = $bookId"))
        }

        val reopened = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            val repository = LibraryRepository(reopened.libraryDao())
            // Deleting history removes only the history row.
            repository.deleteHistory(bookId)
            assertEquals(0, repository.history(10).size)
            assertEquals("https://v9.test/book", repository.book(bookId)?.url)
            assertEquals(5_000L, repository.book(bookId)?.lastReadAt)
            assertEquals(40, repository.progress(bookId)?.charOffset)
            assertEquals(1, repository.readChapterStats()[bookId]?.readCount)
        } finally {
            reopened.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            assertEquals(LibrarySchemaVersion, connection.long("PRAGMA user_version").toInt())
            // The list row was deleted, but the backfill/index remain valid and
            // the book itself is intact.
            assertEquals(0, connection.long("SELECT COUNT(*) FROM history").toInt())
            assertEquals(1, connection.long("SELECT COUNT(*) FROM books").toInt())
            assertTrue(connection.indexExists("index_history_readAt", "history"))
        }
    }

    @Test
    fun `unknown schema version fails loudly instead of wiping the library`() = runTest {
        val file = File(tempDir(), "newer.db")
        val created = buildLibraryDatabase(libraryDatabaseBuilder(file))
        try {
            LibraryRepository(created.libraryDao()).saveBook(book("https://newer.test/book"))
        } finally {
            created.close()
        }
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec("PRAGMA user_version = 99")
        }

        val failed = runCatching {
            val db = buildLibraryDatabase(libraryDatabaseBuilder(file))
            try {
                db.libraryDao().shelfCount()
            } finally {
                db.close()
            }
        }
        assertTrue(failed.isFailure, "unknown schema version must fail loudly")
    }

    /** Strips the glossary shapes so a v15 file can be built from fresh data. */
    private fun dropGlossaryTables(connection: SQLiteConnection) {        GLOSSARY_TABLES.asReversed().forEach { table ->
            connection.exec("DROP TABLE IF EXISTS $table")
        }
    }

    /** Rebuilds the v16 extraction table (no target) so Room runs 16 -> 17. */
    private fun downgradeToV16Stamp(file: File, chapterId: Long) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec("DROP TABLE glossary_extractions")
            connection.exec(
                "CREATE TABLE `glossary_extractions` (" +
                    "`chapterId` INTEGER NOT NULL, `bodySha256` TEXT NOT NULL, " +
                    "`provider` TEXT NOT NULL, `model` TEXT NOT NULL, " +
                    "`termsCount` INTEGER NOT NULL, `extractedAt` INTEGER NOT NULL, " +
                    "`contractVersion` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`chapterId`, `bodySha256`, `provider`, `model`))",
            )
            connection.exec(
                "INSERT INTO glossary_extractions VALUES " +
                    "($chapterId, 'sha-v16', 'GEMINI', 'model', 4, 1, 1)",
            )
            connection.exec("PRAGMA user_version = 16")
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'12f575259e1774dd79844f6fc8eddf55' WHERE id = 42",
            )
        }
    }

    /** Rebuilds the v17 extraction table (no outcome) so Room runs 17 -> 18. */
    private fun downgradeToV17(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            connection.exec("ALTER TABLE glossary_extractions DROP COLUMN outcome")
            connection.exec("PRAGMA user_version = 17")
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'47566497aed11e64e2a3a9f69cbbd1ee' WHERE id = 42",
            )
        }
    }

    private fun downgradeToV15(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            dropGlossaryTables(connection)
            connection.exec("PRAGMA user_version = 15")
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'eda5efe50696938c4593af4313d3ee3e' WHERE id = 42",
            )
        }
    }

    private fun downgradeToV14(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            dropGlossaryTables(connection)
            connection.exec("ALTER TABLE book_translations DROP COLUMN genresSourceJson")
            connection.exec("ALTER TABLE book_translations DROP COLUMN genresJson")
            connection.exec("PRAGMA user_version = 14")
            // A genuine v14 file carried the v14 hash published in 14.json.
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'26183d9d593649031edc2ed535ea7721' WHERE id = 42",
            )
        }
    }

    private fun downgradeToV13(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            dropGlossaryTables(connection)
            connection.exec("ALTER TABLE book_translations DROP COLUMN statusSource")
            connection.exec("ALTER TABLE book_translations DROP COLUMN statusText")
            connection.exec("ALTER TABLE book_translations DROP COLUMN genresSourceJson")
            connection.exec("ALTER TABLE book_translations DROP COLUMN genresJson")
            connection.exec("PRAGMA user_version = 13")
            // A genuine v13 file carried the v13 hash published in 13.json.
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'d34c0daa9eeb4a8573c31d7e7e31a96c' WHERE id = 42",
            )
        }
    }

    private fun downgradeToV12(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            dropGlossaryTables(connection)
            connection.exec("ALTER TABLE books DROP COLUMN chaptersLastPage")
            connection.exec("PRAGMA user_version = 12")
            // A genuine v12 file carried the v12 hash published in 12.json.
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'0eb1c3b620a09fa57dfa6c2adfb95bb0' WHERE id = 42",
            )
        }
    }

    private fun downgradeToV11(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            dropGlossaryTables(connection)
            connection.exec("ALTER TABLE books DROP COLUMN chaptersLastPage")
            connection.exec("DROP INDEX index_opds_entries_catalogUrl_updatedAt")
            connection.exec("DROP TABLE opds_entries")
            connection.exec("DROP INDEX index_local_book_files_origin_catalog_url_origin_entry_url")
            connection.exec("ALTER TABLE local_book_files DROP COLUMN origin_catalog_url")
            connection.exec("ALTER TABLE local_book_files DROP COLUMN origin_entry_url")
            connection.exec("ALTER TABLE local_book_files DROP COLUMN origin_catalog_name")
            connection.exec("PRAGMA user_version = 11")
            // A genuine v11 file carried the v11 hash published in 11.json.
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'a2fd3b84ea24a48d3ef9e35e589a2271' WHERE id = 42",
            )
        }
    }

    private fun downgradeToV9(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            dropGlossaryTables(connection)
            connection.exec("DROP INDEX index_history_readAt")
            connection.exec("DROP TABLE history")
            connection.exec("PRAGMA user_version = 9")
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'117dd4519b1602322a7e187aa9956185' WHERE id = 42",
            )
        }
    }

    private fun downgradeToV8(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            dropGlossaryTables(connection)
            connection.exec("DROP INDEX index_video_progress_bookId")
            connection.exec("DROP TABLE video_progress")
            connection.exec("PRAGMA user_version = 8")
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'f86c75a9ad41d8019c00660e05d7ee7d' WHERE id = 42",
            )
        }
    }

    private fun downgradeToV6(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            dropGlossaryTables(connection)
            connection.exec("DROP INDEX index_chapters_read_removedAt_bookId_idx")
            connection.exec("DROP INDEX index_local_book_files_uri")
            connection.exec("DROP INDEX index_local_book_files_sha256")
            connection.exec("DROP INDEX index_chapter_translations_chapterId_source_target_provider_promptHash_pipelineVersion")
            connection.exec(
                "ALTER TABLE chapter_translations DROP COLUMN source",
            )
            connection.exec(
                "CREATE INDEX index_chapter_translations_chapterId " +
                    "ON chapter_translations (chapterId)",
            )

            connection.exec("DROP INDEX index_book_translations_bookId_source_target_provider_promptHash_pipelineVersion")
            connection.exec("ALTER TABLE book_translations DROP COLUMN source")
            connection.exec("ALTER TABLE book_translations DROP COLUMN chapterTitlesJson")
            connection.exec("ALTER TABLE book_translations DROP COLUMN statusText")
            connection.exec("ALTER TABLE book_translations DROP COLUMN statusSource")
            connection.exec("ALTER TABLE book_translations DROP COLUMN genresJson")
            connection.exec("ALTER TABLE book_translations DROP COLUMN genresSourceJson")
            connection.exec(
                "CREATE INDEX index_book_translations_bookId ON book_translations (bookId)",
            )

            connection.exec("PRAGMA user_version = 6")
            // Room rejects a post-migration identity mismatch; a genuine v6
            // file carried the v6 hash, so use the one published in 6.json.
            connection.exec(
                "UPDATE room_master_table SET identity_hash = " +
                    "'9403073cdde554577f01df02440a66c6' WHERE id = 42",
            )
        }
    }

    private fun tempDir(): File =
        Files.createTempDirectory("mirutime-db-migration").toFile().also { tempDirs += it }
}

/** Glossary tables in FK order; a v15 file carries none of them. */
private val GLOSSARY_TABLES = listOf(
    "glossaries",
    "glossary_terms",
    "glossary_translations",
    "glossary_variants",
    "glossary_book_settings",
    "glossary_candidates",
    "glossary_extractions",
)

private fun book(url: String) = BookEntity(
    installId = "chikari",
    url = url,
    title = "Title",
    author = "Author",
    coverUrl = null,
    contentType = "Novel",
    rating = 4.5,
    shelfId = "reading",
    totalChapters = 1,
    inLibrary = true,
    addedAt = 1L,
    updatedAt = 1L,
    lastReadAt = null,
    lastChapterId = null,
    lastChapterIndex = null,
    chapterListHash = null,
    lastUpdateAt = null,
    genresJson = "[]",
)

private fun SQLiteConnection.exec(sql: String) {
    prepare(sql).use { it.step() }
}

private fun SQLiteConnection.long(sql: String): Long =
    prepare(sql).use { statement ->
        check(statement.step()) { "no row for: $sql" }
        statement.getLong(0)
    }

private fun SQLiteConnection.tableExists(table: String): Boolean =
    prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '$table'")
        .use { it.step() }

private fun SQLiteConnection.columns(table: String): Set<String> =
    prepare("PRAGMA table_info('$table')").use { statement ->
        buildSet {
            while (statement.step()) add(statement.getText(1))
        }
    }

private fun SQLiteConnection.uniqueIndexExists(index: String, table: String): Boolean =
    prepare(
        "SELECT 1 FROM sqlite_master " +
            "WHERE type = 'index' AND name = '$index' AND tbl_name = '$table' " +
            "AND sql LIKE '%UNIQUE%'",
    ).use { it.step() }

private fun SQLiteConnection.indexExists(index: String, table: String): Boolean =
    prepare(
        "SELECT 1 FROM sqlite_master " +
            "WHERE type = 'index' AND name = '$index' AND tbl_name = '$table'",
    ).use { it.step() }
