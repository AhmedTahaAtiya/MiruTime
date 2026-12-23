package dev.mirutime.glossary

data class ExtractedCandidate(
    val canonicalOriginal: String,
    val normalizedOriginal: String,
    val caseSensitive: Boolean,
    val wordCount: Int,
    val count: Int,
    val midSentenceCount: Int,
    val sampleSnippet: String,
    val category: TermCategory? = null,
)

/**
 * Extracts recurring domain terminology candidates from original chapter blocks
 * (Latin/Cyrillic TitleCase & proper nouns + CJK bracketed/Katakana/n-gram
 * terms) with hygiene filters against sentence-start noise and German nouns.
 */
object CandidateExtractor {
    private val Connectors = setOf("of", "the", "de", "la", "le", "du", "von", "van", "al", "el")
    private val StopWords = setOf(
        "i", "he", "she", "it", "we", "they", "you", "his", "her", "its", "their", "our", "your",
        "the", "a", "an", "and", "or", "but", "if", "when", "while", "after", "before", "then",
        "however", "therefore", "moreover", "meanwhile", "suddenly", "finally", "actually",
        "indeed", "perhaps", "maybe", "really", "just", "only", "still", "even", "also",
        "chapter", "volume", "book", "part", "prologue", "epilogue", "note", "translator",
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        "january", "february", "march", "april", "may", "june", "july", "august",
        "september", "october", "november", "december",
        "он", "она", "оно", "они", "мы", "вы", "его", "её", "их", "это", "что", "как", "когда",
        "глава", "том", "часть", "пролог", "эпилог", "однако", "затем", "вдруг", "наконец",
    )
    private val ChapterHeaderRegex = Regex("^(?:Chapter|Ch\\.?|Vol\\.?|Volume|Глава|Том)\\s+\\d+$", RegexOption.IGNORE_CASE)
    private val UrlRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val CjkBracketRegex = Regex("[「『《【]([^「『《】」』》]{2,18})[」』》】]")
    private val KatakanaRegex = Regex("[\\u30A0-\\u30FFー]{3,16}")
    private val WordTokenRegex = Regex("[\\p{L}\\p{N}'’-]+")

    fun extractFromBlocks(
        blocks: List<String>,
        sourceLanguage: String? = null,
    ): List<ExtractedCandidate> {
        if (blocks.isEmpty()) return emptyList()
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        val accum = LinkedHashMap<String, MutableCandidate>()

        for (rawBlock in blocks) {
            val block = UrlRegex.replace(rawBlock, " ")
            if (block.isBlank()) continue
            val hasCjk = block.any { it.isCjkLike() }
            if (hasCjk) {
                extractCjkFromBlock(block, lang, accum)
            } else {
                extractAlphabeticFromBlock(block, lang, accum)
            }
        }

        return accum.values
            .filterNot { isMostlyCommonWord(it, blocks) }
            .map {
            ExtractedCandidate(
                canonicalOriginal = it.canonicalOriginal,
                normalizedOriginal = it.normalizedOriginal,
                caseSensitive = it.caseSensitive,
                wordCount = it.wordCount,
                count = it.count,
                midSentenceCount = it.midSentenceCount,
                sampleSnippet = it.sampleSnippet,
                category = it.category,
            )
        }
    }

    fun seedFromMetadata(
        title: String,
        description: String,
        sourceLanguage: String? = null,
    ): List<ExtractedCandidate> = extractFromBlocks(
        blocks = listOf(title, description).filter { it.isNotBlank() },
        sourceLanguage = sourceLanguage,
    ).filter { it.wordCount >= 2 || it.midSentenceCount > 0 || it.canonicalOriginal.any { c -> c.isCjkLike() } }

    /**
     * Evaluates whether accumulated evidence across all stored original chapters
     * warrants promoting a `CANDIDATE` into `OBSERVING` (eligible for the glossary).
     */
    fun shouldPromoteToObserving(
        totalOccurrences: Int,
        chapterCount: Int,
        midSentenceCount: Int,
        wordCount: Int,
        sourceLanguage: String?,
        isCjk: Boolean = false,
        category: TermCategory? = null,
        canonicalLength: Int = 0,
    ): Boolean {
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        if (chapterCount < 3 || totalOccurrences < 5) return false
        if (isCjk) {
            // A CJK term has to recur across the book, not just inside one chapter:
            // a name in ten chapters, or a phrase in ten, is a term; a passing word
            // is not. Shape decides only between candidates that already qualify.
            if (chapterCount < MinCjkChapters || totalOccurrences < MinCjkOccurrences) return false
            return category != null || canonicalLength in 2..4
        }
        if (wordCount >= 2) {
            return midSentenceCount >= 2 || totalOccurrences >= 6
        }
        // German capitalizes all nouns; never auto-promote unverified single-word German terms.
        if (lang == "de") return false
        return midSentenceCount >= 3 && (midSentenceCount.toDouble() / totalOccurrences.toDouble()) >= 0.40
    }

    /** CJK has no case or spaces, so recurrence is the only cheap evidence. */
    private const val MinCjkChapters = 10
    private const val MinCjkOccurrences = 10

    private fun extractAlphabeticFromBlock(
        block: String,
        lang: String,
        accum: MutableMap<String, MutableCandidate>,
    ) {
        val tokens = WordTokenRegex.findAll(block).toList()
        if (tokens.isEmpty()) return

        var i = 0
        while (i < tokens.size) {
            val match = tokens[i]
            val word = match.value
            if (!isCapitalizedWord(word)) {
                i++
                continue
            }

            // Try multi-word TitleCase sequence (2..4 core capitalized words + optional connector).
            var endIdx = i
            var capCount = 1
            var j = i + 1
            while (j < tokens.size && capCount < 4) {
                val gap = block.substring(tokens[j - 1].range.last + 1, tokens[j].range.first)
                if (gap.any { it !in charArrayOf(' ', '\t', '-', '–') } || gap.isEmpty()) break
                val nextWord = tokens[j].value
                if (isCapitalizedWord(nextWord)) {
                    endIdx = j
                    capCount++
                    j++
                } else if (nextWord.lowercase() in Connectors && j + 1 < tokens.size) {
                    val afterGap = block.substring(tokens[j].range.last + 1, tokens[j + 1].range.first)
                    if (afterGap.isNotEmpty() && afterGap.all { it == ' ' } && isCapitalizedWord(tokens[j + 1].value)) {
                        endIdx = j + 1
                        capCount++
                        j += 2
                    } else {
                        break
                    }
                } else {
                    break
                }
            }

            val startChar = tokens[i].range.first
            val endChar = tokens[endIdx].range.last + 1
            val phrase = stripPossessive(sanitizeTermText(block.substring(startChar, endChar)))
            val isMidSentence = isMidSentenceOffset(block, startChar)

            if (capCount >= 2) {
                if (isAcceptablePhrase(phrase, wordCount = capCount)) {
                    record(
                        accum = accum,
                        phrase = phrase,
                        caseSensitive = false,
                        wordCount = capCount,
                        midSentence = isMidSentence,
                        snippet = snippetFor(block, startChar, endChar),
                    )
                }
                i = endIdx + 1
                continue
            }

            // Single capitalized word: only extract when mid-sentence (never solely sentence-initial)
            // and never auto-extract single German nouns.
            if (lang != "de" && isMidSentence && isAcceptableSingleWord(phrase)) {
                val shortAmbiguous = phrase.length <= 5
                record(
                    accum = accum,
                    phrase = phrase,
                    caseSensitive = shortAmbiguous,
                    wordCount = 1,
                    midSentence = true,
                    snippet = snippetFor(block, startChar, endChar),
                )
            }
            i++
        }
    }

    private fun extractCjkFromBlock(
        block: String,
        lang: String,
        accum: MutableMap<String, MutableCandidate>,
    ) {
        for (m in CjkBracketRegex.findAll(block)) {
            val inner = sanitizeTermText(m.groupValues[1])
            if (inner.length in 2..16 && inner.any { it.isCjkLike() } && !CjkTermFilter.isStopWord(inner, lang)) {
                record(
                    accum = accum,
                    phrase = inner,
                    caseSensitive = false,
                    wordCount = 1,
                    midSentence = true,
                    snippet = snippetFor(block, m.range.first, m.range.last + 1),
                    category = CjkTermFilter.categoryOf(inner, lang),
                )
            }
        }
        for (m in KatakanaRegex.findAll(block)) {
            val word = sanitizeTermText(m.value)
            if (word.length >= 3 && !CjkTermFilter.isStopWord(word, lang)) {
                record(
                    accum = accum,
                    phrase = word,
                    caseSensitive = false,
                    wordCount = 1,
                    midSentence = true,
                    snippet = snippetFor(block, m.range.first, m.range.last + 1),
                    category = CjkTermFilter.categoryOf(word, lang),
                )
            }
        }
        // Mixed Han+Katakana compounds such as `冒険者ギルド` / `レイセヘル王国`
        // are not produced by either single-script pass above.
        val mixedRuns = Regex("[\\u4E00-\\u9FFF\\u30A0-\\u30FFー]{2,}").findAll(block)
        for (run in mixedRuns) {
            val value = run.value
            val hasHan = value.any { it in '\u4E00'..'\u9FFF' }
            val hasKana = value.any { it in '\u30A0'..'\u30FF' }
            if (!hasHan || !hasKana) continue
            for (len in 2..minOf(8, value.length)) {
                for (offset in 0..(value.length - len)) {
                    val sub = value.substring(offset, offset + len)
                    if (CjkTermFilter.isStopWord(sub, lang)) continue
                    val category = CjkTermFilter.categoryOf(sub, lang) ?: continue
                    record(
                        accum = accum,
                        phrase = sub,
                        caseSensitive = false,
                        wordCount = 1,
                        midSentence = true,
                        snippet = snippetFor(block, run.range.first + offset, run.range.first + offset + len),
                        category = category,
                    )
                }
            }
        }
        // Only maximal repeated Han substrings survive: a fragment such as
        // `ネット` / `スーパー` is dropped when the longer `ネットスーパー` already
        // explains most of its occurrences inside the same block.
        val hanRuns = Regex("[\\u4E00-\\u9FFF]{2,}").findAll(block)
        val localCounts = LinkedHashMap<String, MutableList<IntRange>>()
        for (run in hanRuns) {
            val s = run.value
            for (len in 2..minOf(8, s.length)) {
                for (offset in 0..(s.length - len)) {
                    val sub = s.substring(offset, offset + len)
                    if (CjkTermFilter.isStopWord(sub, lang)) continue
                    val absStart = run.range.first + offset
                    localCounts.getOrPut(sub) { ArrayList(2) } += absStart until (absStart + len)
                }
            }
        }
        val drop = HashSet<String>()
        for ((longer, longerRanges) in localCounts) {
            if (longer.length < 3) continue
            for (len in 2 until longer.length) {
                for (offset in 0..(longer.length - len)) {
                    val sub = longer.substring(offset, offset + len)
                    val subRanges = localCounts[sub] ?: continue
                    if (subRanges.size >= 2 && longerRanges.size >= 0.8 * subRanges.size) drop += sub
                }
            }
        }
        for ((sub, ranges) in localCounts) {
            if (sub in drop) continue
            val category = CjkTermFilter.categoryOf(sub, lang) ?: continue
            for (r in ranges) {
                record(
                    accum = accum,
                    phrase = sub,
                    caseSensitive = false,
                    wordCount = 1,
                    midSentence = true,
                    snippet = snippetFor(block, r.first, r.last + 1),
                    category = category,
                )
            }
        }
    }

    private fun record(
        accum: MutableMap<String, MutableCandidate>,
        phrase: String,
        caseSensitive: Boolean,
        wordCount: Int,
        midSentence: Boolean,
        snippet: String,
        category: TermCategory? = null,
    ) {
        val norm = normalizePhrase(phrase, caseSensitive)
        if (norm.isEmpty()) return
        val key = "$caseSensitive\u0000$norm"
        val entry = accum.getOrPut(key) {
            MutableCandidate(
                canonicalOriginal = phrase,
                normalizedOriginal = norm,
                caseSensitive = caseSensitive,
                wordCount = wordCount,
                sampleSnippet = snippet,
                category = category,
            )
        }
        entry.count++
        if (midSentence) entry.midSentenceCount++
    }

    private val PossessiveSuffix = Regex("['’ʼ]s$", RegexOption.IGNORE_CASE)

    /** `Cao Xing's` and `Cao Xing` are one term. */
    private fun stripPossessive(phrase: String): String {
        val stripped = PossessiveSuffix.replace(phrase, "")
        return if (stripped.length >= 2) stripped else phrase
    }

    /**
     * A capitalized phrase that appears lowercase at least as often is an ordinary
     * word (`Territory` vs `territory`), not terminology.
     */
    private fun isMostlyCommonWord(candidate: MutableCandidate, blocks: List<String>): Boolean {
        val phrase = candidate.canonicalOriginal
        if (candidate.caseSensitive || phrase.any { it.isCjkLike() }) return false
        val lower = phrase.lowercase()
        if (lower == phrase) return false
        var lowerCount = 0
        for (block in blocks) {
            var from = 0
            while (true) {
                val at = block.indexOf(lower, from)
                if (at < 0) break
                val before = if (at > 0) block[at - 1] else ' '
                val afterIdx = at + lower.length
                val after = if (afterIdx < block.length) block[afterIdx] else ' '
                if (!before.isLetter() && !after.isLetter()) lowerCount++
                from = at + lower.length
            }
        }
        return lowerCount >= candidate.count
    }

    private fun isCapitalizedWord(word: String): Boolean {
        if (word.length < 2) return false
        val first = word[0]
        if (!first.isLetter() || !first.isUpperCase()) return false
        // Skip ALL-CAPS shouting longer than 1 word unless short acronym? Keep single words with at least one lowercase or >=3.
        return word.any { it.isLowerCase() } || word.length in 2..5
    }

    private fun isMidSentenceOffset(block: String, start: Int): Boolean {
        var idx = start - 1
        while (idx >= 0 && block[idx].isWhitespace()) idx--
        if (idx < 0) return false
        val prev = block[idx]
        return prev !in charArrayOf('.', '!', '?', '…', ':', '—', '–', '"', '«', '“', '「', '『')
    }

    private fun isAcceptableSingleWord(phrase: String): Boolean {
        if (phrase.length < 3) return false
        if (phrase.all { it.isDigit() }) return false
        if (phrase.lowercase() in StopWords) return false
        return !ChapterHeaderRegex.matches(phrase)
    }

    private fun isAcceptablePhrase(phrase: String, wordCount: Int): Boolean {
        if (phrase.length < 4 || phrase.length > 64) return false
        if (ChapterHeaderRegex.matches(phrase)) return false
        val words = phrase.split(' ')
        if (words.size == wordCount && words.all { it.lowercase() in StopWords }) return false
        return true
    }

    private fun snippetFor(block: String, start: Int, end: Int): String {
        val from = (start - 32).coerceAtLeast(0)
        val to = (end + 32).coerceAtMost(block.length)
        return sanitizeTermText(block.substring(from, to))
    }

    private class MutableCandidate(
        val canonicalOriginal: String,
        val normalizedOriginal: String,
        val caseSensitive: Boolean,
        val wordCount: Int,
        var count: Int = 0,
        var midSentenceCount: Int = 0,
        val sampleSnippet: String,
        val category: TermCategory? = null,
    )
}
