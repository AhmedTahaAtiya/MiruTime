package dev.mirutime.app.features.settings.ui

import android.app.Activity
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.app.design.appFontFile
import dev.mirutime.app.design.appFontKind
import dev.mirutime.app.design.rememberAppFontResolution
import dev.mirutime.app.features.settings.data.AppFontDefault
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.core.log.MiruLog
import dev.mirutime.feature.reader.api.ReaderAssetPort
import dev.mirutime.feature.reader.ui.ReaderFontCatalog
import dev.mirutime.feature.reader.ui.ReaderFontMimeTypes
import dev.mirutime.uikit.ChoiceOption
import dev.mirutime.uikit.ChoiceSheet
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruRowDivider
import dev.mirutime.uikit.MiruIconButton
import dev.mirutime.uikit.MiruSectionCard
import dev.mirutime.uikit.MiruSize
import dev.mirutime.uikit.MiruSlider
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.SearchableChoiceSheet
import dev.mirutime.uikit.SettingsPage
import dev.mirutime.uikit.SettingsValueRow
import dev.mirutime.uikit.ThemeMode
import dev.mirutime.app.design.components.ThemePickerRails
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Appearance: app language, app font and the theme picker rails (classic
// themes, ready made backgrounds from GitHub, the user's own backgrounds).
// The theme drives the real app theme; the language is applied by
// MainActivity's locale-wrapped base context and a recreate, so visible strings
// switch now.
@Composable
fun AppearanceSettingsScreen(
    contentPadding: PaddingValues,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    customBg: String?,
    bgLibrary: List<String>,
    onCustomBg: (String?) -> Unit,
    onRemoveBg: (String) -> Unit,
    assets: ReaderAssetPort,
) {
    var languageSheet by remember { mutableStateOf(false) }
    var fontSheet by remember { mutableStateOf(false) }
    var pendingArchive by remember { mutableStateOf<PendingFontArchive?>(null) }
    var fontOptions by remember { mutableStateOf<List<String>?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // File work must outlive this screen: removing a custom copy on the way
    // out still has to finish. Previews/tests fall back to the screen scope.
    val appScope = (context.applicationContext as? MiruApp)?.appScope ?: scope
    val fontResolution = rememberAppFontResolution(logResolution = false)
    val fontImportFailed = stringResource(R.string.st_app_font_import_failed)
    LaunchedEffect(Unit) {
        fontOptions = listOf(AppFontDefault) +
            ReaderFontCatalog.load().filterNot { it == AppFontDefault }
    }
    val selectedFontKey = effectiveAppFontKey(AppSettings.appFontFamily, fontOptions)

    fun applyImportedFont(asset: ReaderAssetPort.StoredAsset) {
        AppSettings.appCustomFontFile = File(asset.path).name
        AppSettings.appCustomFontName = asset.displayName
        pendingArchive = null
        MiruLog.event("settings", "app_font_custom_imported")
    }

    fun importArchiveCandidate(pending: PendingFontArchive, candidateKey: String) {
        val previousFileName = pending.previousFileName
        pendingArchive = null
        appScope.launch {
            val previousPath = withContext(Dispatchers.IO) {
                appFontFile(context.applicationContext.filesDir, previousFileName)
                    ?.takeIf { it.isFile }
                    ?.absolutePath
            }
            val asset = assets.importFontFromArchive(pending.uri, candidateKey, previousPath)
            withContext(Dispatchers.Main) {
                if (asset != null) {
                    applyImportedFont(asset)
                } else {
                    Toast.makeText(context, fontImportFailed, Toast.LENGTH_SHORT).show()
                    MiruLog.event(
                        "settings",
                        "app_font_custom_import_failed",
                        "source" to "archive",
                    )
                }
            }
        }
    }

    val fontPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val previousFileName = AppSettings.appCustomFontFile
            appScope.launch {
                val previousPath = withContext(Dispatchers.IO) {
                    appFontFile(context.applicationContext.filesDir, previousFileName)
                        ?.takeIf { it.isFile }
                        ?.absolutePath
                }
                when (val result = assets.prepareFontImport(uri, previousPath)) {
                    is ReaderAssetPort.FontImportResult.Imported -> withContext(Dispatchers.Main) {
                        applyImportedFont(result.asset)
                    }
                    is ReaderAssetPort.FontImportResult.Choice -> withContext(Dispatchers.Main) {
                        pendingArchive = PendingFontArchive(uri, result.candidates, previousFileName)
                        MiruLog.event(
                            "settings",
                            "app_font_archive_choice",
                            "candidates" to result.candidates.size,
                        )
                    }
                    ReaderAssetPort.FontImportResult.Failed -> withContext(Dispatchers.Main) {
                        pendingArchive = null
                        Toast.makeText(context, fontImportFailed, Toast.LENGTH_SHORT).show()
                        MiruLog.event(
                            "settings",
                            "app_font_custom_import_failed",
                            "source" to "picker",
                        )
                    }
                }
            }
        }
    }

    fun deleteCustomFontCopy(fileName: String?) {
        if (fileName == null) return
        appScope.launch {
            withContext(Dispatchers.IO) {
                val path = appFontFile(context.applicationContext.filesDir, fileName)
                    ?.takeIf { it.isFile }
                    ?.absolutePath
                if (path != null) assets.deleteFont(path)
            }
            MiruLog.event("settings", "app_font_custom_removed")
        }
    }

    SettingsPage(contentPadding) {
        item(key = "language") {
            MiruSectionCard(
                title = stringResource(R.string.st_language),
                description = stringResource(R.string.st_language_desc),
                contentPadding = PaddingValues(0.dp),
            ) {
                SettingsValueRow(
                    title = stringResource(R.string.st_language_app),
                    value = appLanguageLabel(AppSettings.appLanguage),
                    onClick = { languageSheet = true },
                )
            }
        }
        item(key = "app-font") {
            val customFile = AppSettings.appCustomFontFile
            MiruSectionCard(
                title = stringResource(R.string.st_app_font),
                description = stringResource(R.string.st_app_font_desc),
                contentPadding = PaddingValues(0.dp),
            ) {
                SettingsValueRow(
                    title = stringResource(R.string.st_app_font_family),
                    value = appFontOptionLabel(selectedFontKey),
                    onClick = { fontSheet = true },
                )
                MiruRowDivider()
                SettingsValueRow(
                    title = stringResource(R.string.st_app_font_custom),
                    subtitle = when {
                        customFile == null -> null
                        fontResolution.customUnavailable ->
                            stringResource(R.string.st_app_font_custom_unavailable)
                        else -> stringResource(R.string.st_app_font_custom_active)
                    },
                    value = AppSettings.appCustomFontName
                        ?: stringResource(R.string.st_app_font_custom_none),
                    onClick = {
                        pendingArchive = null
                        fontPicker.launch(ReaderFontMimeTypes)
                    },
                    trailing = if (customFile != null) {
                        {
                            RemoveAppFontButton(
                                contentDescription = stringResource(R.string.st_app_font_custom_remove),
                                onClick = {
                                    AppSettings.appCustomFontFile = null
                                    AppSettings.appCustomFontName = null
                                    MiruLog.event(
                                        "settings",
                                        "app_font_changed",
                                        "kind" to appFontKind(AppSettings.appFontFamily, null),
                                        "custom_cleared" to true,
                                    )
                                    deleteCustomFontCopy(customFile)
                                },
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }
        item(key = "scale") {
            MiruSectionCard(
                title = stringResource(R.string.st_scale),
                description = stringResource(R.string.st_scale_desc),
                contentPadding = PaddingValues(MiruSpace.L),
            ) {
                ScaleSlider(
                    label = stringResource(R.string.st_text_scale),
                    value = AppSettings.textScale,
                    contentDescriptionRes = R.string.st_scale_a11y_fmt,
                    onChange = { AppSettings.textScale = it },
                )
                Spacer(modifier = Modifier.height(MiruSpace.L))
                ScaleSlider(
                    label = stringResource(R.string.st_ui_scale),
                    value = AppSettings.uiScale,
                    contentDescriptionRes = R.string.st_ui_scale_a11y_fmt,
                    onChange = { AppSettings.uiScale = it },
                )
            }
        }
        item(key = "theme") {
            MiruSectionCard(
                title = stringResource(R.string.st_theme),
                description = stringResource(R.string.settings_appearance_desc),
                contentPadding = PaddingValues(MiruSpace.L),
            ) {
                ThemePickerRails(
                    selected = themeMode,
                    customBg = customBg,
                    bgLibrary = bgLibrary,
                    onSelect = onThemeMode,
                    onCustomBg = onCustomBg,
                    onRemoveBg = onRemoveBg,
                    modifier = Modifier.padding(0.dp),
                )
            }
        }
    }

    if (languageSheet) {
        ChoiceSheet(
            title = stringResource(R.string.st_language_app),
            description = stringResource(R.string.st_language_sheet_desc),
            options = appLanguageOptions(),
            selected = AppSettings.appLanguage,
            onSelect = { code ->
                val changed = AppSettings.appLanguage != code
                AppSettings.appLanguage = code
                languageSheet = false
                // The locale is read in attachBaseContext, so only a recreate
                // can rebuild the already-composed resources.
                if (changed) (context as? Activity)?.recreate()
            },
            onClose = { languageSheet = false },
        )
    }

    val pendingFontArchive = pendingArchive
    if (pendingFontArchive != null) {
        SearchableChoiceSheet(
            title = stringResource(R.string.st_app_font_archive_title),
            description = stringResource(R.string.st_app_font_archive_desc),
            options = pendingFontArchive.candidates.map { candidate ->
                ChoiceOption(
                    key = candidate.key,
                    label = candidate.fileName,
                    description = candidate.subtitle(),
                )
            },
            selected = "",
            onSelect = { key -> importArchiveCandidate(pendingFontArchive, key) },
            onClose = { pendingArchive = null },
            searchPlaceholder = stringResource(R.string.st_app_font_search),
            emptyLabel = stringResource(R.string.st_app_font_search_empty),
            closeLabel = stringResource(R.string.st_app_font_archive_cancel),
        )
    }

    if (fontSheet) {
        AppFontChoiceSheet(
            selected = selectedFontKey,
            options = fontOptions,
            onSelect = { key ->
                val previousFamily = AppSettings.appFontFamily
                val previousCustom = AppSettings.appCustomFontFile
                if (previousFamily != key || previousCustom != null) {
                    AppSettings.appFontFamily = key
                    AppSettings.appCustomFontFile = null
                    AppSettings.appCustomFontName = null
                    MiruLog.event(
                        "settings",
                        "app_font_changed",
                        "kind" to appFontKind(key, null),
                        "custom_cleared" to (previousCustom != null),
                    )
                    deleteCustomFontCopy(previousCustom)
                }
            },
            onClose = { fontSheet = false },
        )
    }
}

/**
 * What the settings row and sheet mark as selected. Once the catalog is loaded
 * a stale or unknown saved key would mark nothing and show a raw id, while the
 * app actually falls back to Noto Sans — show Default instead.
 */
internal fun effectiveAppFontKey(stored: String, options: List<String>?): String {
    val canonical = ReaderFontCatalog.canonicalKey(stored)
    if (canonical == AppFontDefault) return AppFontDefault
    if (canonical in ReaderFontCatalog.legacyOptions()) return canonical
    val loaded = options ?: return AppFontDefault
    return if (canonical in loaded) canonical else AppFontDefault
}

@Composable
private fun AppFontChoiceSheet(
    selected: String,
    options: List<String>?,
    onSelect: (String) -> Unit,
    onClose: () -> Unit,
) {
    val shown = options ?: listOf(AppFontDefault)
    SearchableChoiceSheet(
        title = stringResource(R.string.st_app_font),
        description = stringResource(R.string.st_app_font_desc),
        options = shown.map { key -> ChoiceOption(key, appFontOptionLabel(key)) },
        selected = selected,
        onSelect = onSelect,
        onClose = onClose,
        searchPlaceholder = stringResource(R.string.st_app_font_search),
        emptyLabel = stringResource(R.string.st_app_font_search_empty),
    )
}

@Composable
private fun appFontOptionLabel(key: String): String = when {
    key == AppFontDefault -> stringResource(R.string.st_app_font_default)
    else -> when (ReaderFontCatalog.canonicalKey(key)) {
        "serif" -> stringResource(R.string.st_app_font_serif)
        "sans-serif" -> stringResource(R.string.st_app_font_sans)
        "monospace" -> stringResource(R.string.st_app_font_mono)
        else -> ReaderFontCatalog.displayName(key)
    }
}

@Composable
private fun RemoveAppFontButton(
    contentDescription: String,
    onClick: () -> Unit,
) {
    MiruIconButton(
        icon = Icons.Outlined.Delete,
        contentDescription = contentDescription,
        onClick = onClick,
        tint = LocalMiruExtraColors.current.muted,
        iconSize = MiruSize.IconCompact,
    )
}

@Composable
private fun ScaleSlider(
    label: String,
    value: Int,
    @StringRes contentDescriptionRes: Int,
    onChange: (Int) -> Unit,
) {
    val extra = LocalMiruExtraColors.current
    // Moving the slider must not change LocalDensity mid-gesture: Compose
    // resets every pointerInput on a density change, so the thumb would stop
    // after the first 5% step. The draft is applied once, on release.
    var draft by remember { mutableStateOf<Int?>(null) }
    val shown = draft ?: value
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.st_scale_value_fmt, shown),
                style = MaterialTheme.typography.bodyMedium,
                color = extra.muted,
            )
        }
        MiruSlider(
            value = shown.toFloat(),
            onValueChange = {
                draft = ((it / 5f).roundToInt() * 5).coerceIn(50, 150)
            },
            valueRange = 50f..150f,
            steps = 0,
            contentDescription = stringResource(contentDescriptionRes, shown),
            onValueChangeFinished = {
                draft?.let(onChange)
                draft = null
            },
        )
    }
}

private data class PendingFontArchive(
    val uri: Uri,
    val candidates: List<ReaderAssetPort.FontCandidate>,
    val previousFileName: String?,
)
