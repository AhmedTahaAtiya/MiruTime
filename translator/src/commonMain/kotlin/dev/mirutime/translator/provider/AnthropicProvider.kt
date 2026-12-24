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
import dev.mirutime.translator.internal.splitToBudget
import dev.mirutime.translator.internal.translationsJsonSchema
import dev.mirutime.translator.internal.withProviderTimeout
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.TimeSource

internal class AnthropicProvider(
    private val http: TranslationHttpClient,
    config: TranslationProviderConfig,
    timeSource: TimeSource,
    private val eventListener: TranslationEventListener? = null,
) : TranslationProvider {
    override val id: ProviderId = ProviderId.ANTHROPIC

    private val model = config.model?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
    private val endpoint = (config.baseUrl?.trimEnd('/') ?: BASE_URL) + "/v1/messages"
    private val logHost = extractHost(endpoint)
    private val timeout = config.timeout
    private val timeoutMs = if (config.budgetedHttpTimeout) timeout.inWholeMilliseconds else null
    private val maxOutputTokens = config.maxOutputTokens
    private val maxTokens = maxOutputTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS
    private val reasoningEffort = normalizeReasoningEffort(config.reasoningEffort)
    private val thinkingMode = resolveAnthropicThinking(model, reasoningEffort, maxTokens)
    private val maxCharsPerRequest = config.maxCharsPerRequest
    private val concurrency = config.chunkConcurrency.coerceIn(1, 32)
    private val keys = KeyRotator(config.apiKeys, timeSource = timeSource)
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
            maxOutputTokens = maxTokens,
            defaultMaxOutputTokens = DEFAULT_MAX_TOKENS,
            target = request.target,
            reasoningEffort = (thinkingMode as? AnthropicThinking.Adaptive)?.effort,
            reservedReasoningTokens = (thinkingMode as? AnthropicThinking.LegacyBudget)?.tokens,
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
                        "x-api-key" to key.orEmpty(),
                        "anthropic-version" to ANTHROPIC_VERSION,
                    ),
                    timeoutMs = timeoutMs,
                )
            }
        },
        parse = { response ->
            parseResponse(parseContent(response.bodyAsText(), group.size), group, id)
        },
        logContext = ExecutionLogContext(meta, group.size, group.sumOf { it.text.length }),
    )

    private fun body(prompt: String, input: String, extractTerms: Boolean): String = buildJsonObject {
        put("model", model)
        put("max_tokens", maxTokens)
        put("system", prompt)
        when (thinkingMode) {
            AnthropicThinking.Default -> Unit
            AnthropicThinking.Disabled -> putJsonObject("thinking") {
                put("type", "disabled")
            }
            is AnthropicThinking.LegacyBudget -> putJsonObject("thinking") {
                put("type", "enabled")
                put("budget_tokens", thinkingMode.tokens)
            }
            is AnthropicThinking.Adaptive -> putJsonObject("thinking") {
                put("type", "adaptive")
            }
        }
        putJsonArray("messages") {
            add(
                buildJsonObject {
                    put("role", "user")
                    put("content", input)
                },
            )
        }
        putJsonObject("output_config") {
            if (thinkingMode is AnthropicThinking.Adaptive) {
                put("effort", thinkingMode.effort)
            }
            putJsonObject("format") {
                put("type", "json_schema")
                put("schema", translationsJsonSchema(extractTerms))
            }
        }
    }.toString()

    private fun parseContent(body: String, expected: Int): String {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "unexpected Anthropic response"),
            )

        when (root["stop_reason"]?.jsonPrimitive?.contentOrNull) {
            "max_tokens", "model_context_window_exceeded" -> throw TranslationFailure(
                TranslationError.Truncated(id, expected, 0),
            )
            "refusal" -> throw TranslationFailure(
                TranslationError.ContentBlocked(id, "refusal"),
            )
            "schema_enforcement_failed" -> throw TranslationFailure(
                TranslationError.InvalidResponse(id, "Anthropic schema enforcement failed"),
            )
        }

        val content = root["content"]?.jsonArray
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "Anthropic returned no content"),
            )
        val text = buildString {
            for (part in content) {
                val obj = part as? JsonObject ?: continue
                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> append(obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    "refusal" -> throw TranslationFailure(
                        TranslationError.ContentBlocked(id, "refusal"),
                    )
                }
            }
        }.trim()

        return text.takeIf { it.isNotBlank() }
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "Anthropic returned empty text"),
            )
    }

    private sealed interface AnthropicThinking {
        data object Default : AnthropicThinking
        data object Disabled : AnthropicThinking
        data class LegacyBudget(val tokens: Int) : AnthropicThinking
        data class Adaptive(val effort: String) : AnthropicThinking
    }

    private companion object {
        const val BASE_URL = "https://api.anthropic.com"
        const val DEFAULT_MODEL = "claude-sonnet-5-5"
        const val DEFAULT_MAX_TOKENS = 65_536
        const val ANTHROPIC_VERSION = "2023-06-01"
        const val MIN_LEGACY_BUDGET_TOKENS = 1_024
        val LEGACY_EFFORT_BUDGETS = mapOf(
            "low" to 1_024,
            "medium" to 4_096,
            "high" to 16_384,
            "xhigh" to 32_768,
            "max" to 32_768,
        )
        val ADAPTIVE_EFFORT_LEVELS = setOf("low", "medium", "high", "xhigh", "max")
        val LEGACY_CLAUDE_REGEX = Regex("claude-(?:3-7|(?:sonnet|opus|haiku)-4-(?:[015](?!\\d)|2025))")

        private fun isLegacyBudgetClaude(model: String): Boolean =
            LEGACY_CLAUDE_REGEX.containsMatchIn(model.trim().lowercase())

        private fun resolveAnthropicThinking(
            model: String,
            effort: String?,
            maxTokens: Int,
        ): AnthropicThinking {
            if (effort == null) return AnthropicThinking.Default
            if (effort == "off" || effort == "none") return AnthropicThinking.Disabled
            if (isLegacyBudgetClaude(model)) {
                val raw = LEGACY_EFFORT_BUDGETS[effort] ?: return AnthropicThinking.Default
                // Anthropic requires 1024 <= budget_tokens < max_tokens.
                if (maxTokens <= MIN_LEGACY_BUDGET_TOKENS) return AnthropicThinking.Default
                val clamped = raw
                    .coerceAtMost(maxTokens - MIN_LEGACY_BUDGET_TOKENS)
                    .coerceAtLeast(MIN_LEGACY_BUDGET_TOKENS)
                return AnthropicThinking.LegacyBudget(clamped)
            }
            if (effort !in ADAPTIVE_EFFORT_LEVELS) return AnthropicThinking.Default
            return AnthropicThinking.Adaptive(effort)
        }
    }
}
