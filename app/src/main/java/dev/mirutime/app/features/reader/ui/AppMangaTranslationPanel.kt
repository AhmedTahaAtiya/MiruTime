package dev.mirutime.app.features.reader.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.R
import dev.mirutime.app.features.manga.MangaFeature
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.data.TranslationConfig
import dev.mirutime.app.features.settings.ui.MangaTranslationSection
import dev.mirutime.app.features.settings.ui.TranslationConfigContent
import dev.mirutime.app.features.settings.ui.isTranslationSaveEnabled
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.SheetSection

/**
 * Manga translation panel: the same per-book pair/provider editor novels use, plus the manga-only
 * mode/lookahead controls. The global artifact wipe lives in Settings, not here.
 */
@Composable
fun AppMangaTranslationPanel(
    bookUrl: String,
    onDismiss: () -> Unit,
) {
    val s = AppSettings
    val context = LocalContext.current
    var sources by remember(bookUrl) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(bookUrl) {
        sources = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            MangaFeature.supportedSources(context).toSet()
        }
    }
    var config by remember(bookUrl) {
        mutableStateOf(s.novelTranslationFor(bookUrl) ?: TranslationConfig())
    }

    AppBottomSheet(
        title = stringResource(R.string.rd_translation),
        description = stringResource(R.string.st_manga_desc),
        onClose = onDismiss,
        doneLabel = stringResource(R.string.st_save),
        doneEnabled = isTranslationSaveEnabled(config),
        onDone = {
            s.setNovelTranslation(bookUrl, config)
            onDismiss()
        },
    ) {
        TranslationConfigContent(
            config = config,
            showScope = false,
            sourceFilter = sources,
            afterPair = {
                SheetSection(
                    title = stringResource(R.string.st_manga_title),
                    initiallyExpanded = false,
                ) {
                    MangaTranslationSection(showPerformance = true)
                }
            },
        ) { config = it }
    }
}