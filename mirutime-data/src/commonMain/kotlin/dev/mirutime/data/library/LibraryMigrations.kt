package dev.mirutime.data.library

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/**
 * Schema v7: translation identity became language-pair aware, and book
 * translations can persist a chapter-title map. Existing rows are preserved;
 * only exact-key duplicates (same chapter/book + source/target/provider/
 * prompt/pipeline) are collapsed, preferring a COMPLETE row and then the
 * newest one.
 *
 * No destructive fallback runs before this migration: v6 -> v7 is always
 * applied in place.
 */
object LibraryMigrations {
    val MIGRATION_6_7: Migration = Migration(6, 7) { connection ->
        migrateV6ToV7(connection)
    }

    /**
     * Schema v8: additive covering indexes only. Read stats stop scanning the
     * chapters table, and local SAF books stop scanning on URI/sha lookups.
     */
    val MIGRATION_7_8: Migration = Migration(7, 8) { connection ->
        migrateV7ToV8(connection)
    }

    /**
     * Schema v9: additive video progress table. Text [ProgressEntity] stays
     * untouched; a video book's position is milliseconds, not block offsets.
     */
    val MIGRATION_8_9: Migration = Migration(8, 9) { connection ->
        migrateV8ToV9(connection)
    }

    /**
     * Schema v10: additive history table. One row per book, backfilled from
     * `books.lastReadAt`; the book columns stay the library's sort key, so
     * deleting history rows never touches the library (FR-061/FR-065).
     */
    val MIGRATION_9_10: Migration = Migration(9, 10) { connection ->
        migrateV9ToV10(connection)
    }

    /**
     * Schema v11: additive OPDS catalog table. Credentials stay out of the
     * database so they never ride the backup export.
     */
    val MIGRATION_10_11: Migration = Migration(10, 11) { connection ->
        migrateV10ToV11(connection)
    }

    /**
     * Schema v12: catalogue provenance on local files plus the rendered-entry
     * cache. Purely additive: no existing row is rewritten.
     */
    val MIGRATION_11_12: Migration = Migration(11, 12) { connection ->
        migrateV11ToV12(connection)
    }

    /**
     * Schema v13: the last known chapter-list page, so an interrupted/legacy
     * import can resume paging. Additive; null means unknown.
     */
    val MIGRATION_12_13: Migration = Migration(12, 13) { connection ->
        migrateV12ToV13(connection)
    }

    /**
     * Schema v14: the translated book status. Additive nullable column; a row
     * cached before this version simply re-requests the details batch once.
     */
    val MIGRATION_13_14: Migration = Migration(13, 14) { connection ->
        migrateV13ToV14(connection)
    }

    /**
     * Schema v15: translated book genres. Additive columns; a cached row
     * re-requests the details batch once to fill them.
     */
    val MIGRATION_14_15: Migration = Migration(14, 15) { connection ->
        migrateV14ToV15(connection)
    }

    /**
     * Schema v16: the whole glossary feature in one step — glossaries, terms,
     * preferred translations, variants, per-book settings, statistical
     * candidates (carrying the target surface a book's own MT used) and
     * extraction stamps.
     *
     * The only schema change after the last released version (v15), so it is a
     * single step: v15 has no glossary table at all, nothing is copied, renamed
     * or dropped, and no existing row is rewritten. `16.json` is the source of
     * truth for every shape below.
     */
    val MIGRATION_15_16: Migration = Migration(15, 16) { connection ->
        migrateV15ToV16(connection)
    }

    /**
     * Schema v17: the extraction stamp becomes target-language aware. A chapter
     * translated to a second language must learn its own terms, because terms
     * are stored per target; the old identity would report it as already
     * extracted. The table is rebuilt to extend the primary key; existing rows
     * are kept with an empty target, so they never count as an extraction for
     * any target and the chapter is relearned once.
     */
    val MIGRATION_16_17: Migration = Migration(16, 17) { connection ->
        migrateV16ToV17(connection)
    }

    /**
     * Schema v18: the extraction stamp records its outcome. Existing stamps
     * with a positive `termsCount` become `SUCCESS_TERMS`; zero-term rows stay
     * `UNKNOWN` so those chapters are learned once more.
     */
    val MIGRATION_17_18: Migration = Migration(17, 18) { connection ->
        migrateV17To18(connection)
    }

    val ALL: Array<Migration> =
        arrayOf(
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
            MIGRATION_14_15,
            MIGRATION_15_16,
            MIGRATION_16_17,
            MIGRATION_17_18,
        )
}

/**
 * Migrates a staged backup database (never the live one) to [toVersion].
 *
 * Applies exactly the same in-place steps Room runs for the live migrations,
 * then updates `PRAGMA user_version` and Room's master identity hash so the
 * live import can open the staged file as an ordinary current-version
 * database. The whole step is one transaction: a corrupt or unsupported
 * backup leaves the staged file unchanged and is never published over the
 * live database.
 */
fun migrateBackupDatabase(
    databasePath: String,
    fromVersion: Int,
    toVersion: Int = LibrarySchemaVersion,
) {
    require(toVersion == LibrarySchemaVersion) {
        "Backup migration target $toVersion is not supported (expected $LibrarySchemaVersion)"
    }
    require(fromVersion in MinimumRestorableBackupSchemaVersion..BackupSourceSchemaVersion) {
        "Backup schema $fromVersion cannot be migrated to $toVersion " +
            "(supported: v$MinimumRestorableBackupSchemaVersion..v$BackupSourceSchemaVersion)"
    }

    try {
        BundledSQLiteDriver().open(databasePath).use { connection ->
            connection.exec("PRAGMA busy_timeout = 5000")
            val actual = connection.userVersion()
            if (actual != fromVersion) {
                error(
                    "Backup database schema version $actual does not match the manifest " +
                        "version $fromVersion",
                )
            }
            connection.exec("BEGIN IMMEDIATE")
            try {
                migrateBackupSteps(connection, fromVersion)
                connection.exec("PRAGMA user_version = $toVersion")
                updateRoomIdentity(connection)
                connection.exec("COMMIT")
            } catch (e: Throwable) {
                runCatching { connection.exec("ROLLBACK") }
                throw e
            }
            verifyRestoredDatabase(connection, toVersion)
        }
    } catch (e: Exception) {
        throw IllegalStateException(
            "Backup database migration v$fromVersion -> v$toVersion failed: " +
                (e.message ?: e::class.simpleName),
            e,
        )
    }
}

/**
 * Integrity + version check used while staging. Unlike
 * [verifyDatabaseSnapshot], it accepts a legacy v6..v15 database because the
 * restore path migrates it before verification/import.
 */
fun inspectBackupDatabase(databasePath: String): Int {
    BundledSQLiteDriver().open(databasePath).use { connection ->
        connection.requireIntegrity()
        val version = connection.userVersion()
        val supported = version == LibrarySchemaVersion ||
            version in MinimumRestorableBackupSchemaVersion..BackupSourceSchemaVersion
        if (!supported) {
            error(
                "Backup database schema version $version is not supported " +
                    "(v$MinimumRestorableBackupSchemaVersion..v$BackupSourceSchemaVersion are " +
                    "migrated to v$LibrarySchemaVersion; v$LibrarySchemaVersion is current)",
            )
        }
        return version
    }
}

private fun migrateBackupSteps(connection: SQLiteConnection, fromVersion: Int) {
    if (fromVersion < 7) migrateV6ToV7(connection)
    if (fromVersion < 8) migrateV7ToV8(connection)
    if (fromVersion < 9) migrateV8ToV9(connection)
    if (fromVersion < 10) migrateV9ToV10(connection)
    if (fromVersion < 11) migrateV10ToV11(connection)
    if (fromVersion < 12) migrateV11ToV12(connection)
    if (fromVersion < 13) migrateV12ToV13(connection)
    if (fromVersion < 14) migrateV13ToV14(connection)
    if (fromVersion < 15) migrateV14ToV15(connection)
    if (fromVersion < 16) migrateV15ToV16(connection)
    if (fromVersion < 17) migrateV16ToV17(connection)
    if (fromVersion < 18) migrateV17To18(connection)
}

private fun migrateV6ToV7(connection: SQLiteConnection) {
    connection.exec("ALTER TABLE chapter_translations ADD COLUMN source TEXT NOT NULL DEFAULT ''")
    connection.exec("ALTER TABLE book_translations ADD COLUMN source TEXT NOT NULL DEFAULT ''")
    connection.exec(
        "ALTER TABLE book_translations ADD COLUMN chapterTitlesJson TEXT NOT NULL DEFAULT '{}'",
    )

    // Legacy rows never had a source, so several sourceHash revisions can
    // now share one identity. Keep the best row per identity.
    connection.exec(
        """
        DELETE FROM chapter_translations
        WHERE EXISTS (
            SELECT 1 FROM chapter_translations AS newer
            WHERE newer.chapterId = chapter_translations.chapterId
                AND newer.source = chapter_translations.source
                AND newer.target = chapter_translations.target
                AND newer.provider = chapter_translations.provider
                AND newer.promptHash = chapter_translations.promptHash
                AND newer.pipelineVersion = chapter_translations.pipelineVersion
                AND (
                    (CASE WHEN UPPER(newer.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                        < (CASE WHEN UPPER(chapter_translations.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                    OR (
                        (CASE WHEN UPPER(newer.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                            = (CASE WHEN UPPER(chapter_translations.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                        AND newer.updatedAt > chapter_translations.updatedAt
                    )
                    OR (
                        (CASE WHEN UPPER(newer.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                            = (CASE WHEN UPPER(chapter_translations.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                        AND newer.updatedAt = chapter_translations.updatedAt
                        AND newer.translationId > chapter_translations.translationId
                    )
                )
        )
        """.trimIndent(),
    )
    // Defensive even though the foreign key cascade should have removed
    // them: a hand-edited/legacy database may have foreign keys off.
    connection.exec(
        "DELETE FROM translation_blocks WHERE translationId NOT IN " +
            "(SELECT translationId FROM chapter_translations)",
    )

    connection.exec(
        """
        DELETE FROM book_translations
        WHERE EXISTS (
            SELECT 1 FROM book_translations AS newer
            WHERE newer.bookId = book_translations.bookId
                AND newer.source = book_translations.source
                AND newer.target = book_translations.target
                AND newer.provider = book_translations.provider
                AND newer.promptHash = book_translations.promptHash
                AND newer.pipelineVersion = book_translations.pipelineVersion
                AND (
                    (CASE WHEN UPPER(newer.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                        < (CASE WHEN UPPER(book_translations.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                    OR (
                        (CASE WHEN UPPER(newer.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                            = (CASE WHEN UPPER(book_translations.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                        AND newer.updatedAt > book_translations.updatedAt
                    )
                    OR (
                        (CASE WHEN UPPER(newer.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                            = (CASE WHEN UPPER(book_translations.status) = 'COMPLETE' THEN 0 ELSE 1 END)
                        AND newer.updatedAt = book_translations.updatedAt
                        AND newer.translationId > book_translations.translationId
                    )
                )
        )
        """.trimIndent(),
    )

    connection.exec("DROP INDEX IF EXISTS index_chapter_translations_chapterId")
    connection.exec("DROP INDEX IF EXISTS index_book_translations_bookId")
    connection.exec(
        "CREATE UNIQUE INDEX IF NOT EXISTS " +
            "index_chapter_translations_chapterId_source_target_provider_promptHash_pipelineVersion " +
            "ON chapter_translations (chapterId, source, target, provider, promptHash, pipelineVersion)",
    )
    connection.exec(
        "CREATE UNIQUE INDEX IF NOT EXISTS " +
            "index_book_translations_bookId_source_target_provider_promptHash_pipelineVersion " +
            "ON book_translations (bookId, source, target, provider, promptHash, pipelineVersion)",
    )
}

/**
 * v8 byte-for-byte matches [LibraryMigrations.MIGRATION_7_8]: additive indexes
 * only, no data rewrite.
 */
private fun migrateV7ToV8(connection: SQLiteConnection) {
    connection.exec(
        "CREATE INDEX IF NOT EXISTS index_chapters_read_removedAt_bookId_idx " +
            "ON chapters (read, removedAt, bookId, idx)",
    )
    connection.exec(
        "CREATE INDEX IF NOT EXISTS index_local_book_files_uri " +
            "ON local_book_files (uri)",
    )
    connection.exec(
        "CREATE INDEX IF NOT EXISTS index_local_book_files_sha256 " +
            "ON local_book_files (sha256)",
    )
}

/**
 * v9 byte-for-byte matches [LibraryMigrations.MIGRATION_8_9]: additive table
 * and index only, no data rewrite.
 */
private fun migrateV8ToV9(connection: SQLiteConnection) {
    connection.exec(
        "CREATE TABLE IF NOT EXISTS video_progress (" +
            "bookId INTEGER NOT NULL, " +
            "chapterId INTEGER NOT NULL, " +
            "positionMs INTEGER NOT NULL, " +
            "durationMs INTEGER NOT NULL, " +
            "updatedAt INTEGER NOT NULL, " +
            "PRIMARY KEY(bookId, chapterId), " +
            "FOREIGN KEY(bookId) REFERENCES books(bookId) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE, " +
            "FOREIGN KEY(chapterId) REFERENCES chapters(chapterId) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE)",
    )
    connection.exec(
        "CREATE INDEX IF NOT EXISTS index_video_progress_bookId " +
            "ON video_progress (bookId)",
    )
}

/**
 * v10 byte-for-byte matches [LibraryMigrations.MIGRATION_9_10]: additive table
 * and index, plus a one-time backfill from the denormalized `books` columns.
 * Historical rows are preserved; only the new history table is written.
 */
private fun migrateV9ToV10(connection: SQLiteConnection) {
    connection.exec(
        "CREATE TABLE IF NOT EXISTS history (" +
            "bookId INTEGER NOT NULL, " +
            "readAt INTEGER NOT NULL, " +
            "chapterIndex INTEGER, " +
            "chapterId INTEGER, " +
            "PRIMARY KEY(bookId), " +
            "FOREIGN KEY(bookId) REFERENCES books(bookId) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE)",
    )
    connection.exec(
        "CREATE INDEX IF NOT EXISTS index_history_readAt ON history (readAt)",
    )
    // Backfill only when the source columns are present: a minimal/legacy
    // snapshot without them must still migrate (and simply start with no
    // history). Real v6+ databases always carry these columns.
    val bookColumns = connection.columns("books")
    if ("lastReadAt" !in bookColumns) return
    val chapterIndexExpr = if ("lastChapterIndex" in bookColumns) "lastChapterIndex" else "NULL"
    val chapterIdExpr = if ("lastChapterId" in bookColumns) "lastChapterId" else "NULL"
    // Idempotent: bookId is the PK, so re-running (e.g. a re-opened backup)
    // cannot duplicate; only books that were read get a row.
    connection.exec(
        "INSERT OR IGNORE INTO history(bookId, readAt, chapterIndex, chapterId) " +
            "SELECT bookId, lastReadAt, $chapterIndexExpr, $chapterIdExpr " +
            "FROM books WHERE lastReadAt IS NOT NULL",
    )
}

/**
 * v11 byte-for-byte matches [LibraryMigrations.MIGRATION_10_11]: one additive
 * table, no data rewrite.
 */
private fun migrateV10ToV11(connection: SQLiteConnection) {
    connection.exec(
        "CREATE TABLE IF NOT EXISTS opds_catalogs (" +
            "id TEXT NOT NULL, " +
            "name TEXT NOT NULL, " +
            "url TEXT NOT NULL, " +
            "addedAt INTEGER NOT NULL, " +
            "PRIMARY KEY(id))",
    )
}

/**
 * v12 byte-for-byte matches [LibraryMigrations.MIGRATION_11_12]: three additive
 * `local_book_files` columns, their lookup index, and the new entry table.
 *
 * Column-guarded because a downgraded test/snapshot file can already carry the
 * columns while still reporting v11.
 */
private fun migrateV11ToV12(connection: SQLiteConnection) {
    val columns = connection.columns("local_book_files")
    ORIGIN_COLUMNS.forEach { column ->
        if (column !in columns) {
            connection.exec(
                "ALTER TABLE local_book_files ADD COLUMN $column TEXT NOT NULL DEFAULT ''",
            )
        }
    }
    connection.exec(
        "CREATE INDEX IF NOT EXISTS index_local_book_files_origin_catalog_url_origin_entry_url " +
            "ON local_book_files (origin_catalog_url, origin_entry_url)",
    )
    connection.exec(
        "CREATE TABLE IF NOT EXISTS opds_entries (" +
            "catalogUrl TEXT NOT NULL, " +
            "entryUrl TEXT NOT NULL, " +
            "feed_url TEXT NOT NULL DEFAULT '', " +
            "title TEXT NOT NULL, " +
            "author TEXT NOT NULL, " +
            "description TEXT NOT NULL, " +
            "coverUrl TEXT, " +
            "formatsJson TEXT NOT NULL, " +
            "updatedAt INTEGER NOT NULL, " +
            "PRIMARY KEY(catalogUrl, entryUrl))",
    )
    // Same guard as the origin columns: a pre-release v12 file may already
    // carry the table without the column.
    if ("feed_url" !in connection.columns("opds_entries")) {
        connection.exec(
            "ALTER TABLE opds_entries ADD COLUMN feed_url TEXT NOT NULL DEFAULT ''",
        )
    }
    connection.exec(
        "CREATE INDEX IF NOT EXISTS index_opds_entries_catalogUrl_updatedAt " +
            "ON opds_entries (catalogUrl, updatedAt)",
    )
}

/**
 * v13 byte-for-byte matches [LibraryMigrations.MIGRATION_12_13]: one nullable
 * `books` column, no data rewrite. Column-guarded because a downgraded
 * test/snapshot file can already carry it while still reporting v12.
 */
private fun migrateV12ToV13(connection: SQLiteConnection) {
    if ("chaptersLastPage" !in connection.columns("books")) {
        connection.exec("ALTER TABLE books ADD COLUMN chaptersLastPage INTEGER")
    }
}

/**
 * v14 matches [LibraryMigrations.MIGRATION_13_14]: two nullable
 * `book_translations` columns (translated status and the source text it came
 * from), no data rewrite.
 */
private fun migrateV13ToV14(connection: SQLiteConnection) {
    if (!connection.tableExists("book_translations")) return
    val columns = connection.columns("book_translations")
    if ("statusText" !in columns) {
        connection.exec("ALTER TABLE book_translations ADD COLUMN statusText TEXT")
    }
    if ("statusSource" !in columns) {
        connection.exec("ALTER TABLE book_translations ADD COLUMN statusSource TEXT")
    }
}

/**
 * v15 matches [LibraryMigrations.MIGRATION_14_15]: two non-null
 * `book_translations` columns (translated genres and their source list),
 * defaulting to an empty JSON array so no existing row is rewritten.
 */
private fun migrateV14ToV15(connection: SQLiteConnection) {
    if (!connection.tableExists("book_translations")) return
    val columns = connection.columns("book_translations")
    if ("genresJson" !in columns) {
        connection.exec(
            "ALTER TABLE book_translations ADD COLUMN genresJson TEXT NOT NULL DEFAULT '[]'",
        )
    }
    if ("genresSourceJson" !in columns) {
        connection.exec(
            "ALTER TABLE book_translations ADD COLUMN genresSourceJson TEXT NOT NULL DEFAULT '[]'",
        )
    }
}

/**
 * Live and backup v15 -> v16 share this body so the two can never drift.
 *
 * v15 has no glossary table at all, so nothing is copied, renamed or dropped:
 * the tables are created directly with their final shape and no existing row is
 * rewritten. `16.json` is the source of truth for every shape below.
 */
private fun migrateV15ToV16(connection: SQLiteConnection) {
    connection.exec(
        "CREATE TABLE IF NOT EXISTS `glossaries` (" +
            "`glossaryId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `uid` TEXT NOT NULL, " +
            "`scope` TEXT NOT NULL, `bookId` INTEGER, `name` TEXT NOT NULL, `sourceLanguage` TEXT, " +
            "`targetLanguage` TEXT, `enabled` INTEGER NOT NULL, `linkedBookUrl` TEXT, " +
            "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
            "FOREIGN KEY(`bookId`) REFERENCES `books`(`bookId`) ON UPDATE NO ACTION ON DELETE CASCADE)",
    )
    connection.exec("CREATE UNIQUE INDEX IF NOT EXISTS `index_glossaries_uid` ON `glossaries` (`uid`)")
    connection.exec("CREATE UNIQUE INDEX IF NOT EXISTS `index_glossaries_bookId` ON `glossaries` (`bookId`)")
    connection.exec("CREATE INDEX IF NOT EXISTS `index_glossaries_scope` ON `glossaries` (`scope`)")

    connection.exec(
        "CREATE TABLE IF NOT EXISTS `glossary_terms` (" +
            "`termId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `glossaryId` INTEGER NOT NULL, " +
            "`termUid` TEXT NOT NULL, `canonicalOriginal` TEXT NOT NULL, " +
            "`normalizedOriginal` TEXT NOT NULL, `category` TEXT, `gender` TEXT, `note` TEXT, " +
            "`caseSensitive` INTEGER NOT NULL, `ignored` INTEGER NOT NULL, `origin` TEXT NOT NULL, " +
            "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
            "FOREIGN KEY(`glossaryId`) REFERENCES `glossaries`(`glossaryId`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE)",
    )
    connection.exec(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_glossary_terms_glossaryId_termUid` " +
            "ON `glossary_terms` (`glossaryId`, `termUid`)",
    )
    connection.exec(
        "CREATE UNIQUE INDEX IF NOT EXISTS " +
            "`index_glossary_terms_glossaryId_normalizedOriginal_caseSensitive` " +
            "ON `glossary_terms` (`glossaryId`, `normalizedOriginal`, `caseSensitive`)",
    )
    connection.exec(
        "CREATE INDEX IF NOT EXISTS `index_glossary_terms_glossaryId_ignored` " +
            "ON `glossary_terms` (`glossaryId`, `ignored`)",
    )

    connection.exec(
        "CREATE TABLE IF NOT EXISTS `glossary_translations` (" +
            "`glossaryId` INTEGER NOT NULL, `termUid` TEXT NOT NULL, `targetLang` TEXT NOT NULL, " +
            "`preferredText` TEXT NOT NULL, `origin` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`glossaryId`, `termUid`, `targetLang`), " +
            "FOREIGN KEY(`glossaryId`, `termUid`) REFERENCES `glossary_terms`(`glossaryId`, `termUid`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE)",
    )
    connection.exec(
        "CREATE INDEX IF NOT EXISTS `index_glossary_translations_glossaryId_targetLang` " +
            "ON `glossary_translations` (`glossaryId`, `targetLang`)",
    )

    connection.exec(
        "CREATE TABLE IF NOT EXISTS `glossary_variants` (" +
            "`glossaryId` INTEGER NOT NULL, `termUid` TEXT NOT NULL, `targetLang` TEXT NOT NULL, " +
            "`text` TEXT NOT NULL, `origin` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`glossaryId`, `termUid`, `targetLang`, `text`), " +
            "FOREIGN KEY(`glossaryId`, `termUid`) REFERENCES `glossary_terms`(`glossaryId`, `termUid`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE)",
    )
    connection.exec(
        "CREATE INDEX IF NOT EXISTS `index_glossary_variants_glossaryId_termUid_targetLang` " +
            "ON `glossary_variants` (`glossaryId`, `termUid`, `targetLang`)",
    )

    connection.exec(
        "CREATE TABLE IF NOT EXISTS `glossary_book_settings` (" +
            "`bookId` INTEGER NOT NULL, `enabledOverride` INTEGER, " +
            "`showOriginalMode` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`bookId`), " +
            "FOREIGN KEY(`bookId`) REFERENCES `books`(`bookId`) ON UPDATE NO ACTION ON DELETE CASCADE)",
    )

    connection.exec(
        "CREATE TABLE IF NOT EXISTS `glossary_candidates` (" +
            "`bookId` INTEGER NOT NULL, `source` TEXT NOT NULL, `count` INTEGER NOT NULL, " +
            "`chapters` INTEGER NOT NULL, `category` TEXT, `translation` TEXT, " +
            "`targetLang` TEXT, `variantsJson` TEXT, `scannedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`bookId`, `source`), " +
            "FOREIGN KEY(`bookId`) REFERENCES `books`(`bookId`) ON UPDATE NO ACTION ON DELETE CASCADE)",
    )

    connection.exec(
        "CREATE TABLE IF NOT EXISTS `glossary_extractions` (" +
            "`chapterId` INTEGER NOT NULL, `bodySha256` TEXT NOT NULL, `provider` TEXT NOT NULL, " +
            "`model` TEXT NOT NULL, `termsCount` INTEGER NOT NULL, `extractedAt` INTEGER NOT NULL, " +
            "`contractVersion` INTEGER NOT NULL, " +
            "PRIMARY KEY(`chapterId`, `bodySha256`, `provider`, `model`))",
    )
}

/**
 * Live and backup v16 -> v17: rebuild `glossary_extractions` with `targetLang`
 * in the primary key. Old rows are copied with an empty target so they never
 * match a real extraction; the chapter is relearned once for the active target.
 */
private fun migrateV16ToV17(connection: SQLiteConnection) {
    connection.exec(
        "CREATE TABLE IF NOT EXISTS `glossary_extractions_v17` (" +
            "`chapterId` INTEGER NOT NULL, `bodySha256` TEXT NOT NULL, `provider` TEXT NOT NULL, " +
            "`model` TEXT NOT NULL, `targetLang` TEXT NOT NULL, `termsCount` INTEGER NOT NULL, " +
            "`extractedAt` INTEGER NOT NULL, `contractVersion` INTEGER NOT NULL, " +
            "PRIMARY KEY(`chapterId`, `bodySha256`, `provider`, `model`, `targetLang`))",
    )
    connection.exec(
        "INSERT OR IGNORE INTO `glossary_extractions_v17` " +
            "(`chapterId`, `bodySha256`, `provider`, `model`, `targetLang`, " +
            "`termsCount`, `extractedAt`, `contractVersion`) " +
            "SELECT `chapterId`, `bodySha256`, `provider`, `model`, '', " +
            "`termsCount`, `extractedAt`, `contractVersion` FROM `glossary_extractions`",
    )
    connection.exec("DROP TABLE `glossary_extractions`")
    connection.exec("ALTER TABLE `glossary_extractions_v17` RENAME TO `glossary_extractions`")
}

/**
 * Live and backup v17 -> v18: add the extraction `outcome`. Rows that recorded
 * terms are a successful extraction; zero-term rows stay `UNKNOWN` so the
 * chapter is re-learned once under the outcome-aware contract.
 */
private fun migrateV17To18(connection: SQLiteConnection) {
    if (!connection.tableExists("glossary_extractions")) return
    if ("outcome" !in connection.columns("glossary_extractions")) {
        connection.exec(
            "ALTER TABLE `glossary_extractions` ADD COLUMN `outcome` TEXT NOT NULL " +
                "DEFAULT 'UNKNOWN'",
        )
    }
    connection.exec(
        "UPDATE `glossary_extractions` SET `outcome` = 'SUCCESS_TERMS' " +
            "WHERE `termsCount` > 0 AND `outcome` = 'UNKNOWN'",
    )
}

/**
 * Room refuses to open a migrated file whose `room_master_table` still carries
 * an older hash. The live import opens the staged database through Room, so the
 * migrator publishes the current identity itself. `16.json` is the source of
 * truth.
 */
private fun updateRoomIdentity(connection: SQLiteConnection) {
    if (!connection.tableExists("room_master_table")) return
    connection.exec(
        "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
            "VALUES (42, '$V18_IDENTITY_HASH')",
    )
}

internal fun verifyRestoredDatabase(connection: SQLiteConnection, expectedVersion: Int) {
    connection.requireIntegrity()
    val version = connection.userVersion()
    if (version != expectedVersion) {
        error("Migrated database reports schema version $version instead of $expectedVersion")
    }
    REQUIRED_V7_TABLES.forEach { table ->
        if (!connection.tableExists(table)) {
            error("Migrated database is missing table $table")
        }
    }
    REQUIRED_V7_COLUMNS.forEach { (table, columns) ->
        val actual = connection.columns(table)
        columns.forEach { column ->
            if (column !in actual) {
                error("Migrated database is missing column $table.$column")
            }
        }
    }
    REQUIRED_V7_INDEXES.forEach { (index, table) ->
        if (!connection.uniqueIndexExists(index, table)) {
            error("Migrated database is missing unique index $index on $table")
        }
    }
    REQUIRED_V8_INDEXES.forEach { (index, table) ->
        if (!connection.indexExists(index, table)) {
            error("Migrated database is missing index $index on $table")
        }
    }
    REQUIRED_V9_TABLES.forEach { table ->
        if (!connection.tableExists(table)) {
            error("Migrated database is missing table $table")
        }
    }
    REQUIRED_V9_INDEXES.forEach { (index, table) ->
        if (!connection.indexExists(index, table)) {
            error("Migrated database is missing index $index on $table")
        }
    }
    REQUIRED_V10_TABLES.forEach { table ->
        if (!connection.tableExists(table)) {
            error("Migrated database is missing table $table")
        }
    }
    REQUIRED_V10_INDEXES.forEach { (index, table) ->
        if (!connection.indexExists(index, table)) {
            error("Migrated database is missing index $index on $table")
        }
    }
    REQUIRED_V11_TABLES.forEach { table ->
        if (!connection.tableExists(table)) {
            error("Migrated database is missing table $table")
        }
    }
    REQUIRED_V12_TABLES.forEach { table ->
        if (!connection.tableExists(table)) {
            error("Migrated database is missing table $table")
        }
    }
    REQUIRED_V12_COLUMNS.forEach { (table, columns) ->
        val actual = connection.columns(table)
        columns.forEach { column ->
            if (column !in actual) {
                error("Migrated database is missing column $table.$column")
            }
        }
    }
    REQUIRED_V12_INDEXES.forEach { (index, table) ->
        if (!connection.indexExists(index, table)) {
            error("Migrated database is missing index $index on $table")
        }
    }
    REQUIRED_V13_COLUMNS.forEach { (table, columns) ->
        val actual = connection.columns(table)
        columns.forEach { column ->
            if (column !in actual) {
                error("Migrated database is missing column $table.$column")
            }
        }
    }
    REQUIRED_V14_COLUMNS.forEach { (table, columns) ->
        val actual = connection.columns(table)
        columns.forEach { column ->
            if (column !in actual) {
                error("Migrated database is missing column $table.$column")
            }
        }
    }
    REQUIRED_V15_COLUMNS.forEach { (table, columns) ->
        val actual = connection.columns(table)
        columns.forEach { column ->
            if (column !in actual) {
                error("Migrated database is missing column $table.$column")
            }
        }
    }
    REQUIRED_V16_TABLES.forEach { table ->
        if (!connection.tableExists(table)) {
            error("Migrated database is missing table $table")
        }
    }
    REQUIRED_V16_COLUMNS.forEach { (table, columns) ->
        val actual = connection.columns(table)
        columns.forEach { column ->
            if (column !in actual) {
                error("Migrated database is missing column $table.$column")
            }
        }
    }
    REQUIRED_V16_UNIQUE_INDEXES.forEach { (index, table) ->
        if (!connection.uniqueIndexExists(index, table)) {
            error("Migrated database is missing unique index $index on $table")
        }
    }
    REQUIRED_V16_INDEXES.forEach { (index, table) ->
        if (!connection.indexExists(index, table)) {
            error("Migrated database is missing index $index on $table")
        }
    }
    REQUIRED_V17_COLUMNS.forEach { (table, columns) ->
        val actual = connection.columns(table)
        columns.forEach { column ->
            if (column !in actual) {
                error("Migrated database is missing column $table.$column")
            }
        }
    }
    REQUIRED_V18_COLUMNS.forEach { (table, columns) ->
        val actual = connection.columns(table)
        columns.forEach { column ->
            if (column !in actual) {
                error("Migrated database is missing column $table.$column")
            }
        }
    }
}

private const val V9_IDENTITY_HASH = "117dd4519b1602322a7e187aa9956185"
private const val V10_IDENTITY_HASH = "5290005f22d81a551a46b9dd80932d07"
private const val V11_IDENTITY_HASH = "a2fd3b84ea24a48d3ef9e35e589a2271"
private const val V12_IDENTITY_HASH = "0eb1c3b620a09fa57dfa6c2adfb95bb0"
private const val V15_IDENTITY_HASH = "eda5efe50696938c4593af4313d3ee3e"
private const val V18_IDENTITY_HASH = "5a35d69b80ab472db287ac14fe62a682"

private val REQUIRED_V7_TABLES = listOf(
    "books",
    "chapters",
    "chapter_translations",
    "translation_blocks",
    "book_translations",
)

private val REQUIRED_V7_COLUMNS = mapOf(
    "chapter_translations" to listOf("source"),
    "book_translations" to listOf("source", "chapterTitlesJson"),
)

private val REQUIRED_V7_INDEXES = mapOf(
    "index_chapter_translations_chapterId_source_target_provider_promptHash_pipelineVersion" to
        "chapter_translations",
    "index_book_translations_bookId_source_target_provider_promptHash_pipelineVersion" to
        "book_translations",
)

private val REQUIRED_V8_INDEXES = mapOf(
    "index_chapters_read_removedAt_bookId_idx" to "chapters",
    "index_local_book_files_uri" to "local_book_files",
    "index_local_book_files_sha256" to "local_book_files",
)

private val REQUIRED_V9_TABLES = listOf("video_progress")

private val REQUIRED_V9_INDEXES = mapOf(
    "index_video_progress_bookId" to "video_progress",
)

private val REQUIRED_V10_TABLES = listOf("history")

private val REQUIRED_V10_INDEXES = mapOf(
    "index_history_readAt" to "history",
)

private val REQUIRED_V11_TABLES = listOf("opds_catalogs")

private val REQUIRED_V12_TABLES = listOf("opds_entries")

private val ORIGIN_COLUMNS = listOf(
    "origin_catalog_url",
    "origin_entry_url",
    "origin_catalog_name",
)

private val REQUIRED_V12_COLUMNS = mapOf(
    "local_book_files" to ORIGIN_COLUMNS,
    "opds_entries" to listOf("feed_url"),
)

private val REQUIRED_V12_INDEXES = mapOf(
    "index_local_book_files_origin_catalog_url_origin_entry_url" to "local_book_files",
    "index_opds_entries_catalogUrl_updatedAt" to "opds_entries",
)

private val REQUIRED_V13_COLUMNS = mapOf(
    "books" to listOf("chaptersLastPage"),
)

private val REQUIRED_V14_COLUMNS = mapOf(
    "book_translations" to listOf("statusText", "statusSource"),
)

private val REQUIRED_V15_COLUMNS = mapOf(
    "book_translations" to listOf("genresJson", "genresSourceJson"),
)

private val REQUIRED_V16_TABLES = listOf(
    "glossaries",
    "glossary_book_settings",
    "glossary_terms",
    "glossary_translations",
    "glossary_variants",
    "glossary_candidates",
    "glossary_extractions",
)

private val REQUIRED_V16_COLUMNS = mapOf(
    "glossaries" to listOf("linkedBookUrl"),
    "glossary_extractions" to listOf("contractVersion"),
    "glossary_terms" to listOf("ignored", "origin", "gender", "note"),
    "glossary_translations" to listOf("origin"),
    "glossary_variants" to listOf("text"),
    "glossary_candidates" to listOf("translation", "targetLang", "variantsJson"),
)

private val REQUIRED_V16_UNIQUE_INDEXES = mapOf(
    "index_glossaries_uid" to "glossaries",
    "index_glossaries_bookId" to "glossaries",
    "index_glossary_terms_glossaryId_termUid" to "glossary_terms",
    "index_glossary_terms_glossaryId_normalizedOriginal_caseSensitive" to "glossary_terms",
)

private val REQUIRED_V16_INDEXES = mapOf(
    "index_glossaries_scope" to "glossaries",
    "index_glossary_terms_glossaryId_ignored" to "glossary_terms",
    "index_glossary_translations_glossaryId_targetLang" to "glossary_translations",
    "index_glossary_variants_glossaryId_termUid_targetLang" to "glossary_variants",
)

private val REQUIRED_V17_COLUMNS = mapOf(
    "glossary_extractions" to listOf("targetLang"),
)

private val REQUIRED_V18_COLUMNS = mapOf(
    "glossary_extractions" to listOf("outcome"),
)

/**
 * Previous accepted backup schema (also still produced by dev builds before
 * v18); the only restore source that is not the current version.
 */
private const val BackupSourceSchemaVersion = 17

private fun SQLiteConnection.exec(sql: String) {
    prepare(sql).use { it.step() }
}

private fun SQLiteConnection.userVersion(): Int =
    prepare("PRAGMA user_version").use { statement ->
        if (statement.step()) statement.getLong(0).toInt() else -1
    }

private fun SQLiteConnection.requireIntegrity() {
    prepare("PRAGMA integrity_check").use { statement ->
        val ok = statement.step() && statement.getText(0).equals("ok", ignoreCase = true)
        if (!ok) error("Database integrity check failed")
    }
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
            "AND (sql LIKE '%UNIQUE%' OR sql LIKE '%unique%')",
    ).use { it.step() }

private fun SQLiteConnection.indexExists(index: String, table: String): Boolean =
    prepare(
        "SELECT 1 FROM sqlite_master " +
            "WHERE type = 'index' AND name = '$index' AND tbl_name = '$table'",
    ).use { it.step() }
