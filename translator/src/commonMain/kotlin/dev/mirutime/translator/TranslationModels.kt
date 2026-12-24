package dev.mirutime.translator

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Canonical BCP-47 language tag. */
@JvmInline
value class LanguageCode private constructor(val value: String) {
    override fun toString(): String = value

    companion object {
        fun parse(raw: String): LanguageCode {
            val cleaned = raw.trim().replace('_', '-')
            require(cleaned.isNotEmpty()) { "language code is blank" }
            require(!cleaned.equals("auto", ignoreCase = true)) {
                "auto must be represented as null source"
            }

            val parts = cleaned.split('-')
            val language = parts.first().lowercase()
            val normalized = buildList {
                add(language)
                for (part in parts.drop(1)) {
                    when (part.length) {
                        4 -> add(part.lowercase().replaceFirstChar { it.uppercase() })
                        2, 3 -> add(part.uppercase())
                        else -> add(part.lowercase())
                    }
                }
            }
            return LanguageCode(normalized.joinToString("-"))
        }
    }
}

enum class ProviderId {
    GOOGLE_PA,
    GOOGLE_FREE,
    GEMINI,
    OPENAI,
    OPENAI_COMPATIBLE,
    ANTHROPIC,
    DEEPL,
    YANDEX_CLOUD,

    /**
     * Unofficial Yandex Translate endpoint (`srv=android`). Experimental and opt-in only:
     * no SLA, and the endpoint may break or block requests at any time.
     */
    YANDEX_FREE,

    /**
     * Unofficial Yandex browser page-translation endpoint (`srv=yabrowser`). Experimental
     * and opt-in only: no SLA, and the endpoint may break or block requests at any time.
     */
    YANDEX_PA;

    companion object {
        fun from(raw: String): ProviderId? =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
    }
}

/** Providers that accept a prompt and can return an LLM `terms` array. */
val ProviderId.isLlm: Boolean
    get() = when (this) {
        ProviderId.GEMINI,
        ProviderId.OPENAI,
        ProviderId.OPENAI_COMPATIBLE,
        ProviderId.ANTHROPIC,
        -> true

        else -> false
    }

enum class TranslationScope {
    STANDARD,
    FULL,
}

data class PromptSpec(
    val text: String,
    val version: String = "",
    /**
     * Per-request instructions appended after the rendered base prompt (or
     * built-in default prompt when [text] is blank). Excluded from cache
     * prompt identity (`promptHash`).
     */
    val ephemeralAppendix: String? = null,
    /**
     * Ask the provider for the glossary `terms` array. Strict structured-output
     * providers only accept a schema where every property is required, so the
     * field is offered only when a caller actually wants terms.
     */
    val extractTerms: Boolean = false,
)

data class TranslationRevision(
    val sourceHash: String = "",
    val pipelineVersion: String = "1",
)

data class TranslationUnit(
    val id: String,
    val text: String,
    /**
     * Optional character budget for the translation (manga bubbles are small). Zero means no limit.
     * Providers are asked to fit the budget; callers still validate and may shorten afterwards.
     */
    val maxChars: Int = 0,
)

enum class OpenAiResponseFormat {
    JSON_OBJECT,
    JSON_SCHEMA,
    OFF,
    ;

    companion object {
        fun from(raw: String?): OpenAiResponseFormat? = when (raw?.trim()?.lowercase()) {
            "json_object" -> JSON_OBJECT
            "json_schema" -> JSON_SCHEMA
            "off", "none" -> OFF
            else -> null
        }
    }
}

data class BatchTranslationRequest(
    val bookId: Long,
    val chapterKey: String,
    val units: List<TranslationUnit>,
    val source: LanguageCode?,
    val target: LanguageCode,
    val provider: ProviderId,
    val prompt: PromptSpec? = null,
    val scope: TranslationScope = TranslationScope.STANDARD,
    val revision: TranslationRevision = TranslationRevision(),
    val meta: TranslationRequestMeta? = null,
)

data class BatchTranslationResult(
    val translations: Map<String, String>,
    val provider: ProviderId,
    val model: String?,
    val promptHash: String,
    val detectedSource: LanguageCode?,
    /**
     * Raw JSON array of LLM-extracted glossary terms; null when the provider
     * omitted or malformed `terms`, `"[]"` when it returned an empty array.
     */
    val termsJson: String? = null,
)

/**
 * Metadata batch (book title, synopsis, chapter titles). Never spends LLM or
 * paid providers: an explicit free [provider] is honored, anything else walks
 * the free chain (PA first).
 */
data class MetadataTranslationRequest(
    val bookId: Long,
    val key: String,
    val units: List<TranslationUnit>,
    val source: LanguageCode?,
    val target: LanguageCode,
    val provider: ProviderId,
    val prompt: PromptSpec? = null,
    val meta: TranslationRequestMeta? = null,
)

data class TitleTranslationRequest(
    val bookId: Long,
    val title: String,
    val source: LanguageCode?,
    val target: LanguageCode,
    val provider: ProviderId,
    val prompt: PromptSpec? = null,
    val meta: TranslationRequestMeta? = null,
)

data class TranslationProviderConfig(
    val provider: ProviderId,
    val apiKeys: List<String> = emptyList(),
    val model: String? = null,
    val baseUrl: String? = null,
    val maxOutputTokens: Int? = null,
    val timeout: Duration = 180.seconds,
    val maxAttempts: Int = 6,
    /**
     * Character budget for one request. `null` or a non-positive value means auto:
     * LLM providers derive it from [maxOutputTokens], other providers use their hard
     * endpoint limit.
     */
    val maxCharsPerRequest: Int? = null,
    val folderId: String? = null,
    val useJsonSchema: Boolean = false,
    val reasoningEffort: String? = null,
    val responseFormat: OpenAiResponseFormat? = null,
    val extraBodyJson: String? = null,
    /** Raw newline-separated `Name: Value` headers; parsed and validated inside OpenAiCompatibleProvider. */
    val customHeadersRaw: String? = null,
    val responsePath: String? = null,
    /** When true, passes per-request `timeoutMs` into [TranslationHttpClient] (used by test probes). */
    val budgetedHttpTimeout: Boolean = false,
    /**
     * Maximum number of chunks/batches translated concurrently. The app configures
     * this per provider because every operator has its own rate limits. Defaults:
     * Google Free, Google PA and Yandex PA — 8; everything else, including all
     * AI providers — 1 (conservative; override per operator in app settings).
     */
    val chunkConcurrency: Int = when (provider) {
        ProviderId.GOOGLE_FREE, ProviderId.GOOGLE_PA, ProviderId.YANDEX_PA -> 8
        else -> 1
    },
) {
    override fun toString(): String =
        "TranslationProviderConfig(provider=$provider, " +
            "apiKeys=${apiKeys.map { "***" }}, model=$model, baseUrl=$baseUrl, " +
            "maxOutputTokens=$maxOutputTokens, timeout=$timeout, maxAttempts=$maxAttempts, " +
            "maxCharsPerRequest=$maxCharsPerRequest, folderId=$folderId, " +
            "useJsonSchema=$useJsonSchema, reasoningEffort=$reasoningEffort, " +
            "responseFormat=$responseFormat, hasExtraBody=${!extraBodyJson.isNullOrBlank()}, " +
            "hasCustomHeaders=${!customHeadersRaw.isNullOrBlank()}, " +
            "responsePath=$responsePath, budgetedHttpTimeout=$budgetedHttpTimeout, " +
            "chunkConcurrency=$chunkConcurrency)"
}
