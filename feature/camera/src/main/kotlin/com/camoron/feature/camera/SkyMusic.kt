package com.camoron.feature.camera

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay

/**
 * A soft, slow ambient loop while Sky view is open and [on], faded in and out so it never starts
 * or stops abruptly. It stays quiet when something else is already playing music, so it never
 * talks over the user's own audio, and stops whenever the app is not in front.
 *
 * The loop (res/raw/sky_ambient.ogg) is synthesised for Camoron by tools/sky_music.py, so there
 * is no third-party licence to carry.
 */
@Composable
internal fun SkyMusic(on: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val player = remember { SkyMusicPlayer(context.applicationContext) }
    DisposableEffect(player) { onDispose { player.release() } }
    val wanted = on && state.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(wanted) {
        if (wanted) player.fadeIn() else player.fadeOut()
    }
}

private class SkyMusicPlayer(private val context: Context) {
    private var player: MediaPlayer? = null
    private var volume = 0f

    suspend fun fadeIn() {
        val audio = context.getSystemService(AudioManager::class.java)
        if (audio?.isMusicActive == true && player?.isPlaying != true) return
        val p = player ?: create() ?: return
        if (!p.isPlaying) p.start()
        while (volume < MAX_VOLUME) {
            volume = (volume + MAX_VOLUME / FADE_STEPS).coerceAtMost(MAX_VOLUME)
            p.setVolume(volume, volume)
            delay(FADE_IN_MS / FADE_STEPS)
        }
    }

    suspend fun fadeOut() {
        val p = player ?: return
        while (volume > 0f && p.isPlaying) {
            volume = (volume - MAX_VOLUME / FADE_STEPS).coerceAtLeast(0f)
            p.setVolume(volume, volume)
            delay(FADE_OUT_MS / FADE_STEPS)
        }
        if (p.isPlaying) p.pause()
    }

    private fun create(): MediaPlayer? = runCatching {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        MediaPlayer.create(context, R.raw.sky_ambient, attributes, AudioManager.AUDIO_SESSION_ID_GENERATE)?.apply {
            isLooping = true
            setVolume(0f, 0f)
        }
    }.getOrNull().also { player = it }

    fun release() {
        player?.release()
        player = null
        volume = 0f
    }

    private companion object {
        /** Mild: well under the phone's media volume, as background rather than a soundtrack. */
        const val MAX_VOLUME = 0.35f
        const val FADE_STEPS = 20
        const val FADE_IN_MS = 2_500L
        const val FADE_OUT_MS = 600L
    }
}
