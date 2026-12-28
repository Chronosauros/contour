package io.github.chronosauros.contour.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/** Both static tracks are stereo. Log setup failures and leave the routing decision to the caller. */
internal fun AudioTrack.configureUsbLoop(out: AudioDeviceInfo, frames: Int, written: Int): Boolean {
    if (written != frames * 2) UsbLog.line("USB audio: write returned $written of ${frames * 2} samples")
    val loop = setLoopPoints(0, frames, -1)
    if (loop != AudioTrack.SUCCESS) UsbLog.line("USB audio: setLoopPoints failed ($loop)")
    val preferred = setPreferredDevice(out)
    if (!preferred) UsbLog.line("USB audio: setPreferredDevice failed for ${out.productName}")
    return preferred
}

/** A looping silent track routed to one USB DAC. Some DACs (KA15) answer HID only while their audio stream runs.
 * No audio focus is requested, so playback in other apps keeps going; zeros add nothing to the mix. */
class UsbAudioKeepAlive private constructor(private val track: AudioTrack) : AutoCloseable {
    companion object {
        private const val RATE = 48000
        // Time for the output stream to open on the DAC before the first HID query.
        private const val SETTLE_MS = 400L
        private val running = java.util.concurrent.atomic.AtomicInteger()
        /** Silent tracks of this app. Android counts them among the active players. */
        val playing get() = running.get()

        fun start(context: Context, device: UsbDevice): UsbAudioKeepAlive? {
            val audio = context.getSystemService(AudioManager::class.java) ?: return null
            val out = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                (it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET) &&
                    device.productName?.let { name -> it.productName?.toString()?.contains(name, ignoreCase = true) } == true
            }
            if (out == null) { UsbLog.line("audio keep-alive: no USB output for ${device.productName}"); return null }
            val frames = RATE / 2
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(frames * 4)
                .build()
            running.incrementAndGet()
            return runCatching {
                val written = track.write(ShortArray(frames * 2), 0, frames * 2)
                track.configureUsbLoop(out, frames, written)
                track.play()
                UsbLog.line("audio keep-alive: silent track started")
                Thread.sleep(SETTLE_MS)
                UsbAudioKeepAlive(track)
            }.getOrElse { track.release(); running.decrementAndGet(); UsbLog.line("audio keep-alive failed: ${it.javaClass.simpleName}"); null }
        }
    }

    override fun close() {
        runCatching { track.stop() }
        track.release()
        running.decrementAndGet()
        UsbLog.line("audio keep-alive: stopped")
    }
}
