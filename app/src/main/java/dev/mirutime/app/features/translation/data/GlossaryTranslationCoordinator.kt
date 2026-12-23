package dev.mirutime.app.features.translation.data

import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.translation.domain.ChapterTranslationResult
import dev.mirutime.app.features.translation.domain.ExtractionStats
import dev.mirutime.app.features.translation.domain.MetadataRequest
import dev.mirutime.app.features.translation.domain.MetadataTranslationResult
import dev.mirutime.app.features.translation.domain.TranslationEngine
import dev.mirutime.app.features.translation.domain.TranslationRequest
import dev.mirutime.core.api.Outcome
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.ExtractionOutcome
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.glossary.CjkTermFilter
import dev.mirutime.glossary.EffectiveGlossaryEntry
import dev.mirutime.glossary.GlossaryAutomatonCache
import dev.mirutime.glossary.GlossaryPackTerm
import dev.mirutime.glossary.SoftGlossaryPrompt
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.normalizePhrase
import dev.mirutime.glossary.sanitizeTermText
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.isLlm
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Decorates a [TranslationEngine] with a soft glossary appendix for LLM
 * providers — the chapter's relevant terms are hinted, not prescribed — and
 * LLM term extraction piggybacked on the translation request. Non-LLM
 * providers pass straight through.
 */
class GlossaryTranslationCoordinator(
    private val delegate: TranslationEngine,
    private val library: LibraryRepository,
    private val glossaryRepository: GlossaryRepository,
    private val automatonCache: GlossaryAutomatonCache = GlossaryAutomatonCache(),
    private val isEnabled: () -> Boolean = { AppSettings.glossaryEnabled },
    private val isLearningEnabled: () -> Boolean = { AppSettings.llmGlossaryLearning },
    private val modelForProvider: (ProviderId) -> String? = ::defaultModelNameForProvider,
) : TranslationEngine {

    override suspend fun translateChapter(
        request: TranslationRequest,
    ): Outcome<ChapterTranslationResult> {
        if (!isEnabled()) return delegate.translateChapter(request)
        if (!request.provider.isLlm) return delegate.translateChapter(request)

        val bookId = request.canonicalBookId ?: library.bookIdByUrlUnique(request.bookUrl)
            ?: return delegate.translateChapter(request)
        if (!glossaryRepository.isGlossaryEnabledForBook(bookId)) {
            return delegate.translateChapter(request)
        }

        val sourceBlocksByIndex = LinkedHashMap<Int, String>(request.units.size)
        for (unit in request.units) {
            val idx = unit.id.toIntOrNull()
            if (idx != null) sourceBlocksByIndex[idx] = unit.text
        }
        if (sourceBlocksByIndex.isEmpty()) return delegate.translateChapter(request)

        val learningOn = isLearningEnabled()
        // Pre-check before building the appendix: an already-stamped chapter
        // must not pay for extraction instructions or `terms` again. The
        // configured model is best-effort (the stamp itself is written under
        // the model the provider actually reports); a mismatch or an empty
        // setting can cost one extra extraction request, and the post-check
        // below still guards the write against the reported model.
        val chapterId = if (learningOn) {
            library.chapterByUrl(bookId, request.chapterUrl)?.chapterId
        } else {
            null
        }
        val bodySha256 = request.revision.sourceHash
        val configuredModel = modelForProvider(request.provider)?.takeIf { it.isNotBlank() }
        val alreadyExtracted = learningOn && chapterId != null &&
            configuredModel != null && bodySha256.isNotBlank() &&
            glossaryRepository.isExtracted(
                chapterId,
                bodySha256,
                request.provider.name,
                configuredModel,
                request.target.value,
            )
        if (alreadyExtracted) {
            MiruLog.event(
                "glossary",
                "glossary-llm-extract",
                "bookId" to bookId,
                "provider" to request.provider.name,
                "skipped" to "already-extracted",
            )
        }
        val extractionOn = learningOn && !alreadyExtracted

        val snapshot = glossaryRepository.buildEffectiveSnapshot(bookId, request.target.value)
        val matcher = automatonCache.getOrCompile(snapshot)
        val glossaryEntries = SoftGlossaryPrompt.relevantEntries(sourceBlocksByIndex.values, matcher)
        val softAppendix = SoftGlossaryPrompt.build(glossaryEntries)
        MiruLog.event(
            "glossary",
            "glossary-soft",
            "bookId" to bookId,
            "provider" to request.provider.name,
            "terms" to glossaryEntries.size,
        )
        val appendix = buildString {
            if (softAppendix.isNotEmpty()) append(softAppendix)
            if (extractionOn) {
                if (isNotEmpty()) append("\n\n")
                append(EXTRACTION_APPENDIX)
            }
        }
        val ephemeralPrompt = if (appendix.isNotBlank()) {
            (request.prompt ?: PromptSpec(text = "")).copy(
                ephemeralAppendix = appendix,
                extractTerms = extractionOn,
            )
        } else {
            request.prompt
        }
        val ephemeralRequest = if (ephemeralPrompt !== request.prompt) {
            request.copy(prompt = ephemeralPrompt)
        } else {
            request
        }

        val primary = delegate.translateChapter(ephemeralRequest)
        if (primary is Outcome.Err) return primary
        val primaryResult = (primary as Outcome.Ok).value

        val extraction = if (extractionOn) {
            extractTerms(
                request = request,
                bookId = bookId,
                chapterId = chapterId,
                bodySha256 = bodySha256,
                glossaryEntries = glossaryEntries,
                sourceBlocks = sourceBlocksByIndex,
                translatedBlocks = primaryResult.translations,
                termsJson = primaryResult.termsJson,
                model = primaryResult.model,
            )
        } else {
            null
        }

        return Outcome.Ok(
            ChapterTranslationResult(
                translations = primaryResult.translations,
                provider = primaryResult.provider,
                model = primaryResult.model,
                termSpans = emptyMap(),
                extraction = extraction,
            ),
        )
    }

    override suspend fun translateMetadata(
        request: MetadataRequest,
    ): Outcome<MetadataTranslationResult> = delegate.translateMetadata(request)

    /**
     * Validates the LLM's `terms` against this chapter and records them. Never
     * fails the chapter and never retries; a missing or unusable `terms` is a log
     * line, not an error. Returns null when this run did not reach the write.
     *
     * Only a valid answer — a non-empty list that passed validation, or an
     * intentionally empty `terms: []` — is stamped as an extraction. Missing,
     * malformed and validator-rejected batches stay retryable.
     */
    private suspend fun extractTerms(
        request: TranslationRequest,
        bookId: Long,
        chapterId: Long?,
        bodySha256: String,
        glossaryEntries: List<EffectiveGlossaryEntry>,
        sourceBlocks: Map<Int, String>,
        translatedBlocks: Map<Int, String>,
        termsJson: String?,
        model: String?,
    ): ExtractionStats? {
        val provider = request.provider.name
        try {
            val raw = termsJson?.takeIf { it.isNotBlank() }
            if (raw == null) {
                MiruLog.event(
                    "glossary",
                    "glossary-llm-extract-failed",
                    "bookId" to bookId,
                    "provider" to provider,
                    "reason" to "no-terms",
                )
                return null
            }

            val parsed = parseExtractedTerms(raw)
            if (parsed == null) {
                MiruLog.event(
                    "glossary",
                    "glossary-llm-extract-failed",
                    "bookId" to bookId,
                    "provider" to provider,
                    "reason" to "bad-terms-json",
                )
                return null
            }
            if (parsed.count > 0 && parsed.items.isEmpty()) {
                MiruLog.event(
                    "glossary",
                    "glossary-llm-extract-failed",
                    "bookId" to bookId,
                    "provider" to provider,
                    "reason" to "bad-terms-items",
                )
                return null
            }

            // The prompt hints map terms as `source=translation`; a model may
            // copy the target form into `s`, so map it back to the source.
            val sourceByTranslation = HashMap<String, String>()
            for (entry in glossaryEntries) {
                val translation = entry.translation?.trim()?.lowercase().orEmpty()
                if (translation.isNotEmpty()) {
                    sourceByTranslation.putIfAbsent(translation, entry.canonicalOriginal)
                }
            }
            val sourceLang = request.source?.value
            val accepted = ArrayList<GlossaryPackTerm>()
            val seen = HashSet<String>()
            // Why a term was dropped, once per reason: "accepted=0" alone says
            // nothing about whether the model or our checks were wrong.
            val rejected = HashMap<String, Int>()
            fun reject(reason: String) {
                rejected.merge(reason, 1, Int::plus)
            }
            // Accepted because the model left the source form in the chapter
            // untranslated; the glossary is what supplies its translation.
            var leftUntranslated = 0
            for (candidate in parsed.items) {
                if (accepted.size >= MAX_EXTRACTED_TERMS) break
                // The model routinely copies `s` with the target form; map it
                // back to the source before any containment check.
                val rawSource = sourceByTranslation[candidate.source.trim().lowercase()]
                    ?: candidate.source
                val source = normalizeExtractedTerm(rawSource)
                val translation = normalizeExtractedTerm(candidate.translation)
                if (source.length !in MIN_SOURCE_CHARS..MAX_SOURCE_CHARS) {
                    reject("source-length")
                    continue
                }
                if (translation.isEmpty()) {
                    reject("empty-translation")
                    continue
                }
                if (translation.split(WHITESPACE).count { it.isNotBlank() } !in
                    MIN_TRANSLATION_WORDS..MAX_TRANSLATION_WORDS
                ) {
                    reject("translation-words")
                    continue
                }
                if (sourceBlocks.values.none { containsTerm(it, source) }) {
                    reject("source-not-in-blocks")
                    continue
                }
                var leftUntranslatedHere = false
                if (translatedBlocks.values.none { containsTerm(it, translation) }) {
                    // The model left the name in its source form inside the
                    // translation (`Gotei 13` in a Russian block); the resolver
                    // replaces that leftover surface, so the pair is usable.
                    if (translatedBlocks.values.none { containsTerm(it, source) }) {
                        reject("translation-not-in-blocks")
                        continue
                    }
                    leftUntranslatedHere = true
                }
                if (CjkTermFilter.isGenericNoun(source, sourceLang)) {
                    reject("generic-noun")
                    continue
                }
                if (source.lowercase() in GENERIC_SOURCES) {
                    reject("generic-source")
                    continue
                }
                if (!seen.add(normalizePhrase(source, caseSensitive = false))) {
                    reject("duplicate")
                    continue
                }
                if (leftUntranslatedHere) leftUntranslated++
                val category = categoryOf(candidate.category)
                accepted += GlossaryPackTerm(
                    source = source,
                    translation = translation,
                    variants = candidate.variants,
                    category = category,
                    // A gender belongs to a character; never store one on a place or an item.
                    gender = candidate.gender.takeIf { category == TermCategory.CHARACTER },
                    note = null,
                )
            }

            val outcome = when {
                parsed.count == 0 -> ExtractionOutcome.SUCCESS_EMPTY
                accepted.isEmpty() -> null
                else -> ExtractionOutcome.SUCCESS_TERMS
            }
            if (outcome == null) {
                // The model answered but the validator dropped every term: the
                // same failure as a missing answer, so the chapter stays retryable.
                MiruLog.event(
                    "glossary",
                    "glossary-llm-extract",
                    "bookId" to bookId,
                    "provider" to provider,
                    "outcome" to "validation-empty",
                    "candidates" to parsed.items.size,
                    "accepted" to 0,
                    "stamped" to false,
                    "rejected" to rejected.entries.joinToString(",") { "${it.key}=${it.value}" },
                )
                return ExtractionStats(
                    newTerms = 0,
                    updatedTerms = 0,
                    accepted = 0,
                    leftUntranslated = leftUntranslated,
                )
            }

            val resolvedModel = model?.takeIf { it.isNotBlank() }
                ?: modelForProvider(request.provider)
            if (chapterId != null && resolvedModel != null && bodySha256.isNotBlank() &&
                glossaryRepository.isExtracted(
                    chapterId,
                    bodySha256,
                    provider,
                    resolvedModel,
                    request.target.value,
                )
            ) {
                MiruLog.event(
                    "glossary",
                    "glossary-llm-extract",
                    "bookId" to bookId,
                    "provider" to provider,
                    "skipped" to "already-extracted",
                )
                return null
            }

            val writes = glossaryRepository.recordExtractedTerms(
                bookId = bookId,
                targetLang = request.target.value,
                terms = accepted,
            )
            val stampChapterId = chapterId
            val stampModel = resolvedModel
            var stamped = false
            if (stampChapterId != null && stampModel != null && bodySha256.isNotBlank()) {
                glossaryRepository.markExtracted(
                    chapterId = stampChapterId,
                    bodySha256 = bodySha256,
                    provider = provider,
                    model = stampModel,
                    targetLang = request.target.value,
                    termsCount = accepted.size,
                    outcome = outcome,
                )
                stamped = true
            }
            MiruLog.event(
                "glossary",
                "glossary-llm-extract",
                "bookId" to bookId,
                "provider" to provider,
                "outcome" to outcome.name,
                "candidates" to parsed.items.size,
                "accepted" to accepted.size,
                "variants" to parsed.items.sumOf { it.variants.size },
                "variantChars" to (parsed.items.flatMap { it.variants }.maxOfOrNull { it.length } ?: 0),
                "leftUntranslated" to leftUntranslated,
                "newTerms" to writes.newTerms,
                "updatedTerms" to writes.updatedTerms,
                "stamped" to stamped,
                "rejected" to rejected.entries.joinToString(",") { "${it.key}=${it.value}" },
            )
            return ExtractionStats(
                newTerms = writes.newTerms,
                updatedTerms = writes.updatedTerms,
                accepted = accepted.size,
                leftUntranslated = leftUntranslated,
            )
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            MiruLog.w(
                "glossary",
                "event=glossary-llm-extract-failed bookId=$bookId " +
                    "provider=$provider error=${e.javaClass.simpleName}",
            )
        }
        return null
    }

    /** The model's `_` word separators (`Gotei_13`) are formatting, not content. */
    private fun normalizeExtractedTerm(raw: String): String =
        sanitizeTermText(raw.replace('_', ' '))

    /**
     * A model returns the dictionary form while the chapter inflects it
     * (`Айзен` vs `Айзена`), so a longer word may also match by its stem. CJK
     * has no word spaces, so it matches as a substring; every other script must
     * match on a word boundary, otherwise `Star` would accept `Started`.
     */
    private fun containsTerm(block: String, term: String): Boolean {
        if (term.length < 2) return false
        val cjk = term.any {
            it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF ||
                it.code in 0x3040..0x30FF || it.code in 0xAC00..0xD7AF
        }
        if (cjk) return block.contains(term, ignoreCase = true)
        val exact = Regex(
            "(?<![\\p{L}\\p{N}])${Regex.escape(term)}(?![\\p{L}\\p{N}])",
            RegexOption.IGNORE_CASE,
        )
        if (exact.containsMatchIn(block)) return true
        if (term.length < 6) return false
        val stem = Regex(
            "(?<![\\p{L}\\p{N}])${Regex.escape(term.take(4))}",
            RegexOption.IGNORE_CASE,
        )
        return stem.containsMatchIn(block)
    }

    private data class ExtractedTerms(
        val items: List<ExtractedTerm>,
        /** Number of raw array elements, so `[]` differs from all-invalid items. */
        val count: Int,
    )

    private fun parseExtractedTerms(raw: String): ExtractedTerms? {
        val array = try {
            Json.parseToJsonElement(raw) as? JsonArray
        } catch (_: Throwable) {
            null
        } ?: return null
        val items = array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val source = (obj["s"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val translation = (obj["t"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            if (source.isBlank() || translation.isBlank()) return@mapNotNull null
            ExtractedTerm(
                source = source,
                translation = translation,
                category = (obj["c"] as? JsonPrimitive)?.contentOrNull,
                gender = normalizeGender((obj["g"] as? JsonPrimitive)?.contentOrNull),
                variants = parseVariants(obj["v"], source, translation),
            )
        }
        return ExtractedTerms(items = items, count = array.size)
    }

    /** Only the documented tags are kept; a junk tag is dropped, never guessed. */
    private fun normalizeGender(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { it == "m" || it == "f" || it == "n" }

    /**
     * Observed surfaces, ready to become variants: no `_` separators,
     * bounded in count, length and words, never the source or the dictionary
     * form, and deduplicated by case because the DB key is case-sensitive.
     */
    private fun parseVariants(raw: JsonElement?, source: String, translation: String): List<String> =
        (raw as? JsonArray).orEmpty().asSequence()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .map(::normalizeExtractedTerm)
            .filter { variant ->
                variant.isNotEmpty() &&
                    variant.length <= MAX_VARIANT_CHARS &&
                    variant.split(WHITESPACE).size <= MAX_VARIANT_WORDS &&
                    !variant.equals(source, ignoreCase = true) &&
                    !variant.equals(translation, ignoreCase = true)
            }
            .distinctBy { it.lowercase() }
            .take(MAX_VARIANTS_PER_TERM)
            .toList()

    private fun categoryOf(raw: String?): TermCategory? = when (raw?.trim()?.lowercase()) {
        "char" -> TermCategory.CHARACTER
        "place" -> TermCategory.PLACE
        "org" -> TermCategory.ORGANIZATION
        "rank" -> TermCategory.RANK
        "item" -> TermCategory.ITEM
        "skill" -> TermCategory.TECHNIQUE
        "concept" -> TermCategory.CONCEPT
        "other" -> TermCategory.OTHER
        else -> null
    }

    private data class ExtractedTerm(
        val source: String,
        val translation: String,
        val category: String?,
        val gender: String?,
        /** Surfaces the model says it wrote; measured, not stored yet. */
        val variants: List<String>,
    )

    private companion object {
        const val MAX_EXTRACTED_TERMS = 20
        const val MIN_SOURCE_CHARS = 2
        const val MAX_SOURCE_CHARS = 40
        const val MAX_VARIANTS_PER_TERM = 3
        const val MAX_VARIANT_CHARS = 40
        const val MAX_VARIANT_WORDS = 3
        const val MIN_TRANSLATION_WORDS = 1
        const val MAX_TRANSLATION_WORDS = 8

        val WHITESPACE = Regex("\\s+")

        /** Function words that are never a name, place, rank or technique. */
        val GENERIC_SOURCES = setOf(
            "the", "and", "of", "a", "an", "to", "in", "on", "at", "he", "she", "it",
            "they", "we", "you", "i", "his", "her", "their", "this", "that",
            "chapter", "part", "volume", "man", "woman", "boy", "girl",
        )
    }
}

/**
 * Extraction contract appended to the prompt of one chapter.
 *
 * `t` carries the dictionary form so a stored term never bakes a case ending
 * into the next prompt; `v` carries the surfaces the model actually wrote, which is
 * the only reliable way to underline a case or plural form in languages whose
 * declension this app does not model (pl, cs, el, ar, hi, bn).
 */
internal const val EXTRACTION_APPENDIX: String =
    "Respond with one JSON object that has both a \"translations\" array and a \"terms\" array — " +
        "not translations alone. \"terms\" lists the glossary terms in this batch: names, places, " +
        "organizations, ranks, techniques, items, titles and nicknames — never common or function " +
        "words. Each item is " +
        "{\"s\":\"<source term>\",\"t\":\"<dictionary form>\",\"c\":\"<category>\"," +
        "\"g\":\"<gender>\",\"v\":[\"<form as written>\"]}: " +
        "\"s\" copied verbatim from the source text, without brackets or markup; " +
        "\"t\" the dictionary form of that term in the target language — nominative singular for " +
        "a noun, masculine singular for an adjective, the name itself for a character — never a " +
        "plural, case or possessive form that only fits one sentence; " +
        "\"v\" 1-2 target-language surfaces exactly as you wrote this term in this batch, carrying " +
        "the case, plural or article the sentence needed, with no extra words, or an empty array " +
        "when only the dictionary form was used; \"c\" one of " +
        "char|place|org|rank|item|skill|concept|other; \"g\" optional, " +
        "only for a character whose gender is clearly supported by the source: m|f|n; " +
        "omit it (or null) when uncertain, never invent a gender, and keep it distinct from " +
        "the grammatical gender of the source-language word. " +
        "Replace every <...> placeholder with the real value — never output angle brackets. " +
        "Good: [{\"s\":\"<name from the source>\",\"t\":\"<that name in the target language, " +
        "nominative>\",\"v\":[\"<the name as this sentence wrote it>\"],\"c\":\"char\",\"g\":\"m\"}," +
        "{\"s\":\"<a place written as two words>\",\"t\":\"<the same place in the target " +
        "language>\",\"v\":[],\"c\":\"place\"}]. " +
        "Bad: a common or function word listed as a term; and a term whose \"t\" is a plural or " +
        "case form — keep the dictionary form in \"t\" and the surface in \"v\". " +
        "If the source is CJK, keep \"s\" in the original script, no romanization. " +
        "At most 20 items; an empty array is valid."

internal fun defaultModelNameForProvider(provider: ProviderId): String? = when (provider) {
    ProviderId.GEMINI -> AppSettings.geminiModel
    ProviderId.OPENAI -> AppSettings.openAiModel
    ProviderId.OPENAI_COMPATIBLE -> AppSettings.openAiCompatibleModel
    ProviderId.ANTHROPIC -> AppSettings.anthropicModel
    else -> null
}
