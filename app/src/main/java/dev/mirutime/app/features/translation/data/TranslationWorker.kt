package dev.mirutime.app.features.translation.data

import android.content.Context
import android.os.PowerManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.mirutime.app.MiruApp
import dev.mirutime.app.features.downloads.data.DownloadNotifications
import dev.mirutime.core.log.MiruLog
import kotlin.coroutines.cancellation.CancellationException

/**
 * Unique translation pass per book. Drains PENDING rows in ascending chapter
 * order as soon as their bodies are downloaded, keeping a dataSync foreground
 * notification and wake lock so long batches survive closing the book screen.
 */
class TranslationWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? MiruApp ?: return Result.failure()
        val bookId = inputData.getLong(KEY_BOOK_ID, -1L)
        if (bookId <= 0) return Result.failure()
        val attempt = runAttemptCount + 1
        val wakeLock = (applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiruTime:translate:$bookId")
            ?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        return try {
            val title = try {
                app.downloadEngine.bookTitle(bookId).orEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                ""
            }
            var foreground = try {
                setForeground(DownloadNotifications.translationForegroundInfo(app, bookId, title, 0, 1))
                true
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                false
            }
            val outcome = app.downloadTranslationRunner.run(bookId, attempt) { done, total ->
                if (foreground) {
                    foreground = try {
                        setForeground(
                            DownloadNotifications.translationForegroundInfo(
                                app,
                                bookId,
                                title,
                                done,
                                total,
                            ),
                        )
                        true
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        false
                    }
                }
            }
            when {
                outcome.shouldRetry && attempt < DownloadTranslationRunner.MAX_ATTEMPTS -> {
                    MiruLog.i(
                        "translation",
                        "download-translation-work bookId=$bookId attempt=$attempt result=retry " +
                            "retryable=${outcome.retryable} translated=${outcome.translated}",
                    )
                    Result.retry()
                }
                else -> {
                    // Close the race where a downloaded chapter arrives just as the
                    // drain loop exited while WorkManager KEEP still holds this work.
                    // Never re-enqueue when unconfigured, retrying, or paused.
                    if (outcome.configured && !outcome.shouldRetry) {
                        val hasNewReady = try {
                            app.libraryRepository.chapterTranslationQueueRows(bookId).any { row ->
                                row.status.equals(DownloadTranslationQueue.STATUS_PENDING, true) &&
                                    app.libraryRepository.downloadTaskForChapter(row.chapterId)?.state != DownloadTranslationRunner.PAUSED &&
                                    app.libraryRepository.chapterBody(row.chapterId) != null
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            false
                        }
                        if (hasNewReady) {
                            try {
                                app.translationScheduler.enqueue(bookId)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                // Best effort; next download wake will re-schedule.
                            }
                        }
                    }
                    MiruLog.i(
                        "translation",
                        "download-translation-work bookId=$bookId attempt=$attempt result=done " +
                            "translated=${outcome.translated} cached=${outcome.cached} " +
                            "failed=${outcome.failed} waiting=${outcome.waiting}",
                    )
                    Result.success()
                }
            }
        } catch (cancellation: CancellationException) {
            MiruLog.i(
                "translation",
                "download-translation-work bookId=$bookId attempt=$attempt result=cancelled",
            )
            throw cancellation
        } catch (error: Throwable) {
            MiruLog.w(
                "translation",
                "download-translation-work bookId=$bookId attempt=$attempt " +
                    "result=failure errorClass=${error::class.simpleName}",
            )
            if (attempt < DownloadTranslationRunner.MAX_ATTEMPTS) Result.retry() else Result.failure()
        } finally {
            DownloadNotifications.clearTranslationStatus(app, bookId)
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    companion object {
        const val KEY_BOOK_ID = "bookId"
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
    }
}
