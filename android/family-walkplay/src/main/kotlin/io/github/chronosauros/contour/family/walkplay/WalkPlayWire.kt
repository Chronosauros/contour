package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import kotlin.math.*
import io.github.chronosauros.contour.core.Q30Biquad.Q30Overflow

/**
 * WalkPlay HID PEQ protocol, SchemeNo11 (CrinEar Protocol Micro).
 *
 * A 1:1 port of `research/protocol/walkplay.py`, itself a port of devicePEQ's walkplayHidHandler.js
 * (0BSD, Jerome O'Flaherty, commit 0617f382) verified bit-exact against the device - except the SchemeNo11
 * frequency/Q compensation of that commit, which is left out: frequency and Q go on the wire exactly as the
 * user set them, as CrinEar's own tool (devicePEQ v0.20 on graph.hangout.audio) writes and reads them.
 * With the compensation a band set to 6900 Hz here read back as 7058 Hz there.
 * Every buffer here is a full 64-byte report with the report ID at [0], so `buf[n] == d[n - 1]`
 * in PROTOCOL.md's WebHID offsets. JS semantics are kept: `Math.round` = floor(x + 0.5),
 * `>> 0` truncation, int32 wrap.
 */
object WalkPlayWire {
    const val REPORT_ID = 0x4B
    const val REPORT_SIZE: Int = 64            // report ID + 63 payload bytes
    const val READ: Int = 0x80
    const val WRITE: Int = 0x01
    const val END: Int = 0x00
    const val CMD_GLOBAL_GAIN: Int = 0x03
    const val CMD_PEQ: Int = 0x09
    const val CMD_VERSION: Int = 0x0C
    const val DESIGN_FS = Q30Biquad.DESIGN_FS

    const val TYPE_LSQ: Int = 1
    const val TYPE_PK: Int = 2
    const val TYPE_HSQ: Int = 3
    const val TYPE_LP: Int = 4
    const val TYPE_HP: Int = 5

    // ---- JS number semantics ---------------------------------------------------------------------

    /** JS `Math.round`. */
    fun jsRound(x: Double): Double = Q30Biquad.jsRound(x)

    /** JS ToInt32 (`x >> 0`, `x & 0xFF` operands) for |x| < 2^63: truncate, then wrap modulo 2^32. */
    fun toInt32(x: Double): Int = Q30Biquad.toInt32(x)

    fun typeCode(type: FilterType): Int = when (type) {
        FilterType.LOW_SHELF -> TYPE_LSQ
        FilterType.PEAK -> TYPE_PK
        FilterType.HIGH_SHELF -> TYPE_HSQ
        FilterType.LOW_PASS -> TYPE_LP
        FilterType.HIGH_PASS -> TYPE_HP
        // No WalkPlay code for these shapes. Refuse by name, never fall back to a peak.
        FilterType.BAND_PASS, FilterType.ALL_PASS, FilterType.NOTCH, FilterType.BAND_STOP ->
            throw IllegalArgumentException("${type.name} is not supported by WalkPlay DACs")
    }

    /** devicePEQ convertToFilterType: unknown codes read as PK. */
    fun filterType(code: Int): FilterType = when (code) {
        TYPE_LSQ -> FilterType.LOW_SHELF
        TYPE_HSQ -> FilterType.HIGH_SHELF
        TYPE_LP -> FilterType.LOW_PASS
        TYPE_HP -> FilterType.HIGH_PASS
        else -> FilterType.PEAK
    }

    // ---- reports ---------------------------------------------------------------------------------

    /** 64-byte output report: report ID, then [payload], zero padded. */
    fun report(vararg payload: Int): ByteArray {
        require(payload.size <= REPORT_SIZE - 1)
        val buf = ByteArray(REPORT_SIZE)
        buf[0] = REPORT_ID.toByte()
        payload.forEachIndexed { i, v -> buf[i + 1] = v.toByte() }
        return buf
    }

    fun versionRequest(): ByteArray = report(READ, CMD_VERSION, END)
    /** Bulk PEQ read (getCurrentSlot): the reply is band 0's packet, the slot byte at buf[36]. */
    fun slotRequest(): ByteArray = report(READ, CMD_PEQ, END)
    fun bandRequest(index: Int): ByteArray = report(READ, CMD_PEQ, 0x00, 0x00, index, END)
    fun preampRequest(): ByteArray = report(READ, CMD_GLOBAL_GAIN, END)

    private fun u8(buf: ByteArray, i: Int): Int = buf[i].toInt() and 0xFF
    private fun u16(buf: ByteArray, i: Int): Int = u8(buf, i) or (u8(buf, i + 1) shl 8)

    /** True for an input report 0x4B answering [cmd] (devicePEQ matches on d[1]). */
    fun isReply(buf: ByteArray, cmd: Int): Boolean =
        buf.size >= 3 && u8(buf, 0) == REPORT_ID && u8(buf, 2) == cmd

    /** Band reply for [index]; the bulk slot read answers with band 0 too. */
    fun isBandReply(buf: ByteArray, index: Int): Boolean =
        isReply(buf, CMD_PEQ) && buf.size >= 37 && u8(buf, 5) == index

    /** VERSION reply: ASCII at d[3..5], e.g. "0.2". */
    fun parseVersion(buf: ByteArray): String {
        require(buf.size >= 7) { "version reply too short: ${buf.size}" }
        return (4..6).map { if (buf[it] < 0) '\uFFFD' else u8(buf, it).toChar() }.joinToString("").trimEnd('\u0000')
    }

    fun parseSlot(buf: ByteArray): Int {
        require(buf.size >= 37) { "slot reply too short: ${buf.size}" }
        return u8(buf, 36)
    }

    /** Global gain reply: int8 dB at d[4]. */
    fun parsePreamp(buf: ByteArray): Int {
        require(buf.size >= 6) { "preamp reply too short: ${buf.size}" }
        return buf[5].toInt()
    }

    /** Raw registers of one band, as the device stores them. [gain256] is signed. */
    data class Registers(val index: Int, val freq: Int, val q256: Int, val gain256: Int, val typeCode: Int)

    /** A decoded band reply: registers plus their values in Hz / dB / Q, as CrinEar's tool shows them. */
    data class DeviceBand(
        val registers: Registers,
        val slotByte: Int,
        val biquad: ByteArray,
        val enabled: Boolean,
        val type: FilterType,
        val freqHz: Double,
        val gainDb: Double,
        val q: Double,
        val offsetDb: Int = 0,
    )

    /** parse_filter / parseFilterPacket. */
    fun parseBand(buf: ByteArray): DeviceBand {
        require(buf.size >= 37) { "band reply too short: ${buf.size}" }
        val index = u8(buf, 5)
        val freqRaw = u16(buf, 28)
        val qRaw = u16(buf, 30)
        var gainRaw = u16(buf, 32)
        if (gainRaw > 32767) gainRaw -= 65536
        val typeCode = u8(buf, 34)
        val type = filterType(typeCode)
        val gain = jsRound(gainRaw / 256.0 * 100) / 100
        val qStored = jsRound(qRaw / 256.0 * 100) / 100
        val freq = freqRaw.toDouble()
        val q = qStored
        val uninit = freqRaw == 0xFFFF && qRaw == 0xFFFF && gainRaw == -1
        val disabled = uninit || freqRaw == 0 || freqRaw == 0xFFFF || q == 0.0
        return DeviceBand(
            registers = Registers(index, freqRaw, qRaw, gainRaw, typeCode),
            slotByte = u8(buf, 36),
            offsetDb = buf[35].toInt(),
            biquad = buf.copyOfRange(8, 28),
            enabled = !disabled,
            type = type,
            freqHz = freq,
            gainDb = gain,
            q = q,
        )
    }

    // ---- writes ------------------------------------------------------------------------------------

    /**
     * One band as it goes on the wire: the biquad uses [freq] and [q] unrounded, the metadata fields get
     * `trunc(freq)`, `round(q * qScale * 256)`, `round(gain * 256)`. [q] is the intended Q: [qScale] is the factor between it and the Q register
     * (the TRN's shelves play the register divided by sqrt(2), `WalkPlayLimits.shelfQScale`), and everything that derives coefficients stays on [q].
     * [rateHz] is the rate the biquad is designed for (`WalkPlayLimits.coefficientRateHz`).
     */
    data class BandWrite(
        val index: Int, val freq: Double, val gainDb: Double, val q: Double, val typeCode: Int,
        val qScale: Double = 1.0, val rateHz: Double = DESIGN_FS,
        /** The biquad is sent wrapped to int32 when it overflows signed Q30 ([WalkPlayLimits.wrapQ30]) instead of being refused. */
        val wrapQ30: Boolean = false,
        /** The gain register over the intended gain ([WalkPlayLimits.shelfGainScale]); [gainDb] is the intended gain, like [q]. */
        val gainScale: Double = 1.0,
        val qShelfFallback: Boolean = false,
    ) {
        /** The Q register value this write stores. */
        internal val qRegister: Int get() = toInt32(jsRound(q * qScale * 256)) and 0xFFFF
        /** The gain register value this write stores (the low 16 bits). */
        internal val gainRegister: Int get() = toInt32(jsRound(gainDb * gainScale * 256)) and 0xFFFF

        /** The registers the device will hold after this write (for the read-back comparison). */
        fun registers(): Registers {
            var g = gainRegister
            if (g > 32767) g -= 65536
            return Registers(index, toInt32(freq) and 0xFFFF, qRegister, g, typeCode)
        }
    }

    /** A user band -> its wire values, unchanged (no SchemeNo11 compensation, see the class comment); a pass filter has no gain, so 0 goes out. */
    fun bandWrite(index: Int, band: Band): BandWrite =
        BandWrite(index, band.freqHz, if (band.type.isPass) 0.0 else band.gainDb, band.q, typeCode(band.type))

    /** [bandWrite] for a DAC with measured conventions: the Q register scale of the band's type and the coefficient rate of [caps]. */
    fun bandWrite(index: Int, band: Band, caps: WalkPlayLimits): BandWrite =
        bandWrite(index, band).copy(qScale = caps.qScale(band.type), rateHz = caps.coefficientRateHz, wrapQ30 = caps.wrapQ30, gainScale = caps.gainScale(band.type),
            qShelfFallback = caps.shelfForm == ShelfForm.Q &&
                (caps.qShelfFallback || (caps.qHighShelfFallback && band.type == FilterType.HIGH_SHELF)))

    /**
     * The decoded band of a read-back, in the intended domain: the register Q divided by the scale of its type. The inverse of [bandWrite]'s Q register
     * (the editor and every comparison work on intended values; the registers stay as read).
     */
    fun intendedQ(q256: Int, type: FilterType, caps: WalkPlayLimits): Double = q256 / 256.0 / caps.qScale(type)

    /** The gain a read-back plays: the register gain divided by the scale of its type ([WalkPlayLimits.shelfGainScale]). */
    fun intendedGain(gain256: Int, type: FilterType, caps: WalkPlayLimits): Double = gain256 / 256.0 / caps.gainScale(type)

    /**
     * The largest shelf Q (two decimals, as a Q is written) for which the shelf biquad stays a real filter at every gain up to [maxAbsGainDb]. The shelf formula takes the
     * square root of `(A + 1/A) * (1/Q - 1) + 2`, which turns negative for a large Q and a large gain: the coefficients are then not numbers ("non-finite biquad coefficients").
     * The vendor's table says Q 0.1-10 for a shelf too, but its own maths (the code here is the vendor's computeIIRFilter) has no answer for the corner; the refusal is right and
     * the table is what overstates. Null when no Q is ruled out (gain 0).
     */
    fun shelfQCeiling(maxAbsGainDb: Double): Double? {
        val a = sqrt(10.0.pow(abs(maxAbsGainDb) / 20))
        val spread = a + 1 / a
        if (spread <= 2.0 + 1e-12) return null
        var q = floor(100.0 / (1 - 2 / spread)) / 100.0 // (spread)(1/q - 1) + 2 >= 0  <=>  1/q >= 1 - 2/spread
        while (spread * (1 / q - 1) + 2 < 0) q -= 0.01
        return q
    }

    /** Whether the slope formula has an answer for a shelf of [gainDb] with [q] (the root in [shelfQCeiling]). */
    fun shelfQDefined(gainDb: Double, q: Double): Boolean = sqrt(10.0.pow(gainDb / 20)).let { a -> (a + 1 / a) * (1 / q - 1) + 2 >= 0 }

    /** [q30Violation] for the values the registers of [w] would hold, i.e. what a read-back decodes (the Q back in the intended domain, see [BandWrite.qScale]). */
    fun q30ViolationQuantized(w: BandWrite): String? {
        val r = w.registers()
        return Q30Biquad.q30Violation(r.freq.toDouble(), r.gain256 / 256.0 / w.gainScale, r.q256 / 256.0 / w.qScale, r.typeCode, w.rateHz)
    }

    /** The length byte of a filter write on Micro and Max (devicePEQ). The TRN Black Pearl takes [TRN_BAND_LEN]. */
    const val BAND_LEN: Int = 0x18
    const val TRN_BAND_LEN: Int = 0x21

    /** Filter write `01 09 18 00 i 00 00` + biquad + freq + q + gain + type + 00 + slot + 00 ([lenByte] 0x21 for the TRN). */
    fun bandWriteReport(w: BandWrite, slot: Int, lenByte: Int = BAND_LEN): ByteArray {
        val biquad = Q30Biquad.computeIir(w.freq, w.gainDb, w.q, w.typeCode, w.rateHz, w.wrapQ30, w.qShelfFallback)
        if (!w.wrapQ30) q30ViolationQuantized(w)?.let { throw Q30Overflow(it) }
        // The frequency register is truncated here; FreeDSP-Studio rounds. For whole Hz (every band the editor
        // makes) they agree, so Contour's rule stays as it is for every DAC.
        val f = toInt32(w.freq) and 0xFFFF
        val q = w.qRegister
        val g = w.gainRegister
        val payload = IntArray(7 + 20 + 10)
        intArrayOf(WRITE, CMD_PEQ, lenByte, 0x00, w.index, 0x00, 0x00).copyInto(payload)
        biquad.forEachIndexed { i, b -> payload[7 + i] = b.toInt() and 0xFF }
        intArrayOf(f and 0xFF, f shr 8, q and 0xFF, q shr 8, g and 0xFF, g shr 8, w.typeCode, 0x00, slot, END)
            .copyInto(payload, 27)
        return report(*payload)
    }

    /** TP35 Pro 1.7. The first and last band update the automatic cut. Make even an
     * unchanged endpoint verifiable. Byte 34 reads back but has no effect on this model.
     * Trim -1 is the flat reference: -1 and 0 play alike at maximum volume. */
    internal fun tp35WriteSequence(bands: List<BandWrite>, db: Int, slot: Int, mute: Int): List<Step> {
        require(slot == 0 && db in -30..0 && bands.size == 10 && bands.indices.all { bands[it].index == it })
        fun checked(b: BandWrite) = Step(bandWriteReport(b, slot), 30, bandReads = b.registers())
        return buildList {
            add(Step(preampWriteReport(mute.toDouble()), 50, preampReads = mute))
            add(checked(standInFor(bands.first())))
            add(checked(standInFor(bands.last())))
            for (band in bands) add(checked(band))
            add(Step(preampWriteReport(db - 1.0), 50, preampReads = db - 1))
            add(Step(TP65_APPLY, 1000))
            add(Step(report(WRITE, 1, 0), 200))
        }
    }

    /** Global gain write `01 03 02 00 g`, g = round(dB) as int8. */
    fun preampWriteReport(db: Double): ByteArray = report(WRITE, CMD_GLOBAL_GAIN, 0x02, 0x00, toInt32(jsRound(db)) and 0xFF)

    /** devicePEQ commit after the filter writes - PERSISTS to flash. */
    val COMMIT_SEQUENCE: List<ByteArray> get() = listOf(
        report(WRITE, 0x05, END),
        report(WRITE, 0x17, END),
        report(WRITE, 0x0A, 0x04, 0x00, 0x00, 0xFF, 0xFF, END), // TEMP_WRITE
        report(WRITE, 0x01, 0x01, END),                         // FLASH_EQ enable + persist
    )
    private val COMMIT_DELAYS_MS = longArrayOf(20, 20, 50, 0)

    /** One report and the pause after it. [preampReads] and [bandReads]: what the preamp or that band must read back before the next step; the session sends the report again until it does. */
    class Step(val report: ByteArray, val delayAfterMs: Long, val preampReads: Int? = null, val bandReads: Registers? = null)

    /** The preamp register the KEYX is muted with while a send moves its bands: it plays -80 dB. */
    const val KEYX_MUTE_REGISTER_DB = -40

    /**
     * The register the Protocol Max is muted with during a send: silence, and it reads back (-50 plays -49.8 dB, from -60 on nothing above the noise 56 dB down, dac-lab run 2026-12-24-crinear-protocol-max, `mute-depth.json`).
     * At -30 bands that moved from high to low frequencies popped 12.0 dB above the loudest moment of the signal, at -80 0.4 dB (`moved/moved-mute30.json`, `moved/moved-mute80.json`, 25.12.2026).
     */
    const val MAX_MUTE_REGISTER_DB = -80

    /**
     * The register the Space II is muted with during a send: silence, and it reads back (-60 plays -59.8 dB, -80 nothing above the noise at -73 dB, dac-lab run 2026-12-24-tanchjim-space-ii, `mute-depth.json`).
     * At -30 bands that moved from high to low frequencies popped 12 dB above the loudest moment of the signal: the filters let out about 30 dB more than they get for a moment (`eqcheck` moved, `switch.json`).
     */
    const val SPACE_2_MUTE_REGISTER_DB = -80

    /**
     * The Truthear KEYX's write. The unit takes the preamp register into its filters when it writes band 0, which it also does by itself at every plug-in, and applies the register again as the global gain:
     * it plays 2 x its register ([playedDb] is what a read reports, [scale] the register over it). A band that moves to another frequency clicks above the signal, so the whole send runs muted:
     * the register to [KEYX_MUTE_REGISTER_DB], a stand-in on band 0 (takes the mute into the filters), bands 1-7, the wanted register (the filters still hold the mute), and the real band 0, which takes
     * it in and is the first frame that lets sound through. Every value is read back before the next frame. [standing] is what band 0 holds now: the stand-in has another frequency than that and than
     * the real band, so that a lost frame of either shows.
     */
    fun keyxWriteSequence(bands: List<BandWrite>, playedDb: Int, scale: Double, slot: Int, standing: Registers? = null): List<Step> {
        fun checked(write: BandWrite) = Step(bandWriteReport(write, slot), 20, bandReads = write.registers())
        fun preamp(registerDb: Double, reads: Int) = Step(preampWriteReport(registerDb), 50, preampReads = reads)
        val taken = setOf(bands[0].registers().freq, standing?.freq)
        val standIn = BandWrite(0, listOf(1000.0, 2000.0, 3000.0).first { it.toInt() !in taken }, 0.0, 1.0, TYPE_PK)
        val muted = preamp(KEYX_MUTE_REGISTER_DB.toDouble(), (KEYX_MUTE_REGISTER_DB / scale).toInt())
        return listOf(muted, checked(standIn)) + bands.drop(1).map(::checked) + preamp(playedDb * scale, playedDb) +
            listOf(checked(bands[0]), Step(ADDED_COMMIT[0], 50), Step(ADDED_COMMIT[1], 200))
    }

    /** What holds a band's slot until its [real] write: PEAK, 0 dB, at another frequency than the real band, so that a lost real write shows in the read-back. */
    private fun standInFor(real: BandWrite) = BandWrite(real.index, if (real.registers().freq == 1000) 2000.0 else 1000.0, 0.0, 1.0, TYPE_PK)

    /**
     * The Protocol Max's write ([OwnCutHeadroom], dac-lab run 2026-12-24-crinear-protocol-max) and the Space II's (run 2026-12-24-tanchjim-space-ii: the same cut, 6 of 8 forced losses invisible without the stand-ins and none with them, 20 of 20 sends at the right level). The unit drops its own cut when band 1 is written and decides about it again at band 10, so in between a boost plays
     * without it: the register goes to [mute] first and is read back. It loses a frame now and then, and a lost band 1 or 10 that had not changed (a flat spare) would read back right while the cut is wrong: both get a
     * stand-in first, so the loss shows and the send goes out again (`lost-frame.json`). Then [addedWriteSequence]: all the bands in ascending order, the [register] of the new EQ, `01 0A` and `01 01 01`. Always whole,
     * also when only the preamp changes: a band written last or alone is sometimes evaluated one write late. Without `01 05` and `01 17`: a send with them once left the unit as after a factory restore
     * (`reset-0446.md`: register 0, filter, work mode and balance at their defaults; the likely cause, not proven, a lost frame).
     */
    fun ownCutWriteSequence(bands: List<BandWrite>, register: Int, mute: Int, slot: Int): List<Step> =
        listOf(Step(preampWriteReport(mute.toDouble()), 50, preampReads = mute)) +
            listOf(bands.first(), bands.last()).map { Step(bandWriteReport(standInFor(it), slot), 20) } +
            addedWriteSequence(bands, register.toDouble(), slot)

    /**
     * Changed bands only, then TEMP_WRITE where the DAC needs the [latch]: RAM-only, no preamp, ramp or flash commit.
     * With [confirm] every band has to read back before the next one.
     */
    fun temporaryBandSequence(bands: List<BandWrite>, slot: Int, latch: Boolean, confirm: Boolean = false): List<Step> =
        bands.map { Step(bandWriteReport(it, slot), 20, bandReads = it.registers().takeIf { confirm }) } +
            if (latch) listOf(Step(report(WRITE, 0x0A, 0x04, 0x00, 0x00, 0xFF, 0xFF, END), 0)) else emptyList()

    /**
     * `write_state(...)` in research/protocol/write_test.py: every band with 20 ms after it, 100 ms more,
     * the preamp and 50 ms, then (when [commit]) the commit sequence with devicePEQ's delays; 200 ms at the end.
     */
    fun writeSequence(bands: List<BandWrite>, preampDb: Double, slot: Int, commit: Boolean): List<Step> {
        val steps = ArrayList<Step>()
        bands.forEachIndexed { i, b -> steps += Step(bandWriteReport(b, slot), if (i == bands.lastIndex) 120 else 20) }
        if (!commit) {
            steps += Step(preampWriteReport(preampDb), 50 + 200)
            return steps
        }
        steps += Step(preampWriteReport(preampDb), 50)
        COMMIT_SEQUENCE.forEachIndexed { i, r ->
            steps += Step(r, COMMIT_DELAYS_MS[i] + if (i == COMMIT_SEQUENCE.lastIndex) 200 else 0)
        }
        return steps
    }

    /** The last two frames of [COMMIT_SEQUENCE], the whole commit of an added WalkPlay DAC: TEMP_WRITE (latch the bands) and FLASH_EQ (`01 01 01`, persist with the EQ on). */
    val ADDED_COMMIT: List<ByteArray> get() = COMMIT_SEQUENCE.takeLast(2)

    /**
     * The write of an added WalkPlay DAC (TEST; SchemeNo11, 15, 16 and 18): devicePEQ's push as it is since v0.22 (commit f4630d2, walkplayHidHandler.js L176-210) - every band with 20 ms after it, 100 ms more, the preamp
     * and 50 ms, TEMP_WRITE and 50 ms, FLASH_EQ; 200 ms at the end. It is [writeSequence] without `01 05` and `01 17`: v0.22 dropped the two because WalkPlay's own Android app names them ERASE_FLASH and RESTORE_FACTORY and they
     * reset the DAC filter, the work mode and the gain mode of a CS43198-SGM8262-TFT-BLE on every push (not on every DAC: a Space II kept its filter); WalkPlay's web page sends them in `resetDevice()` only. The Micro and the Echo-A keep the four-frame commit they were proven with. The Protocol Max sends this sequence too, behind its own front ([ownCutWriteSequence]), and so does the Space II: after a send with
     * the two frames its preamp register once read 0 with -6 held and -6 written (dac-lab run 2026-12-15-space-2-005659-mac-desk-scaled-16481, `hid/08-plan-slotactive.log`), so the preamp was reset and not lost on the way.
     */
    fun addedWriteSequence(bands: List<BandWrite>, preampDb: Double, slot: Int): List<Step> =
        bands.mapIndexed { i, b -> Step(bandWriteReport(b, slot), if (i == bands.lastIndex) 120 else 20) } + listOf(
            Step(preampWriteReport(preampDb), 50),
            Step(ADDED_COMMIT[0], 50),
            Step(ADDED_COMMIT[1], 200),
        )

    /**
     * The TRN Black Pearl's write: `write_bank` of FreeDSP-Studio (MIT, (c) 2026 EffectiveEquivalent, dsp2.rs, commit 1b42f63),
     * proven on the owner's unit from the PC on 19.10.2026. Every band with length byte 0x21 and 25 ms after it, the
     * coefficient commit (50 ms), the preamp (50 ms), `01 01 00` (EQ flash, 200 ms), `01 04 00` (offset and preamp flash, 200 ms).
     * Not devicePEQ's commit: no `01 05`, `01 17` and no `01 01 01`. Only the TRN gets this sequence.
     * Bands 1 and 10 get a stand-in first ([standInFor]). The unit switches its own 5 dB cut on when band 10 is written and off when band 1 is, and it loses a frame now and then. A lost
     * band 10 or 1 that had not changed read back right, and the EQ played 5 dB too loud or too quiet until the next EQ or an unplug (dac-lab run 2026-12-31-trn-black-pearl-cut-phone, `raw.jsonl`).
     */
    fun trnWriteSequence(bands: List<BandWrite>, preampDb: Double, slot: Int): List<Step> =
        (listOf(bands.first(), bands.last()).map(::standInFor) + bands).map { Step(bandWriteReport(it, slot, TRN_BAND_LEN), 25, bandReads = it.registers()) } + listOf(
            Step(report(WRITE, 0x0A, 0x04, 0x00, 0x00, 0xFF, 0xFF), 50),
            Step(preampWriteReport(preampDb), 50, preampReads = preampDb.toInt()),
            Step(report(WRITE, 0x01, END), 200),
            Step(report(WRITE, 0x04, END), 200),
        )

    /** The RAM apply `01 0A 04 00 00 FF FF` (devicePEQ's TEMP_WRITE), the only frame after the band writes that the EPZ TP65 gets. */
    val TP65_APPLY: ByteArray get() = report(WRITE, 0x0A, 0x04, 0x00, 0x00, 0xFF, 0xFF, END)

    /**
     * The EPZ TP65's write (tester builds, https://github.com/Chronosauros/contour/issues/6): only the two frame shapes its owner validated on the unit (Windows, firmware 0.4,
     * issue attachment of 25.11.2026) - band writes `01 09 18 00 i 00 00` and the RAM apply [TP65_APPLY]. A band whose registers equal [current] (the full read right before the
     * send) is not sent, so an untouched band keeps its own bytes and a one-band edit is one band frame, as on the unit. 20 ms after each band (120 ms after the last), the
     * Space II's pacing; 250 ms after the apply before the read-back. No preamp write, no `01 05`, `01 17` or flash `01 01 01`: none of them was tried on a TP65.
     * [WalkPlayGuard][io.github.chronosauros.contour.core.native.WalkPlayGuard] refuses every other frame for the TP65 whoever builds it.
     */
    fun tp65WriteSequence(bands: List<BandWrite>, slot: Int, current: List<Registers>?): List<Step> {
        val changed = bands.filter { b -> current?.getOrNull(b.index) != b.registers() }
        return changed.mapIndexed { i, b -> Step(bandWriteReport(b, slot), if (i == changed.lastIndex) 120 else 20) } + Step(TP65_APPLY, 250)
    }
}
