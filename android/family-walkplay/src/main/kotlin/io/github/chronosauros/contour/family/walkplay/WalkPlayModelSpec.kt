package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay

enum class WalkPlayVariant { MICRO, MAX, TRN, SPACE_2, EPZ_TP65, EMBER_01, SCHEME_15, SCHEME_16, SCHEME_18_SHELVES }

/** Legacy callers supply their live channel policy, v2 callers bind a validated record. */
data class WalkPlayModelSpec(
    val id: String,
    val name: String,
    val protocol: WalkPlayVariant,
    val caps: WalkPlayLimits,
    val preampMin: Int,
    val preampMaxDb: Int,
    val flat: List<WalkPlay.BandWrite>,
    val added: Boolean = false,
    val readOnly: Boolean = false,
    val ram: Boolean = false,
    val verbose: Boolean = false,
    val readBoundsHz: IntRange? = 1..48000,
    val readBoundsDb: ClosedFloatingPointRange<Double>? = -60.0..60.0,
) {
    val bands get() = caps.bands
    val experimental get() = protocol != WalkPlayVariant.MICRO
    val autoInsideEq get() = protocol == WalkPlayVariant.EMBER_01
    val canReset get() = !added && !readOnly && when (id) {
        "micro", "echo-a" -> protocol == WalkPlayVariant.MICRO
        "trn" -> protocol == WalkPlayVariant.TRN
        else -> false
    }

    fun writeSequence(plan: WalkPlayPlan.Ready, slot: Int, current: List<WalkPlay.Registers>? = null): List<WalkPlay.Step> = when {
        added || autoInsideEq -> WalkPlay.addedWriteSequence(plan.bands, plan.preampDb.toDouble(), slot)
        protocol == WalkPlayVariant.TRN -> WalkPlay.trnWriteSequence(plan.bands, plan.preampDb.toDouble(), slot)
        protocol == WalkPlayVariant.EPZ_TP65 -> WalkPlay.tp65WriteSequence(plan.bands, slot, current)
        else -> WalkPlay.writeSequence(plan.bands, plan.preampDb.toDouble(), slot, commit = true)
    }

    /** Max: a full 64-byte input report, read direction; never a write echo, short packet or unknown type. */
    fun isReply(buf: ByteArray, cmd: Int): Boolean = if (protocol == WalkPlayVariant.MICRO) WalkPlay.isReply(buf, cmd)
        else buf.size >= WalkPlay.REPORT_SIZE && WalkPlay.isReply(buf, cmd) && (buf[1].toInt() and 0xFF) == WalkPlay.READ

    fun isBandReply(buf: ByteArray, index: Int): Boolean = if (protocol == WalkPlayVariant.MICRO) WalkPlay.isBandReply(buf, index)
        else index in 0 until caps.bands && isReply(buf, WalkPlay.CMD_PEQ) && WalkPlay.isBandReply(buf, index)

    /** The bulk slot read: Micro accepts any PEQ reply (1.2.2); Max requires a valid band 0 reply. */
    fun isSlotReply(buf: ByteArray): Boolean = if (protocol == WalkPlayVariant.MICRO) WalkPlay.isReply(buf, WalkPlay.CMD_PEQ)
        else isBandReply(buf, 0)

    /** [caps]: as in [plan]; what a Max read may hold (types, gain, Q, frequency) follows them. */
    fun parseBand(buf: ByteArray, index: Int, caps: WalkPlayLimits = this.caps): WalkPlay.DeviceBand {
        if (protocol == WalkPlayVariant.MICRO) return WalkPlay.parseBand(buf)
        require(isBandReply(buf, index)) { "Invalid band $index reply" }
        require(buf[3].toInt() == 0 && buf[4].toInt() == 0) { "Invalid PEQ reply header" }
        val b = WalkPlay.parseBand(buf)
        // TRN and Max (the same register-format tolerance). A read reports what the DAC holds: the TRN's own tool can store values the editor refuses to send (a tester's
        // Black Pearl, 11.10.2026: 9300 Hz, Q 2.0, -10.4 dB against the former +-10 dB caps) and a Max can hold +-12 dB bands or a LOW PASS (the bench's candidates, dac-lab run 09), so an enabled band is checked
        // against the register format only (frequency below the 96 kHz design rate's Nyquist, gain +-60 dB), never
        // against the caps; sending keeps the caps ([plan]). The type may be any code the unit takes (1 to 5, the
        // pass filters included): a read must not fail on what a tool wrote, or Contour could not replace it.
        // A disabled spare slot is no read failure whatever its type byte (an erased slot reads 0xFF, a zeroed one 0).
        if (b.enabled) {
            require(b.registers.typeCode in WalkPlay.TYPE_LSQ..WalkPlay.TYPE_HP) { "Unsupported ${caps.name} native type" }
            // Register format documented for the strict dialect, independent of send policy.
            val hz = requireNotNull(readBoundsHz)
            val db = requireNotNull(readBoundsDb)
            require(b.registers.freq in hz && b.registers.q256 in 1..0xFFFF &&
                b.registers.gain256 in (db.start * 256).toInt()..(db.endInclusive * 256).toInt()) { "Malformed ${if (protocol == WalkPlayVariant.TRN) "TRN" else caps.name} registers" }
        }
        return b
    }

    fun parseSlot(buf: ByteArray, caps: WalkPlayLimits = this.caps): Int {
        if (protocol == WalkPlayVariant.MICRO) return WalkPlay.parseSlot(buf)
        require(isBandReply(buf, 0)) { "Invalid bulk slot reply" }
        parseBand(buf, 0, caps)
        return WalkPlay.parseSlot(buf) // opaque byte, echoed unchanged; no assumption about preset 101
    }

    fun parseVersion(buf: ByteArray): String {
        if (protocol == WalkPlayVariant.MICRO) return WalkPlay.parseVersion(buf)
        require(isReply(buf, WalkPlay.CMD_VERSION)) { "Invalid version reply" }
        val version = WalkPlay.parseVersion(buf)
        require(version.isNotEmpty() && version.all { it.code in 0x20..0x7E }) { "Invalid firmware version" }
        return version
    }

    /**
     * The preamp read: `80 03 00` (devicePEQ's, proven on the Micro, the Max, the TRN and the Space II). The EPZ TP65 gets `80 03 01`, the form its owner's Windows tool read on the unit
     * (reply `80 03 02 00 00`, offset 0; issue #6 attachment, 25.11.2026); `80 03 00` was never sent to a TP65.
     */
    fun preampRequest(): ByteArray = if (protocol == WalkPlayVariant.EPZ_TP65) WalkPlay.report(WalkPlay.READ, WalkPlay.CMD_GLOBAL_GAIN, 0x01) else WalkPlay.preampRequest()

    fun parsePreamp(buf: ByteArray): Int {
        if (protocol == WalkPlayVariant.MICRO) return WalkPlay.parsePreamp(buf)
        require(isReply(buf, WalkPlay.CMD_GLOBAL_GAIN)) { "Invalid preamp reply" }
        // TRN: the preamp is the int8 at d[4], read the way devicePEQ and FreeDSP-Studio read it, and the two bytes before it are
        // not checked. A tester's Black Pearl on firmware 0.5 (09.11.2026) answered `80 03 02 32 01`, and with the 0x32 every
        // read and every send stopped at "Invalid preamp header". The TRN fills that position with stale bytes in its settings
        // replies too (research/trn-settings-walkplay-2026-10-27/FINDINGS.md). The Max keeps the strict header (no unit to test).
        if (protocol != WalkPlayVariant.TRN && protocol != WalkPlayVariant.SPACE_2 && protocol != WalkPlayVariant.EPZ_TP65 && protocol != WalkPlayVariant.EMBER_01) require(buf[3].toInt() == 2 && buf[4].toInt() == 0) { "Invalid preamp header" }
        return WalkPlay.parsePreamp(buf)
    }

}
