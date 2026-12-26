package io.github.chronosauros.contour.lab

import android.content.*
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private const val LIMIT_MS = 600_000L
private val USB_OUTPUTS = mapOf(AudioDeviceInfo.TYPE_USB_DEVICE to "usb_device",
    AudioDeviceInfo.TYPE_USB_HEADSET to "usb_headset")

/** The PCM encodings of a bit-perfect mixer, the widest first. */
private class Pcm(val encoding: Int, val width: Int, val label: String)

private val PCM = listOf(Pcm(AudioFormat.ENCODING_PCM_32BIT, 4, "pcm_32bit"),
    Pcm(AudioFormat.ENCODING_PCM_24BIT_PACKED, 3, "pcm_24bit_packed"), Pcm(AudioFormat.ENCODING_PCM_16BIT, 2, "pcm_16bit"))

/** One period of x[t] = sum_i cos(2 pi k_i t / n + p_i), p_i = -pi i^2 / K, with its largest sample at [peakDbfs]. */
internal fun multitone(n: Int, k: List<Int>, peakDbfs: Double): FloatArray {
    val x = DoubleArray(n)
    k.forEachIndexed { i, bin ->
        val phase = -PI * i.toDouble() * i / k.size
        for (t in 0 until n) x[t] += cos(2 * PI * (bin.toLong() * t % n) / n + phase)
    }
    val scale = 10.0.pow(peakDbfs / 20) / x.maxOf { abs(it) }
    return FloatArray(n) { (x[it] * scale).toFloat() }
}

/** The tones k_i one after another, each round([stepMs] rate / 1000) samples of sin(2 pi k_i t / n) from phase 0 at [peakDbfs], with 10 ms raised-cosine ends:
 * for a DAC that drops samples or whose clock wanders. The schedule is that of tools/tones.py in dac-lab. */
internal fun steps(rate: Int, n: Int, k: List<Int>, peakDbfs: Double, stepMs: Int): FloatArray {
    val length = (stepMs * rate / 1000.0).roundToInt()
    val edge = rate / 100
    val peak = 10.0.pow(peakDbfs / 20)
    return FloatArray(length * k.size) { at ->
        val t = at % length
        val near = minOf(t, length - 1 - t)
        val gate = if (near >= edge) 1.0 else 0.5 - 0.5 * cos(PI * near / edge)
        (peak * gate * sin(2 * PI * (k[at / length].toLong() * t % n) / n)).toFloat()
    }
}

/** [mono] as interleaved stereo little-endian integers of [width] bytes, both channels the same. */
private fun interleaved(mono: FloatArray, width: Int): ByteArray {
    val full = (1L shl (8 * width - 1)) - 1
    val out = ByteArray(mono.size * 2 * width)
    var at = 0
    for (v in mono) {
        val s = (v.toDouble() * full).roundToLong()
        repeat(2) { for (b in 0 until width) out[at++] = (s shr (8 * b)).toByte() }
    }
    return out
}

/** The test signal of the Mac rig on the USB output, looped without a gap. Where the phone offers it (Android 14) it goes out bit-perfect,
 * past the phone's effects and its media volume; else as a static buffer looped by Android.
 * Main thread only. It never plays anywhere but USB and stops by itself after ten minutes. */
internal class LabTone(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var track: AudioTrack? = null
    private var writer: Thread? = null
    @Volatile private var feeding = false
    /** The device whose mixer this asked to be bit-perfect. */
    private var mixed: AudioDeviceInfo? = null
    private var watching = false
    private val limit = Runnable { stop() }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { stop() }
    }
    private val outputs = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.isSink && it.type in USB_OUTPUTS }) stop()
        }
    }

    suspend fun play(request: LabRequest): JsonObject {
        stop()
        fun refused(reason: String) = buildJsonObject {
            put("action", "play")
            put("result", "refused")
            put("issues", JsonArray(listOf(JsonPrimitive(reason))))
        }
        val rate = requireNotNull(request.rate)
        val n = requireNotNull(request.n)
        val bins = requireNotNull(request.k)
        val peak = requireNotNull(request.peakDbfs)
        if (rate !in 8_000..768_000 || n !in 64..(1 shl 20) || bins.size !in 1..512 ||
            bins.any { it <= 0 || it >= n / 2 } || bins.distinct().size != bins.size || peak !in -120.0..0.0)
            return refused("rate, n, k or peakDbfs out of range")
        val stepMs = request.stepMs
        if (stepMs != null && (stepMs !in 50..2_000 || bins.size * (stepMs * rate / 1000L + 1) > 1 shl 20))
            return refused("stepMs out of range")
        val usb = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in USB_OUTPUTS }
        if (usb.isEmpty()) return refused("the output is not a USB device")
        if (usb.size > 1) return refused("several USB outputs")
        val mono = withContext(Dispatchers.Default) { if (stepMs == null) multitone(n, bins, peak) else steps(rate, n, bins, peak, stepMs) }
        var exact = if (Build.VERSION.SDK_INT >= 34) bitPerfect(usb.single(), rate) else null
        var next = exact?.let { (format, pcm) -> streamed(format, pcm) }
        var float = true
        if (next == null) {
            unmix()
            exact = null
            next = withContext(Dispatchers.Default) {
                open(rate, mono, AudioFormat.ENCODING_PCM_FLOAT) ?: open(rate, mono, AudioFormat.ENCODING_PCM_16BIT)
                    ?.also { float = false }
            } ?: return refused("Android refused the stream")
        }
        val period = exact?.let { (_, pcm) -> withContext(Dispatchers.Default) { interleaved(mono, pcm.width) } }
        track = next
        next.preferredDevice = usb.single()
        // Silent until Android says the stream is on USB: never the speaker.
        next.setVolume(0f)
        next.play()
        if (period != null) writer = feed(next, period)
        var waited = 0
        while (next.routedDevice == null && waited++ < 40) delay(50)
        val routed = next.routedDevice
        val type = routed?.let { USB_OUTPUTS[it.type] }
        if (type == null) {
            stop()
            return refused("the output is not a USB device")
        }
        next.setVolume(1f)
        watch(next)
        return buildJsonObject {
            put("action", "play")
            put("result", "playing")
            put("rate", next.sampleRate)
            stepMs?.let { put("stepMs", it) }
            put("encoding", exact?.second?.label ?: if (float) "float" else "pcm_16bit")
            put("bitPerfect", exact != null)
            put("output", type)
            put("usb", true)
            put("name", routed.productName.toString())
            // A bit-perfect stream is not turned down by the media volume: the DAC gets the peak that was asked for.
            put("mediaVolumeApplies", exact == null)
            put("mediaVolume", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            put("mediaVolumeMax", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            put("seconds", LIMIT_MS / 1000)
        }
    }

    /** Asks for the mixer that hands the app's own samples to [device] at [rate]. Null when the phone offers or grants none. */
    @RequiresApi(34)
    private fun bitPerfect(device: AudioDeviceInfo, rate: Int): Pair<AudioFormat, Pcm>? = runCatching {
        val offered = audio.getSupportedMixerAttributes(device).filter {
            it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT && it.format.sampleRate == rate && it.format.channelCount == 2
        }
        val (mixer, pcm) = PCM.firstNotNullOfOrNull { pcm -> offered.firstOrNull { it.format.encoding == pcm.encoding }?.let { it to pcm } }
            ?: return null
        if (!audio.setPreferredMixerAttributes(media, device, mixer)) return null
        mixed = device
        mixer.format to pcm
    }.getOrNull()

    private fun unmix() {
        val device = mixed ?: return
        mixed = null
        if (Build.VERSION.SDK_INT >= 34) runCatching { audio.clearPreferredMixerAttributes(media, device) }
    }

    /** A streamed track of exactly the mixer's format, a quarter of a second of buffer. */
    private fun streamed(format: AudioFormat, pcm: Pcm): AudioTrack? = runCatching {
        AudioTrack.Builder().setAudioAttributes(media).setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(format.sampleRate / 4 * 2 * pcm.width).build()
    }.getOrNull()

    private fun feed(playing: AudioTrack, period: ByteArray): Thread {
        feeding = true
        return thread(name = "lab-tone") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var at = 0
            while (feeding) {
                val written = playing.write(period, at, period.size - at)
                if (written < 0) break
                if (written == 0) Thread.sleep(5)
                at = (at + written) % period.size
            }
        }
    }

    private fun open(rate: Int, mono: FloatArray, encoding: Int): AudioTrack? {
        val float = encoding == AudioFormat.ENCODING_PCM_FLOAT
        val samples = mono.size * 2
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(media)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(encoding)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples * if (float) 4 else 2)
                .build()
        }.getOrNull() ?: return null
        val looped = runCatching {
            val written = if (float)
                track.write(FloatArray(samples) { mono[it / 2] }, 0, samples, AudioTrack.WRITE_BLOCKING)
            else track.write(ShortArray(samples) { (mono[it / 2] * 32767).roundToInt().toShort() }, 0, samples)
            written == samples && track.setLoopPoints(0, mono.size, -1) == AudioTrack.SUCCESS
        }.getOrDefault(false)
        if (looped) return track
        track.release()
        return null
    }

    /** An unplugged DAC or a cut must not move the tone to the phone speaker. */
    private fun watch(playing: AudioTrack) {
        ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        audio.registerAudioDeviceCallback(outputs, main)
        watching = true
        playing.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener { route ->
            if (track === playing && route.routedDevice?.type !in USB_OUTPUTS) stop()
        }, main)
        main.postDelayed(limit, LIMIT_MS)
    }

    /** True when something was playing. */
    fun stop(): Boolean {
        main.removeCallbacks(limit)
        if (watching) {
            context.unregisterReceiver(noisy)
            audio.unregisterAudioDeviceCallback(outputs)
            watching = false
        }
        feeding = false
        val current = track
        track = null
        // Pausing releases a writer that waits for room; it is gone before the track is.
        runCatching { current?.pause() }
        runCatching { current?.flush() }
        writer?.join(1_000)
        writer = null
        current?.release()
        unmix()
        return current != null
    }
}
