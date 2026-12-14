package dev.mirutime.translator.provider

import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationFailure
import dev.mirutime.translator.TranslationHttpClient
import dev.mirutime.translator.TranslationProviderConfig
import dev.mirutime.translator.TranslationUnit
import dev.mirutime.translator.internal.KeyRotator
import dev.mirutime.translator.internal.KeyedHttpExecutor
import dev.mirutime.translator.internal.LLM_UNIT_OVERHEAD
import dev.mirutime.translator.internal.ParsedResponse
import dev.mirutime.translator.internal.ProviderRequest
import dev.mirutime.translator.internal.ProviderResult
import dev.mirutime.translator.internal.TranslationProvider
import dev.mirutime.translator.internal.aggregateTerms
import dev.mirutime.translator.internal.boundedMap
import dev.mirutime.translator.internal.chunkUnitGroups
import dev.mirutime.translator.internal.jsonInput
import dev.mirutime.translator.internal.llmMaxChars
import dev.mirutime.translator.internal.parseResponse
import dev.mirutime.translator.internal.renderPrompt
import dev.mirutime.translator.internal.splitToBudget
import dev.mirutime.translator.internal.withProviderTimeout
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.TimeSource

internal class GeminiProvider(
    private val http: TranslationHttpClient,
    config: TranslationProviderConfig,
    timeSource: TimeSource,
) : TranslationProvider {
    override val id: ProviderId = ProviderId.GEMINI

    private val model = config.model?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
    private val endpoint = (config.baseUrl?.trimEnd('/') ?: BASE_URL) +
        "/v1beta/models/$model:generateContent"
    private val timeout = config.timeout
    private val maxOutputTokens = config.maxOutputTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_OUTPUT
    private val maxCharsPerRequest = config.maxCharsPerRequest
    private val concurrency = config.chunkConcurrency.coerceIn(1, 32)
    private val keys = KeyRotator(config.apiKeys, timeSource = timeSource)
    private val executor = KeyedHttpExecutor(keys, id, config.maxAttempts)

    override suspend fun translate(request: ProviderRequest): ProviderResult {
        val prompt = renderPrompt(request.prompt, request.source, request.target)
        val maxChars = llmMaxChars(
            configured = maxCharsPerRequest,
            maxOutputTokens = maxOutputTokens,
            defaultMaxOutputTokens = DEFAULT_MAX_OUTPUT,
            target = request.target,
        )
        val plan = splitToBudget(request.units, maxChars, id)
        val groups = chunkUnitGroups(plan.units, maxChars, overheadPerUnit = LLM_UNIT_OVERHEAD)
        val extractTerms = request.prompt?.extractTerms == true
        val results = if (concurrency == 1) {
            groups.map { group -> translateGroup(group, prompt, extractTerms) }
        } else {
            boundedMap(groups, concurrency) { group -> translateGroup(group, prompt, extractTerms) }
        }
        val translations = linkedMapOf<String, String>()
        for (parsed in results) {
            translations.putAll(parsed.translations)
        }

        return ProviderResult(
            translations = plan.restore(translations),
            model = model,
            termsJson = aggregateTerms(results.map { it.termsJson }),
        )
    }

    private suspend fun translateGroup(
        group: List<TranslationUnit>,
        prompt: String,
        extractTerms: Boolean,
    ): ParsedResponse = executor.execute(
        request = { key ->
            withProviderTimeout(id, timeout) {
                http.post(
                    url = endpoint,
                    body = body(prompt, jsonInput(group), extractTerms),
                    contentType = ContentType.Application.Json.toString(),
                    headers = mapOf("x-goog-api-key" to key.orEmpty()),
                )
            }
        },
        parse = { response ->
            parseResponse(parseGemini(response.bodyAsText(), group.size), group, id)
        },
    )

    private fun body(prompt: String, input: String, extractTerms: Boolean): String = buildJsonObject {
        putJsonObject("systemInstruction") {
            putJsonArray("parts") {
                add(buildJsonObject { put("text", prompt) })
            }
        }
        putJsonArray("contents") {
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", input) })
                    }
                },
            )
        }
        putJsonArray("safetySettings") {
            for (category in SAFETY_CATEGORIES) {
                add(
                    buildJsonObject {
                        put("category", category)
                        put("threshold", "BLOCK_NONE")
                    },
                )
            }
        }
        putJsonObject("generationConfig") {
            // gemini-3.5-flash-lite ignores temperature/topP and rejects
            // frequency_penalty/presence_penalty with an error, so never add them.
            put("temperature", 0.15)
            put("topP", 0.9)
            put("responseMimeType", "application/json")
            put("responseSchema", responseSchema(extractTerms))
            put("maxOutputTokens", maxOutputTokens)
        }
    }.toString()

    private fun parseGemini(body: String, expected: Int): String {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "unexpected Gemini response"),
            )

        val blockReason = root["promptFeedback"]
            ?.jsonObject?.get("blockReason")
            ?.jsonPrimitive?.contentOrNull
        if (!blockReason.isNullOrBlank()) {
            throw TranslationFailure(TranslationError.ContentBlocked(id, blockReason))
        }

        val candidate = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "Gemini returned no candidates"),
            )
        val finishReason = candidate["finishReason"]?.jsonPrimitive?.contentOrNull
        if (finishReason == "MAX_TOKENS") {
            throw TranslationFailure(TranslationError.Truncated(id, expected, 0))
        }
        if (finishReason in BLOCKED_REASONS) {
            throw TranslationFailure(TranslationError.ContentBlocked(id, finishReason))
        }

        val parts = candidate["content"]?.jsonObject?.get("parts")?.jsonArray
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "Gemini returned no content parts"),
            )
        val text = parts.joinToString("") { part ->
            part.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }.trim()

        return text.takeIf { it.isNotBlank() }
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "Gemini returned empty text"),
            )
    }

    private companion object {
        const val BASE_URL = "https://generativelanguage.googleapis.com"
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_MAX_OUTPUT = 65_536
        val BLOCKED_REASONS = setOf("SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII")
        val SAFETY_CATEGORIES = listOf(
            "HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT",
            "HARM_CATEGORY_CIVIC_INTEGRITY",
        )

        private fun responseSchema(extractTerms: Boolean): JsonObject {
        val full = buildJsonObject {
            put("type", "OBJECT")
            putJsonObject("properties") {
                putJsonObject("translations") {
                    put("type", "ARRAY")
                    putJsonObject("items") {
                        put("type", "OBJECT")
                        putJsonObject("properties") {
                            putJsonObject("id") {
                                put("type", "STRING")
                                put("description", "Block id copied verbatim from the input.")
                            }
                            putJsonObject("text") {
                                put("type", "STRING")
                                put(
                                    "description",
                                    "Translation of the block in the target language.",
                                )
                            }
                        }
                        putJsonArray("required") {
                            add(JsonPrimitive("id"))
                            add(JsonPrimitive("text"))
                        }
                    }
                }
                // Optional: translations must survive a response without terms.
                putJsonObject("terms") {
                    put("type", "ARRAY")
                    putJsonObject("items") {
                        put("type", "OBJECT")
                        putJsonObject("properties") {
                            putJsonObject("s") {
                                put("type", "STRING")
                                put(
                                    "description",
                                    "Term exactly as written in the source text, without " +
                                        "brackets or anchor markers.",
                                )
                            }
                            putJsonObject("t") {
                                put("type", "STRING")
                                put(
                                    "description",
                                    "Dictionary form of the term in the target language: " +
                                        "nominative singular, never a plural or case form.",
                                )
                            }
                            putJsonObject("c") {
                                put("type", "STRING")
                                put(
                                    "description",
                                    "One of char, place, org, rank, item, skill, concept, other.",
                                )
                            }
                            putJsonObject("g") {
                                put("type", "STRING")
                                put(
                                    "description",
                                    "Optional gender of a character term: m, f or n. " +
                                        "Omit when unclear.",
                                )
                            }
                            // Optional here: Gemini tolerates a missing field, and the
                            // few-shot examples in the prompt carry the shape.
                            putJsonObject("v") {
                                put("type", "ARRAY")
                                putJsonObject("items") { put("type", "STRING") }
                                put(
                                    "description",
                                    "1-2 target-language surfaces exactly as written in this " +
                                        "batch: the case, plural or article form the sentence " +
                                        "needed. Empty when only the dictionary form was used.",
                                )
                            }
                        }
                        // `c` and `v` are required here too: when they are
                        // optional Gemini drops them, and the terms arrive without
                        // a category or an observed surface. An empty `v` is still
                        // a valid answer.
                        putJsonArray("required") {
                            add(JsonPrimitive("s"))
                            add(JsonPrimitive("t"))
                            add(JsonPrimitive("c"))
                            add(JsonPrimitive("v"))
                        }
                    }
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("translations"))
            }
        }
        if (extractTerms) return full
        // The terms schema is large; only offer it when a caller extracts.
        val properties = full["properties"]?.jsonObject ?: return full
        return JsonObject(full.toMutableMap().apply {
            put("properties", JsonObject(properties.filterKeys { it != "terms" }))
        })
    }

    }
}
