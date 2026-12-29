package io.github.chronosauros.contour.usb.sim

import io.github.chronosauros.contour.core.Discovery
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.family.fosi.C1BoundDevice
import io.github.chronosauros.contour.family.fosi.C1Codec
import io.github.chronosauros.contour.family.fosi.FosiCodec
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Review builds, `--es simulate fosi-audio-c1`: a C1 as tried on 28.12.2026 (firmware 1.3.10, mode 0, every switch off).
 * Below 1.3.0 the factory modes are 10-24, from 1.3.0 they are 20-34 with ten library modes at 10-19.
 *
 * As on the unit: only reads and `B7` are answered, and any other write empties the reply mailbox. `B9` lands in the active
 * mode. `B5` with a module on raises the FPS switch and `B5 0 0 0` drops it; `A4 0` makes `B6` read zeros but remembers the
 * modules; `C8` switches nothing. `BF` sets the StepSense game and that game's level (only the level reads back, `C0`), `BD`
 * the limiter level. A switch write after new bands shows about a second late, and for [BOOT_MS] after it
 * appears the unit answers with defaults. Time is the sum of the pauses it is told about.
 */
class SimC1(private val firmware: List<Int> = listOf(1, 3, 0x0a), private val boots: Boolean = true) : NativePort {
    private val model = Discovery.catalog.bind(C1BoundDevice.RECORD_ID, ReleaseChannel.REVIEW) as C1BoundDevice
    val endpoint get() = model.usb
    override val deviceKey = "simulated:${model.usb.productName}"
    override fun guard() {}
    private var clock = 0L
    override fun pause(ms: Long) { clock += ms }
    override fun payloadSize(id: Int, kind: NativeHidReports.Kind): Int {
        require(id == FosiCodec.REPORT_ID)
        return FosiCodec.PAYLOAD_BYTES
    }

    private val split = firmware[0] > 1 || firmware[1] >= 3
    private val factory = if (split) 20 else 10
    private val modes = factory + model.factoryModes
    private var active = 0
    private var fps = 0
    /** Limiter, footsteps, EQ: kept by the unit while the FPS switch hides them. */
    private var modules = listOf(0, 0, 0)
    private var peq8 = 0
    private var volume = 46
    private var gain = 1
    private var mic = 17
    private val stepLevels = IntArray(C1Codec.FOOTSTEP_GAMES) { 2 }
    private var limiterLevel = 1
    private var newBands = false
    private var lateUntil = 0L
    private var shown = Triple(0, listOf(0, 0, 0), 0)
    private var mailbox = ByteArray(FosiCodec.PAYLOAD_BYTES)

    private val names = Array(modes) { m ->
        (if (m < factory) "fps_eq_$m" else "preset ${m - factory + 1}").encodeToByteArray()
    }
    private val preamps = FloatArray(modes) { m -> if (m >= factory) -3.5f else 0f }
    private val bands = Array(modes) {
        Array(model.bandCount) { b ->
            val used = b < 5
            val hz = if (used) floatArrayOf(35f, 120f, 1000f, 6000f, 18000f)[b] else 1000f
            ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(if (used) 1 else 0); put(0); putFloat(hz); putFloat(0.707f); putFloat(0f)
            }.array()
        }
    }
    private val kept = Array(modes) { m -> ByteArray(C1Codec.CONFIG_END - 2).also { it[0] = m.toByte() } }

    private fun switches() = Triple(fps, if (fps == 1) modules else listOf(0, 0, 0), peq8)

    /** A switch write: after new bands the reads keep the old state for a second. */
    private fun switching(change: () -> Unit) {
        val old = if (clock < lateUntil) shown else switches()
        change()
        if (newBands) { shown = old; lateUntil = clock + LATE_MS; newBands = false }
    }

    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
        require(kind == NativeHidReports.Kind.OUTPUT && id == FosiCodec.REPORT_ID)
        require(payload.size == FosiCodec.PAYLOAD_BYTES && payload[0].toInt() == FosiCodec.MAGIC)
        mailbox = answer(payload)
    }

    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
        val previous = mailbox
        send(id, NativeHidReports.Kind.OUTPUT, payload)
        if (matches(previous)) return previous.copyOf()
        if (!matches(mailbox)) throw IOException("Native request timed out or returned invalid state")
        return mailbox.copyOf()
    }

    private fun answer(p: ByteArray): ByteArray {
        val cmd = p[1].toInt() and 255
        val a = p[2].toInt() and 255
        val b = p[3].toInt() and 255
        val booting = boots && clock < BOOT_MS
        val (shownFps, shownModules, shownPeq8) = if (booting) Triple(0, listOf(0, 0, 0), 0)
            else if (clock < lateUntil) shown else switches()
        fun reply(vararg bytes: Int) = FosiCodec.payload(cmd, *bytes)
        fun floatAt(data: ByteArray, at: Int) = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getFloat(at)
        fun written() = ByteArray(FosiCodec.PAYLOAD_BYTES)
        return when (cmd) {
            C1Codec.CMD_FIRMWARE -> reply(firmware[0], firmware[1], firmware[2])
            C1Codec.CMD_MODE -> reply(if (booting) 0 else active)
            C1Codec.CMD_FPS -> reply(shownFps)
            C1Codec.CMD_MODULES -> reply(shownModules[0], shownModules[1], shownModules[2])
            C1Codec.CMD_PEQ8 -> reply(shownPeq8, 0)
            C1Codec.CMD_VOLUME -> reply(if (booting) 55 else volume)
            C1Codec.CMD_GAIN -> reply(gain)
            C1Codec.CMD_MIC -> reply(if (booting) 30 else mic)
            C1Codec.CMD_NAME_READ -> reply(a).also { names[a].copyInto(it, 3) }
            C1Codec.CMD_PREAMP_READ -> reply(a).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(3, preamps[a]) }
            C1Codec.CMD_BAND_READ -> reply(a, b).also { bands[b][a].copyInto(it, 4, 0, 2); bands[b][a].copyInto(it, 6, 2, 14) }
            C1Codec.CMD_MODE_CONFIG -> { require(split); reply(a).also { kept[a].copyInto(it, 2) } }
            C1Codec.CMD_FOOTSTEP_LEVEL -> reply(a, stepLevels[a])
            C1Codec.CMD_LIMITER_LEVEL -> reply(limiterLevel)
            C1Codec.CMD_FOOTSTEP_WRITE -> written().also { stepLevels[a] = b }
            C1Codec.CMD_LIMITER_LEVEL_WRITE -> written().also { limiterLevel = a }
            C1Codec.CMD_SELECT -> reply(a).also { require(a < model.userModes); active = a }
            C1Codec.CMD_BAND_WRITE -> written().also {
                val row = bands[active][a]
                val old = row.copyOf()
                p.copyInto(row, 0, 3, 5); p.copyInto(row, 2, 5, 17)
                if (!old.contentEquals(row)) newBands = true
            }
            C1Codec.CMD_PREAMP_WRITE -> written().also { require(a < model.userModes); preamps[a] = floatAt(p, 3) }
            C1Codec.CMD_NAME_WRITE -> written().also { names[a] = p.copyOfRange(3, 19).takeWhile { it != 0.toByte() }.toByteArray() }
            C1Codec.CMD_FPS_WRITE -> written().also { switching { fps = a } }
            C1Codec.CMD_MODULES_WRITE -> written().also {
                switching { modules = listOf(a, b, p[4].toInt()); fps = if (1 in modules) 1 else 0 }
            }
            C1Codec.CMD_PEQ8_WRITE -> written().also { switching { peq8 = a } }
            C1Codec.CMD_MODE_SAVE -> written().also { require(split && a < model.userModes); p.copyInto(kept[a], 0, 2, C1Codec.CONFIG_END) }
            C1Codec.CMD_VOLUME_WRITE -> written().also { volume = a }
            C1Codec.CMD_GAIN_WRITE -> written().also { gain = a }
            C1Codec.CMD_MIC_WRITE -> written().also { mic = a }
            else -> error("Unknown C1 command $cmd")
        }
    }

    private companion object {
        const val BOOT_MS = 1400L
        const val LATE_MS = 1000L
    }
}
