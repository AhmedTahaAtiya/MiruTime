package dev.mirutime.app.features.downloads.data

import dev.mirutime.app.features.settings.data.DefaultDelayJitterPercent
import dev.mirutime.app.features.settings.data.MaxDelayJitterPercent
import kotlin.random.Random

// Additive jitter keeps the configured delay a floor while breaking a fixed
// request cadence. 0% returns the exact base; the percent is clamped to 0..50.
internal fun jitteredDelayMs(
    baseMs: Long,
    jitterPercent: Int = DefaultDelayJitterPercent,
    random: Random = Random.Default,
): Long {
    if (baseMs <= 0L) return 0L
    val percent = jitterPercent.coerceIn(0, MaxDelayJitterPercent)
    if (percent == 0) return baseMs
    val extra = baseMs * percent / 100
    return baseMs + random.nextLong(extra + 1)
}

// Per-plugin download delay: a missing override inherits the global value,
// 0 disables the pause even when the global delay is on.
internal fun effectiveDelayMs(
    overrideMs: Int?,
    globalMs: Int,
    jitterPercent: Int = DefaultDelayJitterPercent,
    random: Random = Random.Default,
): Long = jitteredDelayMs((overrideMs ?: globalMs).toLong(), jitterPercent, random)
