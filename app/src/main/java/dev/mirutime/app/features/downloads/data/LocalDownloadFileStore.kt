package dev.mirutime.app.features.downloads.data

import dev.mirutime.app.features.library.data.CoverBytes
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Writes final files only through a same-directory `.part` rename, so a
 * process death never leaves a path that the DB row claims is complete.
 */
class LocalDownloadFileStore(private val root: File) : DownloadFileStore {
    // Lock ordering: chapterIoLock -> imageIndexLock. Never hold imageIndexLock
    // across slow disk I/O so Coil reads never block behind book/chapter deletes.
    private val chapterIoLock = Any()
    private val imageIndexLock = Any()
    private val urlToChapterImage = lruMap<String, File>(MAX_INDEX_ENTRIES)
    private val urlToChapterTarget = lruMap<String, Pair<Long, Long>>(MAX_INDEX_ENTRIES)
    private val chapterImageDirs = lruMap<Pair<Long, Long>, File>(MAX_INDEX_ENTRIES)

    override fun writeText(bookId: Long, chapterId: Long, html: String): StoredText {
        val target = textFile(bookId, chapterId)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.part")
        temp.writeText(html)
        if (!temp.renameTo(target)) {
            target.delete()
            check(temp.renameTo(target)) { "Cannot store chapter body" }
        }
        return StoredText(
            path = target.absolutePath,
            bytes = target.length(),
            sha256 = sha256(html.toByteArray()),
        )
    }

    override fun readText(path: String): String? =
        runCatching { containedFile(path)?.takeIf { it.isFile }?.readText() }.getOrNull()

    override fun writePage(
        bookId: Long,
        chapterId: Long,
        index: Int,
        url: String,
        bytes: ByteArray,
    ): String {
        val directory = pageDir(bookId, chapterId)
        directory.mkdirs()
        val target = File(directory, "$index.${extension(url)}")
        val temp = File(directory, "${target.name}.part")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.delete()
            check(temp.renameTo(target)) { "Cannot store manga page" }
        }
        return target.absolutePath
    }

    override fun textExists(path: String): Boolean = containedFile(path)?.isFile == true

    override fun pagesExist(pagePathsJson: String): Boolean {
        val paths = pagePaths(pagePathsJson)
        return paths.isNotEmpty() && paths.all { containedFile(it)?.isFile == true }
    }

    override fun pagePaths(pagePathsJson: String): List<String> = runCatching {
        Json.decodeFromString<List<String>>(pagePathsJson)
    }.getOrDefault(emptyList()).filter { it.isNotBlank() }

    override fun deleteChapterFiles(bookId: Long, chapterId: Long) {
        deleteChapterFiles(bookId, chapterId, bodyPath = null)
    }

    override fun deleteChapterFiles(bookId: Long, chapterId: Long, bodyPath: String?) {
        synchronized(chapterIoLock) {
            textFile(bookId, chapterId).delete()
            pageDir(bookId, chapterId).deleteRecursively()
            val defaultDir = chapterImagesDir(bookId, chapterId)
            val recordedDir = synchronized(imageIndexLock) {
                chapterImageDirs[bookId to chapterId]
            }
            val siblingDir = if (!bodyPath.isNullOrBlank()) {
                containedFile(bodyPath)?.takeIf { it.isFile }?.delete()
                novelChapterImagesDirForBodyPath(bodyPath)?.let { containedFile(it.absolutePath) }
            } else {
                null
            }
            defaultDir.deleteRecursively()
            if (recordedDir != null && recordedDir != defaultDir) {
                containedFile(recordedDir.absolutePath)?.deleteRecursively()
            }
            if (siblingDir != null && siblingDir != defaultDir && siblingDir != recordedDir) {
                siblingDir.deleteRecursively()
            }
            synchronized(imageIndexLock) {
                pruneChapterImageIndexLocked(bookId, chapterId, siblingDir)
            }
        }
    }

    override fun deleteBodyFileAndImages(bodyPath: String) {
        if (bodyPath.isBlank()) return
        synchronized(chapterIoLock) {
            containedFile(bodyPath)?.takeIf { it.isFile }?.delete()
            val siblingDir = novelChapterImagesDirForBodyPath(bodyPath)
                ?.let { containedFile(it.absolutePath) }
            siblingDir?.deleteRecursively()
            if (siblingDir != null) {
                val prefix = canonicalPrefix(siblingDir)
                synchronized(imageIndexLock) {
                    chapterImageDirs.entries.removeIf { canonicalMatches(it.value, prefix) || it.value == siblingDir }
                    urlToChapterImage.entries.removeIf { canonicalMatches(it.value, prefix) }
                }
            }
        }
    }

    override fun deleteBookFiles(bookId: Long) {
        synchronized(chapterIoLock) {
            File(root, "manga/$bookId").deleteRecursively()
            File(root, "text/$bookId").deleteRecursively()
            val recordedDirs = synchronized(imageIndexLock) {
                chapterImageDirs.entries
                    .filter { it.key.first == bookId }
                    .map { it.value }
            }
            recordedDirs.forEach { dir ->
                containedFile(dir.absolutePath)?.deleteRecursively()
            }
            synchronized(imageIndexLock) {
                pruneBookImageIndexLocked(bookId)
            }
        }
    }

    override fun writeChapterImage(
        bookId: Long,
        chapterId: Long,
        url: String,
        bytes: ByteArray,
    ): String? {
        if (url.isBlank() || bytes.isEmpty()) return null
        val key = sha256(url.toByteArray())
        return synchronized(chapterIoLock) {
            val directory = resolvedChapterImagesDir(bookId, chapterId)
            val target = writeChapterImageFile(directory, key, url, bytes) ?: return@synchronized null
            synchronized(imageIndexLock) {
                urlToChapterTarget[url] = bookId to chapterId
                urlToChapterImage[url] = target
            }
            target.absolutePath
        }
    }

    override fun writeChapterImageIfRegistered(
        bookId: Long,
        chapterId: Long,
        url: String,
        bytes: ByteArray,
    ): String? {
        if (url.isBlank() || bytes.isEmpty()) return null
        val key = sha256(url.toByteArray())
        val expectedTarget = bookId to chapterId
        return synchronized(chapterIoLock) {
            val directory = synchronized(imageIndexLock) {
                if (urlToChapterTarget[url] != expectedTarget) return@synchronized null
                resolvedChapterImagesDirLocked(bookId, chapterId, bodyPath = null)
            } ?: return@synchronized null
            val target = writeChapterImageFile(directory, key, url, bytes) ?: return@synchronized null
            synchronized(imageIndexLock) {
                if (urlToChapterTarget[url] != expectedTarget) {
                    target.delete()
                    return@synchronized null
                }
                urlToChapterImage[url] = target
            }
            target.absolutePath
        }
    }

    override fun readChapterImage(bookId: Long, chapterId: Long, url: String): ByteArray? {
        if (url.isBlank()) return null
        val resolvedDir = resolvedChapterImagesDir(bookId, chapterId)
        val defaultDir = chapterImagesDir(bookId, chapterId)
        val file = findChapterImageInDir(resolvedDir, url)
            ?: (if (resolvedDir != defaultDir) findChapterImageInDir(defaultDir, url) else null)
            ?: return null
        return readBoundedBytes(file)
    }

    override fun hasValidChapterImage(bookId: Long, chapterId: Long, url: String): Boolean {
        if (url.isBlank()) return false
        val resolvedDir = resolvedChapterImagesDir(bookId, chapterId)
        val defaultDir = chapterImagesDir(bookId, chapterId)
        val file = findChapterImageInDir(resolvedDir, url)
            ?: (if (resolvedDir != defaultDir) findChapterImageInDir(defaultDir, url) else null)
            ?: return false
        return hasValidMagicBytes(file)
    }

    override fun readChapterImageForBook(bookId: Long, url: String): ByteArray? {
        if (url.isBlank()) return null
        val bookTextDir = File(root, "text/$bookId")
        val prefix = runCatching { bookTextDir.canonicalPath + File.separator }.getOrNull()
        val cached = synchronized(imageIndexLock) {
            urlToChapterImage[url]?.takeIf { file ->
                file.isFile && file.length() > 0L && (
                    (prefix != null && canonicalMatches(file, prefix)) ||
                        (urlToChapterTarget[url]?.first == bookId && containedFile(file.absolutePath) != null)
                    )
            }
        }
        if (cached != null) {
            return readBoundedBytes(cached)
        }
        if (!bookTextDir.isDirectory) return null
        val imageDirs = bookTextDir.listFiles()?.filter { it.isDirectory && it.name.endsWith("_images") }
            ?: return null
        for (dir in imageDirs) {
            val match = findChapterImageInDir(dir, url) ?: continue
            val bytes = readBoundedBytes(match) ?: continue
            synchronized(imageIndexLock) {
                urlToChapterImage[url] = match
            }
            return bytes
        }
        return null
    }

    override fun findChapterImageByUrl(url: String): File? {
        if (url.isBlank()) return null
        val (direct, target, resolvedDir) = synchronized(imageIndexLock) {
            val hit = urlToChapterImage[url]
            val t = urlToChapterTarget[url]
            val dir = t?.let { resolvedChapterImagesDirLocked(it.first, it.second, bodyPath = null) }
            Triple(hit, t, dir)
        }
        if (direct != null) {
            if (direct.isFile && direct.length() > 0L) return direct
            synchronized(imageIndexLock) {
                if (urlToChapterImage[url] == direct) urlToChapterImage.remove(url)
            }
        }
        val pair = target ?: return null
        val defaultDir = chapterImagesDir(pair.first, pair.second)
        val primaryDir = resolvedDir ?: defaultDir
        val found = findChapterImageInDir(primaryDir, url)
            ?: (if (primaryDir != defaultDir) findChapterImageInDir(defaultDir, url) else null)
            ?: return null
        synchronized(imageIndexLock) {
            if (urlToChapterTarget[url] == pair) {
                urlToChapterImage[url] = found
            }
        }
        return found
    }

    override fun chapterTargetForUrl(url: String): Pair<Long, Long>? =
        if (url.isBlank()) null else synchronized(imageIndexLock) { urlToChapterTarget[url] }

    override fun registerChapterImages(
        bookId: Long,
        chapterId: Long,
        urls: Collection<String>,
        bodyPath: String?,
    ) {
        if (urls.isEmpty()) return
        val defaultDir = chapterImagesDir(bookId, chapterId)
        val dir = synchronized(imageIndexLock) {
            resolvedChapterImagesDirLocked(bookId, chapterId, bodyPath)
        }
        // Index existing files once outside imageIndexLock to avoid O(U * F) syscalls.
        val existingByHash = HashMap<String, File>()
        if (dir != defaultDir) {
            indexDirFiles(defaultDir, existingByHash)
        }
        indexDirFiles(dir, existingByHash)
        synchronized(imageIndexLock) {
            if (!bodyPath.isNullOrBlank()) {
                if (dir != defaultDir) {
                    chapterImageDirs[bookId to chapterId] = dir
                } else {
                    chapterImageDirs.remove(bookId to chapterId)
                }
            }
            for (url in urls) {
                if (url.isBlank()) continue
                urlToChapterTarget[url] = bookId to chapterId
                val key = sha256(url.toByteArray())
                val existing = existingByHash[key]
                if (existing != null) {
                    urlToChapterImage[url] = existing
                }
            }
        }
    }

    override fun invalidateChapterImageByUrl(url: String) {
        if (url.isBlank()) return
        synchronized(chapterIoLock) {
            val (removed, target, resolvedDir) = synchronized(imageIndexLock) {
                val r = urlToChapterImage.remove(url)
                val t = urlToChapterTarget[url]
                val d = t?.let { resolvedChapterImagesDirLocked(it.first, it.second, bodyPath = null) }
                Triple(r, t, d)
            }
            if (removed != null) {
                containedFile(removed.absolutePath)?.delete()
            }
            val pair = target ?: return@synchronized
            val defaultDir = chapterImagesDir(pair.first, pair.second)
            val primaryDir = resolvedDir ?: defaultDir
            findChapterImageInDir(primaryDir, url)?.let { file ->
                containedFile(file.absolutePath)?.delete()
            }
            if (primaryDir != defaultDir) {
                findChapterImageInDir(defaultDir, url)?.let { file ->
                    containedFile(file.absolutePath)?.delete()
                }
            }
        }
    }

    override fun deleteChapterImages(bookId: Long, chapterId: Long) {
        synchronized(chapterIoLock) {
            val defaultDir = chapterImagesDir(bookId, chapterId)
            val recordedDir = synchronized(imageIndexLock) { chapterImageDirs[bookId to chapterId] }
            defaultDir.deleteRecursively()
            if (recordedDir != null && recordedDir != defaultDir) {
                containedFile(recordedDir.absolutePath)?.deleteRecursively()
            }
            synchronized(imageIndexLock) {
                pruneChapterImageIndexLocked(bookId, chapterId, extraDir = null)
            }
        }
    }

    override fun clearChapterImageIndex() {
        synchronized(imageIndexLock) {
            urlToChapterImage.clear()
            urlToChapterTarget.clear()
            chapterImageDirs.clear()
        }
    }

    override fun encodePagePaths(paths: List<String>): String = Json.encodeToString(paths)

    private fun writeChapterImageFile(
        directory: File,
        key: String,
        url: String,
        bytes: ByteArray,
    ): File? {
        directory.mkdirs()
        val target = File(directory, "$key.${extension(url)}")
        val temp = runCatching { File.createTempFile("$key-", ".part", directory) }.getOrNull()
            ?: return null
        return try {
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    return null
                }
            }
            target
        } catch (_: IOException) {
            null
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun readBoundedBytes(file: File): ByteArray? {
        if (!file.isFile || file.length() !in 1L..MAX_CHAPTER_IMAGE_BYTES) return null
        return runCatching { file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun hasValidMagicBytes(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return runCatching {
            val head = ByteArray(MAGIC_HEADER_BYTES)
            val read = file.inputStream().use { it.read(head) }
            read > 0 && CoverBytes.isValidImage(head.copyOf(read))
        }.getOrDefault(false)
    }

    private fun indexDirFiles(dir: File, into: MutableMap<String, File>) {
        if (!dir.isDirectory) return
        dir.listFiles().orEmpty().forEach { file ->
            if (file.isFile && file.length() > 0L && !file.name.endsWith(".part")) {
                val hash = file.name.substringBefore('.')
                if (hash.isNotEmpty()) into[hash] = file
            }
        }
    }

    private fun findChapterImageInDir(dir: File, url: String): File? {
        if (!dir.isDirectory) return null
        val key = sha256(url.toByteArray())
        val expected = File(dir, "$key.${extension(url)}")
        if (expected.isFile && expected.length() > 0L) return expected
        return dir.listFiles()?.firstOrNull { file ->
            file.isFile &&
                file.length() > 0L &&
                !file.name.endsWith(".part") &&
                file.name.startsWith("$key.")
        }
    }

    private fun resolvedChapterImagesDir(bookId: Long, chapterId: Long): File =
        synchronized(imageIndexLock) {
            resolvedChapterImagesDirLocked(bookId, chapterId, bodyPath = null)
        }

    private fun resolvedChapterImagesDirLocked(
        bookId: Long,
        chapterId: Long,
        bodyPath: String?,
    ): File {
        if (!bodyPath.isNullOrBlank()) {
            val sibling = novelChapterImagesDirForBodyPath(bodyPath)
                ?.let { containedFile(it.absolutePath) }
            if (sibling != null) return sibling
        }
        val recorded = chapterImageDirs[bookId to chapterId]
        if (recorded != null && containedFile(recorded.absolutePath) != null) {
            return recorded
        }
        return chapterImagesDir(bookId, chapterId)
    }

    private fun pruneChapterImageIndexLocked(bookId: Long, chapterId: Long, extraDir: File?) {
        val dirPrefix = canonicalPrefix(chapterImagesDir(bookId, chapterId))
        val pair = bookId to chapterId
        val recordedDir = chapterImageDirs.remove(pair)
        val recordedPrefix = recordedDir?.let(::canonicalPrefix)
        val extraPrefix = extraDir?.let(::canonicalPrefix)
        urlToChapterTarget.entries.removeIf { it.value == pair }
        urlToChapterImage.entries.removeIf { entry ->
            canonicalMatches(entry.value, dirPrefix) ||
                (recordedPrefix != null && canonicalMatches(entry.value, recordedPrefix)) ||
                (extraPrefix != null && canonicalMatches(entry.value, extraPrefix))
        }
    }

    private fun pruneBookImageIndexLocked(bookId: Long) {
        val dirPrefix = canonicalPrefix(File(root, "text/$bookId"))
        val recordedPrefixes = mutableListOf<String>()
        chapterImageDirs.entries.removeIf { entry ->
            if (entry.key.first == bookId) {
                recordedPrefixes += canonicalPrefix(entry.value)
                true
            } else {
                false
            }
        }
        urlToChapterTarget.entries.removeIf { it.value.first == bookId }
        urlToChapterImage.entries.removeIf { entry ->
            canonicalMatches(entry.value, dirPrefix) ||
                recordedPrefixes.any { canonicalMatches(entry.value, it) }
        }
    }

    private fun canonicalPrefix(dir: File): String =
        (runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath) + File.separator

    private fun canonicalMatches(file: File, prefix: String): Boolean {
        val path = runCatching { file.canonicalPath }.getOrNull() ?: file.absolutePath
        return path.startsWith(prefix)
    }

    private fun containedFile(path: String): File? {
        val candidate = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return null
        return candidate.takeIf { it.path.startsWith(rootCanonical.path + File.separator) }
    }

    private fun textFile(bookId: Long, chapterId: Long): File =
        File(root, "text/$bookId/$chapterId.html")

    private fun chapterImagesDir(bookId: Long, chapterId: Long): File =
        File(root, "text/$bookId/${chapterId}_images")

    private fun pageDir(bookId: Long, chapterId: Long): File =
        File(root, "manga/$bookId/$chapterId")

    private fun extension(url: String): String {
        val raw = url.substringBefore('?').substringBefore('#').substringAfterLast('.', "")
            .lowercase()
        return raw.takeIf { it in PAGE_EXTENSIONS } ?: "jpg"
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun <K : Any, V : Any> lruMap(maxEntries: Int): LinkedHashMap<K, V> =
        object : LinkedHashMap<K, V>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
                size > maxEntries
        }

    private companion object {
        const val MAX_INDEX_ENTRIES = 4_000
        const val MAGIC_HEADER_BYTES = 14
        const val MAX_CHAPTER_IMAGE_BYTES = 25L * 1024 * 1024
        val PAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    }
}

/** Sibling image directory created beside a downloaded novel chapter HTML body. */
internal fun novelChapterImagesDirForBodyPath(bodyPath: String): File? {
    if (bodyPath.isBlank()) return null
    val file = File(bodyPath)
    if (!file.extension.equals("html", ignoreCase = true)) return null
    val parent = file.parentFile ?: return null
    return File(parent, "${file.nameWithoutExtension}_images")
}
