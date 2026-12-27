package dev.mirutime.app.features.reader.data

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import dev.mirutime.core.log.MiruLog
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

// Keeps picked reader art inside app storage so a revoked picker grant or a
// restart cannot break it. Both folders are flat and private to the app.
class ReaderAssetStore(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val backgroundDir = File(context.applicationContext.filesDir, "reader/backgrounds")
    private val fontDir = File(context.applicationContext.filesDir, "reader/fonts")
    private val tempDir = File(context.applicationContext.cacheDir, "font-import")

    data class StoredAsset(val path: String, val displayName: String)

    internal sealed interface FontImportResult {
        data class Imported(val asset: StoredAsset) : FontImportResult
        data class Choice(val candidates: List<FontArchivePlanner.Entry>) : FontImportResult
        data object Failed : FontImportResult
    }

    suspend fun importBackground(uri: Uri, previousPath: String? = null): StoredAsset? =
        withContext(Dispatchers.IO) {
            val extension = backgroundExtension(uri) ?: return@withContext null
            copyPicked(uri, backgroundDir, "background", extension)?.also {
                deleteOwned(backgroundDir, previousPath)
            }
        }

    suspend fun importFont(uri: Uri, previousPath: String? = null): StoredAsset? =
        withContext(Dispatchers.IO) {
            val extension = fontExtension(uri) ?: return@withContext null
            val copied = copyPicked(uri, fontDir, "font", extension) ?: return@withContext null
            try {
                currentCoroutineContext().ensureActive()
                if (!validateFontFile(File(copied.path), "direct")) {
                    deleteOwned(fontDir, copied.path)
                    return@withContext null
                }
                currentCoroutineContext().ensureActive()
                deleteOwned(fontDir, previousPath)
                currentCoroutineContext().ensureActive()
                copied
            } catch (cancel: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) {
                    deleteOwned(fontDir, copied.path)
                }
                throw cancel
            }
        }

    internal suspend fun prepareFontImport(
        uri: Uri,
        previousPath: String? = null,
    ): FontImportResult = withContext(Dispatchers.IO) {
        val kind = fontInputKind(uri)
        if (kind == null) {
            MiruLog.w("reader", "font-import-failed stage=detect reason=unsupported")
            return@withContext FontImportResult.Failed
        }
        when (kind) {
            FontInput.Direct -> importFont(uri, previousPath)
                ?.let { FontImportResult.Imported(it) }
                ?: FontImportResult.Failed
            FontInput.Archive -> prepareFontArchive(uri, previousPath)
        }
    }

    internal suspend fun importFontFromArchive(
        uri: Uri,
        candidateKey: String,
        previousPath: String? = null,
    ): StoredAsset? = withContext(Dispatchers.IO) {
        importArchiveEntry(uri, candidateKey, previousPath)
    }

    private suspend fun prepareFontArchive(uri: Uri, previousPath: String?): FontImportResult {
        val context = currentCoroutineContext()
        val plan = try {
            val input = resolver.openInputStream(uri)
            if (input == null) {
                logArchiveFailure("scan", FontArchivePlanner.Failure.Corrupt)
                FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.Corrupt)
            } else {
                input.use { stream ->
                    FontArchivePlanner.scan(
                        input = stream,
                        tempDir = tempDir,
                        checkCancelled = { context.isActive },
                    ) { file ->
                        validateFontFile(file, "archive")
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            MiruLog.w("reader", "font-archive-invalid stage=open class=${error::class.simpleName}")
            FontArchivePlanner.Plan.Failed(FontArchivePlanner.Failure.Corrupt)
        }
        return when (plan) {
            is FontArchivePlanner.Plan.Auto -> {
                MiruLog.event("reader", "font-archive", "mode" to "auto")
                val asset = importArchiveEntry(uri, plan.entry.key, previousPath)
                if (asset != null) FontImportResult.Imported(asset) else FontImportResult.Failed
            }
            is FontArchivePlanner.Plan.Choice -> {
                MiruLog.event(
                    "reader",
                    "font-archive",
                    "mode" to "choice",
                    "candidates" to plan.candidates.size,
                )
                FontImportResult.Choice(plan.candidates)
            }
            is FontArchivePlanner.Plan.Failed -> {
                logArchiveFailure("scan", plan.reason)
                FontImportResult.Failed
            }
        }
    }

    private suspend fun importArchiveEntry(
        uri: Uri,
        candidateKey: String,
        previousPath: String?,
    ): StoredAsset? {
        if (candidateKey.isBlank()) {
            MiruLog.w("reader", "font-import-failed stage=extract reason=blank-key")
            return null
        }
        if (!fontDir.exists() && !fontDir.mkdirs()) {
            MiruLog.w("reader", "font-import-failed stage=extract reason=font-dir")
            return null
        }
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            MiruLog.w("reader", "font-import-failed stage=extract reason=temp-dir")
            return null
        }
        val context = currentCoroutineContext()
        var temp: File? = null
        var published: File? = null
        return try {
            val tempFile = File.createTempFile("font-extract-", ".tmp", tempDir)
            temp = tempFile
            val input = resolver.openInputStream(uri)
            if (input == null) {
                logArchiveFailure("extract", FontArchivePlanner.Failure.Corrupt)
                return null
            }
            val extracted = input.use {
                FontArchivePlanner.extract(
                    input = it,
                    key = candidateKey,
                    out = tempFile,
                    checkCancelled = { context.isActive },
                )
            }
            if (extracted !is FontArchivePlanner.ExtractResult.Extracted) {
                logArchiveFailure(
                    "extract",
                    (extracted as FontArchivePlanner.ExtractResult.Failed).reason,
                )
                return null
            }
            context.ensureActive()
            if (!validateFontFile(tempFile, "archive")) return null
            context.ensureActive()
            val target = File(
                fontDir,
                "font-${UUID.randomUUID().toString().take(8)}-" +
                    "${safeBaseName(extracted.entry.fileName)}.${extracted.entry.extension}",
            )
            if (!tempFile.renameTo(target)) {
                MiruLog.w("reader", "font-import-failed stage=publish reason=rename")
                return null
            }
            temp = null
            published = target
            context.ensureActive()
            deleteOwned(fontDir, previousPath)
            context.ensureActive()
            published = null
            StoredAsset(target.absolutePath, extracted.entry.fileName)
        } catch (cancel: CancellationException) {
            published?.let { target ->
                withContext(NonCancellable + Dispatchers.IO) {
                    deleteOwned(fontDir, target.absolutePath)
                }
            }
            throw cancel
        } catch (error: Exception) {
            published?.let { target ->
                withContext(NonCancellable + Dispatchers.IO) {
                    deleteOwned(fontDir, target.absolutePath)
                }
            }
            MiruLog.w("reader", "font-archive-invalid stage=extract class=${error::class.simpleName}")
            null
        } finally {
            temp?.takeIf { it.exists() }?.delete()
        }
    }

    private fun validateFontFile(file: File, stage: String): Boolean {
        val result = runCatching { Typeface.Builder(file).build() }
        val typeface = result.getOrNull()
        if (typeface == null) {
            val error = result.exceptionOrNull()
            val suffix = error?.let { " class=${it::class.simpleName}" }.orEmpty()
            MiruLog.w("reader", "font-import-invalid stage=$stage reason=unreadable$suffix")
        }
        return typeface != null
    }

    private fun logArchiveFailure(stage: String, reason: FontArchivePlanner.Failure) {
        MiruLog.w("reader", "font-archive-invalid stage=$stage reason=${reason.name.lowercase(Locale.US)}")
    }

    fun deleteBackground(path: String?) {
        deleteOwned(backgroundDir, path)
    }

    fun deleteFont(path: String?) {
        deleteOwned(fontDir, path)
    }

    private suspend fun copyPicked(
        uri: Uri,
        directory: File,
        prefix: String,
        extension: String,
    ): StoredAsset? {
        var temp: File? = null
        var published: File? = null
        return try {
            if (!directory.exists() && !directory.mkdirs()) return null
            val displayName = queryDisplayName(uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "asset"
            val target = File(
                directory,
                "$prefix-${UUID.randomUUID().toString().take(8)}-${safeBaseName(displayName)}.$extension",
            )
            val tempFile = File(directory, "${target.name}.tmp")
            temp = tempFile
            val input = resolver.openInputStream(uri) ?: return null
            input.use { source ->
                tempFile.outputStream().use { targetStream ->
                    val buffer = ByteArray(CopyBufferSize)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = source.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        targetStream.write(buffer, 0, read)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (tempFile.length() == 0L || !tempFile.renameTo(target)) {
                tempFile.delete()
                return null
            }
            temp = null
            published = target
            currentCoroutineContext().ensureActive()
            published = null
            StoredAsset(target.absolutePath, displayName)
        } catch (cancel: CancellationException) {
            published?.let { target ->
                withContext(NonCancellable + Dispatchers.IO) {
                    deleteOwned(directory, target.absolutePath)
                }
            }
            throw cancel
        } catch (_: Exception) {
            published?.let { target ->
                withContext(NonCancellable + Dispatchers.IO) {
                    deleteOwned(directory, target.absolutePath)
                }
            }
            null
        } finally {
            temp?.takeIf { it.exists() }?.delete()
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()

    private fun backgroundExtension(uri: Uri): String? {
        val nameExtension = extensionOf(queryDisplayName(uri))
        if (nameExtension in ImageExtensions) return nameExtension
        return when (resolver.getType(uri).orEmpty().lowercase(Locale.US)) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp" -> "bmp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            else -> null
        }
    }

    private fun fontExtension(uri: Uri): String? {
        val nameExtension = extensionOf(queryDisplayName(uri))
        if (nameExtension == "ttf" || nameExtension == "otf") return nameExtension
        val mime = mimeType(uri)
        return when {
            "otf" in mime || "opentype" in mime -> "otf"
            "ttf" in mime || "sfnt" in mime -> "ttf"
            else -> null
        }
    }

    private fun fontInputKind(uri: Uri): FontInput? {
        val nameExtension = extensionOf(queryDisplayName(uri))
        if (nameExtension == "zip") return FontInput.Archive
        if (nameExtension == "ttf" || nameExtension == "otf") return FontInput.Direct
        val mime = mimeType(uri)
        return when {
            mime in ZipMimeTypes -> FontInput.Archive
            "otf" in mime || "opentype" in mime -> FontInput.Direct
            "ttf" in mime || "sfnt" in mime -> FontInput.Direct
            else -> null
        }
    }

    private fun mimeType(uri: Uri): String = runCatching {
        resolver.getType(uri).orEmpty().lowercase(Locale.US)
    }.onFailure { error ->
        MiruLog.w("reader", "font-import-failed stage=mime class=${error::class.simpleName}")
    }.getOrDefault("")

    private enum class FontInput { Direct, Archive }

    private fun extensionOf(name: String?): String? =
        name?.substringAfterLast('.', "")?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }

    private fun safeBaseName(displayName: String): String =
        displayName
            .substringBeforeLast('.', displayName)
            .replace(Regex("[^A-Za-z0-9_-]+"), "_")
            .trim('_')
            .take(48)
            .ifBlank { "asset" }

    private fun deleteOwned(directory: File, path: String?) {
        val file = path?.let(::File) ?: return
        runCatching {
            if (file.canonicalFile.parentFile == directory.canonicalFile) file.delete()
        }
    }

    private companion object {
        val ImageExtensions = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif",
        )
        val ZipMimeTypes = setOf(
            "application/zip",
            "application/x-zip-compressed",
            "application/x-zip",
        )
        const val CopyBufferSize = 16 * 1024
    }
}
