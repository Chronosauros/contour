package io.github.chronosauros.contour.family.walkplay

import kotlin.math.floor
import kotlin.math.roundToInt
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay

enum class RowKind { TOGGLE, CHOICE, LEVEL, BALANCE }
enum class RowEvidence { HW, VB }

sealed interface RowRead {
    data class WalkPlayGet(val command: Int, val decode: (ByteArray) -> Int?) : RowRead
    data class UacVolume(val unit: Int) : RowRead
}

data class WalkPlayRow(
    val id: String, val label: String, val kind: RowKind, val evidence: RowEvidence,
    val options: List<String> = emptyList(), val shortOptions: List<String> = emptyList(),
    val min: Int = 0, val max: Int = 0, val unit: String = "", val scale: Int = 1, val group: Int = 0,
    val readCommand: Int? = null, val read: RowRead?, val writeCommand: Int?,
    val writeVerified: Boolean, val quietWrite: Boolean = false,
) {
    fun checkValue(v: Int) {
        when (kind) {
            RowKind.TOGGLE, RowKind.CHOICE -> require(v in options.indices) { "$label: $v is not an option (0..${options.lastIndex})" }
            RowKind.LEVEL -> require(v in min..max) { "$label: $v is outside $min..$max" }
            RowKind.BALANCE -> require(v in -max..max) { "$label: $v is outside -$max..$max" }
        }
    }
}

object WalkPlaySettingsCodec {
    const val CMD_MIC = 0x02
    const val CMD_DAC_FILTER = 0x11
    const val CMD_BALANCE = 0x16
    const val CMD_GAIN_MODE = 0x19
    const val CMD_WORK_MODE = 0x1D

    const val CMD_DRE = 0x32

    const val CMD_VOLUME = 0x85

    const val CMD_VOLUME_SAVE = 0x04

    const val CMD_SAVE = 0x01

    const val MIC = "mic"
    const val DAC_FILTER = "dac-filter"
    const val WORK_MODE = "work-mode"
    const val GAIN_MODE = "gain-mode"
    const val BALANCE = "balance"
    const val DRE = "dre"
    const val VOLUME = "volume"

    private fun i8(b: Byte) = b.toInt()
    private fun u(b: Byte) = b.toInt() and 255
    private fun reply(buf: ByteArray, size: Int) = buf.size >= size

    private val micDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 6)) i8(buf[5]) else null }

    private val maxMicDecode: (ByteArray) -> Int? = { buf ->
        if (reply(buf, 6)) {
            val raw = u(buf[4]) or (u(buf[5]) shl 8)
            val signed = if (raw > 32767) raw - 65536 else raw
            floor(signed * 15.0 / 32767 + 0.5).toInt().takeIf { it in -15..15 }
        } else null
    }
    private val filterDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 5)) (u(buf[4]) - 1).takeIf { it in 0..4 } else null }

    private val emberFilterDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 5)) (u(buf[4]) - 1).takeIf { it in 0..5 } else null }
    private val workDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 5)) u(buf[4]).takeIf { it in 0..1 } else null }
    private val gainDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 5)) u(buf[4]).takeIf { it in 0..1 } else null }
    private val keyxGainDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 5)) u(buf[4]).takeIf { it in 0..2 } else null }

    private val dreDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 5)) u(buf[4]).takeIf { it in 0..1 }?.let { 1 - it } else null }

    private val volumeDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 5)) u(buf[4]).takeIf { it in 0..VOLUME_MAX } else null }

    const val VOLUME_MAX = 60

    /** One channel's attenuation: the register holds the negative of the steps as a signed byte. */
    private fun attenuation(buf: ByteArray, steps: Int) = if (reply(buf, 7)) u(buf[6]).let { r -> if (r == 0) 0 else 256 - r }.takeIf { it in 0..steps } else null

    private val balanceDecode: (ByteArray) -> Int? = { buf -> attenuation(buf, BALANCE_STEPS) }
    private val keyxBalanceDecode: (ByteArray) -> Int? = { buf -> attenuation(buf, KEYX_BALANCE_STEPS) }
    // The Protocol Max's register is signed and Device PEQ writes a boost to one side: +5 plays +5 dB there, more than +6 plays +6 (dac-lab run 2026-12-24-crinear-protocol-max). Read as the attenuation below 0.
    private val maxBalanceDecode: (ByteArray) -> Int? = { buf -> if (reply(buf, 7)) -minOf(i8(buf[6]), MAX_BALANCE_BOOST) else null }

    const val BALANCE_STEPS = 15
    const val KEYX_BALANCE_STEPS = 18
    /** The Protocol Max: as the slider of the maker's tool. */
    const val MAX_BALANCE_STEPS = 20
    private const val MAX_BALANCE_BOOST = 6
    private const val LEFT = 0
    private const val RIGHT = 1

    fun balanceChannel(buf: ByteArray): Int? = if (reply(buf, 5)) u(buf[4]).takeIf { it in 0..1 } else null

    private val mic = WalkPlayRow(MIC, "MIC GAIN", RowKind.LEVEL, RowEvidence.VB, min = -15, max = 15, group = 1,
        readCommand = CMD_MIC, read = RowRead.WalkPlayGet(CMD_MIC, micDecode), writeCommand = CMD_MIC, writeVerified = false)

    private val maxMic = mic.copy(read = RowRead.WalkPlayGet(CMD_MIC, maxMicDecode))
    private fun isMaxMic(s: WalkPlayRow) = (s.read as? RowRead.WalkPlayGet)?.decode === maxMicDecode

    private const val MIC_FULL_SCALE = 0x7F00

    private fun maxMicReport(value: Int): ByteArray {
        val t = (value * (32767.0 / 15)).roundToInt().coerceIn(-MIC_FULL_SCALE, MIC_FULL_SCALE).let { if (it < 0) it + 65536 else it }
        return WalkPlay.report(WalkPlay.WRITE, CMD_MIC, 0x02, t and 0xFF, (t shr 8) and 0xFF)
    }

    // The TRN's DAC Filter tab rows: the PC bench (runs/2026-10-21-trn-black-pearl-02 T14, filter 1 -> 2 -> 1) and the WalkPlay capture of 27.10.2026 (the vendor offers each row for the
    // TRN and sends these frames; read back, kept after an unplug) - research/trn-settings-walkplay-2026-10-27/FINDINGS.md.
    private val dacFilter = WalkPlayRow(DAC_FILTER, "FILTER", RowKind.CHOICE, RowEvidence.VB, options = listOf("FAST-LL", "FAST-PC", "SLOW-LL", "SLOW-PC", "NON-OS"), group = 0,
        readCommand = CMD_DAC_FILTER, read = RowRead.WalkPlayGet(CMD_DAC_FILTER, filterDecode), writeCommand = CMD_DAC_FILTER, writeVerified = true)
    private val workMode = WalkPlayRow(WORK_MODE, "OUTPUT", RowKind.CHOICE, RowEvidence.VB, options = listOf("CLASS H", "CLASS AB"), group = 0,
        readCommand = CMD_WORK_MODE, read = RowRead.WalkPlayGet(CMD_WORK_MODE, workDecode), writeCommand = CMD_WORK_MODE, writeVerified = true)
    private val gainMode = WalkPlayRow(GAIN_MODE, "GAIN", RowKind.CHOICE, RowEvidence.VB, options = listOf("LOW", "HIGH"), group = 0,
        readCommand = CMD_GAIN_MODE, read = RowRead.WalkPlayGet(CMD_GAIN_MODE, gainDecode), writeCommand = CMD_GAIN_MODE, writeVerified = true)

    private val readOnlyMic = mic.copy(writeCommand = null)

    private val balance = WalkPlayRow(BALANCE, "BALANCE", RowKind.BALANCE, RowEvidence.VB, max = BALANCE_STEPS, group = 0,
        readCommand = CMD_BALANCE, read = RowRead.WalkPlayGet(CMD_BALANCE, balanceDecode), writeCommand = CMD_BALANCE, writeVerified = true)
    private val swappedBalanceDecode: (ByteArray) -> Int? = { buf -> balanceDecode(buf) }

    private val swappedBalance = balance.copy(read = RowRead.WalkPlayGet(CMD_BALANCE, swappedBalanceDecode))
    private fun isSwappedBalance(s: WalkPlayRow) = (s.read as? RowRead.WalkPlayGet)?.decode === swappedBalanceDecode

    private val dre = WalkPlayRow(DRE, "DRE", RowKind.TOGGLE, RowEvidence.VB, options = listOf("OFF", "ON"), group = 0,
        readCommand = CMD_DRE, read = RowRead.WalkPlayGet(CMD_DRE, dreDecode), writeCommand = CMD_DRE, writeVerified = false)

    private val volume = WalkPlayRow(VOLUME, "VOLUME", RowKind.LEVEL, RowEvidence.VB, min = 0, max = VOLUME_MAX, group = 1,
        readCommand = CMD_VOLUME, read = RowRead.WalkPlayGet(CMD_VOLUME, volumeDecode), writeCommand = CMD_VOLUME, writeVerified = false)

    const val MAX_WORK_MODE_VERIFIED = true

    private val maxBalance = balance.copy(max = MAX_BALANCE_STEPS, read = RowRead.WalkPlayGet(CMD_BALANCE, maxBalanceDecode))
    private val maxRows = listOf(dacFilter, workMode.copy(writeVerified = MAX_WORK_MODE_VERIFIED), maxBalance, maxMic.copy(writeVerified = MAX_MIC_VERIFIED))

    const val MAX_MIC_VERIFIED = true

    const val SPACE2_VERIFIED = true

    const val SPACE2_MIC_VERIFIED = true

    private val space2WorkMode = workMode.copy(options = listOf("CLASS AB", "CLASS H"))

    const val SPACE2_DRE_VERIFIED = true

    const val SPACE2_VOLUME_VERIFIED = true

    private val space2Rows = listOf(dacFilter, space2WorkMode, gainMode, balance).map { it.copy(writeVerified = SPACE2_VERIFIED) } +
        dre.copy(writeVerified = SPACE2_DRE_VERIFIED) + volume.copy(writeVerified = SPACE2_VOLUME_VERIFIED) + maxMic.copy(writeVerified = SPACE2_MIC_VERIFIED)

    const val EMBER_VERIFIED = true

    const val EMBER_FILTER_VERIFIED = true

    const val EMBER_VOLUME_VERIFIED = true
    const val EMBER_VOLUME_UNIT = 0x0A
    private val emberVolume = WalkPlayRow(VOLUME, "VOLUME", RowKind.LEVEL, RowEvidence.HW, min = -160, max = 0, unit = "dB", scale = 2, group = 1,
        read = RowRead.UacVolume(EMBER_VOLUME_UNIT), writeCommand = EMBER_VOLUME_UNIT, writeVerified = EMBER_VOLUME_VERIFIED)

    private val emberFilter = dacFilter.copy(
        options = listOf("SHORT DELAY SHARP ROLL-OFF", "SHORT DELAY SLOW ROLL-OFF", "SHARP ROLL-OFF", "SLOW ROLL-OFF", "SUPER SLOW ROLL-OFF", "LOW DISPERSION SHORT DELAY"),
        shortOptions = listOf("SD SHARP", "SD SLOW", "SHARP", "SLOW", "SUPER SLOW", "LOW DISP"),
        read = RowRead.WalkPlayGet(CMD_DAC_FILTER, emberFilterDecode), writeVerified = EMBER_FILTER_VERIFIED, quietWrite = true,
    )
    private val octaveMicDecode: (ByteArray) -> Int? = { b ->
        if (!reply(b, 6)) null else (u(b[4]) or (b[5].toInt() shl 8))
            .takeIf { it in -3072..3072 && it % 384 == 0 }?.div(384)
    }
    // Filter 3 to 4 peaked 6.9 dB above the tone (2026-12-30-nicehck-octave).
    private val octaveRows = listOf(dacFilter.copy(quietWrite = true),
        balance.copy(max = 50, read = RowRead.WalkPlayGet(CMD_BALANCE) { attenuation(it, 50) }),
        mic.copy(min = -8, max = 8, unit = "×1.5 dB", read = RowRead.WalkPlayGet(CMD_MIC, octaveMicDecode), writeVerified = true))

    private val emberRows = listOf(emberFilter, swappedBalance.copy(writeVerified = EMBER_VERIFIED), emberVolume, maxMic.copy(writeVerified = EMBER_VERIFIED))

    // Truthear KEYX: every value of these rows written and read back on the unit (run 2026-12-23-truthear-keyx-01-mac). Three gain modes, 18 balance steps each side.
    private val keyxGain = gainMode.copy(options = listOf("LOW", "MEDIUM", "HIGH"), read = RowRead.WalkPlayGet(CMD_GAIN_MODE, keyxGainDecode))
    private val keyxBalance = balance.copy(max = KEYX_BALANCE_STEPS, read = RowRead.WalkPlayGet(CMD_BALANCE, keyxBalanceDecode))
    private val keyxRows = listOf(dacFilter, workMode, keyxGain, keyxBalance, maxMic).map { it.copy(writeVerified = true) }

    // TP35 Pro 1.7 rounds input gain to 1.5 dB steps, including the web driver's half steps.
    private val tp35MicDecode: (ByteArray) -> Int? = { b ->
        if (reply(b, 6)) (u(b[4]) or (b[5].toInt() shl 8)).takeIf { it % 384 == 0 && it in -3840..3840 }?.div(384) else null
    }
    private val tp35Rows = listOf(dacFilter, workMode, gainMode, balance,
        mic.copy(min = -10, max = 10, unit = "×1.5 dB", read = RowRead.WalkPlayGet(CMD_MIC, tp35MicDecode), writeVerified = true))

    fun of(profile: WalkPlayModelSpec): List<WalkPlayRow> = rows(profile.id)

    fun rows(id: String): List<WalkPlayRow> = when (id) {
        "trn" -> listOf(dacFilter, workMode, gainMode, balance, maxMic.copy(writeVerified = true))
        "max" -> maxRows
        "space-2" -> space2Rows
        "nicehck-octave" -> octaveRows
        "ember-01" -> emberRows
        "keyx" -> keyxRows
        TP35_PRO -> tp35Rows
        "micro", "echo-a" -> listOf(readOnlyMic)
        else -> emptyList()
    }

    fun row(profile: WalkPlayModelSpec, id: String): WalkPlayRow =
        of(profile).firstOrNull { it.id == id } ?: throw IllegalArgumentException("${profile.name} has no setting \"$id\" (${of(profile).joinToString { it.id }.ifEmpty { "none" }})")

    fun readRequests(s: WalkPlayRow): List<ByteArray> = when (s.id) {
        BALANCE -> listOf(WalkPlay.report(WalkPlay.READ, CMD_BALANCE, 0x02, 0x00, 0x00), WalkPlay.report(WalkPlay.READ, CMD_BALANCE, 0x02, 0x01, 0x00))
        else -> listOf(WalkPlay.report(WalkPlay.READ, requireNotNull(s.readCommand), WalkPlay.END))
    }

    fun isReply(s: WalkPlayRow, buf: ByteArray, channel: Int? = null): Boolean =
        buf.size >= WalkPlay.REPORT_SIZE && WalkPlay.isReply(buf, requireNotNull(s.readCommand)) && (buf[1].toInt() and 255) == WalkPlay.READ &&
            (s.id != BALANCE || (channel != null && balanceChannel(buf) == channel))

    fun decode(s: WalkPlayRow, buf: ByteArray): Int? = (s.read as? RowRead.WalkPlayGet)?.decode?.invoke(buf)

    /** The row's own decoder, so that its range applies; the swapped row reads its channels the other way round. */
    fun balanceValue(s: WalkPlayRow, channel0: ByteArray, channel1: ByteArray): Int? =
        if (isSwappedBalance(s)) balanceValue(channel1, channel0) else within(s, difference(channel0, channel1) { decode(s, it) })

    fun balanceValue(channel0: ByteArray, channel1: ByteArray): Int? = difference(channel0, channel1, balanceDecode)

    private fun difference(channel0: ByteArray, channel1: ByteArray, steps: (ByteArray) -> Int?): Int? {
        val left = steps(channel0) ?: return null
        val right = steps(channel1) ?: return null
        return left - right
    }

    /** A balance another tool left can reach past the row's ends; only the Max reads one so (its two sides are signed). */
    private fun within(s: WalkPlayRow, balance: Int?) = balance?.coerceIn(-s.max, s.max)

    private fun balanceFrame(c: Int, steps: Int) = WalkPlay.report(WalkPlay.WRITE, CMD_BALANCE, 0x04, c, 0x00, if (steps == 0) 0 else 256 - steps, 0x00)

    fun writeReports(s: WalkPlayRow, value: Int): List<ByteArray> {
        require(s.writeCommand != null) { "${s.label} is read only" }
        s.checkValue(value)
        return when (s.id) {
            DAC_FILTER -> listOf(WalkPlay.report(WalkPlay.WRITE, CMD_DAC_FILTER, 0x01, value + 1))
            WORK_MODE -> listOf(WalkPlay.report(WalkPlay.WRITE, CMD_WORK_MODE, 0x01, value))
            GAIN_MODE -> listOf(WalkPlay.report(WalkPlay.WRITE, CMD_GAIN_MODE, 0x01, value))
            BALANCE -> if (isSwappedBalance(s)) listOf(balanceFrame(1, maxOf(value, 0)), balanceFrame(0, maxOf(-value, 0)))
                else listOf(balanceFrame(RIGHT, maxOf(-value, 0)), balanceFrame(LEFT, maxOf(value, 0)))
            DRE -> listOf(WalkPlay.report(WalkPlay.WRITE, CMD_DRE, 0x01, 1 - value))
            VOLUME -> listOf(WalkPlay.report(WalkPlay.WRITE, CMD_VOLUME, 0x01, value))
            MIC -> listOf(when {
                (s.read as? RowRead.WalkPlayGet)?.decode.let { it === octaveMicDecode || it === tp35MicDecode } -> {
                    val raw = value * 384
                    WalkPlay.report(WalkPlay.WRITE, CMD_MIC, 2, raw and 255, (raw shr 8) and 255)
                }
                isMaxMic(s) -> maxMicReport(value)
                else -> WalkPlay.report(WalkPlay.WRITE, CMD_MIC, 0x02, 0x80, value and 0xFF)
            })
            else -> throw IllegalArgumentException("${s.label} has no write")
        }
    }

    fun saveReport(): ByteArray = WalkPlay.report(WalkPlay.WRITE, CMD_SAVE, WalkPlay.END)

    fun saveVolumeReport(): ByteArray = WalkPlay.report(WalkPlay.WRITE, CMD_VOLUME_SAVE, WalkPlay.END)
}
