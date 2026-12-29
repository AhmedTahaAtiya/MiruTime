package dev.mirutime.app.features.downloads.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/** One unique WorkManager chain per book; Room rows decide what is left. */
class WorkManagerDownloadScheduler(
    context: Context,
) : DownloadScheduler {
    private val workManager = WorkManager.getInstance(context.applicationContext)
    private val runs = DownloadRunGuard()

    override fun enqueue(bookId: Long) {
        runs.start(bookId) { token ->
            workManager.enqueueUniqueWork(
                workName(bookId),
                // Appends when a worker is already running; a finished chain is
                // replaced so a later "+100" starts fresh work.
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                buildRequest(bookId, token = token),
            )
        }
    }

    /** Re-arms the same book chain after a bounded attempt; false when the run was cancelled or superseded. */
    fun retryLater(bookId: Long, attempt: Int, delayMs: Long, token: String?): Boolean =
        runs.retry(bookId, token) { runToken ->
            workManager.enqueueUniqueWork(
                workName(bookId),
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                buildRequest(bookId, attempt = attempt, delayMs = delayMs, token = runToken),
            )
        }

    override fun cancel(bookId: Long) {
        runs.cancel(bookId) { workManager.cancelUniqueWork(workName(bookId)) }
    }

    private fun buildRequest(
        bookId: Long,
        attempt: Int? = null,
        delayMs: Long = 0L,
        token: String? = null,
    ): OneTimeWorkRequest {
        val input = Data.Builder()
            .putLong(DownloadWorker.KEY_BOOK_ID, bookId)
            .apply {
                attempt?.let { putInt(DownloadWorker.KEY_ATTEMPT, it) }
                token?.let { putString(DownloadWorker.KEY_RUN_TOKEN, it) }
            }
            .build()
        return OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(input)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .addTag(TAG)
            .apply {
                if (delayMs > 0L) setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            }
            .build()
    }

    private fun workName(bookId: Long): String = "download-book-$bookId"

    private companion object {
        const val TAG = "download-book"
    }
}
