package dev.mirutime.glossary

data class ExpectedAnchor(
    val wireId: Int,
    val blockIndex: Int,
    val termUid: String,
    val matchedSurface: String,
    val entry: EffectiveGlossaryEntry,
)

data class AnchoredChapterRequest(
    val blocks: Map<Int, String>,
    val anchoredBlockIndices: Set<Int>,
    val skippedLiteralBlockIndices: Set<Int>,
    val expectedAnchors: List<ExpectedAnchor>,
    val expectedByBlock: Map<Int, List<ExpectedAnchor>>,
)

data class AnchorValidationResult(
    val cleanedBlocks: Map<Int, String>,
    val spansByBlock: Map<Int, List<TranslatedTermSpan>>,
    val failedBlockIndices: Set<Int>,
    /**
     * Subset of [failedBlockIndices] whose id/anchor structure was broken, as
     * opposed to a well-formed anchor whose content is not the term. Only
     * structural failures may trip the circuit breaker: a model that writes a
     * different surface is a fallback case, not a broken provider.
     */
    val structuralFailedBlockIndices: Set<Int> = emptySet(),
)

/**
 * Unified anchor protocol `⟦N:Source Term⟧` shared across all 10 providers.
 *
 * - Skips any source block containing literal `⟦` / `⟧` (protects LitRPG prose).
 * - Tolerates provider spacing / fullwidth colon `：` / Arabic-Indic digits.
 * - Enforces exact bijection `{expectedIds}` per anchored block with no duplicates,
 *   invented IDs, nested/unclosed brackets, or empty terms.
 * - Returns failed block indices so the caller runs ONE batched un-anchored retry.
 */
/** What goes inside `⟦N:…⟧`: the source surface, its glossary translation, or both. */
enum class AnchorInner { SOURCE, TARGET }

object AnchorCodec {
    const val ANCHOR_OPEN: Char = '⟦' // U+27E6
    const val ANCHOR_CLOSE: Char = '⟧' // U+27E7
    const val DEFAULT_MAX_ANCHORS_PER_BLOCK: Int = 16

    // Tolerant scan for `⟦ 12 : inner ⟧` or `⟦ 12 ： inner ⟧`.
    private val AnchorPattern = Regex(
        """⟦\s*([0-9\u0660-\u0669\u06F0-\u06F9]+)\s*[:：]\s*(.*?)\s*⟧""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )

    private val Whitespace = Regex("\\s+")

    fun containsLiteralAnchors(text: String): Boolean =
        ANCHOR_OPEN in text || ANCHOR_CLOSE in text

    fun injectAnchors(
        blocks: Map<Int, String>,
        matcher: AhoCorasickMatcher,
        snapshot: EffectiveGlossarySnapshot,
        maxAnchorsPerBlock: Int = DEFAULT_MAX_ANCHORS_PER_BLOCK,
        // A model copies what is inside the brackets far more reliably than it
        // follows a hint, so the glossary form is spelled out where it is used.
        inner: AnchorInner = AnchorInner.SOURCE,
    ): AnchoredChapterRequest {
        val outBlocks = LinkedHashMap<Int, String>(blocks.size)
        val anchoredBlocks = LinkedHashSet<Int>()
        val skippedLiteral = LinkedHashSet<Int>()
        val expectedAll = ArrayList<ExpectedAnchor>()
        val expectedByBlock = LinkedHashMap<Int, List<ExpectedAnchor>>()
        var nextWireId = 1

        for ((blockIndex, text) in blocks) {
            if (text.isBlank()) {
                outBlocks[blockIndex] = text
                continue
            }
            if (containsLiteralAnchors(text)) {
                outBlocks[blockIndex] = text
                skippedLiteral += blockIndex
                continue
            }
            val rawMatches = matcher.findMatches(text)
            if (rawMatches.isEmpty()) {
                outBlocks[blockIndex] = text
                continue
            }

            // Cap density by priority (`Book APPROVED > Shared > AUTO_STABLE > OBSERVING`),
            // then longest match, then earliest position; re-sort accepted matches by position.
            val selected = if (rawMatches.size > maxAnchorsPerBlock.coerceAtLeast(1)) {
                rawMatches.sortedWith(
                    compareBy<TermMatch> { it.entry.effectiveRank }
                        .thenByDescending { it.end - it.start }
                        .thenBy { it.start },
                )
                    .take(maxAnchorsPerBlock.coerceAtLeast(1))
                    .sortedBy { it.start }
            } else {
                rawMatches
            }

            val blockExpected = ArrayList<ExpectedAnchor>(selected.size)
            val rewritten = buildString(text.length + selected.size * 8) {
                var cursor = 0
                for (match in selected) {
                    if (match.start < cursor) continue
                    append(text, cursor, match.start)
                    val wireId = nextWireId++
                    append(ANCHOR_OPEN)
                    append(wireId)
                    append(':')
                    val translated = match.entry.translation?.takeIf { it.isNotBlank() }
                    val innerText = when {
                        translated == null -> match.matchedText
                        inner == AnchorInner.TARGET -> translated
                        else -> match.matchedText
                    }
                    append(innerText)
                    append(ANCHOR_CLOSE)
                    val expected = ExpectedAnchor(
                        wireId = wireId,
                        blockIndex = blockIndex,
                        termUid = match.entry.termUid,
                        matchedSurface = match.matchedText,
                        entry = match.entry,
                    )
                    blockExpected += expected
                    expectedAll += expected
                    cursor = match.end
                }
                if (cursor < text.length) append(text, cursor, text.length)
            }

            outBlocks[blockIndex] = rewritten
            anchoredBlocks += blockIndex
            expectedByBlock[blockIndex] = blockExpected
        }

        return AnchoredChapterRequest(
            blocks = outBlocks,
            anchoredBlockIndices = anchoredBlocks,
            skippedLiteralBlockIndices = skippedLiteral,
            expectedAnchors = expectedAll,
            expectedByBlock = expectedByBlock,
        )
    }

    /**
     * Appends structural anchor preservation rules and compact glossary hints for
     * already-known terms in this batch. Returns [basePrompt] unchanged when no
     * anchors are present. Never used to compute `promptHash`.
     */
    fun buildLlmPromptAppendix(
        basePrompt: String,
        request: AnchoredChapterRequest,
        inner: AnchorInner = AnchorInner.SOURCE,
    ): String {
        if (request.expectedAnchors.isEmpty()) return basePrompt
        val hints = LinkedHashMap<String, EffectiveGlossaryEntry>()
        for (anchor in request.expectedAnchors) {
            val e = anchor.entry
            if (!e.translation.isNullOrBlank()) hints.putIfAbsent(e.termUid, e)
        }

        return buildString {
            if (basePrompt.isNotBlank()) {
                append(basePrompt.trim())
                append("\n\n")
            }
            append(
                if (inner == AnchorInner.TARGET) {
                    "The bracketed segments like ⟦1:Коэ⟧ are terminology anchors and already " +
                        "contain the target-language term. Keep that term, inflect it for its role " +
                        "in the sentence, and keep the exact brackets and numeric identifier."
                } else {
                    "The bracketed segments like ⟦1:Term⟧ are terminology anchors. " +
                        "Replace the text inside each anchor with the glossary translation of that " +
                        "term, inflected for its role in the sentence; never keep the original " +
                        "surface inside the brackets, and keep the exact brackets and numeric " +
                        "identifier."
                },
            )
            append(
                "\nA glossary gender is the character's own gender and must drive pronouns and " +
                    "verb/adjective agreement in the target language, never the source word's gender; " +
                    "if a character's gender is not given, infer it from the text. Inflect each " +
                    "glossary term for its role in the sentence: never paste the dictionary form, " +
                    "keep the case ending the sentence needs.",
            )
            if (hints.isNotEmpty()) {
                append("\nGlossary: ")
                hints.values.take(32).forEachIndexed { index, entry ->
                    if (index > 0) append("; ")
                    append(entry.canonicalOriginal)
                    append('=')
                    append(entry.translation)
                    genderBadge(entry.gender)?.let { append(" (").append(it).append(')') }
                }
            }
        }.trimEnd()
    }

    /**
     * `m`/`f`/`n` lowercased for the hint; any other tag is passed through as
     * written. Never guesses a gender from the term text.
     */
    private fun genderBadge(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = value.lowercase()
        return if (lower == "m" || lower == "f" || lower == "n") lower else value
    }

    fun extractAndValidate(
        translatedBlocks: Map<Int, String>,
        request: AnchoredChapterRequest,
        targetLang: String,
    ): AnchorValidationResult {
        val cleaned = LinkedHashMap<Int, String>(translatedBlocks.size)
        val spansByBlock = LinkedHashMap<Int, List<TranslatedTermSpan>>()
        val failed = LinkedHashSet<Int>()
        val structuralFailed = LinkedHashSet<Int>()

        for ((blockIndex, rawText) in translatedBlocks) {
            if (blockIndex !in request.anchoredBlockIndices) {
                // A model can echo the protocol into a block that never had an
                // anchor. Only a source block that literally contained `⟦`/`⟧`
                // is author text and must survive as-is.
                cleaned[blockIndex] = if (blockIndex in request.skippedLiteralBlockIndices) {
                    rawText
                } else {
                    sanitizeResidualAnchors(rawText)
                }
                continue
            }
            val expected = request.expectedByBlock[blockIndex].orEmpty()
            val expectedById = expected.associateBy { it.wireId }

            when (val parsed = parseBlock(rawText, expectedById, targetLang)) {
                is ParsedBlockOutcome.Parsed -> {
                    cleaned[blockIndex] = parsed.block.cleanText
                    spansByBlock[blockIndex] = parsed.block.spans
                }
                is ParsedBlockOutcome.Failure -> {
                    failed += blockIndex
                    if (parsed.structural) structuralFailed += blockIndex
                    cleaned[blockIndex] = sanitizeResidualAnchors(rawText)
                }
            }
        }

        return AnchorValidationResult(
            cleanedBlocks = cleaned,
            spansByBlock = spansByBlock,
            failedBlockIndices = failed,
            structuralFailedBlockIndices = structuralFailed,
        )
    }

    /**
     * Strips any broken/stray anchor syntax on anchored blocks so `⟦`/`⟧`
     * protocol tokens never leak to DB, reader UI, TTS, or EPUB export.
     */
    fun sanitizeResidualAnchors(text: String): String {
        if (!containsLiteralAnchors(text)) return text
        val unwrapped = AnchorPattern.replace(text) { it.groupValues[2] }
        return unwrapped
            .replace(ANCHOR_OPEN.toString(), "")
            .replace(ANCHOR_CLOSE.toString(), "")
    }

    private data class ParsedBlock(
        val cleanText: String,
        val spans: List<TranslatedTermSpan>,
    )

    private sealed class ParsedBlockOutcome {
        data class Parsed(val block: ParsedBlock) : ParsedBlockOutcome()

        /**
         * [structural] is true for a broken protocol (missing/duplicate ids,
         * stray brackets); false for a well-formed anchor whose content is not
         * the term. Only structural failures may trip the circuit breaker.
         */
        data class Failure(val structural: Boolean) : ParsedBlockOutcome()
    }

    private fun parseBlock(
        rawText: String,
        expectedById: Map<Int, ExpectedAnchor>,
        targetLang: String,
    ): ParsedBlockOutcome {
        val matches = AnchorPattern.findAll(rawText).toList()
        if (matches.size != expectedById.size) return ParsedBlockOutcome.Failure(structural = true)

        val seenIds = HashSet<Int>(matches.size)
        val spans = ArrayList<TranslatedTermSpan>(matches.size)
        val cleanBuilder = StringBuilder(rawText.length)
        var cursor = 0

        for (match in matches) {
            if (match.range.first < cursor) return ParsedBlockOutcome.Failure(structural = true)
            // Check for stray/unclosed `⟦` or `⟧` outside valid anchors.
            val gap = rawText.substring(cursor, match.range.first)
            if (ANCHOR_OPEN in gap || ANCHOR_CLOSE in gap) {
                return ParsedBlockOutcome.Failure(structural = true)
            }

            val wireId = parseAsciiDigits(match.groupValues[1])
                ?: return ParsedBlockOutcome.Failure(structural = true)
            val expected = expectedById[wireId]
                ?: return ParsedBlockOutcome.Failure(structural = true)
            if (!seenIds.add(wireId)) return ParsedBlockOutcome.Failure(structural = true)

            val inner = match.groupValues[2].trim()
            if (inner.isEmpty() || ANCHOR_OPEN in inner || ANCHOR_CLOSE in inner) {
                return ParsedBlockOutcome.Failure(structural = true)
            }

            cleanBuilder.append(gap)
            val innerStart = cleanBuilder.length
            cleanBuilder.append(inner)
            // Keep the span on the term words only; neighbours pulled in by MT stay plain text.
            val narrowed = SurfaceTrimmer.trim(
                inner,
                expected.entry.translation,
                wordCount(expected.matchedSurface),
            )
            val spanStart = innerStart + (narrowed?.first ?: 0)
            val spanEnd = innerStart + (narrowed?.last?.plus(1) ?: inner.length)
            val surface = cleanBuilder.substring(spanStart, spanEnd)

            if (!isPlausibleTermSurface(surface, expected.entry, targetLang, narrowed != null)) {
                // A well-formed anchor whose content is not this term: fail the
                // block so it is retried without anchors, never rewritten in place.
                return ParsedBlockOutcome.Failure(structural = false)
            }

            spans += TranslatedTermSpan(
                start = spanStart,
                end = spanEnd,
                termUid = expected.termUid,
                surfaceAtTranslation = surface,
            )
            cursor = match.range.last + 1
        }

        if (cursor < rawText.length) {
            val tail = rawText.substring(cursor)
            if (ANCHOR_OPEN in tail || ANCHOR_CLOSE in tail) {
                return ParsedBlockOutcome.Failure(structural = true)
            }
            cleanBuilder.append(tail)
        }

        if (seenIds != expectedById.keys) return ParsedBlockOutcome.Failure(structural = true)
        return ParsedBlockOutcome.Parsed(ParsedBlock(cleanBuilder.toString(), spans))
    }

    /**
     * The bracketed surface must actually render this term: the stored
     * translation, an observed/curated variant, the untranslated source (the
     * resolver substitutes the term) or a valid inflection of it. When the
     * trimmer trusted the whole inner ([allowContains] false), only an exact
     * form passes, so a clause that merely contains the term is rejected.
     */
    private fun isPlausibleTermSurface(
        surface: String,
        entry: EffectiveGlossaryEntry,
        targetLang: String,
        allowContains: Boolean,
    ): Boolean {
        if (surface.isEmpty()) return false
        val translation = entry.translation?.takeIf { it.isNotBlank() } ?: return true
        if (surface.equals(translation, ignoreCase = true)) return true
        if (allowContains && surface.contains(translation, ignoreCase = true)) return true
        if (surface.equals(entry.canonicalOriginal, ignoreCase = true)) return true
        if (entry.observedVariants.any { it.equals(surface, ignoreCase = true) }) return true
        if (InflectionRules.isValidInflectedSurface(translation, surface, targetLang)) return true
        if (sharesTermStem(surface, translation)) return true
        if (entry.targetVariants.any {
                InflectionRules.isValidInflectedSurface(it, surface, targetLang)
            }
        ) {
            return true
        }
        val targetKey = MorphologyCluster.voteGroupKey(translation, targetLang)
        return targetKey.isNotBlank() &&
            MorphologyCluster.voteGroupKey(surface, targetLang) == targetKey
    }

    /**
     * Word-wise stem equality: `Лазурного Дракона` is a form of
     * `Лазурный Дракон`, while `и пошёл домой` is not. It tolerates the case
     * endings the inflection rules do not model, without accepting an unrelated
     * phrase that happens to be the same length.
     */
    private fun sharesTermStem(surface: String, translation: String): Boolean {
        val a = surface.trim().split(Whitespace).filter { it.isNotEmpty() }
        val b = translation.trim().split(Whitespace).filter { it.isNotEmpty() }
        if (a.size != b.size || a.isEmpty()) return false
        return a.zip(b).all { (x, y) ->
            val need = minOf(3, minOf(x.length, y.length))
            if (need < 2) return@all x.equals(y, ignoreCase = true)
            var common = 0
            while (common < x.length && common < y.length &&
                x[common].lowercaseChar() == y[common].lowercaseChar()
            ) {
                common++
            }
            common >= need
        }
    }

    private fun wordCount(text: String): Int = text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }

    private fun parseAsciiDigits(raw: String): Int? {
        if (raw.isEmpty()) return null
        val normalized = buildString(raw.length) {
            for (ch in raw) {
                val digit = when (ch) {
                    in '0'..'9' -> ch
                    in '\u0660'..'\u0669' -> ('0'.code + (ch.code - 0x0660)).toChar()
                    in '\u06F0'..'\u06F9' -> ('0'.code + (ch.code - 0x06F0)).toChar()
                    else -> return null
                }
                append(digit)
            }
        }
        return normalized.toIntOrNull()
    }
}
