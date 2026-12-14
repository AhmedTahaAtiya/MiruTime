package dev.mirutime.app.features.manga

import dev.mirutime.app.features.settings.data.NovelPrompt
import dev.mirutime.app.features.translation.data.composePrompt
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.isLlm

/**
 * Builds the [PromptSpec] sent for manga bubbles on LLM providers.
 *
 * Non-LLM providers (Google, DeepL, Yandex) ignore prompts cleanly by returning `null` here so
 * editing a global or per-book LLM prompt never invalidates non-LLM manga caches.
 */
object MangaPromptPlanner {

    internal const val MANGA_DEFAULT_PROMPT: String =
        "Translate manga/comic speech bubbles from {source_language} to {target_language}. " +
            "The input is a JSON array of objects with id, text, and optional max fields, ordered in reading order on the page. " +
            "Use surrounding bubbles as dialogue context (pronouns, gender, tone, split sentences) while translating " +
            "each item naturally and concisely in spoken comic style. " +
            "When an item has a max field, keep the translation within that character limit by tightening phrasing rather than dropping meaning. " +
            "Return only JSON with a translations array; each item must contain the exact id copied from the input and the translated text. " +
            "Do not merge, drop, renumber, or reorder items."

    internal const val MANGA_CONTRACT_SUFFIX: String =
        "The input is a JSON array of manga bubbles ({id, text, max}) in reading order. " +
            "Use adjacent bubbles as context, respect the max character limit when present, and return only JSON " +
            "{\"translations\":[{\"id\":\"...\",\"text\":\"...\"}]} with exact input ids and item count."

    fun isLlmProvider(provider: ProviderId): Boolean = provider.isLlm

    fun resolvePrompt(
        provider: ProviderId,
        mangaPrompt: String,
        novelPrompt: NovelPrompt?,
    ): PromptSpec? {
        if (!isLlmProvider(provider)) return null
        val custom = composePrompt(
            base = mangaPrompt,
            override = novelPrompt?.prompt.orEmpty(),
            append = novelPrompt?.append == true,
        )
        return if (custom == null) {
            PromptSpec(text = MANGA_DEFAULT_PROMPT, version = "manga-default-1")
        } else {
            PromptSpec(
                text = custom.text + "\n\n" + MANGA_CONTRACT_SUFFIX,
                version = "manga-custom-1",
            )
        }
    }
}
