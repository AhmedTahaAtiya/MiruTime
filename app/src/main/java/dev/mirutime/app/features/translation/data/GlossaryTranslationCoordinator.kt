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
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.glossary.AnchorCodec
import dev.mirutime.glossary.AnchorInner
import dev.mirutime.glossary.AnchoredChapterRequest
import dev.mirutime.glossary.CjkTermFilter
import dev.mirutime.glossary.GlossaryAutomatonCache
import dev.mirutime.glossary.GlossaryPackTerm
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.normalizePhrase
import dev.mirutime.glossary.sanitizeTermText
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationUnit
import dev.mirutime.translator.isLlm
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Decorates a [TranslationEngine] with Glossary terminology anchoring (`⟦N:Term⟧`),
 * ephemeral LLM prompt appendices, single batched un-anchored retry on validation
 * failure, a per-(provider, model) circuit breaker, and LLM term extraction
 * piggybacked on the translation request.
 */
class GlossaryTranslationCoordinator(
    private val delegate: TranslationEngine,
    private val library: LibraryRepository,
    private val glossaryRepository: GlossaryRepository,
    private val automatonCache: GlossaryAutomatonCache = GlossaryAutomatonCache(),
    private val isEnabled: () -> Boolean = { AppSettings.glossaryEnabled },
    private val isLearningEnabled: () -> Boolean = { AppSettings.llmGlossaryLearning },
    private val modelForProvider: (ProviderId) -> String? = ::defaultModelNameForProvider,
    private val maxAnchorsPerBlock: Int = AnchorCodec.DEFAULT_MAX_ANCHORS_PER_BLOCK,
    private val now: () -> Long = System::currentTimeMillis,
    /** Cap for the single un-anchored retry; it must fit inside the chapter budget. */
    private val retryTimeoutMs: Long = RETRY_TIMEOUT_MS,
    /** When the primary call already used this much, the retry is skipped. */
    private val retrySkipAfterMs: Long = RETRY_SKIP_AFTER_MS,
) : TranslationEngine {

    private data class BreakerState(val failures: Int, val lastFailureAt: Long)

    private val breakerStates = ConcurrentHashMap<String, BreakerState>()

    /**
     * Open only while failures are recent: a provider that broke an hour ago is
     * worth retrying, otherwise one bad book disables anchoring for the rest of
     * the process.
     */
    private fun isBreakerOpen(key: String): Boolean {
        val state = breakerStates[key] ?: return false
        if (now() - state.lastFailureAt >= CIRCUIT_BREAKER_WINDOW_MS) {
            breakerStates.remove(key, state)
            return false
        }
        return state.failures >= CIRCUIT_BREAKER_THRESHOLD
    }

    private fun recordBreakerFailure(key: String) {
        breakerStates.compute(key) { _, old -> BreakerState((old?.failures ?: 0) + 1, now()) }
    }

    override suspend fun translateChapter(
        request: TranslationRequest,
    ): Outcome<ChapterTranslationResult> {
        if (!isEnabled()) return delegate.translateChapter(request)
        val startedAt = now()

        val bookId = request.canonicalBookId ?: library.bookIdByUrlUnique(request.bookUrl)
            ?: return delegate.translateChapter(request)
        if (!glossaryRepository.isGlossaryEnabledForBook(bookId)) {
            return delegate.translateChapter(request)
        }

        val sourceBlocksByIndex = LinkedHashMap<Int, String>(request.units.size)
        val unitOrder = ArrayList<Pair<Int?, TranslationUnit>>(request.units.size)
        for (unit in request.units) {
            val idx = unit.id.toIntOrNull()
            if (idx != null) sourceBlocksByIndex[idx] = unit.text
            unitOrder += idx to unit
        }
        if (sourceBlocksByIndex.isEmpty()) return delegate.translateChapter(request)

        val isLlm = request.provider.isLlm
        // Extraction needs no known terms or anchors: chapter 1 must work too.
        val extractionOn = isLlm && isLearningEnabled()

        val snapshot = glossaryRepository.buildEffectiveSnapshot(bookId, request.target.value)
        val matcher = automatonCache.getOrCompile(snapshot)
        val anchored = AnchorCodec.injectAnchors(
            blocks = sourceBlocksByIndex,
            matcher = matcher,
            snapshot = snapshot,
            maxAnchorsPerBlock = maxAnchorsPerBlock,
            inner = AnchorInner.TARGET,
        )

        val breakerKey = circuitBreakerKey(request.provider)
        val breakerOpen = isBreakerOpen(breakerKey)
        if (breakerOpen) {
            MiruLog.event(
                "glossary",
                "anchor-circuit-open",
                "bookId" to bookId,
                "provider" to request.provider.name,
            )
        }
        // An open breaker only skips anchoring; extraction needs no anchor protocol.
        val anchorOn = !breakerOpen && anchored.expectedAnchors.isNotEmpty()
        if (!anchorOn && !extractionOn) return delegate.translateChapter(request)

        val anchoredUnits = if (anchorOn) {
            unitOrder.map { (idx, unit) ->
                if (idx != null && idx in anchored.blocks) {
                    unit.copy(text = anchored.blocks.getValue(idx))
                } else {
                    unit
                }
            }
        } else {
            request.units
        }
        val appendix = buildString {
            if (anchorOn && isLlm) {
                append(
                    AnchorCodec.buildLlmPromptAppendix(
                        basePrompt = "",
                        request = anchored,
                        inner = AnchorInner.TARGET,
                    ),
                )
            }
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
        val ephemeralRequest = request.copy(units = anchoredUnits, prompt = ephemeralPrompt)

        val primary = delegate.translateChapter(ephemeralRequest)
        if (primary is Outcome.Err) return primary
        val primaryResult = (primary as Outcome.Ok).value

        val validation = if (anchorOn) {
            AnchorCodec.extractAndValidate(
                translatedBlocks = primaryResult.translations,
                request = anchored,
                targetLang = request.target.value,
            )
        } else {
            null
        }

        if (validation != null &&
            anchored.anchoredBlockIndices.size >= MIN_ANCHORED_BLOCKS_FOR_BREAKER
        ) {
            // Only a broken protocol means the provider is failing; a model that
            // wrote a non-term surface is a content fallback and must not open it.
            if (validation.structuralFailedBlockIndices.size == anchored.anchoredBlockIndices.size) {
                recordBreakerFailure(breakerKey)
            } else {
                breakerStates.remove(breakerKey)
            }
        }

        val finalTranslations = LinkedHashMap(validation?.cleanedBlocks ?: primaryResult.translations)
        if (validation != null && validation.failedBlockIndices.isNotEmpty()) {
            val failedUnits = unitOrder.mapNotNull { (idx, unit) ->
                if (idx != null && idx in validation.failedBlockIndices) unit else null
            }
            if (failedUnits.isNotEmpty()) {
                // Sent without the extraction appendix: one chapter extracts once.
                val retryRequest = request.copy(units = failedUnits)
                val elapsed = now() - startedAt
                val retryOutcome = if (retryTimeoutMs > 0 && elapsed <= retrySkipAfterMs) {
                    try {
                        withTimeoutOrNull(retryTimeoutMs) {
                            delegate.translateChapter(retryRequest)
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        MiruLog.w(
                            "glossary",
                            "event=anchor-retry-error provider=${request.provider.name} " +
                                "blocks=${failedUnits.size} error=${e.javaClass.simpleName}",
                        )
                        null
                    }
                } else {
                    // No time left in the chapter budget: keep the sanitized
                    // primary text instead of letting the retry time the chapter out.
                    MiruLog.w(
                        "glossary",
                        "event=anchor-retry-skipped provider=${request.provider.name} " +
                            "blocks=${failedUnits.size} elapsedMs=$elapsed",
                    )
                    null
                }
                if (retryOutcome is Outcome.Ok) {
                    for ((idx, text) in retryOutcome.value.translations) {
                        if (idx in validation.failedBlockIndices) {
                            finalTranslations[idx] = if (idx in anchored.skippedLiteralBlockIndices) {
                                text
                            } else {
                                AnchorCodec.sanitizeResidualAnchors(text)
                            }
                        }
                    }
                }
            }
        }

        if (validation != null) {
            MiruLog.event(
                "glossary",
                "anchor-translate",
                "bookId" to bookId,
                "provider" to request.provider.name,
                "anchoredBlocks" to anchored.anchoredBlockIndices.size,
                "failedBlocks" to validation.failedBlockIndices.size,
            )
        }

        val extraction = if (extractionOn) {
            extractTerms(
                request = request,
                bookId = bookId,
                anchored = anchored,
                sourceBlocks = sourceBlocksByIndex,
                translatedBlocks = finalTranslations,
                termsJson = primaryResult.termsJson,
                model = primaryResult.model,
            )
        } else {
            null
        }

        return Outcome.Ok(
            ChapterTranslationResult(
                translations = finalTranslations,
                provider = primaryResult.provider,
                model = primaryResult.model,
                termSpans = validation?.spansByBlock.orEmpty(),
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
     */
    private suspend fun extractTerms(
        request: TranslationRequest,
        bookId: Long,
        anchored: AnchoredChapterRequest,
        sourceBlocks: Map<Int, String>,
        translatedBlocks: Map<Int, String>,
        termsJson: String?,
        model: String?,
    ): ExtractionStats? {
        try {
            val raw = termsJson?.takeIf { it.isNotBlank() }
            if (raw == null) {
                MiruLog.event(
                    "glossary",
                    "glossary-llm-extract-failed",
                    "bookId" to bookId,
                    "provider" to request.provider.name,
                    "reason" to "no-terms",
                )
                return null
            }

            val candidates = parseExtractedTerms(raw)
            if (candidates == null) {
                MiruLog.event(
                    "glossary",
                    "glossary-llm-extract-failed",
                    "bookId" to bookId,
                    "provider" to request.provider.name,
                    "reason" to "bad-terms-json",
                )
                return null
            }

            // With the target term inside the anchor the model reports `s` as
            // the target form; map it back to the source surface it stands for.
            val sourceByTranslation = HashMap<String, String>()
            for (anchor in anchored.expectedAnchors) {
                val translation = anchor.entry.translation?.trim()?.lowercase().orEmpty()
                if (translation.isNotEmpty()) {
                    sourceByTranslation.putIfAbsent(translation, anchor.matchedSurface)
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
            for (candidate in candidates) {
                if (accepted.size >= MAX_EXTRACTED_TERMS) break
                // The model sees anchored text and routinely copies the marker
                // back in `s`/`t`; unwrap it before any containment check.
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
                if (translatedBlocks.values.none { containsTerm(it, translation) }) {
                    // The model left the name in its source form inside the
                    // translation (`Gotei 13` in a Russian block); the resolver
                    // replaces that leftover surface, so the pair is usable.
                    if (translatedBlocks.values.none { containsTerm(it, source) }) {
                        reject("translation-not-in-blocks")
                        continue
                    }
                    leftUntranslated++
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

            val chapterId = library.chapterByUrl(bookId, request.chapterUrl)?.chapterId
            val bodySha256 = request.revision.sourceHash
            val provider = request.provider.name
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
            // A run that recorded nothing is exactly what a validation bug looks
            // like; stamping it would make the chapter unretryable.
            val stamped = writes.total > 0 &&
                chapterId != null && resolvedModel != null && bodySha256.isNotBlank()
            if (chapterId != null && resolvedModel != null && bodySha256.isNotBlank()) {
                glossaryRepository.markExtracted(
                    chapterId = chapterId,
                    bodySha256 = bodySha256,
                    provider = provider,
                    model = resolvedModel,
                    targetLang = request.target.value,
                    termsCount = writes.total,
                )
            }
            MiruLog.event(
                "glossary",
                "glossary-llm-extract",
                "bookId" to bookId,
                "provider" to provider,
                "candidates" to candidates.size,
                "accepted" to accepted.size,
                "variants" to candidates.sumOf { it.variants.size },
                "variantChars" to (candidates.flatMap { it.variants }.maxOfOrNull { it.length } ?: 0),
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
                    "provider=${request.provider.name} error=${e.javaClass.simpleName}",
            )
        }
        return null
    }

    /**
     * Removes leftover anchors and the model's `_` word separators (`Gotei_13`),
     * which are formatting, not content.
     */
    private fun normalizeExtractedTerm(raw: String): String =
        sanitizeTermText(AnchorCodec.sanitizeResidualAnchors(raw).replace('_', ' '))

    /**
     * A model returns the dictionary form while the chapter inflects it
     * (`Айзен` vs `Айзена`), so a short word must also match by its stem. The
     * four-letter floor keeps an unrelated word from passing on a coincidence.
     */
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

    private fun parseExtractedTerms(raw: String): List<ExtractedTerm>? {
        val array = try {
            Json.parseToJsonElement(raw) as? JsonArray
        } catch (_: Throwable) {
            null
        } ?: return null
        return array.mapNotNull { item ->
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
    }

    /** Only the documented tags are kept; a junk tag is dropped, never guessed. */
    private fun normalizeGender(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { it == "m" || it == "f" || it == "n" }

    /**
     * Observed surfaces, ready to become variants: no anchors or `_` separators,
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

    private fun circuitBreakerKey(provider: ProviderId): String =
        "${provider.name}:${modelForProvider(provider).orEmpty()}"

    private data class ExtractedTerm(
        val source: String,
        val translation: String,
        val category: String?,
        val gender: String?,
        /** Surfaces the model says it wrote; measured, not stored yet. */
        val variants: List<String>,
    )

    private companion object {
        const val CIRCUIT_BREAKER_THRESHOLD = 3
        /** Failures older than this no longer open the breaker. */
        const val CIRCUIT_BREAKER_WINDOW_MS = 30 * 60 * 1000L
        const val MIN_ANCHORED_BLOCKS_FOR_BREAKER = 3
        /** Cap for the un-anchored retry; must fit inside `DefaultChapterTimeout`. */
        const val RETRY_TIMEOUT_MS = 60_000L
        /** Primary calls slower than this leave too little budget for a retry. */
        const val RETRY_SKIP_AFTER_MS = 240_000L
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
 * `t` carries the dictionary form so an anchor never bakes a case ending into
 * the next prompt; `v` carries the surfaces the model actually wrote, which is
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
        "\"s\" copied verbatim from the source text, without brackets or anchor markers; " +
        "\"t\" the dictionary form of that term in the target language — nominative singular for " +
        "a noun, masculine singular for an adjective, the name itself for a character — never a " +
        "plural, case or possessive form that only fits one sentence; " +
        "\"v\" 1-2 target-language surfaces exactly as you wrote this term in this batch, carrying " +
        "the case, plural or article the sentence needed, with no extra words, or an empty array " +
        "when only the dictionary form was used; \"c\" one of " +
        "char|place|org|rank|item|skill|concept|other; \"g\" optional, " +
        "only for a character whose gender is clear from the text: m|f|n. " +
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
