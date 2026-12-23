package dev.mirutime.glossary

/** One resolved non-overlapping pattern match inside source text. */
data class TermMatch(
    val start: Int,
    val end: Int,
    val matchedText: String,
    val entry: EffectiveGlossaryEntry,
)

/**
 * Multi-pattern Aho-Corasick matcher supporting 3,000-10,000+ glossary terms
 * in O(text.length + matches) time with longest non-overlapping match
 * selection and script-aware word boundary checks.
 */
class AhoCorasickMatcher private constructor(
    private val nodes: List<Node>,
    private val patterns: List<PatternRecord>,
    /** Stems are matched even when the text continues a word (`Медуз` + `ы`). */
    private val allowLetterTail: Boolean = false,
) {
    private class Node {
        val children = HashMap<Char, Int>(4)
        var fail: Int = 0
        var outputs: MutableList<Int>? = null
    }

    private data class PatternRecord(
        val original: String,
        val length: Int,
        val caseSensitive: Boolean,
        val entry: EffectiveGlossaryEntry,
    )

    fun findMatches(text: String): List<TermMatch> {
        if (text.isEmpty() || patterns.isEmpty()) return emptyList()
        val candidates = ArrayList<TermMatch>()
        var state = 0

        for (i in text.indices) {
            val ch = text[i].lowercaseChar()
            while (state != 0 && !nodes[state].children.containsKey(ch)) {
                state = nodes[state].fail
            }
            state = nodes[state].children[ch] ?: 0
            val outputs = nodes[state].outputs ?: continue

            for (patternIdx in outputs) {
                val pattern = patterns[patternIdx]
                val end = i + 1
                val start = end - pattern.length
                if (start < 0) continue

                if (pattern.caseSensitive && !matchesExactCase(text, start, pattern.original)) {
                    continue
                }
                if (!hasValidBoundaries(text, start, end)) {
                    continue
                }
                candidates += TermMatch(
                    start = start,
                    end = end,
                    matchedText = text.substring(start, end),
                    entry = pattern.entry,
                )
            }
        }

        if (candidates.size <= 1) return candidates
        return selectLongestNonOverlapping(candidates)
    }

    private fun matchesExactCase(text: String, start: Int, expected: String): Boolean {
        if (start + expected.length > text.length) return false
        for (k in expected.indices) {
            if (text[start + k] != expected[k]) return false
        }
        return true
    }

    private fun hasValidBoundaries(text: String, start: Int, end: Int): Boolean {
        val firstChar = text[start]
        val lastChar = text[end - 1]
        if (start > 0 && !firstChar.isCjkLike()) {
            val prev = text[start - 1]
            if (!prev.isCjkLike() && prev.isWordChar() && firstChar.isWordChar()) {
                return false
            }
        }
        if (!allowLetterTail && end < text.length && !lastChar.isCjkLike()) {
            val next = text[end]
            if (!next.isCjkLike() && next.isWordChar() && lastChar.isWordChar()) {
                return false
            }
        }
        return true
    }

    private fun selectLongestNonOverlapping(candidates: List<TermMatch>): List<TermMatch> {
        // Priority: earliest start? No: longest match wins even if a shorter match
        // starts earlier or overlaps inside it (e.g. "Spirit Core" over "Core"),
        // then higher layer priority, then earlier start.
        val sorted = candidates.sortedWith(
            compareByDescending<TermMatch> { it.end - it.start }
                .thenBy { it.entry.effectiveRank }
                .thenBy { it.start },
        )
        val accepted = ArrayList<TermMatch>(sorted.size)
        for (candidate in sorted) {
            val overlaps = accepted.any { existing ->
                candidate.start < existing.end && candidate.end > existing.start
            }
            if (!overlaps) {
                accepted += candidate
            }
        }
        accepted.sortBy { it.start }
        return accepted
    }

    companion object {
        fun compile(
            entries: Iterable<EffectiveGlossaryEntry>,
            allowLetterTail: Boolean = false,
        ): AhoCorasickMatcher {
            val root = Node()
            val nodes = ArrayList<Node>(256)
            nodes += root
            val patterns = ArrayList<PatternRecord>()

            for (entry in entries) {
                val phrases = buildList {
                    val main = sanitizeTermText(entry.canonicalOriginal)
                    if (main.isNotEmpty()) add(main)
                    entry.variants.forEach { variant ->
                        val clean = sanitizeTermText(variant)
                        if (clean.isNotEmpty() && clean != main) add(clean)
                    }
                }
                for (phrase in phrases) {
                    val patternIdx = patterns.size
                    patterns += PatternRecord(
                        original = phrase,
                        length = phrase.length,
                        caseSensitive = entry.caseSensitive,
                        entry = entry,
                    )
                    var curr = 0
                    for (rawChar in phrase) {
                        val ch = rawChar.lowercaseChar()
                        val next = nodes[curr].children[ch]
                        if (next != null) {
                            curr = next
                        } else {
                            val newIdx = nodes.size
                            nodes += Node()
                            nodes[curr].children[ch] = newIdx
                            curr = newIdx
                        }
                    }
                    val list = nodes[curr].outputs ?: ArrayList<Int>(1).also { nodes[curr].outputs = it }
                    list += patternIdx
                }
            }

            // Build failure links via BFS using index queue to stay allocation-light.
            val queue = ArrayDeque<Int>()
            for ((_, childIdx) in nodes[0].children) {
                nodes[childIdx].fail = 0
                queue.addLast(childIdx)
            }
            while (queue.isNotEmpty()) {
                val curr = queue.removeFirst()
                val currFail = nodes[curr].fail
                for ((ch, next) in nodes[curr].children) {
                    var f = currFail
                    while (f != 0 && !nodes[f].children.containsKey(ch)) {
                        f = nodes[f].fail
                    }
                    val failTarget = nodes[f].children[ch] ?: 0
                    nodes[next].fail = failTarget
                    val inherited = nodes[failTarget].outputs
                    if (!inherited.isNullOrEmpty()) {
                        val dest = nodes[next].outputs ?: ArrayList<Int>(inherited.size).also {
                            nodes[next].outputs = it
                        }
                        dest += inherited
                    }
                    queue.addLast(next)
                }
            }

            return AhoCorasickMatcher(nodes, patterns, allowLetterTail)
        }
    }
}

/**
 * Bounded thread-safe LRU cache of compiled [AhoCorasickMatcher] instances for
 * the active books, keyed by `(bookId, targetLanguage, revision)`.
 */
class GlossaryAutomatonCache(
    private val maxEntries: Int = 3,
) {
    private data class Key(
        val bookId: Long,
        val targetLanguage: String,
        val revision: Long,
    )

    private val lock = GlossaryCacheLock()
    private val entries = LinkedHashMap<Key, AhoCorasickMatcher>()

    fun getOrCompile(snapshot: EffectiveGlossarySnapshot): AhoCorasickMatcher {
        val key = Key(
            bookId = snapshot.bookId,
            targetLanguage = normalizeLanguageTag(snapshot.targetLanguage),
            revision = snapshot.revision,
        )
        lock.withLock {
            entries[key]?.let { existing ->
                entries.remove(key)
                entries[key] = existing
                existing
            }
        }?.let { return it }
        val compiled = AhoCorasickMatcher.compile(snapshot.translatedEntries())
        return lock.withLock {
            entries[key]?.let { raced ->
                entries.remove(key)
                entries[key] = raced
                return@withLock raced
            }
            entries[key] = compiled
            while (entries.size > maxEntries.coerceAtLeast(1)) {
                val eldest = entries.keys.firstOrNull() ?: break
                entries.remove(eldest)
            }
            compiled
        }
    }

    fun invalidateBook(bookId: Long) {
        lock.withLock {
            val iter = entries.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().bookId == bookId) iter.remove()
            }
        }
    }

    fun clear() = lock.withLock { entries.clear() }
}
