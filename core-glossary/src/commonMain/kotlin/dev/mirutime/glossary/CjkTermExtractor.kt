package dev.mirutime.glossary

/**
 * Frequency-first CJK term extractor.
 *
 * A term is a word or phrase that this chapter keeps using; category regexes
 * are only a display hint and never decide whether something is a term. Three
 * cheap statistics do the filtering:
 *
 * - recurrence: the phrase must appear several times in one chapter;
 * - word boundaries: candidates are built from adjacent segmented tokens, so a
 *   phrase never spans a verb or a particle;
 * - dominance: a phrase that is just a frequent term with extra characters
 *   glued on (`陈墨干` next to `陈墨`) is dropped.
 */
class CjkTermExtractor(
    private val segmenter: TermSegmenter = RegexTermSegmenter,
) {
    fun extractFromBlocks(
        blocks: List<String>,
        sourceLanguage: String? = null,
    ): List<ExtractedCandidate> {
        if (blocks.isEmpty()) return emptyList()
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        val counts = HashMap<String, Int>()
        val snippets = HashMap<String, String>()
        val categories = HashMap<String, TermCategory>()
        for (block in blocks) {
            if (block.isBlank() || !block.any { it.isCjkLike() }) continue
            val tokens = segmenter.tokenize(block, lang)
            for (token in tokens) {
                if (token.text.length == 1) counts[token.text] = (counts[token.text] ?: 0) + 1
            }
            for (run in runs(tokens, lang)) {
                for (start in run.indices) {
                    var joined = ""
                    var end = run[start].end
                    for (endIndex in start until minOf(start + 6, run.size)) {
                        val token = run[endIndex]
                        if (endIndex > start && !block.substring(end, token.start).all { it.isWhitespace() }) break
                        joined += token.text
                        end = token.end
                        if (joined.length > 10) break
                        counts[joined] = (counts[joined] ?: 0) + 1
                        if (joined.length >= 2) {
                            snippets.getOrPut(joined) { snippetFor(block, run[start].start, end) }
                            categories.getOrPut(joined) {
                                CjkTermFilter.categoryOf(joined, lang) ?: TermCategory.OTHER
                            }
                        }
                    }
                }
            }
        }
        val accepted = counts.filter { (text, count) ->
            if (text.length < 2 || !CjkTermFilter.isViable(text, lang)) return@filter false
            // Closed vocabulary (ranks, techniques) is a term at first mention;
            // everything else has to earn it by repetition.
            CjkTermFilter.isKnownTerm(text, lang) ||
                (count >= minOccurrences(text.length) &&
                    (startsWithKnownTerm(text, lang) || !dominatedByPart(text, count, counts)))
        }
        // Keep the longest term when a shorter candidate is merely a suffix of
        // a more frequent compound (`山脉` vs `魔兽山脉`).
        val maximal = accepted.filter { (text, count) ->
            if (CjkTermFilter.isKnownTerm(text, lang)) return@filter true
            accepted.none { (other, otherCount) ->
                other !== text && other.length > text.length && text in other && otherCount >= 0.8 * count
            }
        }
        return maximal.map { (text, count) ->
            ExtractedCandidate(
                canonicalOriginal = text,
                normalizedOriginal = normalizePhrase(text, false),
                caseSensitive = false,
                wordCount = 1,
                count = count,
                midSentenceCount = count,
                sampleSnippet = snippets[text].orEmpty(),
                category = categories[text] ?: TermCategory.OTHER,
            )
        }
    }

    private fun runs(tokens: List<TermToken>, lang: String): List<List<TermToken>> {
        val runs = ArrayList<List<TermToken>>()
        var run = ArrayList<TermToken>()
        for (token in tokens) {
            val keep = isWordToken(token.text) &&
                (!CjkTermFilter.isStopWord(token.text, lang) || CjkTermFilter.isSuffixWord(token.text, lang))
            if (keep) {
                run += token
            } else if (run.isNotEmpty()) {
                runs += run
                run = ArrayList()
            }
        }
        if (run.isNotEmpty()) runs += run
        return runs
    }

    /**
     * A term must repeat inside one chapter; the book-wide frequency lives in
     * `totalOccurrences`. One hit per chapter is enough to keep a rare name.
     */
    private fun minOccurrences(length: Int): Int = 2

    /**
     * True when the phrase is explained by a more frequent *word* inside it:
     * `陈墨干` (2 hits) against `陈墨` (24 hits) is a segmentation accident.
     *
     * Single characters never count as the explaining part: every name whose
     * first character is common (`云棱` against `云`, `法犸` against `法`) would
     * otherwise be thrown away, which is exactly what went wrong before.
     */
    private fun dominatedByPart(text: String, count: Int, counts: Map<String, Int>): Boolean {
        for (split in 1 until text.length) {
            val left = text.substring(0, split)
            val right = text.substring(split)
            val part = maxOf(
                if (left.length >= 2) counts[left] ?: 0 else 0,
                if (right.length >= 2) counts[right] ?: 0 else 0,
            )
            if (part > count * 2) return true
        }
        return false
    }

    /** `斗宗体验卡` is a card built on the rank `斗宗`, not a glued fragment. */
    private fun startsWithKnownTerm(text: String, lang: String): Boolean =
        (1 until text.length).any { end -> CjkTermFilter.isKnownTerm(text.substring(0, end), lang) }

    private fun isWordToken(text: String): Boolean {
        if (text.isEmpty() || !text.all { it.isCjkLike() || it.isLetterOrDigit() }) return false
        if (text.length >= 2) return true
        // ICU may return one CJK character per token on Android builds without a
        // CJK dictionary; single Han/Katakana tokens are allowed inside a run.
        // Hiragana particles flush it, so Japanese grammar stays intact.
        return text[0].isCjkLike() && text[0] !in '\u3040'..'\u309F'
    }

    private fun snippetFor(block: String, start: Int, end: Int): String {
        val from = (start - 32).coerceAtLeast(0)
        val to = (end + 32).coerceAtMost(block.length)
        return sanitizeTermText(block.substring(from, to))
    }
}
