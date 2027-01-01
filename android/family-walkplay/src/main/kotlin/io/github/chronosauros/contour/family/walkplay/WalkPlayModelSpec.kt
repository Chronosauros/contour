package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.OwnCutSpec
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import kotlin.math.floor
import kotlin.math.roundToInt

enum class WalkPlayVariant { MICRO, MAX, TRN, SPACE_2, EPZ_TP65, EMBER_01, OCTAVE, KEYX, SCHEME_15, SCHEME_16, SCHEME_18_SHELVES }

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
    /** RAM A/B ends with the latch `01 0A` (record `ab.latch`). Without it the latch is no RAM frame of this DAC. */
    val ramLatch: Boolean = false,
    val verbose: Boolean = false,
    val readBoundsHz: IntRange? = 1..48000,
    val readBoundsDb: ClosedFloatingPointRange<Double>? = -60.0..60.0,
    /** The preamps the DAC can play are the multiples of this many dB (record `preamp.step`); another one goes down to the next, quieter. */
    val preampStep: Int = 1,
    /** The preamp register over the preamp the DAC plays (record `wireEncoding.preampScale`): plans and reads stay in played dB, the wire holds this much of them. */
    val preampScale: Double = 1.0,
    /** The part of the preamp in front of the filters (record `acoustic.preampInFront`), 1 = all of it. */
    val preampInFront: Double = 1.0,
    /** The cut the DAC makes by itself in front of its filters (record `acoustic.ownCut`): [OwnCutHeadroom]. */
    val ownCut: OwnCutSpec? = null,
    /** The highest preamp register where it goes above the preamp's own range (record `wireEncoding.preampRegisterMax`). */
    val preampRegisterMax: Int? = null,
) {
    /** The highest preamp register that may leave. */
    val registerMax: Int get() = preampRegisterMax ?: preampMaxDb

    /** The register a send is muted with where it goes out muted; the KEYX, the Protocol Max and the Space II go below the preamp's own range. */
    val muteRegister: Int get() = if (id == TP35_PRO) -80 else when (protocol) {
        WalkPlayVariant.OCTAVE -> Octave.MUTE
        WalkPlayVariant.KEYX -> WalkPlay.KEYX_MUTE_REGISTER_DB
        WalkPlayVariant.TRN -> -80
        WalkPlayVariant.MAX -> WalkPlay.MAX_MUTE_REGISTER_DB
        WalkPlayVariant.SPACE_2 -> WalkPlay.SPACE_2_MUTE_REGISTER_DB
        else -> preampMin
    }

    // TRN 0.6: at maximum USB volume the first linear whole-dB step was -6 on
    // Mac and -8 on Nothing. Use -8 for flat and every EQ, including after a host change.
    val trimReference get() = if (protocol == WalkPlayVariant.TRN) -8 else 0

    /** The register over the preamp the DAC plays with these bands ([OwnCutHeadroom.lift]), 0 on every other DAC. */
    fun lift(rows: List<WalkPlay.Registers>): Int = if (ownCut == null) 0 else OwnCutHeadroom.lift(rows, this) + trimReference

    /** What AUTO cuts where the filters need [neededDb]: more when only [preampInFront] of the preamp stands in front of them. With none in front the room is made elsewhere ([ownCut]). */
    fun autoPreamp(neededDb: Int): Int = if (preampInFront == 0.0) neededDb else floor(neededDb / preampInFront + 1e-9).toInt()

    /**
     * What goes out for [bands]. The SchemeNo11 DACs get every high shelf as a low one. A DAC that may play the coefficient bytes gets that only for a boost whose bytes overflow Q30;
     * one measured to play its registers takes the boost as it is ([WalkPlayLimits.wrapQ30]), and the EMBER-01 has its own headroom.
     */
    fun outgoing(bands: List<Band>): TurnedShelves = TurnedShelves.of(bands, ::turns)

    private fun turns(b: Band) = b.type == FilterType.HIGH_SHELF &&
        (!experimental || !caps.wrapQ30 && !autoInsideEq && FilterType.LOW_SHELF in caps.types && b.enabled && b.gainDb > 0 && overflows(b))

    /**
     * What goes out for [bands] with the preamp [preampDb] (null = AUTO). The preamp of the EPZ TP65 is never written, so there the largest boosted shelves are turned round too, as few as leave
     * its register at 0 dB. Where no number of them does, the bands stay as they are and the send is refused.
     */
    fun outgoing(bands: List<Band>, preampDb: Double?): TurnedShelves {
        val plain = outgoing(bands)
        if (protocol != WalkPlayVariant.EPZ_TP65) return plain
        fun register(out: TurnedShelves) = if (preampDb == null) autoRegister(bands, out) else floor(preampDb + out.levelDb + 1e-6).toInt()
        if (register(plain) == 0) return plain
        val boosts = bands.filter { it.type.isShelf && it.enabled && it.gainDb > 0 && !turns(it) }.sortedByDescending { it.gainDb }
        return boosts.indices.asSequence().map { n -> TurnedShelves.of(bands) { turns(it) || it in boosts.take(n + 1) } }
            .firstOrNull { register(it) == 0 } ?: plain
    }

    /**
     * The register AUTO needs for [bands], counted on what goes out. A boost sent as a cut is counted as the boost too and the louder answer stands: a shelf of Q 0.71 rises 0.0003 dB over its own gain,
     * which [Preamp.auto] lets pass for a boost only, and a whole dB for it would put the preamp out of the EPZ TP65's reach.
     */
    fun autoRegister(bands: List<Band>): Int = autoRegister(bands, outgoing(bands, null))

    private fun autoRegister(bands: List<Band>, out: TurnedShelves): Int {
        val needed = autoPreamp(Preamp.auto(out.bands, caps.dsp))
        return if (!experimental || out.levelDb == 0.0) needed
            else maxOf(needed, minOf(preampMaxDb, floor(autoPreamp(Preamp.auto(bands, caps.dsp)) + out.levelDb + 1e-6).toInt()))
    }

    private fun overflows(b: Band) = runCatching { WalkPlay.bandWriteReport(WalkPlay.bandWrite(0, b, caps), 0) }.exceptionOrNull() is Q30Biquad.Q30Overflow

    val bands get() = caps.bands
    val experimental get() = protocol != WalkPlayVariant.MICRO
    val autoInsideEq get() = protocol == WalkPlayVariant.EMBER_01
    val canReset get() = !added && !readOnly && when (id) {
        "micro", "echo-a" -> protocol == WalkPlayVariant.MICRO
        "trn" -> protocol == WalkPlayVariant.TRN
        else -> false
    }

    /** [current], the bands the DAC holds by the read right before the send, is the TP65's and the KEYX's. */
    fun destination(current: Int) = if (protocol == WalkPlayVariant.OCTAVE) Octave.CUSTOM else current

    fun writeSequence(plan: WalkPlayPlan.Ready, slot: Int, current: List<WalkPlay.Registers>? = null): List<WalkPlay.Step> = when {
        protocol == WalkPlayVariant.OCTAVE -> Octave.sequence(plan)
        id == TP35_PRO -> WalkPlay.tp35WriteSequence(plan.bands, plan.preampDb + lift(plan.bands.map { it.registers() }), slot, muteRegister)
        protocol == WalkPlayVariant.KEYX -> WalkPlay.keyxWriteSequence(plan.bands, plan.preampDb, preampScale, slot, current?.first())
        protocol == WalkPlayVariant.TRN -> {
            val register = plan.preampDb + lift(plan.bands.map { it.registers() })
            listOf(WalkPlay.Step(WalkPlay.preampWriteReport(muteRegister.toDouble()), 50, preampReads = muteRegister)) +
                WalkPlay.trnWriteSequence(plan.bands, register.toDouble(), slot)
        }
        ownCut != null -> WalkPlay.ownCutWriteSequence(plan.bands, plan.preampDb + lift(plan.bands.map { it.registers() }), muteRegister, slot)
        added || autoInsideEq -> WalkPlay.addedWriteSequence(plan.bands, plan.preampDb.toDouble(), slot)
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
        // The preamp is the int8 at d[4], read the way devicePEQ and FreeDSP-Studio read it, and the two bytes before it are not
        // checked on any DAC. A tester's Black Pearl on firmware 0.5 (09.11.2026) answered `80 03 02 32 01`, and with the 0x32 every
        // read and every send stopped at "Invalid preamp header". The TRN fills that position with stale bytes in its settings
        // replies too (research/trn-settings-walkplay-2026-10-27/FINDINGS.md).
        val register = WalkPlay.parsePreamp(buf)
        // A positive register of the KEYX plays 0 dB (measured), so it reads as 0.
        return ((if (protocol == WalkPlayVariant.KEYX) minOf(register, 0) else register) / preampScale).roundToInt()
    }

}
