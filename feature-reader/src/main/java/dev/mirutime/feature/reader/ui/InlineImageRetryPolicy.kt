package dev.mirutime.feature.reader.ui

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Per-chapter retry coordinator for inline novel chapter images:
 * - Each image URL gets up to [maxAutoRetries] automatic retries (bypassing caches).
 * - When an image still fails, the chapter itself is refreshed ONCE (fresh HTML,
 *   fresh signed CDN URLs, fresh cookies/Referer).
 * - A manual Retry click bypasses caches and invalidates any corrupt local copy;
 *   if it still fails, the next manual failure escalates to refreshing the chapter.
 */
internal class InlineImageRetryPolicy(
    private val maxAutoRetries: Int = 2,
    val delayMs: Long = 1_000L,
) {
    private val autoFailures = ConcurrentHashMap<String, Int>()
    private val autoRefreshed = AtomicBoolean(false)
    private val manualRefreshInFlight = AtomicBoolean(false)

    fun onAutoError(url: String): InlineImageRetry {
        val attempt = autoFailures.merge(url, 1, Int::plus) ?: 1
        return when {
            attempt <= maxAutoRetries -> InlineImageRetry.Retry(delayMs)
            autoRefreshed.compareAndSet(false, true) -> InlineImageRetry.RefreshChapter
            else -> InlineImageRetry.Stop
        }
    }

    fun onManualError(): InlineImageRetry =
        if (manualRefreshInFlight.compareAndSet(false, true)) {
            InlineImageRetry.RefreshChapter
        } else {
            InlineImageRetry.Stop
        }

    fun clearManualRefresh() {
        manualRefreshInFlight.set(false)
    }

    fun reset(url: String) {
        autoFailures.remove(url)
    }
}

internal sealed interface InlineImageRetry {
    data class Retry(val delayMs: Long) : InlineImageRetry
    data object RefreshChapter : InlineImageRetry
    data object Stop : InlineImageRetry
}
