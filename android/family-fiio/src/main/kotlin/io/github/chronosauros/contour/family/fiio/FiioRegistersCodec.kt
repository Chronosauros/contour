package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.*
import kotlin.math.*

// JS nearest rounding tie direction, not Kotlin bankers rounding.
internal fun quantize(v: Double, scale: Int) = floor(v * scale + 0.5).toInt()
/** Tenths of a dB (pregain, band gain) rounded DOWN: quieter, never louder; a value already on the 0.1 dB grid is unchanged. */
internal fun tenthsDown(v: Double) = floor(v * 10 + 1e-6).toInt()
internal fun range(value: Double, min: Double, max: Double, field: String) {
    require(value.isFinite() && value in min..max) { "$field outside [$min, $max]: $value" }
}

internal class FiioRegistersCodec(private val config: FiioConfig) {
    private fun fixed(n: Double): String {
        if (!n.isFinite()) return n.toString()
        val value = floor(abs(n) * 100 + 0.5).toLong()
        val sign = if (n < 0) "-" else ""
        return "$sign${value / 100}.${(value % 100).toString().padStart(2, '0')}"
    }
    fun paddingBand(index: Int) = Band("pad-$index", FilterType.PEAK, 100.0, 0.0, 1.0, enabled = true)
    /** [readback]: the registers come from the DAC. On a [FiioConfig.qReadbackSlack] config their Q may sit just outside [minQ, maxQ] by the
     * same drift [matches] accepts ([qSlack]): the DAC stores Q 0.10 as 0.09, 10.00 as 10.03 and 9.99 as 10.02 (KA15 USER2, Pixel, 21.10.2026),
     * and a strict check there locked every read of that slot. Written registers ([compileBand]) and configs without the slack stay strict. */
    fun validateRegisters(r: FiioRegisters, readback: Boolean = false) {
        require(r.index in 0 until config.maxFilters)
        val type = requireNotNull(config.typeCodes.entries.singleOrNull { it.value == r.typeCode }?.key) {
            "Unsupported native filter type ${r.typeCode}; never coerce to PK"
        }
        range(r.frequencyHz.toDouble(), config.minFrequencyHz.toDouble(), config.maxFrequencyHz.toDouble(), "Frequency")
        range(r.gainTenths / 10.0, config.minGainDb, config.maxGainDb, "Gain")
        val maxQHundredths = maxQHundredths(type)
        if (readback && config.qReadbackSlack && r.qHundredths in minQHundredths - qSlack(minQHundredths)..maxQHundredths + qSlack(maxQHundredths)) return
        range(r.qHundredths / 100.0, config.minQ, config.nativeMaxQ(type), "Native Q")
    }
    /** Allowed Q readback drift in hundredths for a register Q of [qHundredths] ([FiioConfig.qReadbackSlack] configs only): 1 + q/250. */
    fun qSlack(qHundredths: Int) = 1 + qHundredths / 250
    /** The Q range as whole register hundredths, rounded inwards. */
    val minQHundredths: Int get() = kotlin.math.ceil(config.minQ * 100 - 1e-9).toInt()
    fun maxQHundredths(type: FilterType): Int = floor(config.nativeMaxQ(type) * 100 + 1e-9).toInt()
    /** Registers equal, or on a [FiioConfig.qReadbackSlack] config differing only by the Q drift [qSlack] allows ([expected] is the side the slack is counted from). */
    fun registersMatch(expected: FiioRegisters, actual: FiioRegisters): Boolean =
        if (!config.qReadbackSlack) expected == actual
        else expected.copy(qHundredths = 0) == actual.copy(qHundredths = 0) && abs(expected.qHundredths - actual.qHundredths) <= qSlack(expected.qHundredths)
    fun amplitude(gain: Double) = 10.0.pow(abs(gain) / 40.0)
    fun nativeQ(type: FilterType, q: Double, gain: Double): Double {
        if (type == FilterType.PEAK && config.peakingGainCompensation) return q * amplitude(gain)
        if (type.isShelf && config.shelfAlphaCompensation) {
            val a = amplitude(gain)
            val radicand = (a + 1 / a) * (1 / q - 1) + 2
            require(radicand.isFinite() && radicand > 0) { "Unrepresentable shelf slope" }
            return 1 / sqrt(radicand)
        }
        // Shelves and peaks have their measured register scale; pass filters: the Q as it is
        return if (type.isShelf) q * config.shelfQScale else if (type == FilterType.PEAK) q * config.peakQScale else q
    }
    fun intendedQ(type: FilterType, q: Double, gain: Double): Double {
        if (type == FilterType.PEAK && config.peakingGainCompensation) return q / amplitude(gain)
        if (type.isShelf && config.shelfAlphaCompensation) {
            val a = amplitude(gain)
            val denominator = 1 + (1 / (q * q) - 2) / (a + 1 / a)
            require(denominator.isFinite() && denominator > 0) { "Unsupported stored shelf slope" }
            return 1 / denominator
        }
        return if (type.isShelf) q / config.shelfQScale else if (type == FilterType.PEAK) q / config.peakQScale else q
    }
    fun compileBand(band: Band, index: Int): FiioRegisters {
        require(band.enabled || (band.freqHz.isFinite() && band.gainDb.isFinite() && band.q.isFinite())) { "Non-finite disabled band" }
        // A disabled filter cannot affect the signal. Preserve legal disabled PK/shelf metadata,
        // but pad a pass filter or foreign metadata before any active-band validation.
        val maxQ = config.nativeMaxQ(band.type)
        if (!band.enabled && (band.type.isPass || band.type !in config.typeCodes ||
                band.freqHz !in config.minFrequencyHz.toDouble()..config.maxFrequencyHz.toDouble() ||
                band.gainDb !in config.minGainDb..config.maxGainDb ||
                (if (config.airLinkLaw && band.type == FilterType.PEAK) band.q !in AirLinkLaw.range(band.freqHz)
                else nativeQ(band.type, band.q, 0.0) !in config.minQ..maxQ))) {
            return compileBand(paddingBand(index), index)
        }
        val code = config.typeCodes[band.type] ?: throw IllegalArgumentException("Unsupported filter type ${band.type}")
        range(band.freqHz, config.minFrequencyHz.toDouble(), config.maxFrequencyHz.toDouble(), "Frequency")
        // A pass filter has no gain: register 0 whatever the band stores, and its stored gain is not range-checked.
        if (!band.type.isPass) range(band.gainDb, config.minGainDb, config.maxGainDb, "Gain")
        require(band.q.isFinite() && band.q > 0) { "Invalid Q" }
        // Disabled peaks and shelves retain shape/frequency/Q but write exactly zero gain.
        // Source splitUnsignedValue and fiioGainBytesFromValue use JS bitwise truncation;
        // Gains and pregain round DOWN here (tenthsDown), never toward zero or nearest; only Q uses nearest rounding. Compensation uses the realised native gain.
        val gain = if (band.enabled && !band.type.isPass) tenthsDown(band.gainDb) else 0 // was JS truncation toward zero: a cut got shallower
        val hz = if (config.airLinkLaw) AirLinkLaw.registerHz(band.freqHz) else band.freqHz.toInt()
        if (config.airLinkLaw && band.type == FilterType.PEAK) {
            val limit = AirLinkLaw.range(band.freqHz)
            require(band.q in limit) { "Peak Q outside ${fixed(limit.start)}..${fixed(limit.endInclusive)} at ${band.freqHz.toInt()} Hz: ${fixed(band.q)}" }
            return FiioRegisters(index, hz, gain, AirLinkLaw.peakRegister(hz, band.q), code).also { validateRegisters(it) }
        }
        val q = nativeQ(band.type, band.q, gain / 10.0)
        // Only an ULP-scale inverse-transform allowance, never clamp an unrepresentable Q.
        // This lets exact native boundary registers survive floating-point inverse/import.
        require(q.isFinite() && q >= config.minQ - 4 * config.minQ.ulp &&
            q <= maxQ + 4 * maxQ.ulp) {
            if (band.type.isShelf && config.shelfQScale != 1.0)
                "Shelf Q outside ${fixed(config.shelfQMin)}..${fixed(config.shelfQMax)}: ${fixed(band.q)}"
            else if (band.type == FilterType.PEAK && config.peakQScale != 1.0)
                "Peak Q outside ${fixed(config.peakQMin)}..${fixed(config.peakQMax)}: ${fixed(band.q)}"
            else "Compensated native Q out of range: $q"
        }
        return FiioRegisters(index, hz, gain, quantize(q, 100), code).also { validateRegisters(it) }
    }
}
