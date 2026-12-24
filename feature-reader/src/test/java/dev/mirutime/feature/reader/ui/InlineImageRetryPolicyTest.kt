package dev.mirutime.feature.reader.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class InlineImageRetryPolicyTest {

    @Test
    fun `two auto retries then one shared chapter refresh then stop`() {
        val policy = InlineImageRetryPolicy(maxAutoRetries = 2, delayMs = 1_000L)
        val first = "https://cdn.example/1.jpg"
        val second = "https://cdn.example/2.jpg"

        assertEquals(InlineImageRetry.Retry(1_000L), policy.onAutoError(first))
        assertEquals(InlineImageRetry.Retry(1_000L), policy.onAutoError(first))
        assertEquals(InlineImageRetry.RefreshChapter, policy.onAutoError(first))
        assertEquals(InlineImageRetry.Stop, policy.onAutoError(first))

        // Second image still gets its own auto retries, but chapter refresh stays capped at 1.
        assertEquals(InlineImageRetry.Retry(1_000L), policy.onAutoError(second))
        assertEquals(InlineImageRetry.Retry(1_000L), policy.onAutoError(second))
        assertEquals(InlineImageRetry.Stop, policy.onAutoError(second))
    }

    @Test
    fun `manual error gates in-flight refresh and re-arms after clearManualRefresh`() {
        val policy = InlineImageRetryPolicy()
        assertEquals(InlineImageRetry.RefreshChapter, policy.onManualError())
        assertEquals(InlineImageRetry.Stop, policy.onManualError())

        policy.clearManualRefresh()
        assertEquals(InlineImageRetry.RefreshChapter, policy.onManualError())
    }

    @Test
    fun `auto refresh cap does not block manual chapter refresh`() {
        val policy = InlineImageRetryPolicy(maxAutoRetries = 1, delayMs = 500L)
        val url = "https://cdn.example/1.jpg"
        assertEquals(InlineImageRetry.Retry(500L), policy.onAutoError(url))
        assertEquals(InlineImageRetry.RefreshChapter, policy.onAutoError(url))
        assertEquals(InlineImageRetry.Stop, policy.onAutoError(url))

        assertEquals(InlineImageRetry.RefreshChapter, policy.onManualError())
        assertEquals(InlineImageRetry.Stop, policy.onManualError())
    }

    @Test
    fun `reset clears per-url auto retries without resetting auto refresh cap`() {
        val policy = InlineImageRetryPolicy(maxAutoRetries = 1, delayMs = 500L)
        val url = "https://cdn.example/1.jpg"
        assertEquals(InlineImageRetry.Retry(500L), policy.onAutoError(url))
        assertEquals(InlineImageRetry.RefreshChapter, policy.onAutoError(url))

        policy.reset(url)
        assertEquals(InlineImageRetry.Retry(500L), policy.onAutoError(url))
        assertEquals(InlineImageRetry.Stop, policy.onAutoError(url))
    }

    @Test
    fun `zero maxAutoRetries escalates straight to refresh`() {
        val policy = InlineImageRetryPolicy(maxAutoRetries = 0, delayMs = 500L)
        assertEquals(InlineImageRetry.RefreshChapter, policy.onAutoError("https://cdn.example/1.jpg"))
        assertEquals(InlineImageRetry.Stop, policy.onAutoError("https://cdn.example/1.jpg"))
    }
}
