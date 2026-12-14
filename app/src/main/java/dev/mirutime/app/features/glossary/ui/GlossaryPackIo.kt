package dev.mirutime.app.features.glossary.ui

import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import dev.mirutime.data.library.GlossaryEntity
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.GlossaryTermItem
import dev.mirutime.glossary.GlossaryPack
import dev.mirutime.glossary.GlossaryPackTerm
import dev.mirutime.glossary.GlossaryScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Reads a pack file the user picked; `null` means the file could not be read. */
@Composable
internal fun rememberPackFilePicker(onLoaded: (String?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sink = rememberUpdatedState(onLoaded)
    val launcher: ManagedActivityResultLauncher<Array<String>, Uri?> =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val raw = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    }.getOrNull()
                }
                sink.value(raw)
            }
        }
    return remember(launcher) {
        { launcher.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
    }
}

/** Saves a pack the caller produces; `onResult(false)` means the write failed. */
@Composable
internal fun rememberPackSaver(
    fileName: String,
    produce: suspend () -> String?,
    onResult: (Boolean) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val producer = rememberUpdatedState(produce)
    val resultSink = rememberUpdatedState(onResult)
    val launcher: ManagedActivityResultLauncher<String, Uri?> =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching { producer.value() }.getOrNull()
                }
                val written = if (text == null) {
                    false
                } else {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(text.toByteArray())
                            } != null
                        }.getOrDefault(false)
                    }
                }
                resultSink.value(written)
            }
        }
    return remember(launcher, fileName) { { launcher.launch(fileName) } }
}

/** A glossary pack built from the terms that have a translation. */
internal fun buildPack(
    glossary: GlossaryEntity,
    items: List<GlossaryTermItem>,
    targetLang: String,
): GlossaryPack = GlossaryPack(
    name = glossary.name,
    from = glossary.sourceLanguage.orEmpty(),
    to = targetLang,
    book = glossary.linkedBookUrl,
    terms = items.mapNotNull { item ->
        val translation = item.preferred?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        if (item.term.ignored) return@mapNotNull null
        GlossaryPackTerm(
            source = item.term.canonicalOriginal,
            translation = translation,
            variants = item.variants.filter { it != translation }.distinct(),
            category = categoryOf(item.term.category),
            gender = item.term.gender,
            note = item.term.note,
        )
    },
)

/** `glossaries()` lookup of the shared glossary for one language pair. */
internal suspend fun GlossaryRepository.globalForPair(from: String, to: String): GlossaryEntity? =
    glossaries().firstOrNull {
        it.scope == GlossaryScope.GLOBAL.name && it.sourceLanguage.equals(from, ignoreCase = true) &&
            it.targetLanguage.equals(to, ignoreCase = true)
    }
