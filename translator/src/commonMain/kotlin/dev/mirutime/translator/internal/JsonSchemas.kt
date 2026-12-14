package dev.mirutime.translator.internal

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Structured-output schema for every caller that asks for JSON.
 *
 * [includeTerms] adds the glossary `terms` array. It is a parameter rather than
 * a constant because OpenAI rejects a strict schema that lists a property it
 * does not also require: a request that does not want terms must not offer the
 * field at all, and a request that does must require every field. `c` and `g`
 * are therefore required-but-nullable instead of optional.
 */
internal fun translationsJsonSchema(includeTerms: Boolean): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("translations") {
            put("type", "array")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("id") {
                        put("type", "string")
                        put("description", "Block id copied verbatim from the input.")
                    }
                    putJsonObject("text") {
                        put("type", "string")
                        put("description", "Translation of the block in the target language.")
                    }
                }
                putJsonArray("required") {
                    add(JsonPrimitive("id"))
                    add(JsonPrimitive("text"))
                }
                put("additionalProperties", false)
            }
        }
        if (includeTerms) {
            putJsonObject("terms") {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("s") {
                            put("type", "string")
                            put(
                                "description",
                                "Term exactly as written in the source text, without brackets " +
                                    "or anchor markers.",
                            )
                        }
                        putJsonObject("t") {
                            put("type", "string")
                            put(
                                "description",
                                "Dictionary form of the term in the target language: " +
                                    "nominative singular, never a plural or case form.",
                            )
                        }
                        putJsonObject("c") {
                            put("type", nullableString())
                            put(
                                "description",
                                "One of char, place, org, rank, item, skill, concept, other; " +
                                    "null when unsure.",
                            )
                        }
                        putJsonObject("g") {
                            put("type", nullableString())
                            put(
                                "description",
                                "Gender of a character term: m, f or n; null when unclear.",
                            )
                        }
                        putJsonObject("v") {
                            put("type", "array")
                            putJsonObject("items") { put("type", "string") }
                            put(
                                "description",
                                "1-2 target-language surfaces exactly as written in this batch: " +
                                    "the case, plural or article form the sentence needed. " +
                                    "Empty when only the dictionary form was used.",
                            )
                        }
                    }
                    putJsonArray("required") {
                        add(JsonPrimitive("s"))
                        add(JsonPrimitive("t"))
                        add(JsonPrimitive("c"))
                        add(JsonPrimitive("g"))
                        add(JsonPrimitive("v"))
                    }
                    put("additionalProperties", false)
                }
            }
        }
    }
    putJsonArray("required") {
        add(JsonPrimitive("translations"))
        if (includeTerms) add(JsonPrimitive("terms"))
    }
    put("additionalProperties", false)
}

/** OpenAI's strict mode wants optional values expressed as a nullable type. */
private fun nullableString(): JsonArray = JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null")))
