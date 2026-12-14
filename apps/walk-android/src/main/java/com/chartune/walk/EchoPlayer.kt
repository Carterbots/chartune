package com.chartune.walk

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Proximity playback for one Echo at a time, mirroring iOS
 * EchoPlayer. Audio is downloaded from the CDN / presigned
 * download_url into filesDir/echo-cache/ (SPEC 4.3: local sandbox
 * files, never streamed through the Go server), then played with
 * MediaPlayer while EchoController feeds it distance-attenuated
 * volume. The engine keeps rendering underneath at a ducked
 * master gain.
 */
class EchoPlayer(context: Context) {

    class PlayerException(message: String) : IOException(message)

    data class PlayerState(
        val playingEchoId: String? = null,
        val isPreviewingDraft: Boolean = false,
    )

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    /** Fired on the main thread when playback ends naturally or is
     * stopped, so the controller can restore the engine gain. */
    var onPlaybackEnded: (() -> Unit)? = null

    private var player: MediaPlayer? = null
    private var fadeRunnable: Runnable? = null
    private var currentVolume: Float = 1f

    val isPlaying: Boolean get() = player?.isPlaying == true

    /**
     * Download (or reuse the cache) and start an Echo at the gain
     * for the walker's current distance.
     */
    suspend fun play(echo: EchoItem, distanceM: Double) {
        val file = cachedFile(echo)
        startPlayer(file, EchoProximity.gain(distanceM))
        _state.value = PlayerState(playingEchoId = echo.id)
    }

    /** Preview a just-recorded local draft before uploading. */
    fun playDraft(file: File) {
        startPlayer(file, volume = 1f)
        _state.value = PlayerState(isPreviewingDraft = true)
    }

    /** Distance attenuation update from the location pipeline. */
    fun updateVolume(distanceM: Double) {
        if (!isPlaying || _state.value.playingEchoId == null) return
        currentVolume = EchoProximity.gain(distanceM)
        player?.setVolume(currentVolume, currentVolume)
    }

    /**
     * Fade out over ~0.8 s (leaving the exit radius, pausing the
     * walk) instead of cutting the memory off mid-word.
     */
    fun fadeOutAndStop() {
        val active = player
        if (active == null || !active.isPlaying) {
            finish()
            return
        }
        cancelFade()
        val runnable = object : Runnable {
            override fun run() {
                val current = player
                if (current == null) {
                    fadeRunnable = null
                    return
                }
                currentVolume *= FADE_FACTOR
                if (currentVolume < FADE_FLOOR) {
                    fadeRunnable = null
                    finish()
                } else {
                    current.setVolume(currentVolume, currentVolume)
                    mainHandler.postDelayed(this, FADE_STEP_MS)
                }
            }
        }
        fadeRunnable = runnable
        mainHandler.postDelayed(runnable, FADE_STEP_MS)
    }

    fun stopImmediately() {
        finish()
    }

    // --- Cache ---

    private fun cacheDirectory(): File =
        File(appContext.filesDir, "echo-cache").apply { mkdirs() }

    private suspend fun cachedFile(echo: EchoItem): File {
        val extension = echo.fileExtension.ifBlank { "wav" }
        val destination = File(cacheDirectory(), "${echo.id}.$extension")
        if (destination.isFile && destination.length() > 0) {
            return destination
        }
        val downloadUrl = echo.downloadUrl
            ?: throw PlayerException("回声音频地址缺失")
        val bytes = try {
            BackendHttp.getBytes(downloadUrl)
        } catch (e: IOException) {
            throw PlayerException("回声音频下载失败")
        }
        val temporary = File(cacheDirectory(), "${echo.id}.$extension.part")
        temporary.writeBytes(bytes)
        if (!temporary.renameTo(destination)) {
            temporary.copyTo(destination, overwrite = true)
            temporary.delete()
        }
        return destination
    }

    // --- Player plumbing ---

    private fun startPlayer(file: File, volume: Float) {
        cancelFade()
        releasePlayer()
        val newPlayer = MediaPlayer()
        try {
            newPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            newPlayer.setDataSource(file.absolutePath)
            newPlayer.setOnCompletionListener { finish() }
            newPlayer.setOnErrorListener { _, _, _ ->
                finish()
                true
            }
            newPlayer.prepare()
            currentVolume = volume
            newPlayer.setVolume(volume, volume)
            newPlayer.start()
        } catch (e: IOException) {
            newPlayer.release()
            throw PlayerException("回声播放失败")
        } catch (e: IllegalStateException) {
            newPlayer.release()
            throw PlayerException("回声播放失败")
        }
        player = newPlayer
    }

    private fun finish() {
        cancelFade()
        val wasPlaying = player != null
        releasePlayer()
        _state.value = PlayerState()
        if (wasPlaying) {
            onPlaybackEnded?.invoke()
        }
    }

    private fun releasePlayer() {
        player?.let { active ->
            runCatching { active.stop() }
            active.release()
        }
        player = null
    }

    private fun cancelFade() {
        fadeRunnable?.let { mainHandler.removeCallbacks(it) }
        fadeRunnable = null
    }

    private companion object {
        const val FADE_STEP_MS = 80L
        const val FADE_FACTOR = 0.65f
        const val FADE_FLOOR = 0.02f
    }
}
