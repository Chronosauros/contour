package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire
import io.github.chronosauros.contour.family.walkplay.*

/** Compatibility for the legacy nested types. WalkPlayWire and Q30Biquad own the protocol. */
object WalkPlay {
    // Identity, band count, report id and design rate are the records' (devices/crinear-protocol-micro.json, the report id and design rate shared by
    // every WalkPlay record); the generator checks that the WalkPlay records agree on both.
    val VENDOR_ID: Int = Discovery.usb("crinear-protocol-micro").vid
    val PRODUCT_ID: Int = Discovery.usb("crinear-protocol-micro").pid
    const val REPORT_ID = Wire.REPORT_ID
    const val REPORT_SIZE: Int = Wire.REPORT_SIZE
    const val READ: Int = Wire.READ
    const val WRITE: Int = Wire.WRITE
    const val END: Int = Wire.END
    const val CMD_GLOBAL_GAIN: Int = Wire.CMD_GLOBAL_GAIN
    const val CMD_PEQ: Int = Wire.CMD_PEQ
    const val CMD_VERSION: Int = Wire.CMD_VERSION
    const val BANDS = 8
    const val DESIGN_FS = Wire.DESIGN_FS     // the biquad design rate

    const val TYPE_LSQ: Int = Wire.TYPE_LSQ
    const val TYPE_PK: Int = Wire.TYPE_PK
    const val TYPE_HSQ: Int = Wire.TYPE_HSQ
    const val TYPE_LP: Int = Wire.TYPE_LP
    const val TYPE_HP: Int = Wire.TYPE_HP

    fun jsRound(x: Double) = Q30Biquad.jsRound(x)
    fun toInt32(x: Double) = Q30Biquad.toInt32(x)
    fun typeCode(type: FilterType) = Wire.typeCode(type)
    fun filterType(code: Int) = Wire.filterType(code)
    fun report(vararg payload: Int) = Wire.report(*payload)
    fun versionRequest() = Wire.versionRequest()
    fun slotRequest() = Wire.slotRequest()
    fun bandRequest(index: Int) = Wire.bandRequest(index)
    fun preampRequest() = Wire.preampRequest()
    fun isReply(buf: ByteArray, cmd: Int) = Wire.isReply(buf, cmd)
    fun isBandReply(buf: ByteArray, index: Int) = Wire.isBandReply(buf, index)
    fun parseVersion(buf: ByteArray) = Wire.parseVersion(buf)
    fun parseSlot(buf: ByteArray) = Wire.parseSlot(buf)
    fun parsePreamp(buf: ByteArray) = Wire.parsePreamp(buf)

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
    )

    fun parseBand(buf: ByteArray) = Wire.parseBand(buf).legacy()

    data class BandWrite(
        val index: Int, val freq: Double, val gainDb: Double, val q: Double, val typeCode: Int,
        val qScale: Double = 1.0, val rateHz: Double = DESIGN_FS,
        /** The biquad is sent wrapped to int32 when it overflows signed Q30 ([DeviceCapabilities.wrapQ30]) instead of being refused. */
        val wrapQ30: Boolean = false,
        /** The gain register over the intended gain ([DeviceCapabilities.shelfGainScale]); [gainDb] is the intended gain, like [q]. */
        val gainScale: Double = 1.0,
        val qShelfFallback: Boolean = false,
    ) {
        internal fun wire() = Wire.BandWrite(index, freq, gainDb, q, typeCode, qScale, rateHz, wrapQ30, gainScale, qShelfFallback)
        internal val qRegister get() = registers().q256
        internal val gainRegister get() = registers().gain256 and 65535
        fun registers() = wire().registers().legacy()
    }

    /** Factory flat band of [index] on the Micro: byte-identical to the device's own (the record's `slots.factoryFlat`: PK, 0 dB, Q 0.75, 31 / 62 / ... / 4000 Hz). */
    fun factoryFlat(index: Int): BandWrite = WalkCase.MICRO.model.flat[index].legacy()

    fun bandWrite(index: Int, band: Band) = Wire.bandWrite(index, band).legacy()
    fun bandWrite(index: Int, band: Band, caps: DeviceCapabilities) = Wire.bandWrite(index, band, caps.limits()).legacy()
    fun intendedQ(q256: Int, type: FilterType, caps: DeviceCapabilities) = Wire.intendedQ(q256, type, caps.limits())
    fun intendedGain(gain256: Int, type: FilterType, caps: DeviceCapabilities) = Wire.intendedGain(gain256, type, caps.limits())

    class Q30Overflow(message: String) : IllegalArgumentException(message)

    internal inline fun <T> convertOverflow(block: () -> T) = try {
        block()
    } catch (e: Q30Biquad.Q30Overflow) {
        throw Q30Overflow(e.message.orEmpty())
    }

    fun q30Violation(freq: Double, gainDb: Double, q: Double, typeCode: Int, rateHz: Double = DESIGN_FS) =
        Q30Biquad.q30Violation(freq, gainDb, q, typeCode, rateHz)
    fun shelfQCeiling(maxAbsGainDb: Double) = Wire.shelfQCeiling(maxAbsGainDb)
    fun q30ViolationQuantized(w: BandWrite) = Wire.q30ViolationQuantized(w.wire())
    fun computeIir(freq: Double, gainDb: Double, q: Double, typeCode: Int, rateHz: Double = DESIGN_FS,
                   wrapQ30: Boolean = false, qShelfFallback: Boolean = false) =
        convertOverflow { Q30Biquad.computeIir(freq, gainDb, q, typeCode, rateHz, wrapQ30, qShelfFallback) }

    const val BAND_LEN = Wire.BAND_LEN
    const val TRN_BAND_LEN = Wire.TRN_BAND_LEN

    fun bandWriteReport(w: BandWrite, slot: Int, lenByte: Int = BAND_LEN) =
        convertOverflow { Wire.bandWriteReport(w.wire(), slot, lenByte) }
    fun preampWriteReport(db: Double) = Wire.preampWriteReport(db)
    val COMMIT_SEQUENCE get() = Wire.COMMIT_SEQUENCE
    val ADDED_COMMIT get() = Wire.ADDED_COMMIT
    val TP65_APPLY get() = Wire.TP65_APPLY

    class Step(val report: ByteArray, val delayAfterMs: Long)
    private inline fun steps(make: () -> List<Wire.Step>) = convertOverflow { make().map { Step(it.report, it.delayAfterMs) } }

    fun temporaryBandSequence(bands: List<BandWrite>, slot: Int) = steps { Wire.temporaryBandSequence(bands.map { it.wire() }, slot, latch = true) }
    fun writeSequence(bands: List<BandWrite>, preampDb: Double, slot: Int, commit: Boolean) =
        steps { Wire.writeSequence(bands.map { it.wire() }, preampDb, slot, commit) }
    fun addedWriteSequence(bands: List<BandWrite>, preampDb: Double, slot: Int) =
        steps { Wire.addedWriteSequence(bands.map { it.wire() }, preampDb, slot) }
    fun trnWriteSequence(bands: List<BandWrite>, preampDb: Double, slot: Int) =
        steps { Wire.trnWriteSequence(bands.map { it.wire() }, preampDb, slot) }
    fun tp65WriteSequence(bands: List<BandWrite>, slot: Int, current: List<Registers>?) =
        steps { Wire.tp65WriteSequence(bands.map { it.wire() }, slot, current?.map { it.wire() }) }
}

internal fun DeviceCapabilities.limits() = WalkPlayLimits(name, bands, gainMinDb, gainMaxDb, qMin, qMax,
    freqMinHz, freqMaxHz, types, shelfForm, shelfQScale, peakQScale, coefficientRateHz, wrapQ30, shelfGainScale,
    qShelfFallback, qHighShelfFallback, shelfQMaxOverride)
internal fun WalkPlay.Registers.wire() = Wire.Registers(index, freq, q256, gain256, typeCode)
internal fun Wire.Registers.legacy() = WalkPlay.Registers(index, freq, q256, gain256, typeCode)
internal fun Wire.BandWrite.legacy() = WalkPlay.BandWrite(index, freq, gainDb, q, typeCode, qScale, rateHz, wrapQ30, gainScale, qShelfFallback)
internal fun Wire.DeviceBand.legacy() = WalkPlay.DeviceBand(registers.legacy(), slotByte, biquad, enabled, type, freqHz, gainDb, q)
internal fun WalkPlay.DeviceBand.wire() = Wire.DeviceBand(registers.wire(), slotByte, biquad, enabled, type, freqHz, gainDb, q)
internal fun DevicePlan.Ready.wire() = WalkPlayPlan.Ready(bands.map { it.wire() }, preampDb)
internal fun WalkPlayPlan.legacy() = when (this) {
    is WalkPlayPlan.Ready -> DevicePlan.Ready(bands.map { it.legacy() }, preampDb)
    is WalkPlayPlan.Rejected -> DevicePlan.Rejected(issues)
}
