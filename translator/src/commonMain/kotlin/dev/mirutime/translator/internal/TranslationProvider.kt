package dev.mirutime.translator.internal

import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationRequestMeta
import dev.mirutime.translator.TranslationUnit

internal data class ProviderRequest(
    val units: List<TranslationUnit>,
    val source: LanguageCode?,
    val target: LanguageCode,
    val prompt: PromptSpec?,
    val meta: TranslationRequestMeta? = null,
)

internal data class ProviderResult(
    val translations: Map<String, String>,
    val model: String?,
    val detectedSource: LanguageCode? = null,
    /**
     * Raw JSON array of LLM-extracted glossary terms, aggregated over all
     * groups; null when any group omitted or malformed `terms`, `"[]"` for a
     * successful empty extraction.
     */
    val termsJson: String? = null,
)

internal interface TranslationProvider {
    val id: ProviderId

    suspend fun translate(request: ProviderRequest): ProviderResult

    suspend fun detect(text: String, meta: TranslationRequestMeta? = null): LanguageCode? = null
}
