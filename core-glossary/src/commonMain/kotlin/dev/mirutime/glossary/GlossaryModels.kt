package dev.mirutime.glossary

import kotlinx.serialization.Serializable

enum class GlossaryScope {
    BOOK,
    GLOBAL,
}

enum class TermCategory {
    CHARACTER,
    PLACE,
    ORGANIZATION,
    RANK,
    ITEM,
    TECHNIQUE,
    CONCEPT,
    OTHER,
}

enum class ShowOriginalMode {
    OFF,
    FIRST_IN_CHAPTER,
    EVERY_OCCURRENCE,
}

enum class TranslationOrigin {
    USER,
    IMPORT,
    LLM,
}

/**
 * Term occurrence span persisted alongside a clean [translatedText] block in Room.
 * Offsets `[start, end)` address characters in the raw persisted `translatedText`.
 */
@Serializable
data class TranslatedTermSpan(
    val start: Int,
    val end: Int,
    val termUid: String,
    val surfaceAtTranslation: String,
)

/** Effective merged entry for one `(bookId, targetLanguage)` snapshot. */
data class EffectiveGlossaryEntry(
    val termUid: String,
    val glossaryUid: String,
    val scope: GlossaryScope,
    val layerPriority: Int,
    val canonicalOriginal: String,
    val variants: List<String>,
    val caseSensitive: Boolean,
    val category: TermCategory?,
    /** The character's own gender (`m`/`f`/`n` or a free-form tag), not the word's. */
    val gender: String? = null,
    val translation: String?,
    val note: String? = null,
    val origin: TranslationOrigin,
    /** Provider-observed target forms (inflections/transliterations). */
    val targetVariants: List<String> = emptyList(),
    /**
     * Surfaces an LLM actually wrote for this term. They are trusted more than
     * [targetVariants]: a machine-observed case form (`kota` for `kot`) is
     * correct by construction, while an aligner guess needs the similarity gate.
     */
    val observedVariants: List<String> = emptyList(),
) {
    /** Lower priority number wins when layers overlap. */
    val effectiveRank: Int
        get() = when {
            scope == GlossaryScope.BOOK && origin == TranslationOrigin.USER -> 0
            scope == GlossaryScope.BOOK -> 10
            origin == TranslationOrigin.USER -> 20
            else -> 100 + layerPriority.coerceAtLeast(0)
        }
}

/**
 * Immutable snapshot frozen before translating a chapter so concurrent glossary
 * edits in the reader cannot tear term matching mid-flight.
 */
data class EffectiveGlossarySnapshot(
    val bookId: Long,
    val sourceLanguage: String?,
    val targetLanguage: String,
    val revision: Long,
    val entries: List<EffectiveGlossaryEntry>,
) {
    val byUid: Map<String, EffectiveGlossaryEntry> = entries.associateBy { it.termUid }

    /** Entries with a translation for the requested target. */
    fun translatedEntries(): List<EffectiveGlossaryEntry> =
        entries.filter { !it.translation.isNullOrBlank() }
}

private val ZeroWidthRegex = Regex("[\u200B-\u200D\u2060\uFEFF]")
private val ControlAndNewlineRegex = Regex("[\\r\\n\\u0000-\\u001F\\u007F]+")
private val MultiSpaceRegex = Regex("\\s+")

/** Normalizes a language tag (e.g. `"ru_RU"` / `"RU"` -> `"ru-ru"` or `"ru"`). */
fun normalizeLanguageTag(raw: String?): String {
    val cleaned = raw.orEmpty()
        .trim()
        .replace('_', '-')
        .lowercase()
    if (cleaned.isEmpty()) return ""
    val parts = cleaned.split('-').filter { it.isNotBlank() }
    return parts.joinToString("-")
}

/**
 * Removes zero-width characters, line breaks and control characters from a
 * term or variant, collapsing whitespace to single spaces. Protects newline-
 * delimited MT transports such as Google Free.
 */
fun sanitizeTermText(raw: String): String {
    val noZeroWidth = ZeroWidthRegex.replace(raw, "")
    val noControls = ControlAndNewlineRegex.replace(noZeroWidth, " ")
    return MultiSpaceRegex.replace(noControls, " ").trim()
}

/** Normalizes a phrase for deduplication and matching keys. */
fun normalizePhrase(raw: String, caseSensitive: Boolean): String {
    val clean = sanitizeTermText(raw)
    return if (caseSensitive) clean else clean.lowercase()
}

internal fun Char.isCjkLike(): Boolean {
    val code = this.code
    return code in 0x4E00..0x9FFF || // CJK Unified Ideographs
        code in 0x3400..0x4DBF || // CJK Extension A
        code in 0x3040..0x309F || // Hiragana
        code in 0x30A0..0x30FF || // Katakana
        code in 0xAC00..0xD7AF || // Hangul Syllables
        code in 0xFF66..0xFF9D // Halfwidth Katakana
}

internal fun Char.isWordChar(): Boolean = isLetterOrDigit() || isCjkLike()

enum class GlossaryTermFilter {
    ALL,

    /** Has a translation for the current target language. */
    IN_USE,

    /** No translation for the current target language. */
    MISSING_TRANSLATION,

    /** Global scope terms. */
    GLOBAL,
    IGNORED,
}

/** One term of a glossary pack: `from -> to`, with an optional translation. */
@Serializable
data class GlossaryPackTerm(
    val source: String,
    val translation: String,
    val variants: List<String> = emptyList(),
    val category: TermCategory? = null,
    val gender: String? = null,
    val note: String? = null,
)

/** A pack is one language pair with a translation for every term. */
@Serializable
data class GlossaryPack(
    val name: String,
    val from: String,
    val to: String,
    val terms: List<GlossaryPackTerm>,
    /** Library book URL this pack was written for; links a GLOBAL glossary. */
    val book: String? = null,
)
