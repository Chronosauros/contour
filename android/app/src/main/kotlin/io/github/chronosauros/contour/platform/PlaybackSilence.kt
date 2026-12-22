package io.github.chronosauros.contour.platform

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import io.github.chronosauros.contour.usb.UsbAudioKeepAlive
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * True while no app on the phone plays anything. Android lists the active players of every app without a permission and
 * without saying whose they are. Contour's own silent stream for the KA15 is on that list and does not count.
 */
internal class PlaybackSilence(context: Context, private val scope: CoroutineScope) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val mutable = MutableStateFlow(false)
    val state = mutable.asStateFlow()
    private var settling: Job? = null

    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) = players(configs.size)
    }

    fun start() {
        val manager = audio ?: return
        manager.registerAudioPlaybackCallback(callback, Handler(Looper.getMainLooper()))
        mutable.value = silent(manager.activePlaybackConfigurations.size)
    }

    fun stop() {
        audio?.unregisterAudioPlaybackCallback(callback)
        settling?.cancel()
        mutable.value = false
    }

    private fun silent(players: Int) =
        players <= UsbAudioKeepAlive.playing && audio?.mode == AudioManager.MODE_NORMAL

    private fun players(count: Int) {
        settling?.cancel()
        if (!silent(count)) mutable.value = false
        else if (!mutable.value) settling = scope.launch(Dispatchers.Main) {
            // The gap between two songs is not silence.
            delay(SETTLE_MS)
            mutable.value = true
        }
    }

    private companion object { const val SETTLE_MS = 3000L }
}
