package dev.mirutime.translator.internal

import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationFailure
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

internal suspend fun <T> withProviderTimeout(
    provider: ProviderId,
    timeout: Duration,
    block: suspend () -> T,
): T = withTimeoutOrNull(timeout) { block() }
    ?: throw TranslationFailure(TranslationError.Network(provider, "request timed out", isTimeout = true))

internal fun Throwable.isTimeoutError(): Boolean {
    if (this is io.ktor.client.plugins.HttpRequestTimeoutException) return true
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 5) {
        val name = current::class.simpleName.orEmpty()
        if (name.contains("Timeout", ignoreCase = true)) return true
        current = current.cause
        depth++
    }
    return false
}

private val QUOTA_MARKERS = listOf(
    "insufficient_quota",
    "quota_exceeded",
    "quota exceeded",
    "exceeded your current quota",
)

internal fun isQuotaBody(body: String): Boolean =
    QUOTA_MARKERS.any { body.contains(it, ignoreCase = true) }

internal fun htmlEscape(value: String): String {
    if ('&' !in value && '<' !in value && '>' !in value) return value
    return value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}

private val DECIMAL_ENTITY = Regex("""&#(\d+);""")
private val HEX_ENTITY = Regex("""&#[xX]([0-9a-fA-F]+);""")

internal fun htmlUnescape(value: String): String {
    if ('&' !in value) return value
    var decoded = value
    if ("&#" in decoded) {
        decoded = decoded
            .replace(DECIMAL_ENTITY) { match ->
                decodeCodePoint(match.groupValues[1].toIntOrNull()) ?: match.value
            }
            .replace(HEX_ENTITY) { match ->
                decodeCodePoint(match.groupValues[1].toIntOrNull(16)) ?: match.value
            }
    }
    return decoded
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
}

/** Decodes a Unicode code point, including supplementary planes encoded as UTF-16 surrogate pairs. */
private fun decodeCodePoint(codePoint: Int?): String? {
    if (codePoint == null || codePoint <= 0 || codePoint > 0x10FFFF) return null
    if (codePoint < 0x10000) {
        if (codePoint in 0xD800..0xDFFF) return null
        return codePoint.toChar().toString()
    }
    val offset = codePoint - 0x10000
    val high = (0xD800 + (offset shr 10)).toChar()
    val low = (0xDC00 + (offset and 0x3FF)).toChar()
    return "$high$low"
}
