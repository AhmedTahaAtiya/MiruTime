package dev.mirutime.app.features.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.mirutime.app.R
import dev.mirutime.app.features.manga.MangaFeature
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.uikit.ChipOption
import dev.mirutime.uikit.ChipRow
import dev.mirutime.uikit.MiruRowDivider
import dev.mirutime.uikit.MiruSectionCard
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.SettingsPage
import dev.mirutime.uikit.SettingsSwitchRow
import dev.mirutime.uikit.SettingsValueRow

// Translation: the everyday level — the global pair and switch, the provider
// summary (keys, models, limits and prompts live on their own screen), the
// reading display mode, and the per-novel / per-plugin overrides. Per-novel
// pairs live on the book page, per-plugin ones in the plugin settings; this
// screen is the global level they inherit from.
@Composable
fun TranslationSettingsScreen(
    contentPadding: PaddingValues,
    onOpen: (route: String) -> Unit,
) {
    val s = AppSettings
    // The global switch is only meaningful once a target language is set.
    val hasGlobalPair = s.globalTarget.isNotBlank()
    val mangaContext = LocalContext.current
    val mangaAvailable = MangaFeature.available(mangaContext)

    SettingsPage(contentPadding) {
        item(key = "mode") {
            MiruSectionCard(
                title = stringResource(R.string.st_tr_global_title),
                description = stringResource(R.string.st_tr_global_desc),
                contentPadding = PaddingValues(0.dp),
            ) {
                SettingsSwitchRow(
                    title = stringResource(R.string.st_tr_global_switch),
                    subtitle = stringResource(
                        if (hasGlobalPair) R.string.st_tr_global_switch_desc else R.string.st_tr_global_needs_pair,
                    ),
                    checked = s.translationGlobalMode && hasGlobalPair,
                    onChange = { s.translationGlobalMode = it },
                    enabled = hasGlobalPair,
                )
                MiruRowDivider()
                // Same pair editor as the per-novel and per-plugin levels.
                // At the global level a blank side is simply "not set", not
                // an inherited value.
                Column(
                    modifier = Modifier.padding(
                        horizontal = MiruSpace.L,
                        vertical = MiruSpace.S,
                    ),
                ) {
                    TranslationPairControls(
                        source = s.globalSource,
                        target = s.globalTarget,
                        onPairChange = { source, target ->
                            s.globalSource = source
                            s.globalTarget = target
                            // The global mode can never stay on without a target.
                            if (s.globalTarget.isBlank()) s.translationGlobalMode = false
                        },
                        isGlobal = true,
                        sectionTitle = stringResource(R.string.st_tr_pair),
                    )
                }
            }
        }
        item(key = "provider") {
            val option = TranslationProviderOption.from(s.provider)
            val model = when (option) {
                TranslationProviderOption.Gemini -> s.geminiModel
                TranslationProviderOption.OpenAi -> s.openAiModel
                TranslationProviderOption.OpenAiCompatible -> s.openAiCompatibleModel
                TranslationProviderOption.Anthropic -> s.anthropicModel
                else -> ""
            }.trim()
            val summaryTitle = if (option.isLlm && model.isNotEmpty()) {
                "${providerLabel(s.provider)} · $model"
            } else {
                providerLabel(s.provider)
            }
            MiruSectionCard(
                title = stringResource(R.string.st_tr_provider),
                contentPadding = PaddingValues(0.dp),
            ) {
                SettingsValueRow(
                    title = summaryTitle,
                    subtitle = stringResource(R.string.st_tr_provider_desc),
                    value = "",
                    onClick = { onOpen(SettingsRoutes.TranslationProvider) },
                )
                MiruRowDivider()
                SettingsValueRow(
                    title = stringResource(R.string.st_tr_logs),
                    subtitle = stringResource(R.string.st_tr_logs_row_desc),
                    value = "",
                    onClick = { onOpen(SettingsRoutes.TranslationLogs) },
                )
            }
        }
        if (mangaAvailable) {
            item(key = "manga") {
                MiruSectionCard(
                    title = stringResource(R.string.st_manga_title),
                    description = stringResource(R.string.st_manga_desc),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    MangaTranslationSection(showPerformance = true)
                }
            }
        }
        item(key = "display") {
            MiruSectionCard(
                title = stringResource(R.string.st_tr_display),
                description = stringResource(R.string.st_tr_display_desc),
                contentPadding = PaddingValues(0.dp),
            ) {
                // NoveLA semantics: off / translation first / original first.
                // One horizontally scrolling chip line, never a wrapping row.
                ChipRow(
                    options = listOf(
                        ChipOption("off", stringResource(R.string.st_off)),
                        ChipOption("translation", stringResource(R.string.st_tr_order_translation)),
                        ChipOption("original", stringResource(R.string.st_tr_order_original)),
                    ),
                    selectedIds = setOf(
                        when {
                            !s.parallelEnabled -> "off"
                            s.parallelOrder == "TRANSLATION_FIRST" -> "translation"
                            else -> "original"
                        },
                    ),
                    onToggle = { id ->
                        when (id) {
                            "off" -> s.parallelEnabled = false
                            "translation" -> {
                                s.parallelEnabled = true
                                s.parallelOrder = "TRANSLATION_FIRST"
                            }
                            else -> {
                                s.parallelEnabled = true
                                s.parallelOrder = "ORIGINAL_FIRST"
                            }
                        }
                    },
                    contentPadding = PaddingValues(MiruSpace.L),
                )
            }
        }
        item(key = "novels") {
            // Per-novel overrides sit next to the global pair they inherit
            // from; the per-plugin overrides follow below.
            MiruSectionCard(
                title = stringResource(R.string.st_tr_novels),
                description = stringResource(R.string.st_tr_novels_desc),
                contentPadding = PaddingValues(0.dp),
            ) {
                SettingsValueRow(
                    title = stringResource(R.string.st_tr_novels_open),
                    value = stringResource(
                        R.string.st_tr_novels_enabled_fmt,
                        s.novelTranslation.values.count { it.enabled },
                    ),
                    onClick = { onOpen(SettingsRoutes.NovelTranslation) },
                )
            }
        }
        item(key = "plugins") {
            MiruSectionCard(
                title = stringResource(R.string.st_tr_plugins),
                description = stringResource(R.string.st_tr_plugins_desc),
                contentPadding = PaddingValues(0.dp),
            ) {
                SettingsValueRow(
                    title = stringResource(R.string.st_tr_plugins_open),
                    value = stringResource(
                        R.string.st_tr_plugins_enabled_fmt,
                        s.pluginTranslation.values.count { it.enabled },
                    ),
                    onClick = { onOpen(SettingsRoutes.PluginTranslation) },
                )
            }
        }
    }
}
