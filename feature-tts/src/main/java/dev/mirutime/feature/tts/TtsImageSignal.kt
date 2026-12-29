package dev.mirutime.feature.tts

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * The image signal is useful only while the reader cannot see the screen:
 * screen off, keyguard shown or the app in the background.
 */
internal fun ttsImageSignalAllowed(
    appForeground: Boolean,
    screenInteractive: Boolean,
    keyguardLocked: Boolean,
): Boolean = !appForeground || !screenInteractive || keyguardLocked

internal const val ImageSignalSampleRate = 44_100
internal const val ImageSignalDurationMs = 140

private const val ImageSignalFadeMs = 12
private const val ImageSignalFrequencyHz = 820.0
private const val ImageSignalAmplitude = 0.10

/**
 * Soft mono PCM16 tone with faded edges: quiet enough to sit over speech
 * without masking it. Length is [durationMs] at [sampleRate].
 */
internal fun imageSignalPcm(
    sampleRate: Int = ImageSignalSampleRate,
    durationMs: Int = ImageSignalDurationMs,
): ShortArray {
    if (sampleRate <= 0 || durationMs <= 0) return ShortArray(0)
    val frames = (sampleRate.toLong() * durationMs / 1000L).toInt()
    if (frames <= 0) return ShortArray(0)
    val fade = min(frames / 2, maxOf(1, sampleRate * ImageSignalFadeMs / 1000))
    val scale = Short.MAX_VALUE.toDouble() * ImageSignalAmplitude
    return ShortArray(frames) { index ->
        val envelope = when {
            index < fade -> index.toDouble() / fade
            index >= frames - fade -> (frames - 1 - index).toDouble() / fade
            else -> 1.0
        }.coerceIn(0.0, 1.0)
        val sample = sin(2.0 * PI * ImageSignalFrequencyHz * index / sampleRate) * envelope
        (sample * scale).toInt().toShort()
    }
}
