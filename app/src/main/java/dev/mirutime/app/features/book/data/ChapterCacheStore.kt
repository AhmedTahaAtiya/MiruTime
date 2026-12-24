package dev.mirutime.app.features.book.data

import dev.mirutime.app.features.downloads.data.DownloadFileStore
import dev.mirutime.app.features.library.data.CoverBytes
import dev.mirutime.data.library.BookWriteLocks
import dev.mirutime.data.library.ChapterBodyEntity
import dev.mirutime.data.library.ChapterEntity
import dev.mirutime.data.library.ChapterPageEntity
import dev.mirutime.data.library.LibraryRepository
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class ChapterImageSaveReport(
    val chapterFound: Boolean,
    val saved: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
)

/**
 * Cache-on-read writer for remote chapters. It uses the download engine's file
 * store and body/page tables, so a successful reader open survives restart and
 * counts as downloaded, but deliberately never writes download_tasks and never
 * completes a user's queued download.
 */
internal class ChapterCacheStore(
    private val repository: ChapterCacheRepository,
    private val files: DownloadFileStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val bookLocks: BookWriteLocks = BookWriteLocks(),
) {
    suspend fun saveText(bookUrl: String, chapterIndex: Int, html: String, replace: Boolean = false) {
        if (html.isBlank()) return
        val chapter = repository.chapter(bookUrl, chapterIndex) ?: return
        bookLocks.withLock(bookLocks.bookKey(chapter.bookId)) {
            val existing = repository.chapterBody(chapter.chapterId)
            if (!replace && existing != null && withContext(Dispatchers.IO) {
                    files.textExists(existing.path)
                }
            ) {
                return@withLock
            }
            val stored = withContext(Dispatchers.IO) {
                files.writeText(chapter.bookId, chapter.chapterId, html)
            }
            val supersededPath = existing?.path?.takeIf { it != stored.path }
            repository.saveChapterBody(
                ChapterBodyEntity(
                    chapterId = chapter.chapterId,
                    format = "html",
                    path = stored.path,
                    bytes = stored.bytes,
                    sha256 = stored.sha256,
                    fetchedAt = now(),
                ),
            )
            if (supersededPath != null) {
                withContext(Dispatchers.IO) {
                    files.deleteBodyFileAndImages(supersededPath)
                }
            }
        }
    }

    /**
     * Stores the page bytes so the chapter opens offline after a restart. An
     * already complete page row is skipped (no re-download). A page failure
     * aborts the write, so the next open retries instead of claiming a partial
     * chapter is downloaded.
     */
    suspend fun savePages(
        bookUrl: String,
        chapterIndex: Int,
        pageUrls: List<String>,
        fetchPage: suspend (String) -> ByteArray?,
    ): Boolean {
        if (pageUrls.isEmpty()) return false
        val chapter = repository.chapter(bookUrl, chapterIndex) ?: return false
        val cached = repository.chapterPage(chapter.chapterId)
        if (cached != null && withContext(Dispatchers.IO) { files.pagesExist(cached.pagePathsJson) }) return true
        // Fetch one page at a time: holding a whole manga chapter in memory is
        // an OOM. The network stays outside the per-book lock; only each file
        // write and the final row commit are serialized.
        val bookKey = bookLocks.bookKey(chapter.bookId)
        val paths = ArrayList<String>(pageUrls.size)
        var totalBytes = 0L
        for ((index, url) in pageUrls.withIndex()) {
            val bytes = fetchPage(url)?.takeIf { CoverBytes.isValidImage(it) } ?: return false
            var alreadyCached = false
            bookLocks.withLock(bookKey) {
                val existing = repository.chapterPage(chapter.chapterId)
                if (existing != null && withContext(Dispatchers.IO) {
                        files.pagesExist(existing.pagePathsJson)
                    }
                ) {
                    alreadyCached = true
                    return@withLock
                }
                paths += withContext(Dispatchers.IO) {
                    files.writePage(chapter.bookId, chapter.chapterId, index, url, bytes)
                }
                totalBytes += bytes.size
            }
            if (alreadyCached) return true
        }
        bookLocks.withLock(bookKey) {
            repository.saveChapterPage(
                ChapterPageEntity(
                    chapterId = chapter.chapterId,
                    format = "images",
                    pagePathsJson = files.encodePagePaths(paths),
                    totalBytes = totalBytes,
                ),
            )
        }
        return true
    }

    /** Registers existing local novel chapter image files for fast reader lookup. */
    fun registerChapterImages(
        bookId: Long,
        chapterId: Long,
        urls: Collection<String>,
        bodyPath: String? = null,
    ) {
        if (urls.isNotEmpty()) files.registerChapterImages(bookId, chapterId, urls, bodyPath)
    }

    /**
     * Prepares local chapter image registration synchronously before returning
     * chapter content to the reader so Coil never races behind a background job
     * on normal opens or `forceRefresh`.
     */
    suspend fun prepareChapterImages(
        bookUrl: String,
        chapterIndex: Int,
        urls: List<String>,
        replaceExisting: Boolean = false,
    ) {
        if (urls.isEmpty()) return
        val chapter = repository.chapter(bookUrl, chapterIndex) ?: return
        val bookKey = bookLocks.bookKey(chapter.bookId)
        if (replaceExisting) {
            bookLocks.withLock(bookKey) {
                withContext(Dispatchers.IO) {
                    files.deleteChapterImages(chapter.bookId, chapter.chapterId)
                }
            }
        }
        val bodyPath = repository.chapterBody(chapter.chapterId)?.path
        files.registerChapterImages(chapter.bookId, chapter.chapterId, urls, bodyPath)
    }

    /**
     * Best-effort offline cache for inline novel chapter images. Fetches missing
     * images with bounded concurrency so prefetched chapters capture expiring
     * CDN URLs promptly. Never throws on a single failed image; only cancellation
     * escapes.
     */
    suspend fun saveChapterImages(
        bookUrl: String,
        chapterIndex: Int,
        urls: List<String>,
        replaceExisting: Boolean = false,
        fetchImage: suspend (String) -> ByteArray?,
    ): ChapterImageSaveReport {
        val uniqueUrls = urls.distinct()
        if (uniqueUrls.isEmpty()) return ChapterImageSaveReport(chapterFound = true)
        val chapter = repository.chapter(bookUrl, chapterIndex)
            ?: return ChapterImageSaveReport(chapterFound = false)
        val bookKey = bookLocks.bookKey(chapter.bookId)
        if (replaceExisting) {
            bookLocks.withLock(bookKey) {
                withContext(Dispatchers.IO) {
                    files.deleteChapterImages(chapter.bookId, chapter.chapterId)
                }
            }
        }
        val bodyPath = repository.chapterBody(chapter.chapterId)?.path
        files.registerChapterImages(chapter.bookId, chapter.chapterId, uniqueUrls, bodyPath)
        val saved = AtomicInteger(0)
        val skipped = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val semaphore = Semaphore(INLINE_IMAGE_PREFETCH_CONCURRENCY)
        coroutineScope {
            uniqueUrls.map { url ->
                async {
                    val alreadyStored = !replaceExisting && withContext(Dispatchers.IO) {
                        files.hasValidChapterImage(chapter.bookId, chapter.chapterId, url)
                    }
                    if (alreadyStored) {
                        skipped.incrementAndGet()
                        return@async
                    }
                    semaphore.withPermit {
                        val bytes = try {
                            fetchImage(url)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (bytes == null || !CoverBytes.isValidImage(bytes)) {
                            failed.incrementAndGet()
                            return@withPermit
                        }
                        val written = bookLocks.withLock(bookKey) {
                            if (repository.chapterBody(chapter.chapterId) == null) return@withLock false
                            withContext(Dispatchers.IO) {
                                files.writeChapterImageIfRegistered(chapter.bookId, chapter.chapterId, url, bytes) != null
                            }
                        }
                        if (written) saved.incrementAndGet() else failed.incrementAndGet()
                    }
                }
            }.awaitAll()
        }
        return ChapterImageSaveReport(
            chapterFound = true,
            saved = saved.get(),
            skipped = skipped.get(),
            failed = failed.get(),
        )
    }

    private companion object {
        const val INLINE_IMAGE_PREFETCH_CONCURRENCY = 3
    }
}

/** Narrow persistence seam so cache-on-read tests need no Room database. */
internal interface ChapterCacheRepository {
    suspend fun chapter(bookUrl: String, chapterIndex: Int): ChapterEntity?
    suspend fun chapterBody(chapterId: Long): ChapterBodyEntity?
    suspend fun chapterPage(chapterId: Long): ChapterPageEntity?
    suspend fun saveChapterBody(body: ChapterBodyEntity)
    suspend fun saveChapterPage(page: ChapterPageEntity)
}

internal class LibraryChapterCacheRepository(
    private val library: LibraryRepository,
) : ChapterCacheRepository {
    override suspend fun chapter(bookUrl: String, chapterIndex: Int): ChapterEntity? {
        val book = library.book(bookUrl) ?: return null
        return library.chapterByIndex(book.bookId, chapterIndex)
    }

    override suspend fun chapterBody(chapterId: Long): ChapterBodyEntity? =
        library.chapterBody(chapterId)

    override suspend fun chapterPage(chapterId: Long): ChapterPageEntity? =
        library.chapterPage(chapterId)

    override suspend fun saveChapterBody(body: ChapterBodyEntity) =
        library.saveChapterBody(body)

    override suspend fun saveChapterPage(page: ChapterPageEntity) =
        library.saveChapterPage(page)
}
