package dev.mirutime.app.features.translation.data

import dev.mirutime.core.log.MiruLog
import dev.mirutime.app.features.downloads.data.DownloadFileStore
import dev.mirutime.app.features.translation.domain.TranslationEngine
import dev.mirutime.core.api.MiruError
import dev.mirutime.core.api.Outcome
import dev.mirutime.core.api.PluginError
import dev.mirutime.data.library.ChapterTranslationEntity
import dev.mirutime.data.library.ChapterTranslationQueueRow
import dev.mirutime.data.library.libraryBookKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration

/** Counts one background translation pass; no UI state is fabricated. */
data class TranslationRunOutcome(
    val translated: Int = 0,
    val cached: Int = 0,
    val failed: Int = 0,
    /** Left PENDING for a bounded WorkManager retry. */
    val retryable: Int = 0,
    /** Body not downloaded yet (or queue paused); not attempted. */
    val waiting: Int = 0,
    /** False when the book is gone or translation is not configured for it. */
    val configured: Boolean = true,
) {
    val shouldRetry: Boolean get() = retryable > 0
}

/**
 * Translates chapters whose downloaded body already exists and whose
 * `chapter_translations` intent row is PENDING. Room is both queue and cache,
 * so process death resumes from the same rows; a duplicate worker for the same
 * book is prevented by unique WorkManager work, not by an in-memory set.
 */
class DownloadTranslationRunner(
    private val store: TranslationQueueStore,
    private val engine: TranslationEngine,
    private val cache: ChapterTranslationCache,
    private val files: DownloadFileStore,
    private val configFor: (bookUrl: String) -> ChapterTranslationConfig? =
        { ChapterTranslationPlanner.config(it, activeTranslationMode(it)) },
    private val now: () -> Long = System::currentTimeMillis,
    private val chapterDelayMs: () -> Long = { DEFAULT_CHAPTER_DELAY_MS },
    private val sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val chapterTimeout: Duration = DefaultChapterTimeout,
    private val chapterTimeoutProvider: () -> Duration = { chapterTimeout },
    private val logTitlesFor: suspend (bookUrl: String, chapterIndex: Int) -> LogTitles =
        { _, _ -> LogTitles() },
) {
    suspend fun run(
        bookId: Long,
        attempt: Int = 1,
        onProgress: (suspend (completed: Int, total: Int) -> Unit)? = null,
    ): TranslationRunOutcome {
        val book = store.book(bookId) ?: return TranslationRunOutcome(configured = false)
        // Recover any stale RUNNING rows left behind by a killed worker/process.
        val initialRows = store.queueRows(bookId)
        for (stale in initialRows) {
            if (stale.status.equals(DownloadTranslationQueue.STATUS_RUNNING, true)) {
                mark(stale, DownloadTranslationQueue.STATUS_PENDING)
            }
        }
        // The worker sees the stored raw URL; per-book settings live under the
        // route BookKey. Without this fallback every row reports configured=false.
        val config = translationConfigKeys(book.url, book.installId)
            .firstNotNullOfOrNull(configFor)
        val initialPending = initialRows.count {
            it.status.equals(DownloadTranslationQueue.STATUS_PENDING, true) ||
                it.status.equals(DownloadTranslationQueue.STATUS_RUNNING, true)
        }
        MiruLog.event(
            "translation",
            "download-translation-start",
            "bookId" to bookId,
            "rows" to initialRows.size,
            "pending" to initialPending,
            "configured" to (config != null),
        )
        if (config == null) return TranslationRunOutcome(configured = false)
        val source = config.mode.source
        val target = config.mode.target
        val provider = config.mode.provider
        val promptHash = ChapterTranslationPlanner.promptHash(config.prompt)

        var translated = 0
        var cached = 0
        var failed = 0
        var retryable = 0
        var waiting = 0
        val attemptedIds = HashSet<Long>()
        val totalTracked = initialPending.coerceAtLeast(1)

        // Ascending drain loop: always picks the lowest-idx downloaded chapter
        // next, and re-reads Room after every chapter so newly downloaded
        // chapters from DownloadWorker enter translation immediately.
        while (true) {
            val allRows = store.queueRows(bookId)
            val pending = allRows
                .filter {
                    it.status.equals(DownloadTranslationQueue.STATUS_PENDING, true) &&
                        it.translationId !in attemptedIds
                }
                .sortedWith(compareBy({ it.idx }, { it.translationId }))
            if (pending.isEmpty()) {
                waiting = 0
                break
            }
            var readyRow: ChapterTranslationQueueRow? = null
            var waitingCount = 0
            for (candidate in pending) {
                val sameConfig = candidate.source == source &&
                    candidate.target == target &&
                    candidate.provider == provider &&
                    candidate.promptHash == promptHash &&
                    candidate.pipelineVersion == ChapterTranslationPlanner.PIPELINE_VERSION
                if (!sameConfig) {
                    // Settings changed without a new enqueue; the old intent can
                    // never become a valid cache key.
                    mark(candidate, DownloadTranslationQueue.STATUS_CANCELLED)
                    attemptedIds += candidate.translationId
                    continue
                }
                if (store.book(bookId) == null) {
                    store.delete(candidate.translationId)
                    attemptedIds += candidate.translationId
                    continue
                }
                val chapter = store.chapter(candidate.chapterId)
                if (chapter == null) {
                    failed++
                    mark(candidate, DownloadTranslationQueue.STATUS_FAILED)
                    attemptedIds += candidate.translationId
                    continue
                }
                if (store.downloadState(candidate.chapterId) == PAUSED ||
                    store.body(candidate.chapterId) == null
                ) {
                    waitingCount++
                    continue
                }
                readyRow = candidate
                break
            }
            val row = readyRow ?: run {
                waiting = waitingCount
                break
            }
            attemptedIds += row.translationId
            val chapter = store.chapter(row.chapterId) ?: continue
            val body = store.body(row.chapterId) ?: continue
            val html = files.readText(body.path)
            if (html == null) {
                failed++
                mark(row, DownloadTranslationQueue.STATUS_FAILED)
                MiruLog.w(
                    "translation",
                    "download-translation missing body chapterId=${row.chapterId}",
                )
                continue
            }
            val requestBookUrl = libraryBookKey(book.installId, book.url)
            val logTitles = try {
                logTitlesFor(requestBookUrl, chapter.idx)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                MiruLog.w(
                    "translation",
                    "event=download-log-title-failed error=${error::class.simpleName ?: "error"}",
                )
                LogTitles()
            }
            val request = ChapterTranslationPlanner.requestFromHtml(
                bookUrl = requestBookUrl,
                chapterUrl = chapter.url,
                html = html,
                config = config,
                canonicalBookId = book.bookId,
                bookTitle = logTitles.bookTitle ?: book.title,
                chapterTitle = logTitles.chapterTitle ?: chapter.title,
                chapterIndex = chapter.idx,
            )
            if (request == null) {
                // Nothing textual (image-only or empty parse); not an error and
                // not a cache entry.
                mark(row, DownloadTranslationQueue.STATUS_SKIPPED)
                continue
            }
            val actualHash = request.revision.sourceHash
            val exact = store.exact(
                chapterId = row.chapterId,
                source = source,
                target = target,
                provider = provider,
                promptHash = promptHash,
                sourceHash = actualHash,
                pipelineVersion = ChapterTranslationPlanner.PIPELINE_VERSION,
            )
            if (exact != null &&
                exact.status.equals(DownloadTranslationQueue.STATUS_COMPLETE, true) &&
                store.blocks(exact.translationId).isNotEmpty()
            ) {
                if (exact.translationId == row.translationId) {
                    mark(row, DownloadTranslationQueue.STATUS_COMPLETE)
                } else {
                    store.delete(row.translationId)
                }
                cached++
                onProgress?.invoke(translated + cached + failed, maxOf(totalTracked, translated + cached + failed + pending.size))
                continue
            }
            if (exact == null || exact.translationId == row.translationId) {
                mark(row, DownloadTranslationQueue.STATUS_RUNNING, sourceHash = actualHash)
            }
            onProgress?.invoke(translated + cached + failed, maxOf(totalTracked, translated + cached + failed + pending.size))
            val effectiveTimeout = chapterTimeoutProvider()
            val outcome = try {
                withTimeout(effectiveTimeout) { engine.translateChapter(request) }
            } catch (timeout: TimeoutCancellationException) {
                MiruLog.w(
                    "translation",
                    "download-translation timeout chapterId=${row.chapterId} " +
                        "timeoutMs=${effectiveTimeout.inWholeMilliseconds}",
                )
                null
            } catch (cancellation: CancellationException) {
                withContext(NonCancellable) {
                    if ((exact == null || exact.translationId == row.translationId) &&
                        rowExists(bookId, row.translationId)
                    ) {
                        runCatching {
                            mark(row, DownloadTranslationQueue.STATUS_PENDING, sourceHash = actualHash)
                        }
                    }
                }
                throw cancellation
            } catch (error: Exception) {
                MiruLog.e("translation", "download-translation failed", error)
                null
            }
            when (outcome) {
                is Outcome.Ok -> {
                    val rowStillExists = rowExists(bookId, row.translationId)
                    if (store.book(bookId) == null || store.chapter(row.chapterId) == null || !rowStillExists) {
                        if (rowStillExists) store.delete(row.translationId)
                        continue
                    }
                    try {
                        cache.save(request, outcome.value)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        MiruLog.e("translation", "download-translation save failed", e)
                        try {
                            cache.markFailed(request)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            // Best effort; the row will be retried on the next pass.
                        }
                        failed++
                        continue
                    }
                    if (exact != null && exact.translationId != row.translationId) {
                        store.delete(row.translationId)
                    }
                    translated++
                    onProgress?.invoke(translated + cached + failed, maxOf(totalTracked, translated + cached + failed + pending.size))
                    val moreReady = store.queueRows(bookId).any { next ->
                        next.status.equals(DownloadTranslationQueue.STATUS_PENDING, true) &&
                            next.translationId !in attemptedIds &&
                            store.downloadState(next.chapterId) != PAUSED &&
                            store.body(next.chapterId) != null
                    }
                    if (moreReady) waitBetweenChapters()
                }
                is Outcome.Err -> {
                    if (!rowExists(bookId, row.translationId)) continue
                    if (outcome.error.isRetryable() && attempt < MAX_ATTEMPTS) {
                        if (exact == null || exact.translationId == row.translationId) {
                            mark(row, DownloadTranslationQueue.STATUS_PENDING, sourceHash = actualHash)
                        }
                        retryable++
                    } else {
                        cache.markFailed(request)
                        if (exact != null && exact.translationId != row.translationId) {
                            store.delete(row.translationId)
                        }
                        failed++
                    }
                    onProgress?.invoke(translated + cached + failed, maxOf(totalTracked, translated + cached + failed + pending.size))
                }
                null -> {
                    if (!rowExists(bookId, row.translationId)) continue
                    cache.markFailed(request)
                    if (exact != null && exact.translationId != row.translationId) {
                        store.delete(row.translationId)
                    }
                    failed++
                    onProgress?.invoke(translated + cached + failed, maxOf(totalTracked, translated + cached + failed + pending.size))
                }
            }
        }
        MiruLog.i(
            "translation",
            "download-translation-summary bookId=$bookId pending=$initialPending " +
                "translated=$translated cached=$cached failed=$failed " +
                "retryable=$retryable waiting=$waiting attempt=$attempt",
        )
        return TranslationRunOutcome(
            translated = translated,
            cached = cached,
            failed = failed,
            retryable = retryable,
            waiting = waiting,
        )
    }

    private suspend fun rowExists(bookId: Long, translationId: Long): Boolean =
        store.queueRows(bookId).any { it.translationId == translationId }

    private suspend fun mark(
        row: ChapterTranslationQueueRow,
        status: String,
        sourceHash: String? = null,
    ) {
        store.save(entity(row).copy(status = status, sourceHash = sourceHash ?: row.sourceHash, updatedAt = now()))
    }

    private fun entity(row: ChapterTranslationQueueRow) = ChapterTranslationEntity(
        translationId = row.translationId,
        chapterId = row.chapterId,
        source = row.source,
        target = row.target,
        provider = row.provider,
        model = null,
        promptHash = row.promptHash,
        sourceHash = row.sourceHash,
        pipelineVersion = row.pipelineVersion,
        status = row.status,
        updatedAt = row.updatedAt,
    )

    private suspend fun waitBetweenChapters() {
        val millis = chapterDelayMs().coerceAtLeast(0L)
        if (millis > 0) sleep(millis)
    }

    private fun dev.mirutime.core.api.MiruError.isRetryable(): Boolean = when (this) {
        is PluginError.Network,
        is PluginError.DnsFailure,
        is dev.mirutime.translator.TranslationError.Network,
        is dev.mirutime.translator.TranslationError.RateLimited,
        is dev.mirutime.translator.TranslationError.Server,
        -> true
        else -> false
    }

    companion object {
        const val MAX_ATTEMPTS = 3
        const val DEFAULT_CHAPTER_DELAY_MS = 1_000L
        internal const val PAUSED = "PAUSED"
    }
}
