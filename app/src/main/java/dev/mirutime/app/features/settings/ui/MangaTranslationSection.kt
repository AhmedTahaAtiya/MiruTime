package dev.mirutime.app.features.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.R
import dev.mirutime.app.features.manga.MangaFeature
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.MiruRowDivider
import dev.mirutime.uikit.SettingsRadioRow
import dev.mirutime.uikit.SettingsSliderRow
import dev.mirutime.uikit.SettingsValueRow
import kotlinx.coroutines.launch

/**
 * Rows for the manga lettering controls. The host supplies the section wrapper
 * (`SheetSection` in every sheet, `MiruSectionCard` on the settings screen), so
 * this block folds and looks exactly like the sections beside it instead of
 * inventing its own header.
 *
 * Models are never fetched automatically: the row asks, then downloads on confirm.
 * Renders nothing in the plain build (no engine, no models).
 */
@Composable
fun MangaTranslationSection(showPerformance: Boolean = false) {
    val context = LocalContext.current
    if (!MangaFeature.available(context)) {
        // The plain APK has no engine on purpose: it must not claim the device is too weak.
        if (!MangaFeature.compiledIn()) return
        SettingsValueRow(
            title = stringResource(R.string.st_manga_title),
            subtitle = stringResource(R.string.st_manga_not_supported),
            value = "",
            onClick = {},
        )
        return
    }
    val am = context.getSystemService(android.app.ActivityManager::class.java)
    val memoryInfo = android.app.ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
    // Physical RAM, not the Java heap class: a 4 GB device reports memoryClass 192 and would be
    // treated as 2 GB here (clamping the lookahead to 4 and hiding the top of the range).
    val lowRam = dev.mirutime.feature.reader.MangaReaderLimits.isLowRam(memoryInfo.totalMem)
    // "Several pages ahead" is the requirement; 0/1 made every turn wait for the engine.
    // One window for translation and page preload: at least two, five by default.
    val minAhead = dev.mirutime.feature.reader.MangaReaderLimits.AheadMin
    val maxAhead = if (lowRam) {
        dev.mirutime.feature.reader.MangaReaderLimits.LowRamAheadMax
    } else {
        dev.mirutime.feature.reader.MangaReaderLimits.AheadMax
    }
    val s = AppSettings
    val scope = rememberCoroutineScope()
    var ui by remember { mutableStateOf(MangaFeature.UiState(false, 0L, MangaFeature.knownSources())) }
    var downloading by remember { mutableStateOf(false) }
    var percent by remember { mutableIntStateOf(0) }
    var downloadName by remember { mutableStateOf("") }
    var downloadError by remember { mutableStateOf(false) }
    var confirmDownload by remember { mutableStateOf(false) }
    suspend fun refresh() { ui = withContext(Dispatchers.IO) { MangaFeature.uiState(context) } }
    LaunchedEffect(Unit) { refresh() }

    if (showPerformance) {
        SettingsRadioRow(
            title = stringResource(R.string.st_manga_mode_page),
            subtitle = stringResource(R.string.st_manga_mode_page_desc),
            selected = s.mangaTranslationMode == "page",
            onClick = { s.mangaTranslationMode = "page" },
        )
        MiruRowDivider()
        SettingsRadioRow(
            title = stringResource(R.string.st_manga_mode_chapter),
            subtitle = stringResource(R.string.st_manga_mode_chapter_desc),
            selected = s.mangaTranslationMode == "chapter",
            onClick = { s.mangaTranslationMode = "chapter" },
        )
        MiruRowDivider()
        val ahead = s.mangaTranslationAhead.coerceIn(minAhead, maxAhead)
        SettingsSliderRow(
            title = stringResource(R.string.st_manga_ahead),
            valueText = ahead.toString(),
            value = ahead.toFloat(),
            range = minAhead.toFloat()..maxAhead.toFloat(),
            steps = (maxAhead - minAhead - 1).coerceAtLeast(0),
            onChange = { s.mangaTranslationAhead = it.toInt().coerceIn(minAhead, maxAhead) },
            subtitle = stringResource(R.string.st_manga_ahead_desc) + " " +
                stringResource(R.string.st_manga_ahead_safe),
        )
        MiruRowDivider()
    }
    SettingsValueRow(
        title = stringResource(R.string.st_manga_ocr_models),
        subtitle = stringResource(R.string.st_manga_ocr_models_desc),
        value = MangaFeature.knownSources()
            .joinToString(" · ") { tag -> if (tag in ui.sources) "$tag ✓" else "$tag —" },
        onClick = {},
    )
    MiruRowDivider()
    SettingsValueRow(
        title = stringResource(R.string.st_manga_models_title),
        subtitle = when {
            downloading -> downloadName
            downloadError -> stringResource(R.string.st_manga_models_failed)
            ui.modelsPresent -> null
            else -> stringResource(R.string.st_manga_models_missing)
        },
        value = when {
            downloading -> stringResource(R.string.st_manga_models_progress, percent)
            ui.modelsPresent -> stringResource(R.string.st_manga_models_ready)
            else -> stringResource(R.string.st_manga_models_download)
        },
        enabled = !downloading,
        onClick = { if (!ui.modelsPresent) confirmDownload = true },
    )

    if (confirmDownload) {
        AppBottomSheet(
            title = stringResource(R.string.st_manga_models_title),
            description = stringResource(R.string.st_manga_models_confirm),
            onClose = { confirmDownload = false },
            closeLabel = stringResource(R.string.st_cancel),
            doneLabel = stringResource(R.string.st_manga_models_download),
            onDone = {
                confirmDownload = false
                downloading = true
                downloadError = false
                percent = 0
                scope.launch {
                    MangaFeature.downloadModels(
                        context,
                        onProgress = { p, name -> percent = p; downloadName = name },
                        onDone = { ok ->
                            downloading = false
                            if (!ok) { percent = 0; downloadError = true }
                            scope.launch { refresh() }
                        },
                    )
                }
            },
        ) {
            // The description carries the size and the network requirement.
        }
    }
}
