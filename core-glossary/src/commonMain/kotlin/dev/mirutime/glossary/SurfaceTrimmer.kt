package dev.mirutime.glossary

/**
 * Machine translators often pull neighbouring words into an anchor
 * (`⟦3:Cao Xing⟧` -> `У Цао Син`). The trimmer narrows such a surface to the
 * words that actually render the term, so variants and votes stay clean.
 */
object SurfaceTrimmer {
    private const val MIN_WINDOW_SIMILARITY = 0.6
    private val Word = Regex("\\S+")

    /**
     * Returns the range inside [inner] that should be treated as the term
     * surface, or `null` when [inner] is too long to be trusted (no vote).
     */
    fun trim(inner: String, knownTranslation: String?, sourceWordCount: Int): IntRange? {
        val tokens = Word.findAll(inner).toList()
        if (tokens.isEmpty()) return null
        val known = knownTranslation?.let { Word.findAll(it).map { m -> m.value }.toList() }.orEmpty()
        val expected = if (known.isNotEmpty()) known.size else sourceWordCount.coerceAtLeast(1)
        if (tokens.size <= expected) return edgeTrimmed(inner, 0, tokens.lastIndex, tokens)
        if (known.isNotEmpty()) {
            var bestStart = -1
            var bestScore = 0.0
            for (start in 0..tokens.size - known.size) {
                var score = 0.0
                for (i in known.indices) score += similarity(tokens[start + i].value, known[i])
                score /= known.size
                if (score > bestScore) {
                    bestScore = score
                    bestStart = start
                }
            }
            if (bestStart >= 0 && bestScore >= MIN_WINDOW_SIMILARITY) {
                return edgeTrimmed(inner, bestStart, bestStart + known.size - 1, tokens)
            }
        }
        return if (tokens.size <= expected + 1) edgeTrimmed(inner, 0, tokens.lastIndex, tokens) else null
    }

    /**
     * Finds non-overlapping places in [text] that render [knownTranslation],
     * tolerating inflection (`Цао Син` -> `Цао Сина`), for chapters translated
     * before the glossary existed.
     */
    fun findOccurrences(text: String, knownTranslation: String, minSimilarity: Double = 0.8): List<IntRange> {
        val known = Word.findAll(knownTranslation).map { it.value }.toList()
        if (known.isEmpty() || known.sumOf { w -> w.count { it.isLetterOrDigit() } } < 3) return emptyList()
        val tokens = Word.findAll(text).toList()
        val found = ArrayList<IntRange>()
        var i = 0
        while (i <= tokens.size - known.size) {
            var score = 0.0
            for (k in known.indices) score += similarity(tokens[i + k].value, known[k])
            if (score / known.size >= minSimilarity) {
                edgeTrimmed(text, i, i + known.size - 1, tokens)?.let { found += it }
                i += known.size
            } else {
                i++
            }
        }
        return found
    }

    private fun edgeTrimmed(inner: String, first: Int, last: Int, tokens: List<MatchResult>): IntRange? {
        var start = tokens[first].range.first
        var end = tokens[last].range.last
        while (start <= end && !inner[start].isLetterOrDigit()) start++
        while (end >= start && !inner[end].isLetterOrDigit()) end--
        return if (start <= end) start..end else null
    }

    private fun similarity(a: String, b: String): Double {
        val x = a.filter { it.isLetterOrDigit() }.lowercase()
        val y = b.filter { it.isLetterOrDigit() }.lowercase()
        if (x.isEmpty() || y.isEmpty()) return 0.0
        var common = 0
        while (common < x.length && common < y.length && x[common] == y[common]) common++
        return common.toDouble() / maxOf(x.length, y.length)
    }
}
