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
