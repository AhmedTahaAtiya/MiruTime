package dev.mirutime.translator.internal

import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.ResponsePathToken
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationFailure
import dev.mirutime.translator.TranslationUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Extracts translations from a JSON [body] following validated [tokens].
 * Preserves `choices[0].finish_reason` handling (with safe casts), content-part
 * arrays (`text`/`output_text`), `<think>` stripping, and `termsJson` when
 * the target yields an LLM JSON answer.
 */
internal fun extractResponsePath(
    body: String,
    tokens: List<ResponsePathToken>,
    units: List<TranslationUnit>,
    provider: ProviderId,
    stripThink: (String) -> String,
): ParsedResponse {
    val root = try {
        Json.parseToJsonElement(body)
    } catch (_: Throwable) {
        throw TranslationFailure(
            TranslationError.InvalidResponse(provider, "response is not valid JSON"),
        )
    }

    checkChoicesFinishReason(root, units.size, provider)

    var current = listOf(root)
    for (token in tokens) {
        val next = mutableListOf<JsonElement>()
        for (element in current) {
            when (token) {
                is ResponsePathToken.Field -> {
                    val obj = element as? JsonObject
                        ?: throw TranslationFailure(
                            TranslationError.InvalidResponse(provider, "response path field '${token.name}' not found"),
                        )
                    val value = obj[token.name]
                        ?: throw TranslationFailure(
                            TranslationError.InvalidResponse(provider, "response path field '${token.name}' missing"),
                        )
                    next += value
                }
                is ResponsePathToken.Index -> {
                    val array = element as? JsonArray
                        ?: throw TranslationFailure(
                            TranslationError.InvalidResponse(provider, "response path target is not an array"),
                        )
                    val value = array.getOrNull(token.index)
                        ?: throw TranslationFailure(
                            TranslationError.InvalidResponse(provider, "response path index out of range"),
                        )
                    next += value
                }
                ResponsePathToken.Wildcard -> {
                    val array = element as? JsonArray
                        ?: throw TranslationFailure(
                            TranslationError.InvalidResponse(provider, "response path wildcard target is not an array"),
                        )
                    next.addAll(array)
                }
            }
        }
        current = next
    }

    if (current.isEmpty()) {
        throw TranslationFailure(
            TranslationError.InvalidResponse(provider, "response path matched no elements"),
        )
    }

    // Unwrap a single outer JsonArray (e.g. `data.translations`), unless it is
    // an array of content-part objects (`{type: "text", text: "..."}`) or
    // `{id, text}` translation items meant for parseResponse.
    val items = if (current.size == 1 && current.single() is JsonArray) {
        val arr = current.single() as JsonArray
        if (isContentPartsArray(arr) || isTranslationItemsArray(arr)) {
            listOf(arr)
        } else {
            arr.toList()
        }
    } else {
        current
    }

    if (items.size == 1) {
        val single = items.single()
        val rawText = extractElementText(single, allowJsonFallback = true)
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(provider, "response path value is empty or unsupported"),
            )
        val cleaned = stripThink(rawText.trim()).trim()
        if (cleaned.isEmpty()) {
            throw TranslationFailure(
                TranslationError.InvalidResponse(provider, "response path returned empty text"),
            )
        }
        return try {
            parseResponse(cleaned, units, provider)
        } catch (e: TranslationFailure) {
            // Never swallow Truncated (partial/bad-id JSON or numbered list),
            // broken JSON envelopes, or markdown-fenced JSON responses as plain text.
            val looksLikeJson = cleaned.startsWith('{') ||
                cleaned.startsWith('[') ||
                cleaned.contains("```")
            val isPlainTextMiss = e.error is TranslationError.InvalidResponse ||
                (e.error is TranslationError.Truncated && e.error.actual == 0)
            if (isPlainTextMiss && units.size == 1 && !looksLikeJson) {
                ParsedResponse(mapOf(units.single().id to cleaned), termsJson = null)
            } else if (tokens.any { it is ResponsePathToken.Wildcard } && units.size > 1 && !looksLikeJson) {
                throw TranslationFailure(TranslationError.Truncated(provider, units.size, items.size))
            } else {
                throw e
            }
        }
    }

    if (items.size != units.size) {
        throw TranslationFailure(TranslationError.Truncated(provider, units.size, items.size))
    }

    val translations = LinkedHashMap<String, String>(units.size)
    items.forEachIndexed { index, element ->
        val rawText = extractElementText(element, allowJsonFallback = false)
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(provider, "response path array item is not text"),
            )
        val cleaned = stripThink(rawText.trim()).trim()
        if (cleaned.isEmpty()) {
            throw TranslationFailure(
                TranslationError.InvalidResponse(provider, "response path array item is empty"),
            )
        }
        translations[units[index].id] = cleaned
    }
    return ParsedResponse(translations = translations, termsJson = null)
}

internal fun checkChoicesFinishReason(root: JsonElement, expected: Int, provider: ProviderId) {
    val choices = (root as? JsonObject)?.get("choices") as? JsonArray ?: return
    val first = choices.firstOrNull() as? JsonObject ?: return
    val finishReason = (first["finish_reason"] as? JsonPrimitive)?.contentOrNull ?: return
    when (finishReason) {
        "length" -> throw TranslationFailure(TranslationError.Truncated(provider, expected, 0))
        "content_filter" -> throw TranslationFailure(TranslationError.ContentBlocked(provider, "content_filter"))
    }
}

private fun isTranslationItemsArray(array: JsonArray): Boolean {
    if (array.isEmpty()) return false
    return array.all { elem ->
        val obj = elem as? JsonObject ?: return false
        obj["id"] is JsonPrimitive && obj["text"] is JsonPrimitive
    }
}

private fun isContentPartsArray(array: JsonArray): Boolean {
    if (array.isEmpty()) return false
    var hasTextPart = false
    for (elem in array) {
        val obj = elem as? JsonObject ?: return false
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return false
        if ((type == "text" || type == "output_text") &&
            (obj["text"] as? JsonPrimitive)?.isString == true
        ) {
            hasTextPart = true
        }
    }
    return hasTextPart
}

private fun extractElementText(element: JsonElement, allowJsonFallback: Boolean): String? = when (element) {
    is JsonPrimitive -> element.contentOrNull
    is JsonArray -> if (isContentPartsArray(element)) {
        element.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (type == "text" || type == "output_text") {
                (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            } else {
                null
            }
        }.joinToString("")
    } else if (allowJsonFallback) {
        element.toString()
    } else {
        null
    }
    is JsonObject -> if (allowJsonFallback) element.toString() else null
}
