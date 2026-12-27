package dev.mirutime.app.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import dev.mirutime.app.features.settings.data.AppFontDefault
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.core.log.MiruLog
import dev.mirutime.feature.reader.ui.ReaderFontCatalog
import dev.mirutime.uikit.MiruDefaultFontFamily
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
data class AppFontResolution(
    val fontFamily: FontFamily,
    val customUnavailable: Boolean = false,
)

// Only a bare file name inside filesDir/reader/fonts is persisted; reject any
// path syntax so a restored backup cannot point outside the private folder.
internal fun validAppFontFileName(raw: String?): String? {
    val name = raw?.trim().orEmpty()
    if (name.isEmpty() || name == "." || name == "..") return null
    if ('/' in name || '\\' in name || ".." in name) return null
    return name
}

// Validated private copy under filesDir/reader/fonts, or null for an invalid name.
internal fun appFontFile(filesDir: File, fileName: String?): File? {
    val name = validAppFontFileName(fileName) ?: return null
    val dir = File(filesDir, "reader/fonts")
    return runCatching {
        val canonicalDir = dir.canonicalFile
        val file = File(dir, name).canonicalFile
        if (file.parentFile == canonicalDir) file else null
    }.getOrNull()
}

// Safe log classifier: never logs the family key or file name.
internal fun appFontKind(family: String, customFile: String?): String = when {
    customFile != null -> "custom"
    family == AppFontDefault || family.isBlank() -> "default"
    family.startsWith("sys:") -> "system"
    ReaderFontCatalog.canonicalKey(family) in GenericKeys -> "generic"
    else -> "unknown"
}

private val GenericKeys = setOf("serif", "sans-serif", "monospace")

suspend fun resolveAppFont(
    filesDir: File,
    family: String,
    customFile: String?,
): AppFontResolution = withContext(Dispatchers.IO) {
    val customPath = appFontFile(filesDir, customFile)
        ?.takeIf { it.isFile }
        ?.absolutePath
    // Wait for the system catalog so a stale sys: key from another device
    // falls back before Typeface.create() sees it.
    ReaderFontCatalog.load()
    ReaderFontCatalog.preloadCustomFont(customPath)
    val resolved = ReaderFontCatalog.resolveFont(
        key = family,
        customFontPath = customPath,
        fallback = MiruDefaultFontFamily,
    )
    AppFontResolution(
        fontFamily = resolved.family,
        customUnavailable = customFile != null && !resolved.customLoaded,
    )
}

@Composable
fun rememberAppFontResolution(logResolution: Boolean = true): AppFontResolution {
    val appContext = LocalContext.current.applicationContext
    val family = AppSettings.appFontFamily
    val customFile = AppSettings.appCustomFontFile
    // Start on the bundled family; resolve off the frame thread after first
    // composition and whenever the stored choice changes.
    var state by remember { mutableStateOf(AppFontResolution(MiruDefaultFontFamily)) }
    LaunchedEffect(appContext, family, customFile, logResolution) {
        // Context.getFilesDir() stats the directory; keep it off the frame thread.
        val filesDir = withContext(Dispatchers.IO) { appContext.filesDir }
        val resolution = resolveAppFont(filesDir, family, customFile)
        if (logResolution) {
            MiruLog.event(
                "settings",
                "app_font_resolved",
                "kind" to appFontKind(family, customFile),
                "available" to !resolution.customUnavailable,
            )
        }
        state = resolution
    }
    return state
}
