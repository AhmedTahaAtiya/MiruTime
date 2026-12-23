package dev.mirutime.app.features.translation.data

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.mirutime.app.features.downloads.data.DownloadRetryPolicy
import java.util.concurrent.TimeUnit

/** One unique WorkManager chain per book for the durable translation queue. */
class WorkManagerTranslationScheduler(
    context: Context,
) {
    private val workManager = WorkManager.getInstance(context.applicationContext)

    fun enqueue(bookId: Long) {
        workManager.enqueueUniqueWork(
            workName(bookId),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            buildRequest(bookId),
        )
    }

    /**
     * Wakes the translation worker immediately after a chapter download lands
     * without stacking duplicate WorkRequests while one is already running.
     */
    fun wake(bookId: Long) {
        workManager.enqueueUniqueWork(
            workName(bookId),
            ExistingWorkPolicy.KEEP,
            buildRequest(bookId),
        )
    }

    private fun buildRequest(bookId: Long) = OneTimeWorkRequestBuilder<TranslationWorker>()
        .setInputData(workDataOf(TranslationWorker.KEY_BOOK_ID to bookId))
        .setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        )
        .setBackoffCriteria(
            BackoffPolicy.EXPONENTIAL,
            DownloadRetryPolicy.INITIAL_BACKOFF_MS,
            TimeUnit.MILLISECONDS,
        )
        .addTag(TAG)
        .build()

    fun cancel(bookId: Long) {
        workManager.cancelUniqueWork(workName(bookId))
    }

    fun cancelAll() {
        workManager.cancelAllWorkByTag(TAG)
    }

    private fun workName(bookId: Long): String = "translate-book-$bookId"

    private companion object {
        const val TAG = "translate-book"
    }
}
