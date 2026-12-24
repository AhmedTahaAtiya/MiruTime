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

internal fun htmlUnescape(value: String): String =
    value
        .replace(Regex("""&#(\d+);""")) { match ->
            match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
        }
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
