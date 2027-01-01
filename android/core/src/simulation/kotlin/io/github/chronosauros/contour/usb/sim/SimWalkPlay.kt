package io.github.chronosauros.contour.usb.sim

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.device.BoundDevice
import io.github.chronosauros.contour.core.native.initialBank
import io.github.chronosauros.contour.family.walkplay.WalkPlaySettingsCodec as WalkPlaySettings
import java.io.IOException

/**
 * SIMULATED WalkPlay DAC (Protocol Micro, Protocol Max, TRN Black Pearl, Moondrop Echo-A) for the review builds (`--es simulate`): a register store that answers the reads the way the
 * units do (the write frame with the read bit) and keeps what it is sent - the bands, the preamp, the settings rows and the steps of the factory reset. Based on the synthetic DAC of the
 * core's WalkPlay tests: it checks frames and order, not firmware. A command it does not know stays silent, like the real ones. Nothing here touches USB; the state lives as long as the process.
 * The bands and the preamp are RAM: [replug] brings back what the last `01 01` saved. A DAC whose band frames save by themselves is not modelled.
 * The KEYX's take-in of the preamp register is ([taken]).
 */
class SimWalkPlay(device: BoundDevice, peakOnly: Boolean = false) : NativePort {
    override val deviceKey = "simulated:${device.record.name}"
    private val bandFrames = HashMap<Int, ByteArray>()
    private val trn = device.record.id == "trn-black-pearl"
    private val octave = device.record.id == "nicehck-octave"
    private val tp35 = device.record.id == "epz-tp35-pro"
    private var slot = when { trn || tp35 -> 0; octave -> 32; else -> 101 }
    private var preamp = 0
    /** The KEYX's preamp register as it last went into its filters: by a write of band 1, of band 8 with a boost, and at power-up. */
    var taken = 0
        private set
    private var mic = 0
    private var micLow = 0
    private val ember = device.record.id == "aful-ember-01"
    private val keyx = device.record.id == "truthear-keyx"
    private var filter = 0
    private var work = 0
    private var gain = 0
    private var balanceR0 = 0
    private var balanceR1 = 0
    private var resetSteps = 0
    private val lenByte = if (trn) WalkPlay.TRN_BAND_LEN else WalkPlay.BAND_LEN
    private var savedBands = emptyMap<Int, ByteArray>()
    private var savedPreamp = 0

    private fun save() {
        savedBands = HashMap(bandFrames)
        savedPreamp = preamp
    }

    /** Power off and on: what was only in RAM is gone. */
    fun replug() {
        bandFrames.clear()
        bandFrames.putAll(savedBands)
        preamp = savedPreamp
        taken = preamp
    }

    init {
        val demo = Profile("sim", "SIM", bands = listOf(
            Band("d1", if (peakOnly) FilterType.PEAK else FilterType.LOW_SHELF, 105.0, 4.0, 0.7),
            Band("d2", FilterType.PEAK, 1000.0, -3.0, 1.5),
            Band("d3", if (peakOnly) FilterType.PEAK else FilterType.HIGH_SHELF, 8000.0, 2.0, 0.7)), preampDb = -3.0, createdAt = 0, updatedAt = 0)
        val (gainDb, frames) = device.initialBank(demo, slot, lenByte)
        preamp = if (tp35) gainDb - 1 else gainDb
        frames.forEachIndexed { i, frame -> bandFrames[i] = frame }
        if (trn) { filter = 1; work = 0; gain = 1 }
        save()
        taken = preamp
    }

    private fun report(hex: String): ByteArray = hex.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray().copyOf(WalkPlay.REPORT_SIZE)

    override fun guard() {}
    override fun pause(ms: Long) {}
    override fun payloadSize(id: Int, kind: NativeHidReports.Kind): Int = WalkPlay.REPORT_SIZE - 1

    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
        val b = byteArrayOf(id.toByte()) + payload.copyOf(WalkPlay.REPORT_SIZE - 1)
        val v = b[5].toInt()           // preamp and mic: `01 03 02 00 g`, `01 02 02 80 e`
        val one = b[4].toInt() and 255 // the one-byte rows: `01 11 01 t`, `01 1D 01 t`, `01 19 01 m`
        when (b[2].toInt() and 0xFF) {
            WalkPlay.CMD_PEQ -> {
                val band = b[5].toInt() and 0xFF
                bandFrames[band] = b.copyOf().also { it[1] = WalkPlay.READ.toByte(); it[3] = 0 }
                val boost = ((b[32].toInt() and 255) or (b[33].toInt() shl 8)) > 0
                if (keyx && (band == 0 || band == 7 && boost)) taken = preamp
            }
            WalkPlay.CMD_GLOBAL_GAIN -> preamp = v
            0x01 -> save()
            WalkPlaySettings.CMD_MIC -> { mic = v; micLow = b[4].toInt() } // the EMBER-01 and the Max: 16 bits, lsb first
            WalkPlaySettings.CMD_DAC_FILTER -> filter = one - 1
            WalkPlaySettings.CMD_WORK_MODE -> work = one
            WalkPlaySettings.CMD_GAIN_MODE -> gain = one
            WalkPlaySettings.CMD_BALANCE -> if (one == 0) balanceR0 = b[6].toInt() and 255 else balanceR1 = b[6].toInt() and 255 // `01 16 04 c 00 a 00`
            // the steps of the reset: the vendor's four `01 05 n` and the closing `01 17 00` clear the settings
            0x05 -> if ((b[3].toInt() and 255) in 1..4) resetSteps++
            0x17 -> if (resetSteps == 4) { filter = 0; work = 0; gain = 0; mic = 0; resetSteps = 0 }
        }
    }

    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
        val b = byteArrayOf(id.toByte()) + payload.copyOf(WalkPlay.REPORT_SIZE - 1)
        val reply = when (b[2].toInt() and 0xFF) {
            WalkPlay.CMD_VERSION -> report("4b 80 0c 00").also { "0.6".toByteArray().copyInto(it, 4) }
            WalkPlay.CMD_GLOBAL_GAIN -> report("4b 80 03 02 00").also { it[5] = preamp.toByte() }
            WalkPlay.CMD_PEQ -> bandFrames[b[5].toInt() and 0xFF]?.copyOf()?.also { if (!octave) it[36] = slot.toByte() } ?: silent()
            WalkPlaySettings.CMD_MIC -> report("4b 80 02 02 00").also { it[5] = mic.toByte(); if (ember || keyx || octave || tp35) it[4] = micLow.toByte() }
            WalkPlaySettings.CMD_DAC_FILTER -> if (trn || ember || keyx || octave || tp35) report("4b 80 11 01 00").also { it[4] = (filter + 1).toByte() } else silent()
            WalkPlaySettings.CMD_WORK_MODE -> if (trn || keyx || tp35) report("4b 80 1d 01 00").also { it[4] = work.toByte() } else silent()
            WalkPlaySettings.CMD_GAIN_MODE -> if (trn || keyx || tp35) report("4b 80 19 01 00").also { it[4] = gain.toByte() } else silent()
            WalkPlaySettings.CMD_BALANCE -> if (trn || ember || keyx || octave || tp35) report("4b 80 16 02 00 00 00").also { it[4] = b[4]; it[6] = (if (b[4].toInt() == 0) balanceR0 else balanceR1).toByte() } else silent()
            else -> silent()
        }
        val back = reply.copyOfRange(1, reply.size)
        if (!matches(back)) throw IOException("Native request timed out or returned invalid state")
        return back
    }

    /** The EMBER-01's USB Audio volume, per channel (1 and 2), 1/256 dB. */
    private val uacVolume = IntArray(3)
    override fun classRequest(toDevice: Boolean, request: Int, value: Int, entity: Int, data: ByteArray): Int {
        val ch = value and 255
        if (!ember || request != 1 || value shr 8 != 2 || entity != 0x0A || ch !in 1..2) return -1
        if (toDevice) uacVolume[ch] = (data[0].toInt() and 255) or (data[1].toInt() shl 8)
        else { data[0] = uacVolume[ch].toByte(); data[1] = (uacVolume[ch] shr 8).toByte() }
        return data.size
    }

    /** No answer: the session's own timeout, like a command the real unit ignores. */
    private fun silent(): Nothing = throw IOException("Native request timed out or returned invalid state")
}
