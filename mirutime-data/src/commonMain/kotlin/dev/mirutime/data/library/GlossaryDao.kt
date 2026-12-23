package dev.mirutime.data.library

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Update
import androidx.room3.Upsert

@Dao
interface GlossaryDao {
    // --- glossaries ----------------------------------------------------------

    @Query("SELECT * FROM glossaries WHERE bookId = :bookId LIMIT 1")
    suspend fun glossaryByBookId(bookId: Long): GlossaryEntity?

    @Query("SELECT * FROM glossaries WHERE glossaryId = :glossaryId LIMIT 1")
    suspend fun glossary(glossaryId: Long): GlossaryEntity?

    @Query("SELECT * FROM glossaries WHERE uid = :uid LIMIT 1")
    suspend fun glossaryByUid(uid: String): GlossaryEntity?

    @Query("SELECT * FROM glossaries ORDER BY scope ASC, name ASC, glossaryId ASC")
    suspend fun glossaries(): List<GlossaryEntity>

    /**
     * A global glossary borrows the linked book's title and cover, so its link
     * must follow a book whose key changed (source migration, key repair).
     */
    @Query(
        "UPDATE glossaries SET linkedBookUrl = :newUrl, updatedAt = :updatedAt " +
            "WHERE linkedBookUrl = :oldUrl AND scope = 'GLOBAL'",
    )
    suspend fun relinkGlobalGlossaries(oldUrl: String, newUrl: String, updatedAt: Long)

    @Query(
        "SELECT * FROM glossaries WHERE scope = 'GLOBAL' AND enabled = 1 " +
            "AND sourceLanguage = :sourceLang AND targetLanguage = :targetLang " +
            "ORDER BY name ASC, glossaryId ASC",
    )
    suspend fun enabledGlobalGlossaries(sourceLang: String, targetLang: String): List<GlossaryEntity>

    @Update
    suspend fun updateGlossary(glossary: GlossaryEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertGlossaryIgnore(glossary: GlossaryEntity): Long

    @Upsert
    suspend fun upsertGlossary(glossary: GlossaryEntity): Long

    @Query("DELETE FROM glossaries WHERE glossaryId = :glossaryId")
    suspend fun deleteGlossary(glossaryId: Long)

    // --- per-book settings ---------------------------------------------------

    @Query("SELECT * FROM glossary_book_settings WHERE bookId = :bookId LIMIT 1")
    suspend fun bookSettings(bookId: Long): GlossaryBookSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBookSettingsIgnore(settings: GlossaryBookSettingsEntity): Long

    @Update
    suspend fun updateBookSettings(settings: GlossaryBookSettingsEntity)

    @Upsert
    suspend fun upsertBookSettings(settings: GlossaryBookSettingsEntity)

    @Query("DELETE FROM glossary_book_settings WHERE bookId = :bookId")
    suspend fun deleteBookSettings(bookId: Long)

    // --- terms ---------------------------------------------------------------

    @Query("SELECT * FROM glossary_terms WHERE glossaryId = :glossaryId ORDER BY termId ASC")
    suspend fun termsForGlossary(glossaryId: Long): List<GlossaryTermEntity>

    @Query("SELECT * FROM glossary_terms WHERE glossaryId = :glossaryId AND termUid = :termUid LIMIT 1")
    suspend fun termByUid(glossaryId: Long, termUid: String): GlossaryTermEntity?

    /** `termUid` is a UUID generated per term, so it identifies a row globally. */
    @Query("SELECT * FROM glossary_terms WHERE termUid = :termUid LIMIT 1")
    suspend fun termByUidAnywhere(termUid: String): GlossaryTermEntity?

    @Query(
        "SELECT * FROM glossary_terms WHERE glossaryId = :glossaryId " +
            "AND normalizedOriginal = :normalizedOriginal AND caseSensitive = :caseSensitive LIMIT 1",
    )
    suspend fun termByNormalized(
        glossaryId: Long,
        normalizedOriginal: String,
        caseSensitive: Boolean,
    ): GlossaryTermEntity?

    @Query("SELECT COUNT(*) FROM glossary_terms WHERE glossaryId = :glossaryId")
    suspend fun termCountForGlossary(glossaryId: Long): Int

    @Update
    suspend fun updateTerm(term: GlossaryTermEntity)

    @Update
    suspend fun updateTerms(terms: List<GlossaryTermEntity>)

    @Upsert
    suspend fun upsertTerm(term: GlossaryTermEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTermsIgnore(terms: List<GlossaryTermEntity>): List<Long>

    @Query("DELETE FROM glossary_terms WHERE glossaryId = :glossaryId AND termUid IN (:termUids)")
    suspend fun deleteTermsByUids(glossaryId: Long, termUids: List<String>)

    @Query("DELETE FROM glossary_terms WHERE glossaryId = :glossaryId")
    suspend fun deleteTermsForGlossary(glossaryId: Long)

    // --- translations --------------------------------------------------------

    @Query("SELECT * FROM glossary_translations WHERE glossaryId = :glossaryId AND targetLang = :targetLang")
    suspend fun translationsForLanguage(glossaryId: Long, targetLang: String): List<GlossaryTranslationEntity>

    @Query(
        "SELECT * FROM glossary_translations " +
            "WHERE glossaryId = :glossaryId AND termUid = :termUid AND targetLang = :targetLang LIMIT 1",
    )
    suspend fun translation(glossaryId: Long, termUid: String, targetLang: String): GlossaryTranslationEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTranslationIgnore(translation: GlossaryTranslationEntity): Long

    @Update
    suspend fun updateTranslation(translation: GlossaryTranslationEntity)

    @Upsert
    suspend fun upsertTranslation(translation: GlossaryTranslationEntity)

    @Query(
        "DELETE FROM glossary_translations " +
            "WHERE glossaryId = :glossaryId AND termUid = :termUid AND targetLang = :targetLang",
    )
    suspend fun deleteTranslation(glossaryId: Long, termUid: String, targetLang: String)

    @Query("SELECT * FROM glossary_translations WHERE glossaryId = :glossaryId")
    suspend fun allTranslationsForGlossary(glossaryId: Long): List<GlossaryTranslationEntity>

    // --- variants ------------------------------------------------------------

    @Query(
        "SELECT * FROM glossary_variants " +
            "WHERE glossaryId = :glossaryId AND termUid = :termUid AND targetLang = :targetLang " +
            "ORDER BY text ASC",
    )
    suspend fun variantsForTerm(glossaryId: Long, termUid: String, targetLang: String): List<GlossaryVariantEntity>

    @Query("SELECT * FROM glossary_variants WHERE glossaryId = :glossaryId AND targetLang = :targetLang")
    suspend fun variantsForLanguage(glossaryId: Long, targetLang: String): List<GlossaryVariantEntity>

    @Query("SELECT * FROM glossary_variants WHERE glossaryId = :glossaryId")
    suspend fun variantsForGlossary(glossaryId: Long): List<GlossaryVariantEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertVariantIgnore(variant: GlossaryVariantEntity): Long

    @Upsert
    suspend fun upsertVariant(variant: GlossaryVariantEntity)

    // --- candidates ----------------------------------------------------------

    @Query("SELECT * FROM glossary_candidates WHERE bookId = :bookId ORDER BY count DESC, source ASC")
    suspend fun candidates(bookId: Long): List<GlossaryCandidateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun replaceCandidates(candidates: List<GlossaryCandidateEntity>)

    @Query("DELETE FROM glossary_candidates WHERE bookId = :bookId")
    suspend fun deleteCandidates(bookId: Long)

    // --- extraction stamps ---------------------------------------------------

    /** `outcome` of the stamp, `null` when the chapter was never extracted for this target. */
    @Query(
        "SELECT outcome FROM glossary_extractions " +
            "WHERE chapterId = :chapterId AND bodySha256 = :bodySha256 " +
            "AND provider = :provider AND model = :model AND targetLang = :targetLang " +
            "AND contractVersion = :contractVersion LIMIT 1",
    )
    suspend fun extractedOutcome(
        chapterId: Long,
        bodySha256: String,
        provider: String,
        model: String,
        targetLang: String,
        contractVersion: Int,
    ): String?

    @Upsert
    suspend fun markExtracted(extraction: GlossaryExtractionEntity)

    // --- backup pagination queries -------------------------------------------

    @Query("SELECT * FROM glossaries WHERE glossaryId > :afterId ORDER BY glossaryId ASC LIMIT :limit")
    suspend fun backupGlossaries(afterId: Long, limit: Int): List<GlossaryEntity>

    @Query("SELECT * FROM glossary_terms WHERE termId > :afterId ORDER BY termId ASC LIMIT :limit")
    suspend fun backupGlossaryTerms(afterId: Long, limit: Int): List<GlossaryTermEntity>

    @Query(
        "SELECT * FROM glossary_translations " +
            "ORDER BY glossaryId ASC, termUid ASC, targetLang ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun backupGlossaryTranslations(offset: Int, limit: Int): List<GlossaryTranslationEntity>

    @Query(
        "SELECT * FROM glossary_variants " +
            "ORDER BY glossaryId ASC, termUid ASC, targetLang ASC, text ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun backupGlossaryVariants(offset: Int, limit: Int): List<GlossaryVariantEntity>

    @Query("SELECT * FROM glossary_book_settings WHERE bookId > :afterId ORDER BY bookId ASC LIMIT :limit")
    suspend fun backupGlossaryBookSettings(afterId: Long, limit: Int): List<GlossaryBookSettingsEntity>
}
