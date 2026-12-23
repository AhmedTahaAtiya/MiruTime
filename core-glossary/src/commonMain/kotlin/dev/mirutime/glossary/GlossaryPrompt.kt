package dev.mirutime.glossary

/**
 * Soft glossary appendix for LLM prompts: preferred target-language renderings
 * for the terms that occur in the chapter. It hints instead of prescribing, so
 * the model keeps natural inflection and fluent phrasing.
 */
object SoftGlossaryPrompt {
    const val MAX_TERMS: Int = 32

    private const val INSTRUCTIONS: String =
        "The glossary below lists preferred target-language renderings for terms that occur in this chapter.\n" +
            "Use each rendering when the corresponding source term appears, and inflect it naturally for its grammatical role in the sentence.\n" +
            "Prefer natural, fluent phrasing over a literal or forced insertion; if a term cannot fit grammatically, translate the concept faithfully instead.\n" +
            "A glossary gender is the character's own gender, distinct from the grammatical gender of the source-language word, and must drive pronouns and verb/adjective agreement in the target language. Use a given gender as authoritative; determine a character's gender from the text only when the source provides clear contextual evidence, and do not invent gender information when uncertain."

    /**
     * Terms matched in [blocks], in first appearance order, distinct by uid,
     * with a non-blank translation, capped at [maxTerms].
     */
    fun relevantEntries(
        blocks: Iterable<String>,
        matcher: AhoCorasickMatcher,
        maxTerms: Int = MAX_TERMS,
    ): List<EffectiveGlossaryEntry> {
        val limit = maxTerms.coerceAtLeast(0)
        if (limit == 0) return emptyList()
        val seen = HashSet<String>()
        val entries = ArrayList<EffectiveGlossaryEntry>()
        for (block in blocks) {
            for (match in matcher.findMatches(block)) {
                val entry = match.entry
                if (entry.translation.isNullOrBlank()) continue
                if (!seen.add(entry.termUid)) continue
                entries += entry
                if (entries.size >= limit) return entries
            }
        }
        return entries
    }

    /** Empty string when there are no entries to hint. */
    fun build(entries: List<EffectiveGlossaryEntry>, maxTerms: Int = MAX_TERMS): String {
        val hints = entries
            .mapNotNull { entry ->
                val translation = entry.translation
                if (translation.isNullOrBlank()) null else entry to translation
            }
            .distinctBy { it.first.termUid }
            .take(maxTerms.coerceAtLeast(0))
        if (hints.isEmpty()) return ""
        return buildString {
            append(INSTRUCTIONS)
            append("\nGlossary: ")
            hints.forEachIndexed { index, (entry, translation) ->
                if (index > 0) append("; ")
                append(entry.canonicalOriginal)
                append('=')
                append(translation)
                genderBadge(entry.gender)?.let { append(" (").append(it).append(')') }
            }
        }
    }

    /** `m`/`f`/`n` lowercased for the hint; any other tag is passed through as written. */
    private fun genderBadge(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = value.lowercase()
        return if (lower == "m" || lower == "f" || lower == "n") lower else value
    }
}
