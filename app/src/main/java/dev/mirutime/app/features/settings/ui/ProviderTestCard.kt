package dev.mirutime.app.features.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.data.SettingsLanguages
import dev.mirutime.core.api.Outcome
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.redactedMessage
import dev.mirutime.translator.statusCode
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruButton
import dev.mirutime.uikit.MiruButtonStyle
import dev.mirutime.uikit.MiruCompactButton
import dev.mirutime.uikit.MiruSectionCard
import dev.mirutime.uikit.MiruSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Resolves the target language for provider probe requests:
 * normalizes Android's legacy `"in"` -> `"id"`, avoids same-primary-subtag pairs
 * like `en -> en-US`, and falls back to a supported UI language or `"ru"`.
 */
internal fun resolveTestTargetLanguage(
    globalTarget: String,
    appLanguage: String,
    deviceLanguage: String = Locale.getDefault().language,
): String {
    fun normalize(raw: String): String {
        val cleaned = raw.trim().replace('_', '-')
        return if (cleaned.equals("in", ignoreCase = true) || cleaned.startsWith("in-", ignoreCase = true)) {
            "id" + cleaned.substring(2)
        } else {
            cleaned
        }
    }
    fun usable(raw: String): String? {
        val norm = normalize(raw)
        if (norm.isEmpty()) return null
        val primary = norm.substringBefore('-').lowercase()
        if (primary == "en") return null
        return runCatching { LanguageCode.parse(norm).value }.getOrNull()
    }
    usable(globalTarget)?.let { return it }
    if (appLanguage != "system") {
        usable(appLanguage)?.takeIf { it.substringBefore('-').lowercase() in SettingsLanguages.translation }
            ?.let { return it }
    }
    usable(deviceLanguage)?.takeIf { it.substringBefore('-').lowercase() in SettingsLanguages.translation }
        ?.let { return it }
    return "ru"
}

private data class ProbeUiResult(
    val ok: Boolean,
    val message: String,
    val durationMs: Long,
    val httpStatus: Int? = null,
)

@Composable
internal fun ProviderTestCard(
    providerOption: TranslationProviderOption,
    localNetworkRequired: Boolean,
    localNetworkDenied: Boolean,
    onOpenLogs: () -> Unit,
) {
    val s = AppSettings
    val app = LocalContext.current.applicationContext as MiruApp
    val scope = rememberCoroutineScope()
    val extra = LocalMiruExtraColors.current
    val providerId = remember(providerOption) { ProviderId.from(providerOption.key) ?: ProviderId.GOOGLE_PA }
    val targetCode = remember(s.globalTarget, s.appLanguage) {
        resolveTestTargetLanguage(s.globalTarget, s.appLanguage)
    }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ProbeUiResult?>(null) }

    val configKey = listOf(
        s.provider,
        s.googlePaKeys,
        s.geminiKeys,
        s.geminiModel,
        s.geminiReasoningEffort,
        s.openAiKeys,
        s.openAiModel,
        s.openAiBaseUrl,
        s.openAiReasoningEffort,
        s.openAiCompatibleKeys,
        s.openAiCompatibleModel,
        s.openAiCompatibleBaseUrl,
        s.openAiCompatibleReasoningEffort,
        s.openAiCompatibleResponseFormat,
        s.openAiCompatibleExtraBody,
        s.openAiCompatibleHeaders,
        s.openAiCompatibleResponsePath,
        s.anthropicKeys,
        s.anthropicModel,
        s.anthropicReasoningEffort,
        s.deeplKeys,
        s.yandexCloudKeys,
        s.yandexCloudFolderId,
        s.timeoutSeconds,
        s.maxOutputTokens,
        targetCode,
        localNetworkRequired,
        localNetworkDenied,
    )
    LaunchedEffect(configKey) {
        activeJob?.cancel()
        activeJob = null
        testing = false
        result = null
    }
    DisposableEffect(Unit) {
        onDispose {
            activeJob?.cancel()
            activeJob = null
        }
    }

    MiruSectionCard(
        title = stringResource(R.string.st_tr_test_title),
        description = stringResource(R.string.st_tr_test_pair_fmt, "en", targetCode),
        contentPadding = PaddingValues(horizontal = MiruSpace.L, vertical = MiruSpace.M),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiruSpace.M),
        ) {
            Text(
                text = if (testing) {
                    stringResource(R.string.st_tr_test_running)
                } else {
                    stringResource(R.string.st_tr_test_desc)
                },
                style = MaterialTheme.typography.bodySmall,
                color = extra.muted,
                modifier = Modifier.weight(1f),
            )
            if (testing) {
                MiruButton(
                    onClick = {
                        activeJob?.cancel()
                        activeJob = null
                        testing = false
                    },
                    style = MiruButtonStyle.Secondary,
                ) {
                    Text(stringResource(R.string.st_cancel))
                }
            } else {
                MiruButton(
                    onClick = {
                        activeJob?.cancel()
                        testing = true
                        result = null
                        lateinit var job: Job
                        job = scope.launch {
                            try {
                                val outcome = withContext(Dispatchers.IO) {
                                    app.translationGraph.testProvider(
                                        provider = providerId,
                                        source = LanguageCode.parse("en"),
                                        target = LanguageCode.parse(targetCode),
                                    )
                                }
                                if (activeJob == job) {
                                    result = when (outcome) {
                                        is Outcome.Ok -> ProbeUiResult(
                                            ok = true,
                                            message = outcome.value.first,
                                            durationMs = outcome.value.second,
                                        )
                                        is Outcome.Err -> {
                                            val err = outcome.error as? TranslationError
                                            ProbeUiResult(
                                                ok = false,
                                                message = err?.redactedMessage
                                                    ?: outcome.error::class.simpleName.orEmpty(),
                                                durationMs = 0L,
                                                httpStatus = err?.statusCode,
                                            )
                                        }
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                if (activeJob == job) {
                                    result = ProbeUiResult(
                                        ok = false,
                                        message = e::class.simpleName ?: "error",
                                        durationMs = 0L,
                                    )
                                }
                            } finally {
                                if (activeJob == job) {
                                    testing = false
                                    activeJob = null
                                }
                            }
                        }
                        activeJob = job
                    },
                    style = MiruButtonStyle.Primary,
                ) {
                    Text(stringResource(R.string.st_tr_test_action))
                }
            }
        }
        result?.let { probe ->
            val durationLabel = formatCompactDuration(probe.durationMs, uiLocale())
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = MiruSpace.S),
                verticalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
            ) {
                if (probe.ok) {
                    Text(
                        text = stringResource(R.string.st_tr_test_ok_fmt, probe.message, durationLabel),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                } else {
                    val prefix = if (
                        probe.httpStatus != null &&
                        !probe.message.startsWith("HTTP ${probe.httpStatus}", ignoreCase = true)
                    ) {
                        "HTTP ${probe.httpStatus} · "
                    } else {
                        ""
                    }
                    Text(
                        text = stringResource(R.string.st_tr_test_failed_fmt, prefix + probe.message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    MiruCompactButton(
                        label = stringResource(R.string.st_tr_open_logs),
                        onClick = onOpenLogs,
                    )
                }
            }
        }
    }
}
