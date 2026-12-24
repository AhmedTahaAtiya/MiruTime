package dev.mirutime.translator.internal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val MAX_DETAIL_CHARS = 200
private val URL_PATTERN = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
private val TAG_PATTERN = Regex("<[^>]*>")
private val SPACES = Regex("\\s+")

private val HEADER_SECRET_PATTERNS = listOf(
    Regex("""authorization\s*:\s*[^\r\n]+""", RegexOption.IGNORE_CASE),
    Regex("""proxy-authorization\s*:\s*[^\r\n]+""", RegexOption.IGNORE_CASE),
    Regex("""cookie\s*:\s*[^\r\n]+""", RegexOption.IGNORE_CASE),
    Regex("""set-cookie\s*:\s*[^\r\n]+""", RegexOption.IGNORE_CASE),
    Regex("""x-api-key\s*:\s*\S+""", RegexOption.IGNORE_CASE),
    Regex("""x-goog-api-key\s*:\s*\S+""", RegexOption.IGNORE_CASE),
    Regex("""bearer\s+\S+""", RegexOption.IGNORE_CASE),
    Regex("""deepl-auth-key\s+\S+""", RegexOption.IGNORE_CASE),
    Regex("""api-key\s+\S+""", RegexOption.IGNORE_CASE),
)

private val KEY_SHAPE_PATTERNS = listOf(
    Regex("""\bsk-[A-Za-z0-9_-]{8,}"""),
    Regex("""\bAIza[A-Za-z0-9_-]{10,}"""),
    Regex("""\bAQVN[A-Za-z0-9_-]{8,}"""),
)

private val AUTH_SCHEME_PREFIXES = listOf(
    "Bearer ",
    "Api-Key ",
    "DeepL-Auth-Key ",
    "Token ",
    "Basic ",
)

/**
 * Expands raw secret values with any credential tail following an auth scheme
 * (e.g. `Bearer my-token` -> `Bearer my-token`, `my-token`).
 */
internal fun expandSecretTokens(rawSecrets: Collection<String>): List<String> {
    if (rawSecrets.isEmpty()) return emptyList()
    val expanded = LinkedHashSet<String>()
    for (raw in rawSecrets) {
        val trimmed = raw.trim()
        if (trimmed.length >= 4) {
            expanded.add(trimmed)
        }
        for (prefix in AUTH_SCHEME_PREFIXES) {
            if (trimmed.startsWith(prefix, ignoreCase = true)) {
                val tail = trimmed.substring(prefix.length).trim()
                if (tail.length >= 4) expanded.add(tail)
            }
        }
    }
    return expanded.sortedByDescending { it.length }
}

/**
 * Short, redacted description of a failed response body or exception message:
 * extracts `error.message` when the input is JSON, removes HTML markup, URLs
 * (including query strings), auth/cookie headers, known key shapes, and any
 * caller-supplied secret values.
 */
internal fun sanitizeErrorDetail(
    raw: String?,
    secrets: Collection<String> = emptyList(),
): String {
    val body = raw?.trim().orEmpty()
    if (body.isEmpty()) return ""
    val jsonMessage = runCatching {
        val root = Json.parseToJsonElement(body).jsonObject
        val singular = when (val error = root["error"]) {
            is JsonObject -> error["message"]?.jsonPrimitive?.contentOrNull
            is JsonPrimitive -> error.contentOrNull
            else -> null
        }
        singular?.takeIf { it.isNotBlank() } ?: when (val first = (root["errors"] as? JsonArray)?.firstOrNull()) {
            is JsonObject -> first["message"]?.jsonPrimitive?.contentOrNull
            is JsonPrimitive -> first.contentOrNull
            else -> null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    var detail = jsonMessage ?: body.replace(TAG_PATTERN, " ")
    detail = URL_PATTERN.replace(detail, "[url]")
    for (pattern in HEADER_SECRET_PATTERNS) {
        detail = pattern.replace(detail, "[redacted]")
    }
    for (pattern in KEY_SHAPE_PATTERNS) {
        detail = pattern.replace(detail, "[redacted]")
    }
    for (secret in expandSecretTokens(secrets)) {
        if (detail.contains(secret, ignoreCase = false)) {
            detail = detail.replace(secret, "[redacted]")
        }
    }
    return detail
        .replace(SPACES, " ")
        .trim()
        .take(MAX_DETAIL_CHARS)
}
