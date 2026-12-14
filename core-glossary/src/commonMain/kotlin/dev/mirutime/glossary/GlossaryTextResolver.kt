package dev.mirutime.glossary

data class RenderedTermRange(
    val start: Int,
    val end: Int,
    val termUid: String,
    val isOriginalSuffix: Boolean = false,
)

/**
 * Monotonic mapping between offsets in `plainText` (used by TTS chunking and
 * highlight emission) and `renderedText` (which may include ` (Original)` notes).
 */
class OffsetMap(
    val plainLength: Int,
    val renderedLength: Int,
    private val plainToRenderedTable: IntArray,
) {
    fun plainToRendered(plainOffset: Int): Int {
        if (plainToRenderedTable.isEmpty()) return 0
        val clamped = plainOffset.coerceIn(0, plainLength)
        return plainToRenderedTable[clamped].coerceIn(0, renderedLength)
    }

    companion object {
        fun identity(length: Int): OffsetMap {
            val safe = length.coerceAtLeast(0)
            return OffsetMap(safe, safe, IntArray(safe + 1) { it })
        }
    }
}

data class ResolvedBlock(
    val plainText: String,
    val renderedText: String,
    val clickableSpans: List<RenderedTermRange>,
    val offsetMap: OffsetMap,
)

/**
 * One literal replacement performed by a post-translation regex rule inside a
 * resolved block, used to shift clickable spans and TTS offsets without losing
 * alignment.
 */
data class TextEditSegment(
    val start: Int,
    val end: Int,
    val replacementLength: Int,
)

/**
 * Single canonical resolver shared by Reader, TTS, and EPUB export.
 *
 * Never embeds debug tokens; produces:
 * 1. `plainText` (clean terminology without parentheticals) for TTS and EPUB.
 * 2. `renderedText` + `clickableSpans` + `offsetMap` for the reader.
 */
object GlossaryTextResolver {
    fun resolveChapter(
        blocks: Map<Int, Pair<String, List<TranslatedTermSpan>>>,
        snapshot: EffectiveGlossarySnapshot,
        showOriginalMode: ShowOriginalMode,
        targetLang: String,
        substituteCanonical: Boolean = true,
    ): Map<Int, ResolvedBlock> {
        val result = LinkedHashMap<Int, ResolvedBlock>(blocks.size)
        val shownInChapter = HashSet<String>()
        val normalizedTarget = normalizeLanguageTag(targetLang)
        // Persisted spans come from the aligner and are sparse: most occurrences
        // of a known term never got one. Match the displayed text as well, so the
        // reader underlines what is actually written.
        val matchers = matchersFor(snapshot, normalizedTarget)
        val matcher = matchers.translation
        val stemMatcher = matchers.stem
        val sourceMatcher = matchers.source

        for (blockIndex in blocks.keys.sorted()) {
            val pair = blocks.getValue(blockIndex)
            val found = buildList {
                if (matcher != null) addAll(matchKnownTranslations(pair.first, matcher))
                if (stemMatcher != null) {
                    addAll(matchInflections(pair.first, stemMatcher, normalizedTarget))
                }
            }
            // Stored spans are only meaningful for a term that still has a
            // translation for this target; everything else is a stale position.
            val stored = pair.second.filter { snapshot.byUid[it.termUid]?.translation.isNullOrBlank().not() }
            val known = mergeSpans(pair.first, stored, found)
            val leftovers = if (sourceMatcher != null && substituteCanonical) {
                matchSourceLeftovers(pair.first, sourceMatcher, known)
            } else {
                emptyList()
            }
            val spans = mergeSpans(pair.first, known, leftovers)
            result[blockIndex] = resolveBlock(
                rawTranslatedText = pair.first,
                spans = spans,
                snapshot = snapshot,
                showOriginalMode = showOriginalMode,
                targetLang = normalizedTarget,
                shownInChapter = shownInChapter,
                substituteCanonical = substituteCanonical,
            )
        }
        return result
    }

    /**
     * The reader re-resolves every open chapter on each translation-state emit,
     * so the automata are memoized by snapshot *content* (building them costs
     * milliseconds; hashing a few hundred entries costs microseconds).
     */
    private data class MatcherKey(
        val bookId: Long,
        val targetLang: String,
        val sourceLang: String?,
        val entryCount: Int,
        val entriesHash: Int,
    )

    private class ChapterMatchers(
        val translation: AhoCorasickMatcher?,
        val stem: AhoCorasickMatcher?,
        val source: AhoCorasickMatcher?,
    )

    private val matcherLock = GlossaryCacheLock()
    private val matcherCache = LinkedHashMap<MatcherKey, ChapterMatchers>()

    private fun matchersFor(
        snapshot: EffectiveGlossarySnapshot,
        normalizedTarget: String,
    ): ChapterMatchers {
        val key = MatcherKey(
            bookId = snapshot.bookId,
            targetLang = normalizedTarget,
            sourceLang = snapshot.sourceLanguage,
            entryCount = snapshot.entries.size,
            entriesHash = snapshot.entries.hashCode(),
        )
        matcherLock.withLock { matcherCache[key] }?.let { return it }
        val compiled = ChapterMatchers(
            translation = compileTranslationMatcher(snapshot),
            stem = compileStemMatcher(snapshot, normalizedTarget),
            // An LLM may leave the source name untranslated (`Gotei 13` in a
            // Russian chapter); the glossary still owns it, so render replaces it.
            source = if (normalizeLanguageTag(snapshot.sourceLanguage) == normalizedTarget) {
                null
            } else {
                compileSourceMatcher(snapshot)
            },
        )
        return matcherLock.withLock {
            matcherCache[key] = compiled
            while (matcherCache.size > MATCHER_CACHE_ENTRIES) {
                matcherCache.remove(matcherCache.keys.first())
            }
            compiled
        }
    }

    private const val MATCHER_CACHE_ENTRIES = 4

    /**
     * Matcher over translation stems, used to catch case forms: the base is
     * `Медуза`, the text says `Медузы`. Compiled only for languages whose
     * inflection the ending whitelist actually covers.
     */
    private fun compileStemMatcher(
        snapshot: EffectiveGlossarySnapshot,
        targetLang: String,
    ): AhoCorasickMatcher? {
        val lang = normalizeLanguageTag(targetLang).substringBefore('-')
        if (lang !in InflectedTargets) return null
        val entries = snapshot.anchorableEntries().mapNotNull { entry ->
            val translated = entry.translation?.let(::sanitizeTermText).orEmpty()
            if (translated.length < 5) return@mapNotNull null
            val stem = if (lang == "ru" || lang == "uk") {
                InflectionRules.stemFor(translated, lang)
            } else {
                translated
            }
            if (stem.length < 4) return@mapNotNull null
            entry.copy(canonicalOriginal = stem, variants = emptyList(), caseSensitive = false)
        }
        if (entries.isEmpty()) return null
        return AhoCorasickMatcher.compile(entries, allowLetterTail = true)
    }

    private fun matchInflections(
        rawTranslatedText: String,
        matcher: AhoCorasickMatcher,
        targetLang: String,
    ): List<TranslatedTermSpan> {
        if (rawTranslatedText.isBlank()) return emptyList()
        val result = ArrayList<TranslatedTermSpan>()
        for (match in matcher.findMatches(rawTranslatedText)) {
            val base = match.entry.translation?.let(::sanitizeTermText).orEmpty()
            if (base.isEmpty()) continue
            for (extra in MaxEndingLength downTo 1) {
                val end = match.end + extra
                if (end > rawTranslatedText.length) continue
                val surface = rawTranslatedText.substring(match.start, end)
                if (!surface.last().isLetter()) continue
                if (!InflectionRules.isValidGuessedSurface(base, surface, targetLang)) continue
                result += TranslatedTermSpan(
                    start = match.start,
                    end = end,
                    termUid = match.entry.termUid,
                    surfaceAtTranslation = surface,
                )
                break
            }
        }
        return result
    }

    /**
     * Matcher over `canonicalOriginal` of terms that have a translation for the
     * target. A leftover of the source language inside a translated block is
     * replaced by the stored translation, never inflected.
     */
    private fun compileSourceMatcher(snapshot: EffectiveGlossarySnapshot): AhoCorasickMatcher? {
        val entries = snapshot.anchorableEntries().mapNotNull { entry ->
            val translated = entry.translation?.let(::sanitizeTermText).orEmpty()
            val source = sanitizeTermText(entry.canonicalOriginal)
            // Nothing to fix when the original is already the shown term, and a
            // digits/punctuation-only original would rewrite ordinary numbers.
            // A lone short word (`ok`, `in`) is far more often ordinary text.
            val minLength = if (isLoneWord(source)) MinLoneWordSourceLength else MinSourceSurfaceLength
            if (source.length < minLength || source.none { it.isLetter() }) return@mapNotNull null
            if (source.equals(translated, ignoreCase = true)) return@mapNotNull null
            entry.copy(canonicalOriginal = source, variants = emptyList(), caseSensitive = false)
        }
        if (entries.isEmpty()) return null
        return AhoCorasickMatcher.compile(entries)
    }

    /** A single token: no space, digit or hyphen to make it a name. */
    private fun isLoneWord(surface: String): Boolean =
        surface.none { it == ' ' || it == '-' || it.isDigit() }

    private fun matchSourceLeftovers(
        rawTranslatedText: String,
        matcher: AhoCorasickMatcher,
        occupied: List<TranslatedTermSpan>,
    ): List<TranslatedTermSpan> {
        if (rawTranslatedText.isBlank()) return emptyList()
        val result = ArrayList<TranslatedTermSpan>()
        for (match in matcher.findMatches(flattenLineBreaks(rawTranslatedText))) {
            // `sun` in a sentence is not the name `Sun`; multiword/numbered/
            // hyphenated names qualify on their own shape.
            val surface = match.matchedText
            if (isLoneWord(surface) && !surface.first().isUpperCase()) continue
            // A translated form already found here wins: never stack two spans.
            if (occupied.any { match.start < it.end && match.end > it.start }) continue
            result += TranslatedTermSpan(
                start = match.start,
                end = match.end,
                termUid = match.entry.termUid,
                surfaceAtTranslation = surface,
            )
        }
        return result
    }

    /**
     * Aligner spans plus occurrences found in the text, longest first.
     *
     * No occurrence budget here yet: without the source block a budget can only
     * be guessed from the aligner's sparse spans, and guessing cuts real
     * occurrences (`Чэнь Мо` twice with one span). The budget belongs to the
     * render path that has the source text.
     */
    private fun mergeSpans(
        text: String,
        stored: List<TranslatedTermSpan>,
        matched: List<TranslatedTermSpan>,
    ): List<TranslatedTermSpan> {
        if (matched.isEmpty()) return stored
        val all = (stored + matched)
            .filter { it.start >= 0 && it.end <= text.length && it.start < it.end }
            .sortedWith(compareBy<TranslatedTermSpan> { it.start }.thenByDescending { it.end })
        val accepted = ArrayList<TranslatedTermSpan>(all.size)
        for (span in all) {
            val previous = accepted.lastOrNull()
            if (previous != null && span.start < previous.end) continue
            accepted += span
        }
        return accepted
    }


    /**
     * Compiles an Aho-Corasick matcher over non-blank active glossary
     * translations (used for pre-Glossary translated chapters that lack
     * persisted spans).
     */
    fun compileTranslationMatcher(snapshot: EffectiveGlossarySnapshot): AhoCorasickMatcher? {
        val translationEntries = snapshot.anchorableEntries().mapNotNull { entry ->
            val translated = entry.translation?.let(::sanitizeTermText).orEmpty()
            if (translated.length < 2) return@mapNotNull null
            // Observed spellings (`Чен Мо` next to `Чэнь Мо`, `Юн-юн` next to
            // `Юнь Юнь`) are already collected as variants; matching them makes the
            // reader underline the text as written instead of only the canon.
            val curated = entry.targetVariants
                .map(::sanitizeTermText)
                .filter { it.length >= 2 && it != translated && isPlausibleVariant(translated, it) }
            // An LLM wrote these after seeing the text, so they need no spelling
            // forgiveness: `kot` -> `kota` scores 0.75 and would be dropped.
            val observed = entry.observedVariants
                .map(::sanitizeTermText)
                .filter { it.length >= 2 && it != translated }
            val variants = (curated + observed).distinct()
            entry.copy(
                canonicalOriginal = translated,
                variants = variants,
                caseSensitive = false,
            )
        }
        if (translationEntries.isEmpty()) return null
        return AhoCorasickMatcher.compile(translationEntries)
    }

    /**
     * The aligner stores every surface it ever guessed, including junk (`не`,
     * `Увидев`, `Горном`). A variant is only used when it looks like a spelling
     * of the same name: same first letter and high character similarity once
     * spaces and hyphens are dropped.
     */
    private fun isPlausibleVariant(canonical: String, variant: String): Boolean {
        if (canonical.firstOrNull()?.lowercaseChar() != variant.firstOrNull()?.lowercaseChar()) return false
        return similarity(canonical, variant) >= MinVariantSimilarity
    }

    /** `Чэнь` and `Чен`, `Юн-юн` and `Юнь Юнь` are the same name. */
    private fun transliterationKey(value: String): String = buildString {
        for (ch in value.lowercase()) {
            if (!ch.isLetter()) continue
            when (ch) {
                'ь', 'ъ' -> Unit
                'э', 'ё' -> append('е')
                else -> append(ch)
            }
        }
    }

    private fun similarity(left: String, right: String): Double {
        val a = transliterationKey(left)
        val b = transliterationKey(right)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val previous = IntArray(b.length + 1) { it }
        val current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(current[j - 1] + 1, previous[j] + 1, previous[j - 1] + cost)
            }
            previous.indices.forEach { previous[it] = current[it] }
        }
        val distance = previous[b.length]
        return 1.0 - distance.toDouble() / maxOf(a.length, b.length)
    }

    fun matchKnownTranslations(
        rawTranslatedText: String,
        snapshot: EffectiveGlossarySnapshot,
    ): List<TranslatedTermSpan> {
        val matcher = compileTranslationMatcher(snapshot) ?: return emptyList()
        return matchKnownTranslations(rawTranslatedText, matcher)
    }

    fun matchKnownTranslations(
        rawTranslatedText: String,
        matcher: AhoCorasickMatcher,
    ): List<TranslatedTermSpan> {
        if (rawTranslatedText.isBlank()) return emptyList()
        // A name may be split by a line break (`Чэнь\nМо`); replacing it with a
        // space keeps offsets valid because the length does not change.
        val haystack = flattenLineBreaks(rawTranslatedText)
        return matcher.findMatches(haystack).map { m ->
            TranslatedTermSpan(
                start = m.start,
                end = m.end,
                termUid = m.entry.termUid,
                surfaceAtTranslation = m.matchedText,
            )
        }
    }

    /** Line breaks inside a name become spaces; length is preserved. */
    private fun flattenLineBreaks(raw: String): String =
        if (raw.any { it == '\n' || it == '\r' || it == '\t' }) {
            raw.map { if (it == '\n' || it == '\r' || it == '\t') ' ' else it }.joinToString("")
        } else {
            raw
        }

    fun resolveBlock(
        rawTranslatedText: String,
        spans: List<TranslatedTermSpan>,
        snapshot: EffectiveGlossarySnapshot,
        showOriginalMode: ShowOriginalMode,
        targetLang: String,
        shownInChapter: MutableSet<String> = HashSet(),
        substituteCanonical: Boolean = true,
    ): ResolvedBlock {
        if (spans.isEmpty()) {
            return ResolvedBlock(
                plainText = rawTranslatedText,
                renderedText = rawTranslatedText,
                clickableSpans = emptyList(),
                offsetMap = OffsetMap.identity(rawTranslatedText.length),
            )
        }

        val validSpans = spans
            .filter { it.start in 0..it.end && it.end <= rawTranslatedText.length }
            .sortedBy { it.start }

        if (validSpans.isEmpty()) {
            return ResolvedBlock(
                plainText = rawTranslatedText,
                renderedText = rawTranslatedText,
                clickableSpans = emptyList(),
                offsetMap = OffsetMap.identity(rawTranslatedText.length),
            )
        }

        // Step 1: Build `plainText` and locate clickable spans in plain coordinates.
        val plainBuilder = StringBuilder(rawTranslatedText.length)
        data class PlainSpan(
            val start: Int,
            val end: Int,
            val entry: EffectiveGlossaryEntry,
        )
        val plainSpans = ArrayList<PlainSpan>(validSpans.size)
        var rawCursor = 0

        for (span in validSpans) {
            if (span.start < rawCursor) continue
            plainBuilder.append(rawTranslatedText, rawCursor, span.start)

            val entry = snapshot.byUid[span.termUid]
            val surface = rawTranslatedText.substring(span.start, span.end)
            val chosenSurface = if (substituteCanonical) {
                resolveSurface(
                    rawSurface = surface,
                    span = span,
                    entry = entry,
                    targetLang = targetLang,
                    isSentenceStart = isSentenceStart(plainBuilder),
                )
            } else {
                // The apply toggle is off: the reader shows the text the
                // translator produced. Substituting here would also rewrite
                // TTS and EPUB output (plainText) behind the toggle.
                surface
            }

            val plainStart = plainBuilder.length
            plainBuilder.append(chosenSurface)
            val plainEnd = plainBuilder.length

            if (entry != null && isClickable(entry)) {
                plainSpans += PlainSpan(plainStart, plainEnd, entry)
            }
            rawCursor = span.end
        }
        if (rawCursor < rawTranslatedText.length) {
            plainBuilder.append(rawTranslatedText, rawCursor, rawTranslatedText.length)
        }

        val plainText = plainBuilder.toString()
        if (showOriginalMode == ShowOriginalMode.OFF || plainSpans.isEmpty()) {
            return ResolvedBlock(
                plainText = plainText,
                renderedText = plainText,
                clickableSpans = plainSpans.map { RenderedTermRange(it.start, it.end, it.entry.termUid) },
                offsetMap = OffsetMap.identity(plainText.length),
            )
        }

        // Step 2: Build `renderedText` with optional ` (Original)` annotations + OffsetMap.
        val renderedBuilder = StringBuilder(plainText.length + plainSpans.size * 16)
        val table = IntArray(plainText.length + 1)
        val renderedRanges = ArrayList<RenderedTermRange>(plainSpans.size * 2)
        var plainCursor = 0

        fun copyPlainRange(from: Int, to: Int) {
            for (p in from until to) {
                table[p] = renderedBuilder.length
                renderedBuilder.append(plainText[p])
            }
        }

        for (pSpan in plainSpans) {
            copyPlainRange(plainCursor, pSpan.start)
            val rStart = renderedBuilder.length
            copyPlainRange(pSpan.start, pSpan.end)
            val rEnd = renderedBuilder.length
            renderedRanges += RenderedTermRange(rStart, rEnd, pSpan.entry.termUid, isOriginalSuffix = false)

            val showOriginal = when (showOriginalMode) {
                ShowOriginalMode.OFF -> false
                ShowOriginalMode.FIRST_IN_CHAPTER -> shownInChapter.add(pSpan.entry.termUid)
                ShowOriginalMode.EVERY_OCCURRENCE -> true
            }
            if (showOriginal && pSpan.entry.canonicalOriginal.isNotBlank()) {
                val suffixStart = renderedBuilder.length
                renderedBuilder.append(" (")
                renderedBuilder.append(pSpan.entry.canonicalOriginal)
                renderedBuilder.append(')')
                val suffixEnd = renderedBuilder.length
                renderedRanges += RenderedTermRange(
                    start = suffixStart,
                    end = suffixEnd,
                    termUid = pSpan.entry.termUid,
                    isOriginalSuffix = true,
                )
            }
            plainCursor = pSpan.end
        }
        copyPlainRange(plainCursor, plainText.length)
        table[plainText.length] = renderedBuilder.length

        return ResolvedBlock(
            plainText = plainText,
            renderedText = renderedBuilder.toString(),
            clickableSpans = renderedRanges,
            offsetMap = OffsetMap(
                plainLength = plainText.length,
                renderedLength = renderedBuilder.length,
                plainToRenderedTable = table,
            ),
        )
    }

    /**
     * Remaps clickable spans inside [renderedText] after an external cleanup
     * rule (e.g. `RegexRuleTarget.Translation`) rewrites substrings via [edits].
     */
    fun remapSpansAfterEdits(
        spans: List<RenderedTermRange>,
        edits: List<TextEditSegment>,
        newTextLength: Int,
    ): List<RenderedTermRange> {
        if (spans.isEmpty() || edits.isEmpty()) return spans
        val sortedEdits = edits.sortedBy { it.start }
        return spans.mapNotNull { span ->
            val newStart = forwardOffset(span.start, sortedEdits, newTextLength)
            val newEnd = forwardOffset(span.end, sortedEdits, newTextLength)
            if (newEnd > newStart) span.copy(start = newStart, end = newEnd) else null
        }
    }

    /**
     * Remaps clickable spans across a sequence of per-rule regex passes where each
     * pass operated on the previous pass's output.
     */
    fun remapSpansAfterSteps(
        spans: List<RenderedTermRange>,
        steps: List<Pair<List<TextEditSegment>, Int>>,
    ): List<RenderedTermRange> {
        var current = spans
        for ((edits, resultLen) in steps) {
            if (current.isEmpty()) break
            current = remapSpansAfterEdits(current, edits, resultLen)
        }
        return current
    }

    /**
     * Composes sequential regex cleanup steps on `plainText` and `renderedText` into an
     * updated monotonic [OffsetMap] (`newPlain -> oldPlain -> oldRendered -> newRendered`).
     */
    fun remapOffsetMapAfterEdits(
        base: OffsetMap,
        plainSteps: List<Pair<List<TextEditSegment>, Int>>,
        renderedSteps: List<Pair<List<TextEditSegment>, Int>>,
        newPlainLength: Int,
        newRenderedLength: Int,
    ): OffsetMap {
        val safeNewPlain = newPlainLength.coerceAtLeast(0)
        val safeNewRendered = newRenderedLength.coerceAtLeast(0)
        if (plainSteps.isEmpty() && renderedSteps.isEmpty()) return base

        val plainStepInputs = ArrayList<Int>(plainSteps.size)
        var pLen = base.plainLength
        for ((edits, nextLen) in plainSteps) {
            plainStepInputs += pLen
            pLen = nextLen.coerceAtLeast(0)
        }

        val sortedPlainSteps = plainSteps.map { (edits, _) -> edits.sortedBy { it.start } }
        val sortedRenderedSteps = renderedSteps.map { (edits, outLen) -> edits.sortedBy { it.start } to outLen.coerceAtLeast(0) }

        val table = IntArray(safeNewPlain + 1)
        var lastMapped = 0
        for (newOff in 0..safeNewPlain) {
            var oldPlainOff = newOff
            for (stepIdx in sortedPlainSteps.indices.reversed()) {
                oldPlainOff = backwardOffset(
                    afterOffset = oldPlainOff,
                    sortedEdits = sortedPlainSteps[stepIdx],
                    beforeLength = plainStepInputs[stepIdx],
                )
            }
            var oldRenderedOff = base.plainToRendered(oldPlainOff)
            for ((edits, stepOutLen) in sortedRenderedSteps) {
                oldRenderedOff = forwardOffset(oldRenderedOff, edits, stepOutLen)
            }
            val clamped = oldRenderedOff.coerceIn(lastMapped, safeNewRendered)
            table[newOff] = clamped
            lastMapped = clamped
        }
        return OffsetMap(
            plainLength = safeNewPlain,
            renderedLength = safeNewRendered,
            plainToRenderedTable = table,
        )
    }

    private fun forwardOffset(
        beforeOffset: Int,
        sortedEdits: List<TextEditSegment>,
        afterLength: Int,
    ): Int {
        var delta = 0
        for (edit in sortedEdits) {
            if (edit.end <= beforeOffset) {
                delta += edit.replacementLength - (edit.end - edit.start)
            } else if (edit.start < beforeOffset) {
                return (edit.start + delta + edit.replacementLength).coerceIn(0, afterLength)
            } else {
                break
            }
        }
        return (beforeOffset + delta).coerceIn(0, afterLength)
    }

    private fun backwardOffset(
        afterOffset: Int,
        sortedEdits: List<TextEditSegment>,
        beforeLength: Int,
    ): Int {
        var delta = 0
        for (edit in sortedEdits) {
            val beforeStart = edit.start
            val beforeEnd = edit.end
            val afterStart = beforeStart + delta
            val afterEnd = afterStart + edit.replacementLength
            if (afterEnd <= afterOffset) {
                delta += edit.replacementLength - (beforeEnd - beforeStart)
            } else if (afterStart < afterOffset) {
                if (edit.replacementLength <= 0) return beforeStart.coerceIn(0, beforeLength)
                val beforeLen = beforeEnd - beforeStart
                val rel = ((afterOffset - afterStart).toLong() * beforeLen.toLong()) / edit.replacementLength.toLong()
                return (beforeStart + rel.toInt()).coerceIn(0, beforeLength)
            } else {
                break
            }
        }
        return (afterOffset - delta).coerceIn(0, beforeLength)
    }

    /**
     * Keeps the translator's surface when it is a valid form of the term
     * (inflection, observed variant, same morphology cluster); otherwise the
     * preferred translation replaces it.
     */
    private fun resolveSurface(
        rawSurface: String,
        span: TranslatedTermSpan,
        entry: EffectiveGlossaryEntry?,
        targetLang: String,
        isSentenceStart: Boolean,
    ): String {
        if (entry == null) return rawSurface
        val targetValue = entry.translation?.takeIf { it.isNotBlank() } ?: return rawSurface
        if (rawSurface == targetValue) return rawSurface
        // The block kept the untranslated source name: substitute the saved
        // translation as-is instead of asking the inflection rules.
        if (isSourceLeftoverSurface(rawSurface, entry)) {
            return alignInitialCase(targetValue, rawSurface, isSentenceStart)
        }

        // The text says exactly what the model wrote; re-spelling it as the
        // dictionary form would undo the translation.
        if (entry.observedVariants.any { it.equals(rawSurface, ignoreCase = true) }) {
            return rawSurface
        }

        val targetCluster = MorphologyCluster.voteGroupKey(targetValue, targetLang)
        val rawCluster = MorphologyCluster.voteGroupKey(span.surfaceAtTranslation, targetLang)
        if (targetCluster.isNotBlank() && (rawCluster == targetCluster || rawCluster in targetVariantKeys(entry, targetLang))) {
            return rawSurface
        }
        if (matchesTargetVariant(entry, rawSurface, targetLang) ||
            InflectionRules.isValidInflectedSurface(targetValue, rawSurface, targetLang)
        ) {
            return rawSurface
        }
        return alignInitialCase(targetValue, rawSurface, isSentenceStart)
    }

    /** The surface is the untranslated original, not a form of the translation. */
    private fun isSourceLeftoverSurface(rawSurface: String, entry: EffectiveGlossaryEntry): Boolean {
        val source = sanitizeTermText(entry.canonicalOriginal)
        return source.isNotEmpty() && rawSurface.equals(source, ignoreCase = true)
    }

    private fun matchesTargetVariant(
        entry: EffectiveGlossaryEntry,
        rawSurface: String,
        targetLang: String,
    ): Boolean = entry.targetVariants.any {
        InflectionRules.isValidInflectedSurface(it, rawSurface, targetLang)
    }

    private fun targetVariantKeys(entry: EffectiveGlossaryEntry, targetLang: String): Set<String> =
        entry.targetVariants
            .map { MorphologyCluster.voteGroupKey(it, targetLang) }
            .filter { it.isNotBlank() }
            .toSet()

    private fun alignInitialCase(
        glossaryValue: String,
        rawSurface: String,
        isSentenceStart: Boolean,
    ): String {
        if (glossaryValue.isEmpty() || rawSurface.isEmpty()) return glossaryValue
        // Do not alter mixed-case brand/proper terms such as "iPhone".
        val hasMixedInnerCaps = glossaryValue.drop(1).any { it.isUpperCase() } &&
            glossaryValue.first().isLowerCase()
        if (hasMixedInnerCaps) return glossaryValue

        val firstGlossary = glossaryValue[0]
        val firstRaw = rawSurface[0]
        return if ((isSentenceStart || firstRaw.isUpperCase()) && firstGlossary.isLowerCase()) {
            firstGlossary.uppercaseChar() + glossaryValue.substring(1)
        } else {
            glossaryValue
        }
    }

    private fun isSentenceStart(preceding: CharSequence): Boolean {
        var idx = preceding.length - 1
        while (idx >= 0 && preceding[idx].isWhitespace()) idx--
        if (idx < 0) return true
        return preceding[idx] in charArrayOf('.', '!', '?', '…', '\n')
    }

    /** A span is only clickable when its term still has a target translation. */
    private fun isClickable(entry: EffectiveGlossaryEntry): Boolean =
        !entry.translation.isNullOrBlank()
}

private val InflectedTargets: Set<String> = InflectionRules.InflectedLanguages
private const val MinVariantSimilarity = 0.8
private const val MaxEndingLength = 3
private const val MinSourceSurfaceLength = 2
private const val MinLoneWordSourceLength = 3
