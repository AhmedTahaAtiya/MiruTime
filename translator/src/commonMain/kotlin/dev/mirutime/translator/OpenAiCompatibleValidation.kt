package dev.mirutime.translator

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

const val OPENAI_COMPAT_MAX_EXTRA_BODY_CHARS: Int = 8_192
const val OPENAI_COMPAT_MAX_HEADERS_CHARS: Int = 4_096
const val OPENAI_COMPAT_MAX_RESPONSE_PATH_CHARS: Int = 256

private val PROTECTED_BODY_KEYS = setOf("model", "messages", "stream")

private val FORBIDDEN_HEADER_NAMES = setOf(
    "content-length",
    "transfer-encoding",
    "host",
    "content-type",
    "accept-encoding",
    "connection",
    "keep-alive",
    "proxy-connection",
    "upgrade",
    "te",
    "content-encoding",
)

private val RFC_HEADER_NAME = Regex("""^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$""")

sealed interface ResponsePathToken {
    data class Field(val name: String) : ResponsePathToken
    data class Index(val index: Int) : ResponsePathToken
    data object Wildcard : ResponsePathToken
}

enum class OpenAiCompatibleValidationError {
    EXTRA_BODY_TOO_LONG,
    EXTRA_BODY_INVALID_JSON,
    EXTRA_BODY_NOT_OBJECT,
    EXTRA_BODY_PROTECTED_FIELD,
    HEADERS_TOO_LONG,
    HEADER_FORMAT,
    HEADER_INVALID_NAME,
    HEADER_FORBIDDEN,
    HEADER_DUPLICATE,
    HEADER_NON_ASCII,
    PATH_TOO_LONG,
    PATH_INVALID_INDEX,
    PATH_INVALID_SYNTAX,
}

class OpenAiCompatibleValidationException(
    val code: OpenAiCompatibleValidationError,
    val arg: String? = null,
    message: String,
) : IllegalArgumentException(message)

/** Validates optional extra JSON object merged into an OpenAI-compatible request body. */
fun validateExtraBodyJson(raw: String): Result<JsonObject?> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return Result.success(null)
    if (trimmed.length > OPENAI_COMPAT_MAX_EXTRA_BODY_CHARS) {
        return Result.failure(
            OpenAiCompatibleValidationException(
                code = OpenAiCompatibleValidationError.EXTRA_BODY_TOO_LONG,
                arg = OPENAI_COMPAT_MAX_EXTRA_BODY_CHARS.toString(),
                message = "extra body exceeds $OPENAI_COMPAT_MAX_EXTRA_BODY_CHARS characters",
            ),
        )
    }
    val element = try {
        Json.parseToJsonElement(trimmed)
    } catch (_: Throwable) {
        return Result.failure(
            OpenAiCompatibleValidationException(
                code = OpenAiCompatibleValidationError.EXTRA_BODY_INVALID_JSON,
                message = "extra body must be valid JSON",
            ),
        )
    }
    val obj = element as? JsonObject
        ?: return Result.failure(
            OpenAiCompatibleValidationException(
                code = OpenAiCompatibleValidationError.EXTRA_BODY_NOT_OBJECT,
                message = "extra body must be a JSON object",
            ),
        )
    val protected = obj.keys.firstOrNull { it.lowercase() in PROTECTED_BODY_KEYS }
    if (protected != null) {
        return Result.failure(
            OpenAiCompatibleValidationException(
                code = OpenAiCompatibleValidationError.EXTRA_BODY_PROTECTED_FIELD,
                arg = protected,
                message = "protected body field '$protected' cannot be overridden",
            ),
        )
    }
    return Result.success(obj)
}

/** Validates newline-separated `Header: Value` pairs for OpenAI-compatible requests. */
fun validateCustomHeaders(raw: String): Result<List<Pair<String, String>>> {
    if (raw.isBlank()) return Result.success(emptyList())
    if (raw.length > OPENAI_COMPAT_MAX_HEADERS_CHARS) {
        return Result.failure(
            OpenAiCompatibleValidationException(
                code = OpenAiCompatibleValidationError.HEADERS_TOO_LONG,
                arg = OPENAI_COMPAT_MAX_HEADERS_CHARS.toString(),
                message = "custom headers exceed $OPENAI_COMPAT_MAX_HEADERS_CHARS characters",
            ),
        )
    }
    val result = mutableListOf<Pair<String, String>>()
    val seenLower = HashSet<String>()
    raw.lineSequence().forEachIndexed { lineIndex, line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@forEachIndexed
        val lineNo = (lineIndex + 1).toString()
        val colon = trimmed.indexOf(':')
        if (colon <= 0) {
            return Result.failure(
                OpenAiCompatibleValidationException(
                    code = OpenAiCompatibleValidationError.HEADER_FORMAT,
                    arg = lineNo,
                    message = "header line $lineNo must be 'Name: Value'",
                ),
            )
        }
        val name = trimmed.substring(0, colon).trim()
        val value = trimmed.substring(colon + 1).trim()
        if (!RFC_HEADER_NAME.matches(name)) {
            return Result.failure(
                OpenAiCompatibleValidationException(
                    code = OpenAiCompatibleValidationError.HEADER_INVALID_NAME,
                    arg = lineNo,
                    message = "invalid header name on line $lineNo",
                ),
            )
        }
        val lower = name.lowercase()
        if (lower in FORBIDDEN_HEADER_NAMES) {
            return Result.failure(
                OpenAiCompatibleValidationException(
                    code = OpenAiCompatibleValidationError.HEADER_FORBIDDEN,
                    arg = name,
                    message = "header '$name' is managed by the HTTP client",
                ),
            )
        }
        if (!seenLower.add(lower)) {
            return Result.failure(
                OpenAiCompatibleValidationException(
                    code = OpenAiCompatibleValidationError.HEADER_DUPLICATE,
                    arg = name,
                    message = "duplicate header '$name'",
                ),
            )
        }
        if (value.any { ch -> ch != '\t' && ch.code !in 0x20..0x7E }) {
            return Result.failure(
                OpenAiCompatibleValidationException(
                    code = OpenAiCompatibleValidationError.HEADER_NON_ASCII,
                    arg = name,
                    message = "header '$name' contains non-ASCII or control characters",
                ),
            )
        }
        result += name to value
    }
    return Result.success(result)
}

/** Returns values of secret-like custom headers only, to avoid over-redacting headers like Accept. */
fun secretHeaderValues(headers: List<Pair<String, String>>): List<String> = headers
    .filter { (name, _) -> isSecretHeaderName(name) }
    .map { (_, value) -> value }
    .filter { it.isNotBlank() }

private fun isSecretHeaderName(name: String): Boolean {
    val lower = name.lowercase()
    return lower == "authorization" ||
        lower == "proxy-authorization" ||
        lower == "cookie" ||
        lower == "set-cookie" ||
        "key" in lower ||
        "token" in lower ||
        "secret" in lower ||
        "auth" in lower ||
        "password" in lower ||
        "credential" in lower ||
        "signature" in lower ||
        "csrf" in lower
}

/**
 * Validates a response JSON path such as `choices[0].message.content`,
 * `$.choices[*].message.content`, or `data[*].translation`.
 */
fun validateResponsePath(raw: String): Result<List<ResponsePathToken>> {
    var path = raw.trim()
    if (path.isEmpty()) return Result.success(emptyList())
    if (path.length > OPENAI_COMPAT_MAX_RESPONSE_PATH_CHARS) {
        return Result.failure(
            OpenAiCompatibleValidationException(
                code = OpenAiCompatibleValidationError.PATH_TOO_LONG,
                arg = OPENAI_COMPAT_MAX_RESPONSE_PATH_CHARS.toString(),
                message = "response path exceeds $OPENAI_COMPAT_MAX_RESPONSE_PATH_CHARS characters",
            ),
        )
    }
    if (path.startsWith("$.")) {
        path = path.substring(2)
    } else if (path == "$") {
        return Result.success(emptyList())
    } else if (path.startsWith("$[")) {
        path = path.substring(1)
    } else if (path.startsWith("$")) {
        return Result.failure(
            OpenAiCompatibleValidationException(
                code = OpenAiCompatibleValidationError.PATH_INVALID_SYNTAX,
                message = "invalid response path prefix",
            ),
        )
    }
    val tokens = mutableListOf<ResponsePathToken>()
    var i = 0
    while (i < path.length) {
        when (path[i]) {
            '.' -> {
                i++
                if (i >= path.length || path[i] == '.') {
                    return Result.failure(
                        OpenAiCompatibleValidationException(
                            code = OpenAiCompatibleValidationError.PATH_INVALID_SYNTAX,
                            message = "empty segment in response path",
                        ),
                    )
                }
            }
            '[' -> {
                val close = path.indexOf(']', i)
                if (close <= i + 1) {
                    return Result.failure(
                        OpenAiCompatibleValidationException(
                            code = OpenAiCompatibleValidationError.PATH_INVALID_SYNTAX,
                            message = "unclosed or empty '[' in response path",
                        ),
                    )
                }
                val inside = path.substring(i + 1, close).trim()
                if (inside == "*") {
                    tokens += ResponsePathToken.Wildcard
                } else {
                    val idx = inside.toIntOrNull()
                    if (idx == null || idx < 0) {
                        return Result.failure(
                            OpenAiCompatibleValidationException(
                                code = OpenAiCompatibleValidationError.PATH_INVALID_INDEX,
                                arg = inside,
                                message = "invalid index '[$inside]' in response path",
                            ),
                        )
                    }
                    tokens += ResponsePathToken.Index(idx)
                }
                i = close + 1
            }
            ']' -> return Result.failure(
                OpenAiCompatibleValidationException(
                    code = OpenAiCompatibleValidationError.PATH_INVALID_SYNTAX,
                    message = "unexpected ']' in response path",
                ),
            )
            else -> {
                var end = i
                while (end < path.length && path[end] != '.' && path[end] != '[' && path[end] != ']') {
                    end++
                }
                val name = path.substring(i, end).trim()
                if (name.isEmpty()) {
                    return Result.failure(
                        OpenAiCompatibleValidationException(
                            code = OpenAiCompatibleValidationError.PATH_INVALID_SYNTAX,
                            message = "empty field in response path",
                        ),
                    )
                }
                tokens += ResponsePathToken.Field(name)
                i = end
            }
        }
    }
    if (tokens.isEmpty()) {
        return Result.failure(
            OpenAiCompatibleValidationException(
                code = OpenAiCompatibleValidationError.PATH_INVALID_SYNTAX,
                message = "response path cannot be empty",
            ),
        )
    }
    return Result.success(tokens)
}
