package io.github.chronosauros.contour.usb

import android.content.Context
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/**
 * The three tones of the tone check (owner 09.12.2026): a sine of 500, 1000 or 2000 Hz, about 1.5 s, the same low level for all three (peak about -20 dBFS, 20 ms fade in and out), 48 000 Hz 16-bit mono, sent to the USB DAC.
 * The tester taps each tone and says which one got clearly quieter: the filter sent to the DAC is a -12 dB dip at 1000 Hz, so a tone that does not come out of the DAC would give a false answer. Hence the player plays only when a USB
 * output is there (a phone speaker or headphone jack would play all three at the same level and the tester would answer "no difference"); [hasUsbOutput] decides whether the tone section is shown at all.
 * One tone at a time: a tap stops the one that plays. [release] frees the track (the sheet closing, the composable leaving). No permission: the track is media output, nothing is recorded.
 */
class TonePlayer(context: Context, private val guide: TestWatch.Guide?) {
    constructor(context: Context) : this(context, TestWatch.guide)

    private val app = context.applicationContext
    private var track: AudioTrack? = null

    /**
     * Plays [hz]; any tone that plays stops first. [anyOutput] (the review hook of the perf channel) lets it play to the default output when no USB one is there; without it nothing plays then. False = nothing started.
     */
    @Synchronized
    fun play(hz: Int, anyOutput: Boolean = false): Boolean {
        stop()
        val usb = usbOutput(app, guide)
        if (usb == null && !anyOutput) return false
        val pcm = sine(hz)
        val t = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull() ?: return false
        if (t.write(pcm, 0, pcm.size) != pcm.size) { t.release(); return false }
        if (usb != null) t.setPreferredDevice(usb)
        // the track frees itself when the last frame was played; a new tap or release() stops it sooner
        t.setNotificationMarkerPosition(pcm.size)
        t.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(track: AudioTrack) { synchronized(this@TonePlayer) { if (this@TonePlayer.track === track) stop() } }
            override fun onPeriodicNotification(track: AudioTrack) {}
        })
        track = t
        t.play()
        return true
    }

    /** Stops the tone that plays and frees its track. */
    @Synchronized
    fun stop() {
        val t = track ?: return
        track = null
        runCatching { t.stop() }
        runCatching { t.release() }
    }

    fun release() = stop()

    companion object {
        const val RATE = 48_000
        private const val SECONDS = 1.5
        private const val FADE_MS = 20
        /** About -20 dBFS at the peak. */
        private const val PEAK = 0.1

        /** The sine of [hz]: [SECONDS] long, the fade in and out linear over [FADE_MS]. */
        fun sine(hz: Int): ShortArray {
            val n = (RATE * SECONDS).toInt()
            val fade = RATE * FADE_MS / 1000
            return ShortArray(n) { i ->
                val gain = minOf(1.0, i.toDouble() / fade, (n - 1 - i).toDouble() / fade)
                (Short.MAX_VALUE * PEAK * gain * sin(2 * PI * hz * i / RATE)).toInt().toShort()
            }
        }

        private fun usbOutput(context: Context, guide: TestWatch.Guide?): AudioDeviceInfo? {
            val audio = context.getSystemService(AudioManager::class.java) ?: return null
            val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
            if (outputs.size < 2 || guide == null || guide.name.isBlank()) return outputs.firstOrNull()
            // Prefer a unique match. Android may give the audio output a different address and name.
            return runCatching {
                val devices = context.getSystemService(UsbManager::class.java)?.deviceList?.values ?: return@runCatching null
                val dac = devices.singleOrNull { it.vendorId == guide.vid && it.productId == guide.pid && it.productName == guide.name } ?: return@runCatching null
                val direct = outputs.filter { it.address == dac.deviceName }
                if (direct.isNotEmpty()) return@runCatching direct.singleOrNull()
                outputs.singleOrNull { output ->
                    val label = output.productName?.toString()
                    !output.address.startsWith("/dev/bus/usb/") && devices.singleOrNull {
                        label.equals(it.productName, ignoreCase = true) ||
                            (it.manufacturerName != null && label.equals("${it.manufacturerName} ${it.productName}", ignoreCase = true))
                    } === dac
                }
            }.getOrNull() ?: outputs.first()
        }

        fun hasUsbOutput(context: Context, guide: TestWatch.Guide): Boolean = usbOutput(context.applicationContext, guide) != null
        fun hasUsbOutput(context: Context): Boolean = usbOutput(context.applicationContext, TestWatch.guide) != null
    }
}
