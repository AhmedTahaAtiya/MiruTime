package dev.mirutime.app.features.settings.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.mirutime.app.R
import dev.mirutime.app.features.manga.MangaFeature
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.translator.OpenAiResponseFormat
import dev.mirutime.translator.ProviderId
import dev.mirutime.uikit.ChoiceOption
import dev.mirutime.uikit.ChoiceSheet
import dev.mirutime.uikit.MiruChipFlow
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruRowDivider
import dev.mirutime.uikit.MiruSectionCard
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.SettingsPage
import dev.mirutime.uikit.SettingsSliderRow
import dev.mirutime.uikit.SettingsTextField
import dev.mirutime.uikit.SettingsValueRow
import kotlin.math.abs
import kotlin.math.roundToInt

private val GeminiModels = listOf(
    "gemini-3.5-flash-lite",
    "gemini-3.1-flash-lite",
    // Kept as a fallback: not deprecated, but limited to accounts that already
    // used it, so it is no longer the default.
    "gemini-2.5-flash-lite",
)
private val OpenAiModels = listOf("gpt-4o-mini", "gpt-4o", "gpt-4.1-mini", "deepseek-chat", "mistral-small-latest")

internal val MaxOutputTokenStops = listOf(0, 2_000, 4_000, 8_000, 12_000, 16_000, 24_000, 32_000, 48_000, 64_000)

internal fun maxOutputTokensToStopIndex(tokens: Int): Int {
    if (tokens <= 0) return 0
    return MaxOutputTokenStops.indices.minBy { index -> abs(MaxOutputTokenStops[index] - tokens) }
}

internal fun stopIndexToMaxOutputTokens(raw: Float): Int =
    MaxOutputTokenStops[raw.roundToInt().coerceIn(0, MaxOutputTokenStops.lastIndex)]

private enum class ProviderSheet {
    ChooseProvider,
    OpenAiCompatibleApiParams,
    SystemPrompt,
    MangaPrompt,
    GeminiReasoning,
    OpenAiReasoning,
    OpenAiCompatibleReasoning,
    AnthropicReasoning,
}

// Translation service: the provider choice, its keys/models, the request
// limits, the LLM prompt and the per-novel prompt list. Split out of the
// Translation screen so the everyday pair/mode controls stay at the top level.
@Composable
fun TranslationProviderScreen(
    contentPadding: PaddingValues,
    onOpen: (String) -> Unit,
) {
    val s = AppSettings
    var activeSheet by remember { mutableStateOf<ProviderSheet?>(null) }
    val providerOption = TranslationProviderOption.from(s.provider)
    val isLlm = providerOption.isLlm
    // Both editable OpenAI base URLs carry the key and chapter text, so the
    // shared endpoint policy guards them alike: a LAN host needs Android 17's
    // local-network grant, a public http host is rejected.
    val endpointProvider = when (providerOption) {
        TranslationProviderOption.OpenAi -> ProviderId.OPENAI
        TranslationProviderOption.OpenAiCompatible -> ProviderId.OPENAI_COMPATIBLE
        else -> ProviderId.GOOGLE_PA
    }
    val endpointBaseUrl = when (providerOption) {
        TranslationProviderOption.OpenAi -> s.openAiBaseUrl
        TranslationProviderOption.OpenAiCompatible -> s.openAiCompatibleBaseUrl
        else -> ""
    }
    val localNetwork = rememberLocalNetworkPermission(
        provider = endpointProvider,
        baseUrl = endpointBaseUrl,
    )
    val mangaContext = LocalContext.current
    val mangaAvailable = MangaFeature.available(mangaContext)

    SettingsPage(contentPadding) {
        item(key = "provider") {
            MiruSectionCard(
                title = stringResource(R.string.st_tr_provider),
                contentPadding = PaddingValues(0.dp),
            ) {
                SettingsValueRow(
                    title = stringResource(providerOption.label),
                    subtitle = stringResource(providerOption.description),
                    value = stringResource(R.string.st_tr_provider_change),
                    onClick = { activeSheet = ProviderSheet.ChooseProvider },
                )
            }
        }
        when (providerOption) {
            TranslationProviderOption.GooglePa -> item(key = "pa") {
                MiruSectionCard(
                    title = stringResource(R.string.st_tr_pa_keys),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    ApiKeysField(
                        labelRes = R.string.st_tr_keys_label,
                        value = s.googlePaKeys,
                        onChange = { s.googlePaKeys = it },
                        placeholder = "AIzaSy…\nAIzaSy…",
                        tipRes = R.string.st_tr_pa_keys_tip,
                    )
                }
            }
            TranslationProviderOption.Gemini -> item(key = "gemini") {
                MiruSectionCard(
                    title = stringResource(R.string.st_provider_gemini),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    ApiKeysField(
                        labelRes = R.string.st_tr_gemini_key,
                        value = s.geminiKeys,
                        onChange = { s.geminiKeys = it },
                        placeholder = "AIzaSy…\nAIzaSy…",
                        tipRes = R.string.st_tr_gemini_key_tip,
                    )
                    MiruRowDivider()
                    SettingsTextField(
                        label = stringResource(R.string.st_tr_model),
                        value = s.geminiModel,
                        onChange = { s.geminiModel = it },
                        tip = stringResource(R.string.st_tr_gemini_model_tip),
                    )
                    ModelChips(models = GeminiModels, selected = s.geminiModel, onPick = { s.geminiModel = it })
                    val geminiFamily = geminiThinkingFamily(s.geminiModel)
                    if (geminiFamily != GeminiThinkingFamily.Unsupported) {
                        MiruRowDivider()
                        SettingsValueRow(
                            title = stringResource(R.string.st_tr_reasoning_effort),
                            value = reasoningEffortLabel(
                                effectiveGeminiEffortForUi(s.geminiReasoningEffort, geminiFamily),
                            ),
                            onClick = { activeSheet = ProviderSheet.GeminiReasoning },
                        )
                    }
                }
            }
            TranslationProviderOption.OpenAi -> item(key = "openai") {
                MiruSectionCard(
                    title = stringResource(R.string.st_provider_openai),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    SettingsTextField(
                        label = stringResource(R.string.st_tr_openai_url),
                        value = s.openAiBaseUrl,
                        onChange = { s.openAiBaseUrl = it },
                        tip = stringResource(R.string.st_tr_openai_url_tip),
                        error = localNetwork.errorRes?.let { stringResource(it) },
                    )
                    if (localNetwork.required) {
                        LocalNetworkGrantRow(localNetwork)
                    }
                    MiruRowDivider()
                    ApiKeysField(
                        labelRes = R.string.st_tr_openai_keys,
                        value = s.openAiKeys,
                        onChange = { s.openAiKeys = it },
                        placeholder = "sk-…\nsk-…",
                        tipRes = R.string.st_tr_openai_keys_tip,
                    )
                    MiruRowDivider()
                    SettingsTextField(
                        label = stringResource(R.string.st_tr_model),
                        value = s.openAiModel,
                        onChange = { s.openAiModel = it },
                        tip = stringResource(R.string.st_tr_openai_model_tip),
                    )
                    ModelChips(models = OpenAiModels, selected = s.openAiModel, onPick = { s.openAiModel = it })
                    MiruRowDivider()
                    SettingsValueRow(
                        title = stringResource(R.string.st_tr_reasoning_effort),
                        value = reasoningEffortLabel(normalizedEffort(s.openAiReasoningEffort)),
                        onClick = { activeSheet = ProviderSheet.OpenAiReasoning },
                    )
                }
            }
            TranslationProviderOption.OpenAiCompatible -> item(key = "openai_compatible") {
                MiruSectionCard(
                    title = stringResource(R.string.st_provider_openai_compatible),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    SettingsTextField(
                        label = stringResource(R.string.st_tr_openai_url),
                        value = s.openAiCompatibleBaseUrl,
                        onChange = { s.openAiCompatibleBaseUrl = it },
                        tip = stringResource(R.string.st_tr_openai_compatible_url_tip),
                        error = localNetwork.errorRes?.let { stringResource(it) },
                    )
                    if (localNetwork.required) {
                        LocalNetworkGrantRow(localNetwork)
                    }
                    MiruRowDivider()
                    ApiKeysField(
                        labelRes = R.string.st_tr_openai_keys,
                        value = s.openAiCompatibleKeys,
                        onChange = { s.openAiCompatibleKeys = it },
                        placeholder = "sk-…\nsk-…",
                        tipRes = R.string.st_tr_openai_compatible_keys_tip,
                    )
                    MiruRowDivider()
                    SettingsTextField(
                        label = stringResource(R.string.st_tr_model),
                        value = s.openAiCompatibleModel,
                        onChange = { s.openAiCompatibleModel = it },
                        tip = stringResource(R.string.st_tr_openai_compatible_model_tip),
                    )
                    MiruRowDivider()
                    SettingsValueRow(
                        title = stringResource(R.string.st_tr_reasoning_effort),
                        value = reasoningEffortLabel(normalizedEffort(s.openAiCompatibleReasoningEffort)),
                        onClick = { activeSheet = ProviderSheet.OpenAiCompatibleReasoning },
                    )
                    MiruRowDivider()
                    val overridesCount = listOf(
                        parseResponseFormatOption(s.openAiCompatibleResponseFormat) != OpenAiResponseFormat.JSON_OBJECT,
                        s.openAiCompatibleHeaders.isNotBlank(),
                        s.openAiCompatibleExtraBody.isNotBlank(),
                        s.openAiCompatibleResponsePath.isNotBlank(),
                    ).count { it }
                    SettingsValueRow(
                        title = stringResource(R.string.st_tr_api_params),
                        subtitle = stringResource(R.string.st_tr_api_params_desc),
                        value = if (overridesCount == 0) {
                            stringResource(R.string.st_tr_prompt_default)
                        } else {
                            stringResource(R.string.st_tr_api_params_active_fmt, overridesCount)
                        },
                        onClick = { activeSheet = ProviderSheet.OpenAiCompatibleApiParams },
                    )
                }
            }
            TranslationProviderOption.Anthropic -> item(key = "anthropic") {
                MiruSectionCard(
                    title = stringResource(R.string.st_provider_anthropic),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    ApiKeysField(
                        labelRes = R.string.st_tr_anthropic_keys,
                        value = s.anthropicKeys,
                        onChange = { s.anthropicKeys = it },
                        placeholder = "sk-ant-…\nsk-ant-…",
                        tipRes = R.string.st_tr_anthropic_keys_tip,
                    )
                    MiruRowDivider()
                    SettingsTextField(
                        label = stringResource(R.string.st_tr_model),
                        value = s.anthropicModel,
                        onChange = { s.anthropicModel = it },
                        tip = stringResource(R.string.st_tr_anthropic_model_tip),
                    )
                    MiruRowDivider()
                    SettingsValueRow(
                        title = stringResource(R.string.st_tr_reasoning_effort),
                        value = reasoningEffortLabel(effectiveAnthropicEffortForUi(s.anthropicReasoningEffort)),
                        onClick = { activeSheet = ProviderSheet.AnthropicReasoning },
                    )
                }
            }
            TranslationProviderOption.DeepL -> item(key = "deepl") {
                MiruSectionCard(
                    title = stringResource(R.string.st_provider_deepl),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    ApiKeysField(
                        labelRes = R.string.st_tr_deepl_keys,
                        value = s.deeplKeys,
                        onChange = { s.deeplKeys = it },
                        placeholder = "…:fx\n…:fx",
                        tipRes = R.string.st_tr_deepl_keys_tip,
                    )
                }
            }
            TranslationProviderOption.YandexCloud -> item(key = "yandex_cloud") {
                MiruSectionCard(
                    title = stringResource(R.string.st_provider_yandex_cloud),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    ApiKeysField(
                        labelRes = R.string.st_tr_yandex_cloud_keys,
                        value = s.yandexCloudKeys,
                        onChange = { s.yandexCloudKeys = it },
                        placeholder = "AQVN…\nAQVN…",
                        tipRes = R.string.st_tr_yandex_cloud_keys_tip,
                    )
                    MiruRowDivider()
                    SettingsTextField(
                        label = stringResource(R.string.st_tr_yandex_cloud_folder),
                        value = s.yandexCloudFolderId,
                        onChange = { s.yandexCloudFolderId = it },
                        tip = stringResource(R.string.st_tr_yandex_cloud_folder_tip),
                    )
                }
            }
            TranslationProviderOption.GoogleFree,
            TranslationProviderOption.YandexFree,
            TranslationProviderOption.YandexPa -> Unit
        }
        item(key = "test") {
            ProviderTestCard(
                providerOption = providerOption,
                localNetworkRequired = localNetwork.required,
                localNetworkDenied = localNetwork.denied,
                onOpenLogs = { onOpen(SettingsRoutes.TranslationLogs) },
            )
        }
        item(key = "advanced") {
            val maxConcurrency = providerOption.maxChunkConcurrency
            val concurrency = s.chunkConcurrency.coerceIn(1, maxConcurrency)
            MiruSectionCard(
                title = stringResource(R.string.st_tr_advanced),
                description = stringResource(R.string.st_tr_advanced_desc),
                contentPadding = PaddingValues(0.dp),
            ) {
                SettingsSliderRow(
                    title = stringResource(R.string.st_tr_timeout),
                    subtitle = stringResource(R.string.st_tr_timeout_desc),
                    valueText = stringResource(R.string.st_tr_seconds_fmt, s.timeoutSeconds),
                    value = s.timeoutSeconds.toFloat(),
                    range = 30f..600f,
                    steps = 18,
                    onChange = { s.timeoutSeconds = it.toInt() / 30 * 30 },
                )
                MiruRowDivider()
                SettingsSliderRow(
                    title = stringResource(R.string.st_tr_attempts),
                    subtitle = stringResource(R.string.st_tr_attempts_desc),
                    valueText = s.maxAttempts.toString(),
                    value = s.maxAttempts.toFloat(),
                    range = 1f..10f,
                    steps = 8,
                    onChange = { s.maxAttempts = it.toInt() },
                )
                MiruRowDivider()
                SettingsSliderRow(
                    title = stringResource(R.string.st_tr_max_chars),
                    subtitle = stringResource(R.string.st_tr_max_chars_desc),
                    valueText = if (s.maxCharsPerRequest == 0) {
                        stringResource(R.string.st_tr_tokens_auto)
                    } else {
                        s.maxCharsPerRequest.toString()
                    },
                    value = s.maxCharsPerRequest.toFloat(),
                    range = 0f..50_000f,
                    steps = 49,
                    onChange = { s.maxCharsPerRequest = it.toInt() / 1_000 * 1_000 },
                )
                MiruRowDivider()
                SettingsSliderRow(
                    title = stringResource(R.string.st_tr_concurrency),
                    subtitle = stringResource(R.string.st_tr_concurrency_desc),
                    valueText = concurrency.toString(),
                    value = concurrency.toFloat(),
                    range = 1f..maxConcurrency.toFloat(),
                    steps = maxConcurrency - 2,
                    onChange = { s.chunkConcurrency = it.toInt().coerceIn(1, maxConcurrency) },
                )
            }
        }
        if (isLlm) {
            item(key = "prompts") {
                MiruSectionCard(
                    title = stringResource(R.string.st_tr_prompts),
                    description = stringResource(R.string.st_tr_prompts_desc),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    SettingsValueRow(
                        title = stringResource(R.string.st_tr_system_prompt),
                        value = if (s.activePrompt.isBlank()) {
                            stringResource(R.string.st_tr_prompt_default)
                        } else {
                            stringResource(R.string.st_tr_prompt_custom)
                        },
                        onClick = { activeSheet = ProviderSheet.SystemPrompt },
                    )
                    if (mangaAvailable) {
                        MiruRowDivider()
                        SettingsValueRow(
                            title = stringResource(R.string.st_tr_manga_prompt),
                            subtitle = stringResource(R.string.st_tr_manga_prompt_desc),
                            value = if (s.mangaPrompt.isBlank()) {
                                stringResource(R.string.st_tr_prompt_default)
                            } else {
                                stringResource(R.string.st_tr_prompt_custom)
                            },
                            onClick = { activeSheet = ProviderSheet.MangaPrompt },
                        )
                    }
                    MiruRowDivider()
                    SettingsValueRow(
                        title = stringResource(R.string.st_tr_novel_prompts),
                        subtitle = stringResource(R.string.st_tr_novel_prompts_desc),
                        value = stringResource(R.string.st_tr_novel_prompts_count_fmt, s.novelPrompts.size),
                        onClick = { onOpen(SettingsRoutes.NovelPrompts) },
                    )
                }
            }
            item(key = "limits") {
                MiruSectionCard(
                    title = stringResource(R.string.st_tr_limits),
                    description = stringResource(R.string.st_tr_limits_desc),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    SettingsSliderRow(
                        title = stringResource(R.string.st_tr_tokens),
                        subtitle = stringResource(R.string.st_tr_tokens_desc),
                        valueText = if (s.maxOutputTokens == 0) {
                            stringResource(R.string.st_tr_tokens_auto)
                        } else {
                            s.maxOutputTokens.toString()
                        },
                        value = maxOutputTokensToStopIndex(s.maxOutputTokens).toFloat(),
                        range = 0f..MaxOutputTokenStops.lastIndex.toFloat(),
                        steps = MaxOutputTokenStops.size - 2,
                        onChange = { s.maxOutputTokens = stopIndexToMaxOutputTokens(it) },
                    )
                }
            }
        }
    }

    when (activeSheet) {
        ProviderSheet.ChooseProvider -> ChoiceSheet(
            title = stringResource(R.string.st_tr_provider_choose),
            description = stringResource(R.string.st_tr_provider_desc),
            options = TranslationProviderOption.entries.map { option ->
                ChoiceOption(
                    key = option.key,
                    label = stringResource(option.label),
                    description = stringResource(option.description),
                )
            },
            selected = s.provider,
            onSelect = { picked -> s.provider = picked },
            onClose = { activeSheet = null },
        )
        ProviderSheet.OpenAiCompatibleApiParams -> OpenAiCompatibleApiParamsSheet(
            onClose = { activeSheet = null },
        )
        ProviderSheet.SystemPrompt -> PromptManagerSheet(
            onClose = { activeSheet = null },
            rawMode = s.promptRawMode,
            onRawModeChange = { s.promptRawMode = it },
        )
        ProviderSheet.MangaPrompt -> PromptManagerSheet(
            onClose = { activeSheet = null },
            titleRes = R.string.st_tr_manga_prompt,
            descriptionRes = R.string.st_tr_manga_prompt_sheet_desc,
            initialText = s.mangaPrompt,
            onSaveText = { s.mangaPrompt = it },
        )
        ProviderSheet.GeminiReasoning -> {
            val geminiFamily = geminiThinkingFamily(s.geminiModel)
            if (geminiFamily == GeminiThinkingFamily.Unsupported) {
                activeSheet = null
            } else {
                val isGemini25 = geminiFamily == GeminiThinkingFamily.Budget25
                val options = if (isGemini25) {
                    listOf(
                        defaultReasoningOption(),
                        ChoiceOption(
                            "off",
                            stringResource(R.string.st_tr_reasoning_off),
                            pluralStringResource(R.plurals.st_tr_reasoning_gemini_tokens, 0, 0),
                        ),
                        ChoiceOption(
                            "minimal",
                            stringResource(R.string.st_tr_reasoning_minimal),
                            pluralStringResource(R.plurals.st_tr_reasoning_gemini_tokens, 512, 512),
                        ),
                        ChoiceOption(
                            "low",
                            stringResource(R.string.st_tr_reasoning_low),
                            pluralStringResource(R.plurals.st_tr_reasoning_gemini_tokens, 1_024, 1_024),
                        ),
                        ChoiceOption(
                            "medium",
                            stringResource(R.string.st_tr_reasoning_medium),
                            pluralStringResource(R.plurals.st_tr_reasoning_gemini_tokens, 4_096, 4_096),
                        ),
                        ChoiceOption(
                            "high",
                            stringResource(R.string.st_tr_reasoning_high),
                            pluralStringResource(R.plurals.st_tr_reasoning_gemini_tokens, 16_384, 16_384),
                        ),
                    )
                } else {
                    listOf(
                        defaultReasoningOption(),
                        ChoiceOption(
                            "minimal",
                            stringResource(R.string.st_tr_reasoning_minimal),
                            stringResource(R.string.st_tr_reasoning_novel_minimal_desc),
                        ),
                        ChoiceOption(
                            "low",
                            stringResource(R.string.st_tr_reasoning_low),
                            stringResource(R.string.st_tr_reasoning_novel_low_desc),
                        ),
                        ChoiceOption("medium", stringResource(R.string.st_tr_reasoning_medium)),
                        ChoiceOption("high", stringResource(R.string.st_tr_reasoning_high)),
                    )
                }
                ReasoningEffortSheet(
                    providerTag = "GEMINI",
                    descriptionRes = if (isGemini25) {
                        R.string.st_tr_reasoning_gemini_25_desc
                    } else {
                        R.string.st_tr_reasoning_gemini_3_desc
                    },
                    options = options,
                    selected = effectiveGeminiEffortForUi(s.geminiReasoningEffort, geminiFamily),
                    onSelect = { s.geminiReasoningEffort = it },
                    onClose = { activeSheet = null },
                )
            }
        }
        ProviderSheet.OpenAiReasoning -> ReasoningEffortSheet(
            providerTag = "OPENAI",
            descriptionRes = R.string.st_tr_reasoning_openai_desc,
            options = openAiReasoningOptions(includeMax = false),
            selected = normalizedEffort(s.openAiReasoningEffort),
            onSelect = { s.openAiReasoningEffort = it },
            onClose = { activeSheet = null },
        )
        ProviderSheet.OpenAiCompatibleReasoning -> ReasoningEffortSheet(
            providerTag = "OPENAI_COMPATIBLE",
            descriptionRes = R.string.st_tr_reasoning_compatible_desc,
            options = openAiReasoningOptions(includeMax = true),
            selected = normalizedEffort(s.openAiCompatibleReasoningEffort),
            onSelect = { s.openAiCompatibleReasoningEffort = it },
            onClose = { activeSheet = null },
        )
        ProviderSheet.AnthropicReasoning -> ReasoningEffortSheet(
            providerTag = "ANTHROPIC",
            descriptionRes = R.string.st_tr_reasoning_anthropic_desc,
            options = listOf(
                ChoiceOption(
                    "",
                    stringResource(R.string.st_tr_reasoning_default),
                    stringResource(R.string.st_tr_reasoning_anthropic_default_desc),
                ),
                ChoiceOption(
                    "off",
                    stringResource(R.string.st_tr_reasoning_off),
                    stringResource(R.string.st_tr_reasoning_anthropic_off_desc),
                ),
                ChoiceOption(
                    "low",
                    stringResource(R.string.st_tr_reasoning_low),
                    stringResource(R.string.st_tr_reasoning_novel_low_desc),
                ),
                ChoiceOption("medium", stringResource(R.string.st_tr_reasoning_medium)),
                ChoiceOption("high", stringResource(R.string.st_tr_reasoning_high)),
                ChoiceOption("xhigh", stringResource(R.string.st_tr_reasoning_xhigh)),
                ChoiceOption("max", stringResource(R.string.st_tr_reasoning_max)),
            ),
            selected = effectiveAnthropicEffortForUi(s.anthropicReasoningEffort),
            onSelect = { s.anthropicReasoningEffort = it },
            onClose = { activeSheet = null },
        )
        null -> Unit
    }
}

@Composable
private fun ApiKeysField(
    labelRes: Int,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    tipRes: Int,
) {
    SettingsTextField(
        label = stringResource(labelRes),
        value = value,
        onChange = onChange,
        placeholder = placeholder,
        tip = stringResource(tipRes),
        singleLine = false,
        minLines = 2,
        maxLines = 5,
        revealable = true,
    )
}

@Composable
private fun LocalNetworkGrantRow(localNetwork: LocalNetworkPermissionState) {
    MiruRowDivider()
    SettingsValueRow(
        title = stringResource(R.string.st_tr_local_network_allow),
        subtitle = stringResource(
            if (localNetwork.denied) {
                R.string.st_tr_local_network_denied
            } else {
                R.string.st_tr_local_network_allow_desc
            },
        ),
        value = stringResource(R.string.st_tr_local_network_grant),
        onClick = localNetwork.request,
    )
}

@Composable
private fun ModelChips(models: List<String>, selected: String, onPick: (String) -> Unit) {
    MiruChipFlow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MiruSpace.L)
            .padding(bottom = MiruSpace.M),
    ) {
        models.forEach { model ->
            MiruFilterChip(selected = selected == model, onClick = { onPick(model) }, label = model)
        }
    }
}
