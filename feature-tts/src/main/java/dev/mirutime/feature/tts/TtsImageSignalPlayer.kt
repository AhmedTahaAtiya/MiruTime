package dev.mirutime.feature.tts

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import dev.mirutime.core.log.MiruLog

/**
 * Plays a short quiet tone when TTS reaches an image, only while the screen
 * is off/locked or the app is in the background. The tone uses the media
 * stream on top of the engine speech: no audio focus request, no stop or
 * ducking of the running TTS.
 */
class TtsImageSignalPlayer(context: Context) {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val keyguardManager = appContext.getSystemService(KeyguardManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var track: AudioTrack? = null
    private var releaseRunnable: Runnable? = null

    /** Safe to call from the TTS binder thread; state lives on the main looper. */
    fun onImageReached() {
        handler.post { playIfAllowed() }
    }

    private fun playIfAllowed() {
        val foreground = TtsAppVisibility.foreground.value
        val interactive = powerManager?.isInteractive ?: true
        val locked = keyguardManager?.isKeyguardLocked == true
        val allowed = ttsImageSignalAllowed(foreground, interactive, locked)
        MiruLog.d(
            "tts",
            "event=image-signal allowed=$allowed foreground=$foreground interactive=$interactive locked=$locked",
        )
        if (!allowed) return
        playTone()
    }

    private fun playTone() {
        releaseTrack()
        val pcm = imageSignalPcm()
        if (pcm.isEmpty()) return
        val created = try {
            AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(ImageSignalSampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                pcm.size * 2,
                AudioTrack.MODE_STATIC,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
        } catch (error: Exception) {
            MiruLog.w("tts", "event=image-signal-error stage=create error=${describe(error)}")
            return
        }
        try {
            // A static track is STATE_NO_STATIC_DATA until write(), so only
            // STATE_UNINITIALIZED means the platform refused it.
            check(created.state != AudioTrack.STATE_UNINITIALIZED) { "uninitialized" }
            val written = created.write(pcm, 0, pcm.size)
            check(written == pcm.size) { "short write $written/${pcm.size}" }
            created.play()
        } catch (error: Exception) {
            releaseTrack(created)
            MiruLog.w("tts", "event=image-signal-error stage=start error=${describe(error)}")
            return
        }
        track = created
        MiruLog.d("tts", "event=image-signal played=true")
        val runnable = object : Runnable {
            override fun run() {
                if (track === created) {
                    track = null
                    releaseTrack(created)
                }
                if (releaseRunnable === this) releaseRunnable = null
            }
        }
        releaseRunnable = runnable
        handler.postDelayed(runnable, ReleaseDelayMs)
    }

    private fun releaseTrack() {
        releaseRunnable?.let(handler::removeCallbacks)
        releaseRunnable = null
        track?.let(::releaseTrack)
        track = null
    }

    private fun releaseTrack(track: AudioTrack) {
        runCatching { track.stop() }
            .onFailure { MiruLog.w("tts", "event=image-signal-stop-failed error=${describe(it)}") }
        runCatching { track.release() }
            .onFailure { MiruLog.w("tts", "event=image-signal-release-failed error=${describe(it)}") }
    }

    private fun describe(error: Throwable): String = error.message ?: error::class.simpleName.orEmpty()

    private companion object {
        const val ReleaseDelayMs = 600L
    }
}
