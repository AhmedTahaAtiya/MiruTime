package dev.mirutime.translator.provider

import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationEventListener
import dev.mirutime.translator.TranslationFailure
import dev.mirutime.translator.TranslationHttpClient
import dev.mirutime.translator.TranslationProviderConfig
import dev.mirutime.translator.TranslationRequestMeta
import dev.mirutime.translator.TranslationUnit
import dev.mirutime.translator.internal.ExecutionLogContext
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
import dev.mirutime.translator.internal.emitPreExecutorFailure
import dev.mirutime.translator.internal.extractHost
import dev.mirutime.translator.internal.jsonInput
import dev.mirutime.translator.internal.llmMaxChars
import dev.mirutime.translator.internal.normalizeReasoningEffort
import dev.mirutime.translator.internal.parseResponse
import dev.mirutime.translator.internal.renderPrompt
import dev.mirutime.translator.internal.sanitizeErrorDetail
import dev.mirutime.translator.internal.splitToBudget
import dev.mirutime.translator.internal.translationsJsonSchema
import dev.mirutime.translator.internal.withProviderTimeout
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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

internal class OpenAiProvider(
    private val http: TranslationHttpClient,
    config: TranslationProviderConfig,
    timeSource: TimeSource,
    private val eventListener: TranslationEventListener? = null,
) : TranslationProvider {
    override val id: ProviderId = ProviderId.OPENAI

    private val model = config.model?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
    private val endpoint = (config.baseUrl?.trimEnd('/') ?: BASE_URL) + "/v1/responses"
    private val logHost = extractHost(endpoint)
    private val timeout = config.timeout
    private val timeoutMs = if (config.budgetedHttpTimeout) timeout.inWholeMilliseconds else null
    private val reasoningEffort = normalizeReasoningEffort(config.reasoningEffort)
    private val defaultMaxOutput = if (reasoningEffort in HIGH_EFFORT_LEVELS) {
        REASONING_DEFAULT_MAX_OUTPUT
    } else {
        DEFAULT_MAX_OUTPUT
    }
    private val maxOutputTokens = config.maxOutputTokens?.takeIf { it > 0 } ?: defaultMaxOutput
    private val maxCharsPerRequest = config.maxCharsPerRequest
    private val concurrency = config.chunkConcurrency.coerceIn(1, 32)
    private val apiKeys = config.apiKeys
    private val keys = KeyRotator(apiKeys, timeSource = timeSource)
    private val executor = KeyedHttpExecutor(
        keys = keys,
        provider = id,
        maxAttempts = config.maxAttempts,
        eventListener = eventListener,
        logModel = model,
        logHost = logHost,
        secrets = config.apiKeys,
        timeSource = timeSource,
    )

    override suspend fun translate(request: ProviderRequest): ProviderResult {
        val prompt = try {
            renderPrompt(request.prompt, request.source, request.target)
        } catch (e: TranslationFailure) {
            emitPreExecutorFailure(
                eventListener, request.meta, id, model, logHost,
                request.units.size, request.units.sumOf { it.text.length }, e.error,
            )
            throw e
        }
        val maxChars = llmMaxChars(
            configured = maxCharsPerRequest,
            maxOutputTokens = maxOutputTokens,
            defaultMaxOutputTokens = defaultMaxOutput,
            target = request.target,
            reasoningEffort = reasoningEffort,
        )
        val plan = splitToBudget(request.units, maxChars, id)
        val groups = chunkUnitGroups(plan.units, maxChars, overheadPerUnit = LLM_UNIT_OVERHEAD)
        val extractTerms = request.prompt?.extractTerms == true
        val results = if (concurrency == 1) {
            groups.map { group -> translateGroup(group, prompt, extractTerms, request.meta) }
        } else {
            boundedMap(groups, concurrency) { group -> translateGroup(group, prompt, extractTerms, request.meta) }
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
        meta: TranslationRequestMeta?,
    ): ParsedResponse = executor.execute(
        request = { key ->
            withProviderTimeout(id, timeout) {
                http.post(
                    url = endpoint,
                    body = body(prompt, jsonInput(group), extractTerms),
                    contentType = ContentType.Application.Json.toString(),
                    headers = mapOf(
                        HttpHeaders.Authorization to "Bearer ${key.orEmpty()}",
                    ),
                    timeoutMs = timeoutMs,
                )
            }
        },
        parse = { response ->
            parseResponse(parseOpenAi(response.bodyAsText(), group.size), group, id)
        },
        logContext = ExecutionLogContext(meta, group.size, group.sumOf { it.text.length }),
    )

    private fun body(prompt: String, input: String, extractTerms: Boolean): String = buildJsonObject {
        put("model", model)
        put("instructions", prompt)
        put("input", input)
        put("max_output_tokens", maxOutputTokens)
        if (reasoningEffort != null) {
            putJsonObject("reasoning") {
                put("effort", reasoningEffort)
            }
        }
        putJsonObject("text") {
            putJsonObject("format") {
                put("type", "json_schema")
                put("name", "translations")
                put("strict", true)
                put("schema", translationsJsonSchema(extractTerms))
            }
        }
    }.toString()

    private fun parseOpenAi(body: String, expected: Int): String {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "unexpected OpenAI response"),
            )

        if (root["status"]?.jsonPrimitive?.contentOrNull == "failed") {
            val error = root["error"] as? JsonObject
            val rawMessage = error?.get("message")?.jsonPrimitive?.contentOrNull
                ?: error?.get("code")?.jsonPrimitive?.contentOrNull
                ?: "OpenAI response failed"
            throw TranslationFailure(TranslationError.InvalidResponse(id, sanitizeErrorDetail(rawMessage, apiKeys)))
        }

        val incompleteReason = (root["incomplete_details"] as? JsonObject)
            ?.get("reason")
            ?.jsonPrimitive?.contentOrNull
        when (incompleteReason) {
            "content_filter" -> throw TranslationFailure(
                TranslationError.ContentBlocked(id, incompleteReason),
            )
            "max_output_tokens" -> throw TranslationFailure(
                TranslationError.Truncated(id, expected, 0),
            )
        }

        val output = root["output"]?.jsonArray
        val outputText = buildString {
            if (output == null) return@buildString
            for (item in output) {
                val content = (item as? JsonObject)?.get("content") as? JsonArray ?: continue
                for (part in content) {
                    val obj = part as? JsonObject ?: continue
                    when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                        "refusal" -> throw TranslationFailure(
                            TranslationError.ContentBlocked(id, "refusal"),
                        )
                        "output_text" -> append(
                            obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        )
                    }
                }
            }
        }.trim()

        root["output_text"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        return outputText.takeIf { it.isNotBlank() }
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "OpenAI returned empty text"),
            )
    }

    private companion object {
        const val BASE_URL = "https://api.openai.com"
        const val DEFAULT_MODEL = "gpt-4o-mini"
        const val DEFAULT_MAX_OUTPUT = 16_384
        const val REASONING_DEFAULT_MAX_OUTPUT = 32_768
        val HIGH_EFFORT_LEVELS = setOf("high", "xhigh", "max")
    }
}
