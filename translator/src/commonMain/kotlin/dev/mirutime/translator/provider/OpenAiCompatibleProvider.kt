package dev.mirutime.translator.provider

import dev.mirutime.translator.OpenAiResponseFormat
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationEventListener
import dev.mirutime.translator.TranslationFailure
import dev.mirutime.translator.TranslationHttpClient
import dev.mirutime.translator.TranslationProviderConfig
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
import dev.mirutime.translator.internal.checkChoicesFinishReason
import dev.mirutime.translator.internal.chunkUnitGroups
import dev.mirutime.translator.internal.emitPreExecutorFailure
import dev.mirutime.translator.internal.extractHost
import dev.mirutime.translator.internal.extractResponsePath
import dev.mirutime.translator.internal.isActiveReasoning
import dev.mirutime.translator.internal.jsonInput
import dev.mirutime.translator.internal.llmMaxChars
import dev.mirutime.translator.internal.normalizeReasoningEffort
import dev.mirutime.translator.internal.parseResponse
import dev.mirutime.translator.internal.renderPrompt
import dev.mirutime.translator.internal.splitToBudget
import dev.mirutime.translator.internal.translationsJsonSchema
import dev.mirutime.translator.internal.withProviderTimeout
import dev.mirutime.translator.openAiCompatibleChatEndpoint
import dev.mirutime.translator.secretHeaderValues
import dev.mirutime.translator.validateCustomHeaders
import dev.mirutime.translator.validateExtraBodyJson
import dev.mirutime.translator.validateResponsePath
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.TimeSource

/** Any OpenAI chat-completions compatible endpoint (OpenRouter, Ollama, LM Studio...). */
internal class OpenAiCompatibleProvider(
    private val http: TranslationHttpClient,
    private val config: TranslationProviderConfig,
    private val timeSource: TimeSource,
    private val eventListener: TranslationEventListener? = null,
) : TranslationProvider {
    override val id: ProviderId = ProviderId.OPENAI_COMPATIBLE

    private val model = config.model?.takeIf { it.isNotBlank() }
    private val endpoint = config.baseUrl?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let(::openAiCompatibleChatEndpoint)
    private val logHost = extractHost(endpoint)
    private val timeout = config.timeout
    private val timeoutMs = if (config.budgetedHttpTimeout) timeout.inWholeMilliseconds else null
    private val reasoningEffort = normalizeReasoningEffort(config.reasoningEffort)
    private val defaultMaxOutput = if (isActiveReasoning(reasoningEffort)) {
        REASONING_DEFAULT_MAX_OUTPUT
    } else {
        DEFAULT_MAX_OUTPUT
    }
    private val maxOutputTokens = config.maxOutputTokens?.takeIf { it > 0 } ?: defaultMaxOutput
    private val maxCharsPerRequest = config.maxCharsPerRequest
    private val effectiveResponseFormat: OpenAiResponseFormat = config.responseFormat
        ?: if (config.useJsonSchema) OpenAiResponseFormat.JSON_SCHEMA else OpenAiResponseFormat.JSON_OBJECT
    private val concurrency = config.chunkConcurrency.coerceIn(1, 32)
    private val keys = KeyRotator(config.apiKeys, timeSource = timeSource)

    override suspend fun translate(request: ProviderRequest): ProviderResult {
        val totalUnits = request.units.size
        val totalChars = request.units.sumOf { it.text.length }
        fun preflightFail(message: String): Nothing {
            val error = TranslationError.InvalidRequest(id, message)
            emitPreExecutorFailure(
                listener = eventListener,
                meta = request.meta,
                provider = id,
                model = model,
                host = logHost,
                units = totalUnits,
                chars = totalChars,
                error = error,
            )
            throw TranslationFailure(error, preflight = true)
        }

        val resolvedModel = model ?: preflightFail("model is required")
        val url = endpoint ?: preflightFail("baseUrl is required")
        val extraBody = validateExtraBodyJson(config.extraBodyJson.orEmpty())
            .getOrElse { preflightFail(it.message ?: "invalid extra body JSON") }
        val customHeaders = validateCustomHeaders(config.customHeadersRaw.orEmpty())
            .getOrElse { preflightFail(it.message ?: "invalid custom headers") }
        val useResponsePath = !config.responsePath.isNullOrBlank()
        val responsePathTokens = validateResponsePath(config.responsePath.orEmpty())
            .getOrElse { preflightFail(it.message ?: "invalid response path") }

        val hasCustomAuth = customHeaders.any { (name, _) ->
            name.equals(HttpHeaders.Authorization, ignoreCase = true)
        }
        val secrets = config.apiKeys + secretHeaderValues(customHeaders)
        val allowKeyless = hasCustomAuth || config.apiKeys.none { it.isNotBlank() }
        val executor = KeyedHttpExecutor(
            keys = keys,
            provider = id,
            maxAttempts = config.maxAttempts,
            allowKeylessAuth = allowKeyless,
            eventListener = eventListener,
            logModel = resolvedModel,
            logHost = logHost,
            secrets = secrets,
            timeSource = timeSource,
        )

        val prompt = try {
            renderPrompt(request.prompt, request.source, request.target)
        } catch (e: TranslationFailure) {
            emitPreExecutorFailure(eventListener, request.meta, id, resolvedModel, logHost, totalUnits, totalChars, e.error)
            throw e
        }

        val extraMaxTokens = extraBody?.let { obj ->
            obj.entries.firstOrNull { (k, _) ->
                k.equals("max_completion_tokens", ignoreCase = true) ||
                    k.equals("max_tokens", ignoreCase = true)
            }?.value?.let { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.intOrNull }
                ?.takeIf { it > 0 }
        }
        val effectiveMaxOutput = extraMaxTokens ?: maxOutputTokens

        val maxChars = llmMaxChars(
            configured = maxCharsPerRequest,
            maxOutputTokens = effectiveMaxOutput,
            defaultMaxOutputTokens = defaultMaxOutput,
            target = request.target,
            reasoningEffort = reasoningEffort,
        )
        val plan = splitToBudget(request.units, maxChars, id)
        val groups = chunkUnitGroups(plan.units, maxChars, overheadPerUnit = LLM_UNIT_OVERHEAD)
        val extractTerms = request.prompt?.extractTerms == true
        val results = if (concurrency == 1) {
            groups.map { group ->
                translateGroup(
                    executor = executor,
                    group = group,
                    prompt = prompt,
                    model = resolvedModel,
                    url = url,
                    extractTerms = extractTerms,
                    extraBody = extraBody,
                    customHeaders = customHeaders,
                    useResponsePath = useResponsePath,
                    responsePathTokens = responsePathTokens,
                    meta = request.meta,
                )
            }
        } else {
            boundedMap(groups, concurrency) { group ->
                translateGroup(
                    executor = executor,
                    group = group,
                    prompt = prompt,
                    model = resolvedModel,
                    url = url,
                    extractTerms = extractTerms,
                    extraBody = extraBody,
                    customHeaders = customHeaders,
                    useResponsePath = useResponsePath,
                    responsePathTokens = responsePathTokens,
                    meta = request.meta,
                )
            }
        }
        val translations = linkedMapOf<String, String>()
        for (parsed in results) {
            translations.putAll(parsed.translations)
        }

        return ProviderResult(
            translations = plan.restore(translations),
            model = resolvedModel,
            termsJson = aggregateTerms(results.map { it.termsJson }),
        )
    }

    private suspend fun translateGroup(
        executor: KeyedHttpExecutor,
        group: List<TranslationUnit>,
        prompt: String,
        model: String,
        url: String,
        extractTerms: Boolean,
        extraBody: JsonObject?,
        customHeaders: List<Pair<String, String>>,
        useResponsePath: Boolean,
        responsePathTokens: List<dev.mirutime.translator.ResponsePathToken>,
        meta: dev.mirutime.translator.TranslationRequestMeta?,
    ): ParsedResponse = executor.execute(
        request = { key ->
            withProviderTimeout(id, timeout) {
                http.post(
                    url = url,
                    body = body(model, prompt, jsonInput(group), extractTerms, extraBody),
                    contentType = ContentType.Application.Json.toString(),
                    headers = buildRequestHeaders(key, customHeaders),
                    timeoutMs = timeoutMs,
                )
            }
        },
        parse = { response ->
            val rawBody = response.bodyAsText()
            if (useResponsePath) {
                extractResponsePath(rawBody, responsePathTokens, group, id, ::stripLeadingThinkBlocks)
            } else {
                parseResponse(parseContent(rawBody, group.size), group, id)
            }
        },
        logContext = ExecutionLogContext(
            meta = meta,
            units = group.size,
            chars = group.sumOf { it.text.length },
        ),
    )

    private fun buildRequestHeaders(
        key: String?,
        customHeaders: List<Pair<String, String>>,
    ): Map<String, String> {
        val merged = linkedMapOf<String, String>()
        val hasCustomAuth = customHeaders.any { (name, _) ->
            name.equals(HttpHeaders.Authorization, ignoreCase = true)
        }
        if (!hasCustomAuth && !key.isNullOrBlank()) {
            merged[HttpHeaders.Authorization] = "Bearer $key"
        }
        for ((name, value) in customHeaders) {
            merged[name] = value
        }
        return merged
    }

    private fun body(
        model: String,
        prompt: String,
        input: String,
        extractTerms: Boolean,
        extraBody: JsonObject?,
    ): String {
        val extraKeysLower = extraBody?.keys?.map { it.lowercase() }?.toSet().orEmpty()
        val hasMaxCompletionTokens = "max_completion_tokens" in extraKeysLower
        val fields = linkedMapOf<String, JsonElement>()
        fields["model"] = JsonPrimitive(model)
        fields["messages"] = buildJsonObject {
            putJsonArray("messages") {
                add(
                    buildJsonObject {
                        put("role", "system")
                        put("content", prompt)
                    },
                )
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", input)
                    },
                )
            }
        }.getValue("messages")
        if (!hasMaxCompletionTokens && "max_tokens" !in extraKeysLower) {
            fields["max_tokens"] = JsonPrimitive(maxOutputTokens)
        }
        if (reasoningEffort != null && "reasoning_effort" !in extraKeysLower) {
            fields["reasoning_effort"] = JsonPrimitive(reasoningEffort)
        }
        if ("response_format" !in extraKeysLower) {
            when (effectiveResponseFormat) {
                OpenAiResponseFormat.JSON_SCHEMA -> {
                    fields["response_format"] = buildJsonObject {
                        put("type", "json_schema")
                        putJsonObject("json_schema") {
                            put("name", "translations")
                            put("strict", true)
                            put("schema", translationsJsonSchema(extractTerms))
                        }
                    }
                }
                OpenAiResponseFormat.JSON_OBJECT -> {
                    fields["response_format"] = buildJsonObject {
                        put("type", "json_object")
                    }
                }
                OpenAiResponseFormat.OFF -> Unit
            }
        }
        if (extraBody != null) {
            for ((k, v) in extraBody) {
                // Remove any differently-cased key that collides with the user's extra key.
                val colliding = fields.keys.firstOrNull { it.equals(k, ignoreCase = true) && it != k }
                if (colliding != null) fields.remove(colliding)
                fields[k] = v
            }
        }
        return JsonObject(fields).toString()
    }

    private fun parseContent(body: String, expected: Int): String {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "unexpected OpenAI-compatible response"),
            )

        checkChoicesFinishReason(root, expected, id)

        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "OpenAI-compatible response has no choices"),
            )

        val messageText = when (val content = (choice["message"] as? JsonObject)?.get("content")) {
            is JsonPrimitive -> content.contentOrNull
            is JsonArray -> content.mapNotNull { part ->
                val obj = part as? JsonObject ?: return@mapNotNull null
                when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
                    "text", "output_text", null -> (obj["text"] as? JsonPrimitive)?.contentOrNull
                    else -> null
                }
            }.joinToString("")
            else -> null
        }
        // Older/legacy-compatible servers answer with choices[0].text instead
        // of a message object; keep that as the fallback.
        val rawText = (messageText ?: (choice["text"] as? JsonPrimitive)?.contentOrNull)?.trim()
        val text = rawText?.let(::stripLeadingThinkBlocks)?.trim()

        return text?.takeIf { it.isNotBlank() }
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "OpenAI-compatible returned empty text"),
            )
    }

    private fun stripLeadingThinkBlocks(raw: String): String {
        var current = raw
        while (true) {
            val match = LEADING_THINK_BLOCK.find(current) ?: return current
            current = current.substring(match.range.last + 1)
        }
    }

    private companion object {
        const val DEFAULT_MAX_OUTPUT = 4_096
        const val REASONING_DEFAULT_MAX_OUTPUT = 16_384
        val LEADING_THINK_BLOCK = Regex(
            "^\\s*<think\\b[^>]*>.*?</think>\\s*",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
    }
}
