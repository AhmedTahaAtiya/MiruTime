package dev.mirutime.core.text

import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

// Where a cleanup rule is applied. `Both` is NoveLA's behaviour: the rule runs
// on the parsed original (also the translator's input) and on the translation.
@Serializable
enum class RegexRuleScope { Original, Translation, Both }

enum class RegexRuleTarget { Original, Translation }

// One user regex cleanup rule, global or per-novel.
// `wholeWords` wraps the pattern in a Unicode-aware \b…\b.
@Serializable
data class RegexRule(
    val id: Long,
    val pattern: String,
    val replacement: String,
    val description: String,
    val enabled: Boolean,
    val wholeWords: Boolean,
    val scope: RegexRuleScope = RegexRuleScope.Both,
)

fun RegexRule.appliesTo(target: RegexRuleTarget): Boolean = when (scope) {
    RegexRuleScope.Both -> true
    RegexRuleScope.Original -> target == RegexRuleTarget.Original
    RegexRuleScope.Translation -> target == RegexRuleTarget.Translation
}

// Pure regex helpers shared by the rules screen and its edit sheet.

// A term taken from the reader selection stays a literal: escape only the
// metacharacters, so a plain word reads as itself in the editor.
private val REGEX_META = Regex("""([\\.^$|?*+()\[\]{}])""")

fun literalPattern(term: String): String =
    term.replace(REGEX_META) { match -> "\\" + match.value }

/**
 * The rule a term selected in the reader seeds: literal, whole-word, and OFF
 * until it has a replacement — an enabled empty replacement deletes the term
 * from every chapter.
 */
fun termSeedRule(
    term: String,
    id: Long,
    applyTo: RegexRuleScope = RegexRuleScope.Both,
): RegexRule = RegexRule(
    id = id,
    pattern = literalPattern(term),
    replacement = "",
    description = "",
    enabled = false,
    wholeWords = true,
    scope = applyTo,
)

// Compile error text or null when the pattern is valid.
fun regexError(pattern: String): String? {
    if (pattern.isBlank()) return null
    return try {
        Regex(pattern)
        null
    } catch (e: Exception) {
        e.message?.lineSequence()?.firstOrNull()?.take(120) ?: e.toString()
    }
}

// Editing a rule on a loaded chapter recompiles the same pattern for every
// block and every translation emission. Cache the compiled Regex process-wide;
// `Regex`/`Pattern` are safe to share, a Matcher is created per replace call.
private const val COMPILED_CACHE_LIMIT = 512
private val NEVER_MATCH = Regex("(?!)")
private val plainCache = ConcurrentHashMap<String, Regex>()
private val wholeWordsCache = ConcurrentHashMap<String, Regex>()

// Whole-words wraps the pattern so it only matches between word boundaries.
// Lookarounds, not \b: \b is ASCII-only on desktop JVM (Android matches through
// ICU) and it refuses patterns that start or end with a non-word character
// ("Note:", "...", "***") because it needs a word/non-word transition.
// Same form as NoveLA's effectivePattern.
private const val WholeWordStart = "(?<![\\p{L}\\p{N}_])"
private const val WholeWordEnd = "(?![\\p{L}\\p{N}_])"

fun RegexRule.compiled(): Regex? {
    val cache = if (wholeWords) wholeWordsCache else plainCache
    val compiled = cache[pattern] ?: run {
        val regex = try {
            Regex(
                if (wholeWords) "$WholeWordStart(?:$pattern)$WholeWordEnd" else pattern,
            )
        } catch (_: Exception) {
            NEVER_MATCH
        }
        if (cache.size >= COMPILED_CACHE_LIMIT) cache.clear()
        cache[pattern] = regex
        regex
    }
    return compiled.takeUnless { it === NEVER_MATCH }
}

internal fun clearCompiledRuleCache() {
    plainCache.clear()
    wholeWordsCache.clear()
}

data class RegexTextEdit(
    val start: Int,
    val end: Int,
    val replacementLength: Int,
)

data class RegexRuleStepResult(
    val text: String,
    val edits: List<RegexTextEdit>,
)

// Applies the ENABLED rules in order. A rule that fails to compile is skipped
// (it never breaks the text).
fun applyRules(rules: List<RegexRule>, text: String): String = applyFiltered(rules, text)

// Applies only the ENABLED rules that target this stage (original / translation).
fun applyRulesFor(rules: List<RegexRule>, text: String, target: RegexRuleTarget): String =
    applyFiltered(rules, text) { it.appliesTo(target) }

/**
 * Applies matching enabled rules sequentially while recording exact character
 * replacement segments per active pass so external term spans and offset maps
 * stay aligned with the cleaned text.
 */
fun applyRulesForWithSteps(
    rules: List<RegexRule>,
    text: String,
    target: RegexRuleTarget,
): List<RegexRuleStepResult> {
    val active = rules.filter { it.enabled && it.pattern.isNotBlank() && it.appliesTo(target) }
    if (active.isEmpty() || text.isEmpty()) return emptyList()
    val steps = ArrayList<RegexRuleStepResult>(active.size)
    var acc = text
    for (rule in active) {
        val regex = rule.compiled() ?: continue
        try {
            val matcher = regex.toPattern().matcher(acc)
            if (!matcher.find()) continue
            val edits = ArrayList<RegexTextEdit>()
            val sb = StringBuffer(acc.length)
            var lastAppendPos = 0
            do {
                val mStart = matcher.start()
                val mEnd = matcher.end()
                sb.append(acc, lastAppendPos, mStart)
                val repSb = StringBuffer()
                matcher.appendReplacement(repSb, rule.replacement)
                // appendReplacement prepends everything since previous matcher cursor;
                // compute replacement-only length by re-slicing after the gap `(mStart - lastAppendPos)`.
                val gapLen = mStart - lastAppendPos
                val repLen = (repSb.length - gapLen).coerceAtLeast(0)
                sb.append(repSb, gapLen, repSb.length)
                edits += RegexTextEdit(start = mStart, end = mEnd, replacementLength = repLen)
                lastAppendPos = mEnd
            } while (matcher.find())
            if (lastAppendPos < acc.length) {
                sb.append(acc, lastAppendPos, acc.length)
            }
            if (edits.isNotEmpty()) {
                val nextText = sb.toString()
                acc = nextText
                steps += RegexRuleStepResult(text = nextText, edits = edits)
            }
        } catch (_: Exception) {
            // Preserve previous acc on malformed replacement group references.
        }
    }
    return steps
}

private inline fun applyFiltered(
    rules: List<RegexRule>,
    text: String,
    predicate: (RegexRule) -> Boolean = { true },
): String =
    rules.filter { it.enabled && it.pattern.isNotBlank() && predicate(it) }
        .fold(text) { acc, rule ->
            val regex = rule.compiled()
            if (regex == null) acc else try {
                regex.replace(acc, rule.replacement)
            } catch (e: Exception) {
                acc
            }
        }
