package dev.mirutime.data.library

import androidx.room3.withWriteTransaction
import dev.mirutime.glossary.EffectiveGlossaryEntry
import dev.mirutime.glossary.EffectiveGlossarySnapshot
import dev.mirutime.glossary.GlossaryPack
import dev.mirutime.glossary.GlossaryPackTerm
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.glossary.ShowOriginalMode
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.TranslationOrigin
import dev.mirutime.glossary.normalizeLanguageTag
import dev.mirutime.glossary.normalizePhrase
import dev.mirutime.glossary.sanitizeTermText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.random.Random

/** One term as the glossary screen shows it: source, preferred, variants. */
data class GlossaryTermItem(
    val term: GlossaryTermEntity,
    val preferred: String?,
    /** User/imported spellings; these travel in a pack. */
    val variants: List<String>,
    /** Surfaces an LLM observed while translating; local matching only. */
    val observedVariants: List<String> = emptyList(),
)

data class PackMergeResult(
    val new: Int,
    val updated: Int,
    val conflicts: Int,
    val skipped: Int,
)

/** What one [GlossaryRepository.recordExtractedTerms] batch wrote. */
data class ExtractionWrites(
    val newTerms: Int,
    val updatedTerms: Int,
) {
    val total: Int get() = newTerms + updatedTerms
}

/** What [GlossaryRepository.mergePack] would do with a pack, without writing. */
data class PackPreview(
    val new: Int,
    val updated: Int,
    val conflicts: Int,
    val skipped: Int,
)

/**
 * Which extraction contract the stored stamps belong to. Bump it when the
 * prompt or the `terms` schema changes in a way that should re-learn existing
 * chapters: a stamp from an older version no longer counts as extracted, so the
 * next Analyze or forced translation runs extraction again. Use the sentinel
 * `0` for rows written before this column existed.
 */
const val EXTRACTION_CONTRACT_VERSION = 1

/**
 * Result of one LLM extraction run, stored with its stamp. Only the two
 * success outcomes count as extracted; a failed or validator-rejected batch
 * writes no stamp at all, and [UNKNOWN] only exists for rows migrated from v17.
 */
enum class ExtractionOutcome {
    /** The model returned terms that passed validation (possibly all already known). */
    SUCCESS_TERMS,

    /** The model returned a valid, intentionally empty `terms` array. */
    SUCCESS_EMPTY,

    /** Pre-v18 stamp or unclassified run; not counted as extracted. */
    UNKNOWN,
}

/**
 * Durable repository for glossary terms: manual terms, pack imports and
 * LLM-extracted terms. Statistics never create terms here.
 */
class GlossaryRepository(
    private val db: LibraryDatabase,
    private val libraryDao: LibraryDao = db.libraryDao(),
    private val glossaryDao: GlossaryDao = db.glossaryDao(),
    private val bookLocks: BookWriteLocks = BookWriteLocks(),
    private val now: () -> Long = { currentEpochMillis() },
) {
    private val _revision = MutableStateFlow(0L)
    private val _revisions = MutableStateFlow<Map<Long, Long>>(emptyMap())

    /** Monotonic revision of every glossary write; readers repaint on change. */
    val revisionFlow: StateFlow<Long> = _revision.asStateFlow()

    /**
     * Per-book revision of every write that can change what a book renders.
     * Global-glossary edits reach books that already carry glossary state;
     * a book with neither a glossary row nor book settings has nothing to show.
     */
    val revisions: StateFlow<Map<Long, Long>> = _revisions.asStateFlow()

    fun currentRevision(bookId: Long): Long = _revisions.value[bookId] ?: 0L

    private suspend fun bumpRevision(bookId: Long? = null) {
        _revision.update { it + 1L }
        val revision = _revision.value
        // The reader repaints on the global counter; this per-book map only
        // labels each open chapter. No glossary scan is needed per write.
        val affected = LinkedHashSet<Long>().apply {
            bookId?.let(::add)
            addAll(_revisions.value.keys)
        }
        _revisions.update { current -> current + affected.associateWith { revision } }
    }

    suspend fun glossaryForBook(bookId: Long): GlossaryEntity? = glossaryDao.glossaryByBookId(bookId)

    suspend fun bookGlossary(bookId: Long): GlossaryEntity? = glossaryForBook(bookId)

    /** The global master switch is checked by the caller, not here. */
    suspend fun isGlossaryEnabledForBook(bookId: Long): Boolean =
        bookSettings(bookId)?.enabledOverride != false

    /** Non-ignored terms of the book's own glossary; global terms never count. */
    suspend fun activeTermCountForBook(bookId: Long): Int {
        val glossaryId = glossaryDao.glossaryByBookId(bookId)?.glossaryId ?: return 0
        return glossaryDao.termsForGlossary(glossaryId).count { !it.ignored }
    }

    suspend fun glossaries(): List<GlossaryEntity> = glossaryDao.glossaries()

    suspend fun ensureBookGlossary(
        bookId: Long,
        sourceLanguage: String? = null,
    ): GlossaryEntity = bookLocks.withLock(bookLocks.bookKey(bookId)) {
        ensureBookGlossaryLocked(bookId, sourceLanguage)
    }

    private suspend fun ensureBookGlossaryLocked(
        bookId: Long,
        sourceLanguage: String? = null,
    ): GlossaryEntity {
        glossaryDao.glossaryByBookId(bookId)?.let { return it }
        val book = libraryDao.book(bookId)
        val ts = now()
        val normLang = sourceLanguage?.let(::normalizeLanguageTag)?.takeIf { it.isNotEmpty() }
            ?: book?.originLanguage?.let(::normalizeLanguageTag)?.takeIf { it.isNotEmpty() }
        val candidate = GlossaryEntity(
            uid = randomUid(),
            scope = GlossaryScope.BOOK.name,
            bookId = bookId,
            name = book?.title?.takeIf { it.isNotBlank() } ?: "Book #$bookId",
            sourceLanguage = normLang,
            createdAt = ts,
            updatedAt = ts,
        )
        glossaryDao.insertGlossaryIgnore(candidate)
        val created = glossaryDao.glossaryByBookId(bookId)
            ?: error("Failed to ensure glossary for bookId=$bookId")
        bumpRevision(bookId)
        return created
    }

    suspend fun createGlobalGlossary(
        name: String,
        sourceLang: String,
        targetLang: String,
        linkedBookUrl: String? = null,
    ): GlossaryEntity {
        val source = normalizeLanguageTag(sourceLang)
        val target = normalizeLanguageTag(targetLang)
        require(source.isNotEmpty() && target.isNotEmpty()) {
            "A global glossary needs both languages"
        }
        val ts = now()
        val entity = GlossaryEntity(
            uid = randomUid(),
            scope = GlossaryScope.GLOBAL.name,
            bookId = null,
            name = name.trim().ifEmpty { "Glossary" },
            sourceLanguage = source,
            targetLanguage = target,
            linkedBookUrl = linkedBookUrl?.trim()?.takeIf { it.isNotEmpty() },
            createdAt = ts,
            updatedAt = ts,
        )
        glossaryDao.insertGlossaryIgnore(entity)
        bumpRevision()
        return glossaryDao.glossaryByUid(entity.uid) ?: entity
    }

    /**
     * Points a GLOBAL glossary at the book it was written for, or clears the
     * link with `null`. A BOOK glossary is owned by its book, so it is ignored.
     */
    suspend fun setLinkedBook(glossaryId: Long, bookUrl: String?) {
        val existing = glossaryDao.glossary(glossaryId) ?: return
        if (existing.scope != GlossaryScope.GLOBAL.name) return
        val link = bookUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (existing.linkedBookUrl == link) return
        glossaryDao.updateGlossary(existing.copy(linkedBookUrl = link, updatedAt = now()))
        bumpRevision()
    }

    suspend fun setGlossaryEnabled(glossaryId: Long, enabled: Boolean) {
        val existing = glossaryDao.glossary(glossaryId) ?: return
        if (existing.enabled == enabled) return
        glossaryDao.updateGlossary(existing.copy(enabled = enabled, updatedAt = now()))
        bumpRevision()
    }

    // --- terms ---------------------------------------------------------------

    /** Terms with their preferred translation and target variants for [targetLang]. */
    suspend fun termsForGlossary(glossaryId: Long, targetLang: String): List<GlossaryTermItem> {
        val terms = glossaryDao.termsForGlossary(glossaryId)
        if (terms.isEmpty()) return emptyList()
        val normTarget = normalizeLanguageTag(targetLang)
        val translations = if (normTarget.isEmpty()) {
            emptyMap()
        } else {
            glossaryDao.translationsForLanguage(glossaryId, normTarget).associateBy { it.termUid }
        }
        val variants = if (normTarget.isEmpty()) {
            emptyMap()
        } else {
            glossaryDao.variantsForLanguage(glossaryId, normTarget)
                .groupBy { it.termUid }
        }
        return terms.map { term ->
            val rows = variants[term.termUid].orEmpty()
            GlossaryTermItem(
                term = term,
                preferred = translations[term.termUid]?.preferredText?.takeIf { it.isNotBlank() },
                variants = rows.filter { it.origin != TranslationOrigin.LLM.name }.map { it.text },
                observedVariants = rows.filter { it.origin == TranslationOrigin.LLM.name }
                    .map { it.text },
            )
        }
    }

    /**
     * Creates or updates a term, deduplicated by its normalized source. Returns
     * the stable `termUid`.
     */
    suspend fun upsertTerm(
        glossaryId: Long,
        source: String,
        category: TermCategory? = null,
        gender: String? = null,
        note: String? = null,
        caseSensitive: Boolean = false,
        origin: TranslationOrigin,
        ignored: Boolean? = null,
    ): String {
        val clean = sanitizeTermText(source)
        require(clean.isNotEmpty()) { "Original term cannot be blank" }
        val normalized = normalizePhrase(clean, caseSensitive)
        val ts = now()
        val existing = glossaryDao.termByNormalized(glossaryId, normalized, caseSensitive)
        if (existing == null) {
            val term = GlossaryTermEntity(
                glossaryId = glossaryId,
                termUid = randomUid(),
                canonicalOriginal = clean,
                normalizedOriginal = normalized,
                category = category?.name,
                gender = gender,
                note = note,
                caseSensitive = caseSensitive,
                ignored = ignored ?: false,
                origin = origin.name,
                createdAt = ts,
                updatedAt = ts,
            )
            glossaryDao.insertTermsIgnore(listOf(term))
            bumpRevision()
            return glossaryDao.termByNormalized(glossaryId, normalized, caseSensitive)?.termUid
                ?: term.termUid
        }
        glossaryDao.updateTerm(
            existing.copy(
                canonicalOriginal = clean,
                category = category?.name ?: existing.category,
                gender = gender ?: existing.gender,
                note = note ?: existing.note,
                ignored = ignored ?: existing.ignored,
                origin = origin.name,
                updatedAt = ts,
            ),
        )
        bumpRevision()
        return existing.termUid
    }

    /** A blank text removes the preferred translation (term stays as "missing"). */
    suspend fun setPreferred(
        termUid: String,
        targetLang: String,
        text: String,
        origin: TranslationOrigin,
    ) {
        val term = glossaryDao.termByUidAnywhere(termUid) ?: return
        val lang = normalizeLanguageTag(targetLang)
        if (lang.isEmpty()) return
        val clean = sanitizeTermText(text)
        if (clean.isEmpty()) {
            glossaryDao.deleteTranslation(term.glossaryId, termUid, lang)
        } else {
            glossaryDao.upsertTranslation(
                GlossaryTranslationEntity(
                    glossaryId = term.glossaryId,
                    termUid = termUid,
                    targetLang = lang,
                    preferredText = clean,
                    origin = origin.name,
                    updatedAt = now(),
                ),
            )
        }
        bumpRevision()
    }

    suspend fun addVariant(
        termUid: String,
        targetLang: String,
        text: String,
        origin: TranslationOrigin,
    ) {
        val term = glossaryDao.termByUidAnywhere(termUid) ?: return
        val lang = normalizeLanguageTag(targetLang)
        val clean = sanitizeTermText(text)
        if (lang.isEmpty() || clean.isEmpty()) return
        glossaryDao.insertVariantIgnore(
            GlossaryVariantEntity(
                glossaryId = term.glossaryId,
                termUid = termUid,
                targetLang = lang,
                text = clean,
                origin = origin.name,
                updatedAt = now(),
            ),
        )
        bumpRevision()
    }

    suspend fun setIgnored(termUid: String, ignored: Boolean) {
        val term = glossaryDao.termByUidAnywhere(termUid) ?: return
        if (term.ignored == ignored) return
        glossaryDao.updateTerm(term.copy(ignored = ignored, updatedAt = now()))
        bumpRevision()
    }

    suspend fun deleteTerm(termUid: String) {
        val term = glossaryDao.termByUidAnywhere(termUid) ?: return
        glossaryDao.deleteTermsByUids(term.glossaryId, listOf(termUid))
        bumpRevision()
    }

    suspend fun deleteGlossary(glossaryId: Long) {
        glossaryDao.deleteGlossary(glossaryId)
        bumpRevision()
    }

    // --- pack merge ----------------------------------------------------------

    /**
     * Merges a pack into a glossary: a user preferred translation always wins,
     * variants are unioned, and terms missing from the pack stay. A pack that
     * names a book links it to a GLOBAL glossary that has no link yet; an
     * existing link is never overwritten (the UI offers an explicit re-link).
     */
    suspend fun mergePack(glossaryId: Long, pack: GlossaryPack): PackMergeResult {
        val target = normalizeLanguageTag(pack.to)
        // Mirrors previewPack: a pack without a target language writes nothing.
        if (target.isEmpty()) return PackMergeResult(new = 0, updated = 0, conflicts = 0, skipped = pack.terms.size)
        var created = 0
        var updated = 0
        var conflicts = 0
        var skipped = 0
        var linked = false
        db.withWriteTransaction {
            val ts = now()
            val glossary = glossaryDao.glossary(glossaryId)
            val packBook = pack.book?.trim()?.takeIf { it.isNotEmpty() }
            if (glossary != null && glossary.scope == GlossaryScope.GLOBAL.name &&
                glossary.linkedBookUrl == null && packBook != null
            ) {
                glossaryDao.updateGlossary(glossary.copy(linkedBookUrl = packBook, updatedAt = ts))
                linked = true
            }
            for (row in pack.terms) {
                val source = sanitizeTermText(row.source)
                val translation = sanitizeTermText(row.translation)
                if (source.isEmpty() || translation.isEmpty()) {
                    skipped++
                    continue
                }
                val caseSensitive = defaultCaseSensitive(source)
                val normalized = normalizePhrase(source, caseSensitive)
                val existing = glossaryDao.termByNormalized(glossaryId, normalized, caseSensitive)
                val termUid: String
                // One term counts once, whatever changed on it.
                var counted = false
                if (existing == null) {
                    termUid = randomUid()
                    glossaryDao.insertTermsIgnore(
                        listOf(
                            GlossaryTermEntity(
                                glossaryId = glossaryId,
                                termUid = termUid,
                                canonicalOriginal = source,
                                normalizedOriginal = normalized,
                                category = row.category?.name,
                                gender = row.gender?.trim()?.takeIf { it.isNotEmpty() },
                                note = row.note,
                                caseSensitive = caseSensitive,
                                origin = TranslationOrigin.IMPORT.name,
                                createdAt = ts,
                                updatedAt = ts,
                            ),
                        ),
                    )
                    created++
                } else {
                    termUid = existing.termUid
                    val category = row.category
                    val gender = row.gender?.trim()?.takeIf { it.isNotEmpty() }
                    var patched = existing
                    if (!existing.ignored && existing.category == null && category != null) {
                        patched = patched.copy(category = category.name)
                    }
                    if (!existing.ignored && existing.gender == null && gender != null) {
                        patched = patched.copy(gender = gender)
                    }
                    if (patched !== existing) {
                        glossaryDao.updateTerm(patched.copy(updatedAt = ts))
                        updated++
                        counted = true
                    }
                }

                val preferred = glossaryDao.translation(glossaryId, termUid, target)
                when {
                    preferred == null || preferred.preferredText.isBlank() -> {
                        glossaryDao.upsertTranslation(
                            GlossaryTranslationEntity(
                                glossaryId = glossaryId,
                                termUid = termUid,
                                targetLang = target,
                                preferredText = translation,
                                origin = TranslationOrigin.IMPORT.name,
                                updatedAt = ts,
                            ),
                        )
                        updated++
                        counted = true
                    }
                    preferred.origin == TranslationOrigin.USER.name -> {
                        if (preferred.preferredText != translation) conflicts++
                    }
                    else -> {
                        if (preferred.preferredText != translation) {
                            glossaryDao.upsertTranslation(
                                preferred.copy(
                                    preferredText = translation,
                                    origin = TranslationOrigin.IMPORT.name,
                                    updatedAt = ts,
                                ),
                            )
                            updated++
                            counted = true
                        }
                    }
                }

                var variantAdded = false
                for (variant in row.variants.map(::sanitizeTermText).filter { it.isNotEmpty() }) {
                    if (variant == translation) continue
                    val rowId = glossaryDao.insertVariantIgnore(
                        GlossaryVariantEntity(
                            glossaryId = glossaryId,
                            termUid = termUid,
                            targetLang = target,
                            text = variant,
                            origin = TranslationOrigin.IMPORT.name,
                            updatedAt = ts,
                        ),
                    )
                    if (rowId != -1L) variantAdded = true
                }
                // A pack that only adds a spelling is a change the preview must
                // report too, but one term still counts once.
                if (variantAdded && !counted) updated++
            }
        }
        if (created + updated + conflicts > 0 || linked) bumpRevision()
        return PackMergeResult(new = created, updated = updated, conflicts = conflicts, skipped = skipped)
    }

    /**
     * Counts [mergePack] against the current state without writing: the same
     * skips, a new term also counts as one translation write, a USER preferred
     * that disagrees is a conflict.
     */
    suspend fun previewPack(glossaryId: Long, pack: GlossaryPack): PackPreview {
        val target = normalizeLanguageTag(pack.to)
        if (target.isEmpty()) return PackPreview(0, 0, 0, pack.terms.size)
        var created = 0
        var updated = 0
        var conflicts = 0
        var skipped = 0
        for (row in pack.terms) {
            val source = sanitizeTermText(row.source)
            val translation = sanitizeTermText(row.translation)
            if (source.isEmpty() || translation.isEmpty()) {
                skipped++
                continue
            }
            val caseSensitive = defaultCaseSensitive(source)
            val normalized = normalizePhrase(source, caseSensitive)
            val existing = glossaryDao.termByNormalized(glossaryId, normalized, caseSensitive)
            var counted = false
            if (existing == null) {
                created++
            } else if (
                !existing.ignored &&
                ((existing.category == null && row.category != null) ||
                    (existing.gender == null && !row.gender.isNullOrBlank()))
            ) {
                updated++
                counted = true
            }
            val preferred = existing?.let { glossaryDao.translation(glossaryId, it.termUid, target) }
            when {
                preferred == null || preferred.preferredText.isBlank() -> {
                    updated++
                    counted = true
                }
                preferred.origin == TranslationOrigin.USER.name -> {
                    if (preferred.preferredText != translation) conflicts++
                }
                preferred.preferredText != translation -> {
                    updated++
                    counted = true
                }
            }
            // Mirror the write: a spelling the glossary does not hold yet is a
            // change, but the term still counts once.
            if (existing != null && !counted && row.variants.isNotEmpty()) {
                val known = glossaryDao.variantsForTerm(glossaryId, existing.termUid, target)
                    .mapTo(HashSet()) { it.text }
                val adds = row.variants.map(::sanitizeTermText)
                    .any { it.isNotEmpty() && it != translation && it !in known }
                if (adds) updated++
            }
        }
        return PackPreview(new = created, updated = updated, conflicts = conflicts, skipped = skipped)
    }

    // --- effective snapshot --------------------------------------------------

    suspend fun buildEffectiveSnapshot(
        bookId: Long,
        targetLang: String,
    ): EffectiveGlossarySnapshot {
        val normTarget = normalizeLanguageTag(targetLang)
        val book = libraryDao.book(bookId)
        val bookGlossary = glossaryDao.glossaryByBookId(bookId)
        val entries = if (glossaryDao.bookSettings(bookId)?.enabledOverride == false) {
            emptyList()
        } else {
            buildEffectiveEntries(bookId, normTarget)
        }
        return EffectiveGlossarySnapshot(
            bookId = bookId,
            sourceLanguage = bookGlossary?.sourceLanguage
                ?: book?.originLanguage?.let(::normalizeLanguageTag)?.takeIf { it.isNotEmpty() },
            targetLanguage = normTarget,
            revision = currentRevision(bookId),
            entries = entries,
        )
    }

    suspend fun buildEffectiveEntries(bookId: Long, targetLang: String): List<EffectiveGlossaryEntry> {
        val normTarget = normalizeLanguageTag(targetLang)
        if (normTarget.isEmpty()) return emptyList()
        val book = libraryDao.book(bookId)
        val bookGlossary = glossaryDao.glossaryByBookId(bookId)
        val sourceLang = normalizeLanguageTag(bookGlossary?.sourceLanguage ?: book?.originLanguage)

        val layers = buildList {
            bookGlossary?.let { add(it to GlossaryScope.BOOK) }
            if (sourceLang.isNotEmpty()) {
                glossaryDao.enabledGlobalGlossaries(sourceLang, normTarget)
                    .forEach { add(it to GlossaryScope.GLOBAL) }
            }
        }

        // One candidate per (source key, layer). A BOOK term only hides a global
        // row when it is ignored or translated; a book term still awaiting its
        // translation must not remove a translated global term.
        val ignoredByBook = HashSet<String>()
        val candidates = LinkedHashMap<String, MutableList<Pair<EffectiveGlossaryEntry, Int>>>()
        layers.forEachIndexed { index, (glossary, scope) ->
            val layerPriority = if (scope == GlossaryScope.BOOK) 0 else index - 1
            val terms = glossaryDao.termsForGlossary(glossary.glossaryId)
            if (terms.isEmpty()) return@forEachIndexed
            val translations = glossaryDao.translationsForLanguage(glossary.glossaryId, normTarget)
                .filter { it.preferredText.isNotBlank() }
                .associateBy { it.termUid }
            val variants = glossaryDao.variantsForLanguage(glossary.glossaryId, normTarget)
                .groupBy { it.termUid }
            for (term in terms) {
                val key = "${term.caseSensitive}\u0000${term.normalizedOriginal}"
                if (term.ignored) {
                    if (scope == GlossaryScope.BOOK) ignoredByBook += key
                    continue
                }
                val translation = translations[term.termUid] ?: continue
                val entry = EffectiveGlossaryEntry(
                    termUid = term.termUid,
                    glossaryUid = glossary.uid,
                    scope = scope,
                    layerPriority = layerPriority,
                    canonicalOriginal = term.canonicalOriginal,
                    variants = emptyList(),
                    caseSensitive = term.caseSensitive,
                    category = parseCategory(term.category),
                    gender = term.gender,
                    translation = translation.preferredText,
                    note = term.note,
                    origin = parseOrigin(translation.origin),
                    targetVariants = variants[term.termUid].orEmpty()
                        .filter { it.origin != TranslationOrigin.LLM.name }
                        .filter { it.text != translation.preferredText }
                        .map { it.text }
                        .distinct(),
                    observedVariants = variants[term.termUid].orEmpty()
                        .filter { it.origin == TranslationOrigin.LLM.name }
                        .filter { it.text != translation.preferredText }
                        .map { it.text }
                        .distinct(),
                )
                candidates.getOrPut(key) { ArrayList() } += entry to index
            }
        }
        // `effectiveRank` puts BOOK above global and USER above IMPORT/LLM; a
        // tie keeps the earlier layer. This is the same ordering glossary
        // matching uses.
        val merged = LinkedHashMap<String, EffectiveGlossaryEntry>(candidates.size)
        for ((key, list) in candidates) {
            if (key in ignoredByBook) continue
            val winner = list.minWithOrNull(
                compareBy({ it.first.effectiveRank }, { it.second }),
            ) ?: continue
            merged[key] = winner.first
        }
        return merged.values.toList()
    }

    // --- candidates ----------------------------------------------------------

    suspend fun candidates(bookId: Long): List<GlossaryCandidateEntity> = glossaryDao.candidates(bookId)

    /** Rescanning replaces the whole candidate set of the book. */
    suspend fun replaceCandidates(bookId: Long, rows: List<GlossaryCandidateEntity>) {
        db.withWriteTransaction {
            glossaryDao.deleteCandidates(bookId)
            if (rows.isNotEmpty()) {
                glossaryDao.replaceCandidates(rows.map { it.copy(bookId = bookId) })
            }
        }
    }

    // --- extraction stamps ---------------------------------------------------

    /**
     * A chapter counts as extracted only under the current contract and a
     * successful outcome; [ExtractionOutcome.UNKNOWN] (a migrated zero-term
     * stamp) and other contracts stay retryable.
     */
    suspend fun isExtracted(
        chapterId: Long,
        bodySha256: String,
        provider: String,
        model: String,
        targetLang: String,
    ): Boolean {
        if (bodySha256.isBlank()) return false
        val target = normalizeLanguageTag(targetLang)
        if (target.isEmpty()) return false
        val outcome = glossaryDao.extractedOutcome(
            chapterId,
            bodySha256,
            provider,
            model,
            target,
            EXTRACTION_CONTRACT_VERSION,
        ) ?: return false
        return outcome in SUCCESSFUL_EXTRACTION_OUTCOMES
    }

    suspend fun markExtracted(
        chapterId: Long,
        bodySha256: String,
        provider: String,
        model: String,
        targetLang: String,
        termsCount: Int,
        outcome: ExtractionOutcome,
    ) {
        if (bodySha256.isBlank()) return
        val target = normalizeLanguageTag(targetLang)
        if (target.isEmpty()) return
        glossaryDao.markExtracted(
            GlossaryExtractionEntity(
                chapterId = chapterId,
                bodySha256 = bodySha256,
                provider = provider,
                model = model,
                targetLang = target,
                termsCount = termsCount,
                extractedAt = now(),
                contractVersion = EXTRACTION_CONTRACT_VERSION,
                outcome = outcome.name,
            ),
        )
    }

    /**
     * Stores terms extracted by an LLM: an existing term gains a variant, a new
     * term is created with `origin=LLM`. A USER preferred translation is never
     * overwritten; an empty preferred is filled by the first observation.
     * A term stored under the other case-sensitivity flag is the same term, and
     * a gender is only ever filled, never overwritten.
     *
     * The result separates created terms from existing terms this batch changed,
     * so a run that only re-observed known names does not read as "no terms".
     */
    suspend fun recordExtractedTerms(
        bookId: Long,
        targetLang: String,
        terms: List<GlossaryPackTerm>,
    ): ExtractionWrites {
        val target = normalizeLanguageTag(targetLang)
        if (target.isEmpty() || terms.isEmpty()) return ExtractionWrites(newTerms = 0, updatedTerms = 0)
        val glossary = ensureBookGlossary(bookId, null)
        var newTerms = 0
        var updatedTerms = 0
        db.withWriteTransaction {
            val ts = now()
            for (row in terms) {
                val source = sanitizeTermText(row.source)
                val translation = sanitizeTermText(row.translation)
                if (source.isEmpty() || translation.isEmpty()) continue
                val gender = row.gender?.trim()?.takeIf { it.isNotEmpty() }
                val caseSensitive = defaultCaseSensitive(source)
                val normalized = normalizePhrase(source, caseSensitive)
                val existing = glossaryDao.termByNormalized(glossary.glossaryId, normalized, caseSensitive)
                    ?: glossaryDao.termByNormalized(
                        glossary.glossaryId,
                        normalizePhrase(source, !caseSensitive),
                        !caseSensitive,
                    )
                if (existing == null) {
                    glossaryDao.insertTermsIgnore(
                        listOf(
                            GlossaryTermEntity(
                                glossaryId = glossary.glossaryId,
                                termUid = randomUid(),
                                canonicalOriginal = source,
                                normalizedOriginal = normalized,
                                category = row.category?.name,
                                gender = gender,
                                caseSensitive = caseSensitive,
                                origin = TranslationOrigin.LLM.name,
                                createdAt = ts,
                                updatedAt = ts,
                            ),
                        ),
                    )
                    val newUid = glossaryDao
                        .termByNormalized(glossary.glossaryId, normalized, caseSensitive)
                        ?.termUid ?: continue
                    glossaryDao.insertTranslationIgnore(
                        GlossaryTranslationEntity(
                            glossaryId = glossary.glossaryId,
                            termUid = newUid,
                            targetLang = target,
                            preferredText = translation,
                            origin = TranslationOrigin.LLM.name,
                            updatedAt = ts,
                        ),
                    )
                    storeVariants(glossary.glossaryId, newUid, target, row.variants, translation, ts)
                    newTerms++
                    continue
                }
                if (existing.ignored) continue
                val category = row.category
                var patched = existing
                if (existing.category == null && category != null) {
                    patched = patched.copy(category = category.name)
                }
                if (existing.gender == null && gender != null) {
                    patched = patched.copy(gender = gender)
                }
                var modified = patched !== existing
                if (modified) {
                    glossaryDao.updateTerm(patched.copy(updatedAt = ts))
                }
                val preferred = glossaryDao.translation(glossary.glossaryId, existing.termUid, target)
                if (preferred == null || preferred.preferredText.isBlank()) {
                    glossaryDao.upsertTranslation(
                        GlossaryTranslationEntity(
                            glossaryId = glossary.glossaryId,
                            termUid = existing.termUid,
                            targetLang = target,
                            preferredText = translation,
                            origin = TranslationOrigin.LLM.name,
                            updatedAt = ts,
                        ),
                    )
                    modified = true
                } else if (preferred.preferredText != translation) {
                    if (preferred.origin == TranslationOrigin.LLM.name) {
                        // A term learned before the dictionary-form contract
                        // stored the surface the MT happened to write (`Эспады`).
                        // An LLM-owned value is ours to correct; the old surface
                        // stays as a variant. User and imported values are never
                        // touched — see the branch below.
                        glossaryDao.insertVariantIgnore(
                            GlossaryVariantEntity(
                                glossaryId = glossary.glossaryId,
                                termUid = existing.termUid,
                                targetLang = target,
                                text = preferred.preferredText,
                                origin = TranslationOrigin.LLM.name,
                                updatedAt = ts,
                            ),
                        )
                        glossaryDao.upsertTranslation(
                            preferred.copy(
                                preferredText = translation,
                                origin = TranslationOrigin.LLM.name,
                                updatedAt = ts,
                            ),
                        )
                        modified = true
                    } else {
                        // A variant stored by an earlier chapter is a read, not a change.
                        val known = glossaryDao
                            .variantsForTerm(glossary.glossaryId, existing.termUid, target)
                            .any { it.text == translation }
                        glossaryDao.insertVariantIgnore(
                            GlossaryVariantEntity(
                                glossaryId = glossary.glossaryId,
                                termUid = existing.termUid,
                                targetLang = target,
                                text = translation,
                                origin = TranslationOrigin.LLM.name,
                                updatedAt = ts,
                            ),
                        )
                        if (!known) modified = true
                    }
                }
                if (storeVariants(
                        glossaryId = glossary.glossaryId,
                        termUid = existing.termUid,
                        targetLang = target,
                        variants = row.variants,
                        preferred = preferred?.preferredText,
                        ts = ts,
                    )
                ) {
                    modified = true
                }
                if (modified) updatedTerms++
            }
        }
        if (newTerms + updatedTerms > 0) bumpRevision(bookId)
        return ExtractionWrites(newTerms = newTerms, updatedTerms = updatedTerms)
    }

    /**
     * Stores the surfaces an LLM says it wrote. Returns true when at least one
     * row was new, so the caller can count the term as updated. The DB key is
     * case-sensitive, so duplicates are checked lowercased; a form that only
     * repeats the stored translation is not a variant.
     */
    private suspend fun storeVariants(
        glossaryId: Long,
        termUid: String,
        targetLang: String,
        variants: List<String>,
        preferred: String?,
        ts: Long,
    ): Boolean {
        if (variants.isEmpty()) return false
        val known = glossaryDao.variantsForTerm(glossaryId, termUid, targetLang)
            .mapTo(HashSet()) { it.text.lowercase() }
        var inserted = false
        val cleaned = variants.asSequence()
            .map(::sanitizeTermText)
            .filter { it.isNotEmpty() }
            .filter { !it.equals(preferred, ignoreCase = true) }
            .distinctBy { it.lowercase() }
            .take(MAX_EXTRACTED_VARIANTS)
        for (raw in cleaned) {
            if (!known.add(raw.lowercase())) continue
            val rowId = glossaryDao.insertVariantIgnore(
                GlossaryVariantEntity(
                    glossaryId = glossaryId,
                    termUid = termUid,
                    targetLang = targetLang,
                    text = raw,
                    origin = TranslationOrigin.LLM.name,
                    updatedAt = ts,
                ),
            )
            if (rowId != -1L) inserted = true
        }
        return inserted
    }

    // --- book settings -------------------------------------------------------

    suspend fun bookSettings(bookId: Long): GlossaryBookSettingsEntity? = glossaryDao.bookSettings(bookId)

    suspend fun setEnabledOverride(bookId: Long, enabledOverride: Boolean?) =
        updateBookSettings(bookId) { existing, ts -> existing.copy(enabledOverride = enabledOverride, updatedAt = ts) }

    suspend fun setShowOriginalMode(bookId: Long, mode: ShowOriginalMode) =
        updateBookSettings(bookId) { existing, ts -> existing.copy(showOriginalMode = mode.name, updatedAt = ts) }

    private suspend fun updateBookSettings(
        bookId: Long,
        transform: (GlossaryBookSettingsEntity, Long) -> GlossaryBookSettingsEntity,
    ) {
        bookLocks.withLock(bookLocks.bookKey(bookId)) {
            val existing = glossaryDao.bookSettings(bookId)
            val ts = now()
            val base = existing ?: GlossaryBookSettingsEntity(bookId = bookId, updatedAt = ts)
            val updated = transform(base, ts)
            if (existing == null) {
                glossaryDao.insertBookSettingsIgnore(updated)
            } else {
                glossaryDao.updateBookSettings(updated)
            }
        }
        bumpRevision(bookId)
    }

    private companion object {
        const val MAX_EXTRACTED_VARIANTS = 3

        val SUCCESSFUL_EXTRACTION_OUTCOMES = setOf(
            ExtractionOutcome.SUCCESS_TERMS.name,
            ExtractionOutcome.SUCCESS_EMPTY.name,
        )

        fun parseCategory(raw: String?): TermCategory? =
            raw?.let { name -> TermCategory.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }

        fun parseOrigin(raw: String?): TranslationOrigin =
            TranslationOrigin.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: TranslationOrigin.IMPORT

        /** CJK and Korean have no letter case; everything else is case sensitive. */
        fun defaultCaseSensitive(source: String): Boolean =
            source.none { it.code in 0x4E00..0x9FFF || it.code in 0x3040..0x30FF || it.code in 0xAC00..0xD7AF }

        fun randomUid(): String = newGlossaryTermUid()

    }
}

internal expect fun currentEpochMillis(): Long

/** A v4-shaped UUID used for glossary and term identities. */
internal fun newGlossaryTermUid(): String {
    val b = Random.nextBytes(16)
    b[6] = ((b[6].toInt() and 0x0f) or 0x40).toByte()
    b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
    val hex = b.joinToString("") { byte ->
        val v = byte.toInt() and 0xFF
        val hi = "0123456789abcdef"[v ushr 4]
        val lo = "0123456789abcdef"[v and 0x0F]
        "$hi$lo"
    }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
        "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
}
