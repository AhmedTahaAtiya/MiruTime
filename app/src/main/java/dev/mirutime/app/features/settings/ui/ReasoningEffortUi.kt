package dev.mirutime.app.features.settings.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.R
import dev.mirutime.core.log.MiruLog
import dev.mirutime.app.features.settings.data.sanitizeReasoningEffortForLog
import dev.mirutime.uikit.ChoiceOption
import dev.mirutime.uikit.ChoiceSheet

internal enum class GeminiThinkingFamily { Budget25, Level3Plus, Unsupported }

private val GEMINI_4_PLUS_UI_REGEX = Regex("^gemini-(?:[4-9]|\\d{2,})")

internal fun geminiThinkingFamily(model: String): GeminiThinkingFamily {
    val normalized = model.trim().lowercase().removePrefix("models/")
    return when {
        normalized.startsWith("gemini-2.5") -> GeminiThinkingFamily.Budget25
        normalized.startsWith("gemini-3") || GEMINI_4_PLUS_UI_REGEX.containsMatchIn(normalized) ->
            GeminiThinkingFamily.Level3Plus
        else -> GeminiThinkingFamily.Unsupported
    }
}

internal fun normalizedEffort(raw: String): String = raw.trim().lowercase()

internal fun effectiveGeminiEffortForUi(raw: String, family: GeminiThinkingFamily): String {
    val norm = normalizedEffort(raw)
    return when (family) {
        GeminiThinkingFamily.Level3Plus -> if (norm == "off" || norm == "none") "minimal" else norm
        GeminiThinkingFamily.Budget25 -> if (norm == "none") "off" else norm
        GeminiThinkingFamily.Unsupported -> norm
    }
}

internal fun effectiveAnthropicEffortForUi(raw: String): String {
    val norm = normalizedEffort(raw)
    return if (norm == "none") "off" else norm
}

@Composable
internal fun defaultReasoningOption(): ChoiceOption<String> = ChoiceOption(
    "",
    stringResource(R.string.st_tr_reasoning_default),
    stringResource(R.string.st_tr_reasoning_default_desc),
)

@Composable
internal fun openAiReasoningOptions(includeMax: Boolean): List<ChoiceOption<String>> = buildList {
    add(defaultReasoningOption())
    add(ChoiceOption("none", stringResource(R.string.st_tr_reasoning_none)))
    add(
        ChoiceOption(
            "minimal",
            stringResource(R.string.st_tr_reasoning_minimal),
            stringResource(R.string.st_tr_reasoning_novel_minimal_desc),
        ),
    )
    add(
        ChoiceOption(
            "low",
            stringResource(R.string.st_tr_reasoning_low),
            stringResource(R.string.st_tr_reasoning_novel_low_desc),
        ),
    )
    add(ChoiceOption("medium", stringResource(R.string.st_tr_reasoning_medium)))
    add(ChoiceOption("high", stringResource(R.string.st_tr_reasoning_high)))
    add(ChoiceOption("xhigh", stringResource(R.string.st_tr_reasoning_xhigh)))
    if (includeMax) {
        add(ChoiceOption("max", stringResource(R.string.st_tr_reasoning_max)))
    }
}

@Composable
internal fun ReasoningEffortSheet(
    providerTag: String,
    descriptionRes: Int,
    options: List<ChoiceOption<String>>,
    selected: String,
    onSelect: (String) -> Unit,
    onClose: () -> Unit,
) {
    ChoiceSheet(
        title = stringResource(R.string.st_tr_reasoning_effort),
        description = stringResource(descriptionRes),
        options = options,
        selected = selected,
        onSelect = { picked ->
            onSelect(picked)
            MiruLog.event(
                "translation",
                "reasoning-effort-change",
                "provider" to providerTag,
                "effort" to sanitizeReasoningEffortForLog(picked),
            )
        },
        onClose = onClose,
    )
}

@Composable
internal fun reasoningEffortLabel(effort: String): String = when (effort) {
    "" -> stringResource(R.string.st_tr_reasoning_default)
    "off" -> stringResource(R.string.st_tr_reasoning_off)
    "none" -> stringResource(R.string.st_tr_reasoning_none)
    "minimal" -> stringResource(R.string.st_tr_reasoning_minimal)
    "low" -> stringResource(R.string.st_tr_reasoning_low)
    "medium" -> stringResource(R.string.st_tr_reasoning_medium)
    "high" -> stringResource(R.string.st_tr_reasoning_high)
    "xhigh" -> stringResource(R.string.st_tr_reasoning_xhigh)
    "max" -> stringResource(R.string.st_tr_reasoning_max)
    else -> effort
}
