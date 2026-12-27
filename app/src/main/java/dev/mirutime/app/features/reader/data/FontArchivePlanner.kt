package dev.mirutime.app.features.reader.data

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException

/**
 * Safe ZIP font planning/extraction. Entry names are only used as opaque keys
 * and labels; files are written under generated temp names and the caller
 * validates them with a platform Typeface check.
 */
internal object FontArchivePlanner {
    const val MaxEntries = 500
    const val MaxEntryBytes = 64L * 1024 * 1024
    const val MaxTotalBytes = 256L * 1024 * 1024

    data class Entry(
        val entryIndex: Int,
        val key: String,
        val displayName: String,
        val fileName: String,
        val relativeDirectory: String,
        val extension: String,
    )

    enum class Failure { TooManyEntries, TooLarge, Corrupt, NoFonts, Missing }

    sealed interface Plan {
        data class Auto(val entry: Entry) : Plan
        data class Choice(val candidates: List<Entry>) : Plan
        data class Failed(val reason: Failure) : Plan
    }

    sealed interface ExtractResult {
        data class Extracted(val entry: Entry, val bytes: Long) : ExtractResult
        data class Failed(val reason: Failure) : ExtractResult
    }

    fun entryFromName(
        rawName: String,
        entryIndex: Int,
        isDirectory: Boolean = false,
    ): Entry? {
        if (isDirectory) return null
        if (rawName.indexOf('\u0000') >= 0) return null
        val normalized = rawName
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")
        if (normalized.isEmpty()) return null
        val segments = normalized.split('/')
        if (segments.any { it == ".." || it.startsWith(".") || it.equals("__MACOSX", ignoreCase = true) }) {
            return null
        }
        val fileName = segments.last()
        val baseName = fileName.substringBeforeLast('.', "")
        if (baseName.isBlank()) return null
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (extension != "ttf" && extension != "otf") return null
        return Entry(
            entryIndex = entryIndex,
            key = "$entryIndex:$normalized",
            displayName = normalized,
            fileName = fileName,
            relativeDirectory = segments.dropLast(1).joinToString("/"),
            extension = extension,
        )
    }

    fun isExplicitRegular(entry: Entry): Boolean {
        val name = entry.fileName.lowercase(Locale.US)
        if ("italic" in name || "oblique" in name || "bold" in name) return false
        return "regular" in name || "400" in name
    }

    fun classify(entries: List<Entry>): Plan {
        if (entries.isEmpty()) return Plan.Failed(Failure.NoFonts)
        if (entries.size == 1) return Plan.Auto(entries.single())
        val regular = entries.filter(::isExplicitRegular)
        if (regular.size == 1) return Plan.Auto(regular.single())
        return Plan.Choice(entries)
    }

    fun scan(
        input: InputStream,
        tempDir: File,
        maxEntries: Int = MaxEntries,
        maxEntryBytes: Long = MaxEntryBytes,
        maxTotalBytes: Long = MaxTotalBytes,
        checkCancelled: () -> Boolean = { true },
        validateFont: (File) -> Boolean,
    ): Plan {
        val entries = mutableListOf<Entry>()
        var totalBytes = 0L
        var entryCount = 0
        var tempFile: File? = null
        try {
            if (!checkCancelled()) throw CancellationException()
            if (!tempDir.exists() && !tempDir.mkdirs()) return Plan.Failed(Failure.Corrupt)
            ZipInputStream(input).use { zip ->
                while (true) {
                    if (!checkCancelled()) throw CancellationException()
                    val zipEntry = zip.nextEntry ?: break
                    entryCount++
                    if (entryCount > maxEntries) return Plan.Failed(Failure.TooManyEntries)
                    val planned = entryFromName(
                        rawName = zipEntry.name.orEmpty(),
                        entryIndex = entryCount - 1,
                        isDirectory = zipEntry.isDirectory,
                    )
                    var entryBytes = 0L
                    var absoluteFile: File? = null
                    val output = if (planned != null) {
                        val created = File.createTempFile("font-scan-", ".tmp", tempDir)
                        tempFile = created
                        absoluteFile = created
                        created.outputStream().buffered()
                    } else {
                        null
                    }
                    try {
                        val buffer = ByteArray(BufferSize)
                        while (true) {
                            if (!checkCancelled()) throw CancellationException()
                            val read = zip.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            entryBytes += read
                            totalBytes += read
                            if (entryBytes > maxEntryBytes || totalBytes > maxTotalBytes) {
                                return Plan.Failed(Failure.TooLarge)
                            }
                            output?.write(buffer, 0, read)
                        }
                    } finally {
                        output?.close()
                    }
                    if (planned != null && absoluteFile != null) {
                        val valid = runCatching { validateFont(absoluteFile) }.getOrDefault(false)
                        if (!checkCancelled()) throw CancellationException()
                        if (valid) entries += planned
                    }
                    absoluteFile?.let { if (it.exists()) it.delete() }
                    tempFile = null
                    zip.closeEntry()
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IOException) {
            return Plan.Failed(Failure.Corrupt)
        } catch (_: RuntimeException) {
            return Plan.Failed(Failure.Corrupt)
        } finally {
            tempFile?.takeIf { it.exists() }?.delete()
        }
        return classify(withDuplicateLabels(entries))
    }

    fun extract(
        input: InputStream,
        key: String,
        out: File,
        maxEntries: Int = MaxEntries,
        maxEntryBytes: Long = MaxEntryBytes,
        maxTotalBytes: Long = MaxTotalBytes,
        checkCancelled: () -> Boolean = { true },
    ): ExtractResult {
        var totalBytes = 0L
        var entryCount = 0
        try {
            if (!checkCancelled()) throw CancellationException()
            ZipInputStream(input).use { zip ->
                while (true) {
                    if (!checkCancelled()) throw CancellationException()
                    val zipEntry = zip.nextEntry ?: return ExtractResult.Failed(Failure.Missing)
                    entryCount++
                    if (entryCount > maxEntries) return ExtractResult.Failed(Failure.TooManyEntries)
                    val planned = entryFromName(
                        rawName = zipEntry.name.orEmpty(),
                        entryIndex = entryCount - 1,
                        isDirectory = zipEntry.isDirectory,
                    )
                    val isTarget = planned?.key == key
                    var entryBytes = 0L
                    val output = if (isTarget) out.outputStream().buffered() else null
                    try {
                        val buffer = ByteArray(BufferSize)
                        while (true) {
                            if (!checkCancelled()) throw CancellationException()
                            val read = zip.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            entryBytes += read
                            totalBytes += read
                            if (entryBytes > maxEntryBytes || totalBytes > maxTotalBytes) {
                                return ExtractResult.Failed(Failure.TooLarge)
                            }
                            output?.write(buffer, 0, read)
                        }
                    } finally {
                        output?.close()
                    }
                    if (isTarget) {
                        return if (entryBytes == 0L) {
                            ExtractResult.Failed(Failure.Corrupt)
                        } else {
                            ExtractResult.Extracted(planned, entryBytes)
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (cancel: CancellationException) {
            out.takeIf { it.exists() }?.delete()
            throw cancel
        } catch (_: IOException) {
            return ExtractResult.Failed(Failure.Corrupt)
        } catch (_: RuntimeException) {
            return ExtractResult.Failed(Failure.Corrupt)
        }
    }

    private fun withDuplicateLabels(entries: List<Entry>): List<Entry> {
        val normalizedCounts = entries.groupingBy { normalizedPath(it) }.eachCount()
        return entries.map { entry ->
            if ((normalizedCounts[normalizedPath(entry)] ?: 0) > 1) {
                entry.copy(displayName = "${entry.displayName} (entry ${entry.entryIndex})")
            } else {
                entry
            }
        }
    }

    private fun normalizedPath(entry: Entry): String =
        entry.key.substringAfter(':', missingDelimiterValue = entry.key)

    private const val BufferSize = 16 * 1024
}
