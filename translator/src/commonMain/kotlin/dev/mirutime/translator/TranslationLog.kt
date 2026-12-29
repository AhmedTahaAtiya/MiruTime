package dev.mirutime.translator

/** Lifecycle status of one translation request attempt or settled request. */
enum class TranslationLogOutcome {
    RUNNING,
    SUCCESS,
    FAILED,
    TIMEOUT,
    CANCELLED,
}

/** High-level operation type for correlating entries in translation logs. */
enum class TranslationOperationKind {
    CHAPTER,
    MANGA,
    METADATA,
    TITLE,
    PAGE,
    TEST,
    DETECT,
}

/** Correlation metadata attached by callers so chunks share one session without heuristics. */
data class TranslationRequestMeta(
    val sessionId: String,
    val kind: TranslationOperationKind,
    val bookTitle: String? = null,
    val bookTitles: List<String> = emptyList(),
    val bookCount: Int? = null,
    val chapterTitle: String? = null,
    val chapterIndex: Int? = null,
    val pageIndex: Int? = null,
    val pageIndexes: List<Int> = emptyList(),
)

/**
 * Redacted diagnostic event emitted by `:translator`.
 * Never contains chapter bodies, prompts, full URLs, query strings, raw API keys, or secret headers.
 */
data class TranslationLogEvent(
    val requestId: String,
    val sessionId: String,
    val kind: TranslationOperationKind,
    val timestampMs: Long,
    val provider: ProviderId,
    val model: String? = null,
    val keyLabel: String? = null,
    val host: String? = null,
    val units: Int = 0,
    val chars: Int = 0,
    val attempt: Int = 1,
    val httpStatus: Int? = null,
    val attemptDurationMs: Long? = null,
    val totalDurationMs: Long? = null,
    val outcome: TranslationLogOutcome,
    val error: String? = null,
    val isFinal: Boolean = false,
    val bookTitle: String? = null,
    val bookTitles: List<String> = emptyList(),
    val bookCount: Int? = null,
    val chapterTitle: String? = null,
    val chapterIndex: Int? = null,
    val pageIndex: Int? = null,
    val pageIndexes: List<Int> = emptyList(),
)

/**
 * Optional sink for [TranslationLogEvent]s. Null disables logging with zero overhead.
 * Listeners must not break translation if they throw.
 */
fun interface TranslationEventListener {
    fun onEvent(event: TranslationLogEvent)
}

/**
 * Partially masks a user-supplied API key so users can identify which slot failed
 * without exposing the full credential:
 * - length >= 12 -> `#1 sk-a…wxyz`
 * - length 8..11 -> `#1 ab…yz`
 * - length < 8 -> `#1 ••••`
 */
fun maskApiKey(index: Int, key: String?): String? {
    val trimmed = key?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val slot = "#${index + 1}"
    return when {
        trimmed.length >= 12 -> "$slot ${trimmed.take(4)}…${trimmed.takeLast(4)}"
        trimmed.length in 8..11 -> "$slot ${trimmed.take(2)}…${trimmed.takeLast(2)}"
        else -> "$slot ••••"
    }
}

private const val DEFAULT_LOG_TITLE_MAX_CHARS = 160
private val LOG_URL_PATTERN = Regex("""\b[A-Za-z][A-Za-z0-9+.-]*://\S+""")
private val LOG_SECRET_HEADER_PATTERNS = listOf(
    Regex("""authorization\s*:\s*[^\r\n]+""", RegexOption.IGNORE_CASE),
    Regex("""proxy-authorization\s*:\s*[^\r\n]+""", RegexOption.IGNORE_CASE),
    Regex("""cookie\s*:\s*[^\r\n]+""", RegexOption.IGNORE_CASE),
    Regex("""set-cookie\s*:\s*[^\r\n]+""", RegexOption.IGNORE_CASE),
    Regex("""x-api-key\s*:\s*\S+""", RegexOption.IGNORE_CASE),
    Regex("""x-goog-api-key\s*:\s*\S+""", RegexOption.IGNORE_CASE),
    Regex("""bearer\s+\S+""", RegexOption.IGNORE_CASE),
    Regex("""deepl-auth-key\s+\S+""", RegexOption.IGNORE_CASE),
    Regex("""api-key\s+\S+""", RegexOption.IGNORE_CASE),
    Regex("""\b(?:api[_-]?key|token|secret|access[_-]?token)\s*[:=]\s*\S+""", RegexOption.IGNORE_CASE),
)
private val LOG_KEY_SHAPE_PATTERNS = listOf(
    Regex("""\bsk-[A-Za-z0-9_-]{8,}"""),
    Regex("""\bAIza[A-Za-z0-9_-]{10,}"""),
    Regex("""\bAQVN[A-Za-z0-9_-]{8,}"""),
    Regex("""\b(?:gsk_|xoxb-|xoxp-|ghp_|github_pat_)[A-Za-z0-9_-]{8,}"""),
    Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}"""),
)
private val LOG_CONTROL_WS = Regex("""[\u0000-\u001F\u007F\s]+""")
private val LOG_QUERY_SECRET = Regex(
    """(?:(?<=[?&])|[?&])(?:key|api_key|token|access_token|secret|auth|signature|sig)=[^&#\s]+""",
    RegexOption.IGNORE_CASE,
)

/**
 * Redacts titles before they enter translation diagnostic logs: drops URLs,
 * auth/key shapes, control characters/newlines, and caps length.
 */
fun sanitizeLogTitle(
    raw: String?,
    maxChars: Int = DEFAULT_LOG_TITLE_MAX_CHARS,
): String? {
    if (raw.isNullOrBlank()) return null
    var value = raw.replace(LOG_URL_PATTERN, "[url]")
    value = value.replace(LOG_QUERY_SECRET, "[redacted]")
    for (pattern in LOG_SECRET_HEADER_PATTERNS) {
        value = pattern.replace(value, "[redacted]")
    }
    for (pattern in LOG_KEY_SHAPE_PATTERNS) {
        value = pattern.replace(value, "[redacted]")
    }
    value = value.replace(LOG_CONTROL_WS, " ").trim()
    if (value.isEmpty()) return null
    val limit = maxChars.coerceAtLeast(1)
    if (value.length <= limit) return value
    var end = limit - 1
    if (end in 1 until value.length &&
        value[end - 1].isHighSurrogate() &&
        value[end].isLowSurrogate()
    ) {
        end -= 1
    }
    return value.take(end).trimEnd() + "…"
}

fun sanitizeLogTitles(
    raw: List<String>?,
    maxChars: Int = DEFAULT_LOG_TITLE_MAX_CHARS,
): List<String> = raw.orEmpty()
    .mapNotNull { sanitizeLogTitle(it, maxChars) }
    .distinct()
    .take(3)

/** Genre lists are shown in full context; unlike title samples they are not capped to 3. */
fun sanitizeLogGenres(
    raw: List<String>?,
    maxChars: Int = DEFAULT_LOG_TITLE_MAX_CHARS,
): List<String> = raw.orEmpty()
    .mapNotNull { sanitizeLogTitle(it, maxChars) }
    .distinct()
