package io.github.chronosauros.contour.usb

import android.app.NotificationManager
import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.pow
import kotlin.random.Random

/**
 * One settings write with nothing but an inaudible noise on the DAC ([io.github.chronosauros.contour.core.native.DacSetting.quietWrite]). After a FILTER write the first SOUND out of the AFUL EMBER-01 plays at full volume for
 * 130-180 ms, whatever its keys or its USB volume are set to and even seconds later, as long as the stream stays open (dac-lab run 2026-12-05-aful-ember-01-30-mac-controls: 44 of 44; a lower preamp or USB volume for the write does
 * not help and a pause alone only puts it off). A noise counts as that sound as long as its samples are not zeros: with it running over the write and 0.6 s after it, the music that follows starts at the set volume (0 of 39 at
 * -90 dBFS; in a 16-bit stream -100 dBFS rounds to zeros and the jump is back, 15 of 15, run 2026-12-05-aful-ember-01-33-mac-noise-level; in 32 bits -120 dBFS was still enough).
 *
 * So: Android's media stream is muted, which silences every player whether it listens to anything or not, the noise starts on the DAC as an alarm sound (its own volume, not the muted one), the write goes out, the noise runs on for
 * [AFTER_MS] and the media stream is unmuted. The music drops out for about three seconds and goes on.
 */
internal class QuietMusic(private val context: Context) {
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)

    /** [testLevel]: the review hook's own noise peak in dBFS before the alarm volume (DeviceController.quietTest), null = the level of a real write. Runs [write] as the class says. Null = nothing was written: the phone shows no output for the DAC, the media stream could not be muted, or the noise did not run. [device] null (the simulated DAC): the write alone. */
    suspend fun <T : Any> during(device: UsbDevice?, testLevel: Float? = null, write: suspend () -> T): T? {
        if (device == null) return write()
        val am = audio ?: return null
        // Android lists the output a moment after the plug. None after that: a player may hold the DAC for itself, and its music would jump
        val out = output(am, device) ?: run { delay(OUTPUT_MS); output(am, device) }
        if (out == null) {
            UsbLog.line("quiet write: not sent, the phone shows no USB output for this DAC")
            return null
        }
        if (alarmVolumeFixed()) return whileClosed(am, write)
        val before = am.isStreamMute(MUSIC)
        var noise: AudioTrack? = null
        try {
            if (!before) am.adjustStreamVolume(MUSIC, AudioManager.ADJUST_MUTE, 0)
            if (!am.isStreamMute(MUSIC) && am.getStreamVolume(MUSIC) > 0) {
                UsbLog.line("quiet write: not sent, the media volume cannot be muted")
                return null
            }
            delay(BEFORE_MS) // the mute's own ramp, and what is still in the buffers on the way to the DAC
            val index = am.getStreamVolume(ALARM)
            val down = runCatching { am.getStreamVolumeDb(ALARM, index, out.type) }.getOrDefault(Float.NEGATIVE_INFINITY)
            val fixed = alarmVolumeFixed()
            // alarms that are off (their volume, or Do Not Disturb) would leave the DAC without its noise, and the music after the write would jump
            if (am.isStreamMute(ALARM) || !alarmsAllowed() || !down.isFinite() || NOISE_DBFS - down > NOISE_TOP_DBFS) {
                UsbLog.line("quiet write: not sent, the alarm volume is $index ($down dB, fixed: $fixed), alarms allowed by Do Not Disturb: ${alarmsAllowed()}")
                return null
            }
            val level = testLevel ?: (NOISE_DBFS - down).coerceAtLeast(NOISE_DBFS)
            noise = runCatching { start(out, level) }.onFailure { UsbLog.line("quiet write: no noise: ${it.message}") }.getOrNull()
            var ran = 0L
            while (noise != null && noise.playbackHeadPosition < RATE * LEAD_MS / 1000 && ran < START_MS) { delay(STEP_MS); ran += STEP_MS }
            if (noise == null || noise.playbackHeadPosition < RATE * LEAD_MS / 1000) {
                UsbLog.line("quiet write: not sent, the noise did not run on ${out.productName}")
                return null
            }
            UsbLog.line("quiet write: music muted, noise of %.0f dBFS on %s (alarm volume %d = %.1f dB)".format(level, out.productName, index, down))
            // to its end even when the screen goes away: a noise cut short would leave the jump for the music
            return withContext(NonCancellable) {
                try { write() } finally {
                    var after = 0L
                    while (after < AFTER_MS && !gone(am)) { delay(STEP_MS); after += STEP_MS }
                }
            }
        } finally {
            noise?.let { runCatching { it.stop() }; it.release() }
            if (!before) am.adjustStreamVolume(MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        }
    }

    /**
     * The phone has no alarm volume to set: its alarm stream has one step only (a FiiO JM21 music player: 0 of 0, which Android plays at the bottom of its alarm curve, -55.5 dB on the
     * USB output). Nobody can turn it up, and a noise made louder to get through is not enough there ([whileClosed]), so such a phone writes with the stream closed.
     */
    fun alarmVolumeFixed(): Boolean = audio?.let { it.getStreamMaxVolume(ALARM) <= it.getStreamMinVolume(ALARM) } ?: false

    /**
     * [during] on a phone with no alarm volume ([alarmVolumeFixed]): no noise; the write goes out while no stream to the DAC is open. On a FiiO JM21 the noise does not help: the phone sets its
     * USB output to the newest sound's rate and format, so the end of the noise restarts the stream, and a restart after a FILTER write played the music at full volume (3 of 3), while a
     * FILTER write with the stream closed did not (3 of 3, the next start as it is without a write; dac-lab run 2026-12-09-aful-ember-01-jm21-quiet). So: the players are asked to pause
     * (transient exclusive audio focus), nothing may play for [CLOSED_MS] (Android shuts an output that plays nothing after about 3 s), the write goes out, and [AFTER_CLOSED_MS] later the
     * focus is given back and the music goes on, after about nine seconds. A player that keeps playing is a refusal. Null = nothing was written.
     */
    private suspend fun <T : Any> whileClosed(am: AudioManager, write: suspend () -> T): T? {
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener { }
            .build()
        if (am.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            UsbLog.line("closed write: not sent, no audio focus (a call?)")
            return null
        }
        try {
            var quiet = 0L
            var waited = 0L
            while (quiet < CLOSED_MS) {
                if (am.isMusicActive) {
                    quiet = 0
                    if (waited >= PAUSE_MS) {
                        UsbLog.line("closed write: not sent, a player still plays $waited ms after the pause was asked")
                        return null
                    }
                } else quiet += STEP_MS
                delay(STEP_MS)
                waited += STEP_MS
            }
            UsbLog.line("closed write: nothing played for $quiet ms ($waited ms in all), writing")
            // to its end even when the screen goes away: the focus must not come back to the players before the write is out
            return withContext(NonCancellable) { try { write() } finally { delay(AFTER_CLOSED_MS) } }
        } finally {
            am.abandonAudioFocusRequest(focus)
        }
    }

    /** Do Not Disturb lets alarms sound. The alarm stream is muted as well where it does not (total silence on a Pixel 9 Pro: volume 0); this asks the mode itself, for a phone that silences the sound and not the stream. */
    private fun alarmsAllowed(): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return true
        return when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE -> false
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> Build.VERSION.SDK_INT < 30 ||
                runCatching { nm.consolidatedNotificationPolicy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS != 0 }.getOrDefault(true)
            else -> true
        }
    }

    /** The DAC was pulled out: Android would play the rest of the noise on the phone's speaker. An empty list is a read that failed, not a DAC that left. */
    private fun gone(am: AudioManager): Boolean = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).let { all -> all.isNotEmpty() && all.none(::isUsb) }

    private fun isUsb(out: AudioDeviceInfo): Boolean = out.type == AudioDeviceInfo.TYPE_USB_DEVICE || out.type == AudioDeviceInfo.TYPE_USB_HEADSET

    /** The output of [device]: by its name, or the only USB output there is. With several and no name that fits: none, the noise could play on another one. */
    private fun output(am: AudioManager, device: UsbDevice): AudioDeviceInfo? {
        val usb = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::isUsb)
        return usb.firstOrNull { device.productName?.let { n -> it.productName?.toString()?.contains(n, ignoreCase = true) } == true } ?: usb.singleOrNull()
    }

    private fun start(out: AudioDeviceInfo, level: Float): AudioTrack {
        val frames = RATE / 2
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(frames * 2 * Float.SIZE_BYTES).build()
        try {
            val peak = 10f.pow(level / 20f)
            val random = Random(1)
            val written = track.write(FloatArray(frames * 2) { (random.nextFloat() * 2 - 1) * peak }, 0, frames * 2, AudioTrack.WRITE_BLOCKING)
            check(track.configureUsbLoop(out, frames, written)) { "the DAC is not taken as the output" } // never on the speaker
            track.play()
            return track
        } catch (e: Exception) {
            track.release()
            throw e
        }
    }

    private companion object {
        const val MUSIC = AudioManager.STREAM_MUSIC
        const val ALARM = AudioManager.STREAM_ALARM
        const val RATE = 48000
        const val STEP_MS = 50L
        const val BEFORE_MS = 500L
        const val OUTPUT_MS = 1000L
        /** The peak of the noise at the DAC: three steps of a 16-bit stream, so it never rounds to zeros, and far below anything heard, at full volume too. */
        const val NOISE_DBFS = -80f
        /**
         * The loudest noise that is made to get there through a low alarm volume (a Pixel 9 Pro: -22.5 dB at 5 of 7, -39.5 dB at 3, which is -40.5 dBFS). Not more: a phone that turns the DAC's own USB volume down and not the stream
         * would play it as it is made.
         */
        const val NOISE_TOP_DBFS = -39f
        /** How much of the noise has to have left before the write, and how long it may take to start. */
        const val LEAD_MS = 500
        const val START_MS = 2500L
        /** Measured: 0.6 s after the write was enough. */
        const val AFTER_MS = 1200L
        /**
         * [whileClosed]: how long nothing may play before the write, how long the players get to pause, and how long the focus is held after the write. Android shuts an output after 3 s of
         * nothing, but FiiO Music plays to the DAC on its own path, which Android does not see, and once kept playing about 4 s after the pause was asked (dac-lab run
         * 2026-12-09-aful-ember-01-jm21-quiet, g1): 8 s covers that and 4 s of silence after it (owner 09.12.2026: "Tak, 8 s").
         */
        const val CLOSED_MS = 8000L
        const val PAUSE_MS = 3000L
        const val AFTER_CLOSED_MS = 1000L
    }
}
