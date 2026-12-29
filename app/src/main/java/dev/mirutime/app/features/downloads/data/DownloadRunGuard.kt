package dev.mirutime.app.features.downloads.data

import java.util.UUID

/**
 * Keeps the retry scheduled at the end of a run from re-arming a book chain
 * that was cancelled or superseded meanwhile. The WorkManager call runs under
 * the same lock as the token transition, so cancel/retry/enqueue order is total.
 */
class DownloadRunGuard(
    private val newToken: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private val current = HashMap<Long, String>()
    private val cancelled = HashSet<Long>()

    fun start(bookId: Long, enqueue: (String) -> Unit) {
        synchronized(lock) {
            cancelled.remove(bookId)
            val token = newToken()
            current[bookId] = token
            enqueue(token)
        }
    }

    fun cancel(bookId: Long, cancel: () -> Unit) {
        synchronized(lock) {
            cancelled.add(bookId)
            current.remove(bookId)
            cancel()
        }
    }

    /**
     * Enqueues the retry only while [token] belongs to the live run. A token
     * missing from [current] is a run resumed after process death (or work
     * written by an older build) and is adopted when its token is non-blank.
     */
    fun retry(bookId: Long, token: String?, enqueue: (String) -> Unit): Boolean {
        synchronized(lock) {
            if (bookId in cancelled) return false
            val known = current[bookId]
            if (known != null && known != token) return false
            val effective = known ?: token?.takeIf { it.isNotBlank() } ?: newToken()
            current[bookId] = effective
            enqueue(effective)
            return true
        }
    }
}
