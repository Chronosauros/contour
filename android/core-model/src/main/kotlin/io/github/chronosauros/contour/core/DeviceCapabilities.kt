package io.github.chronosauros.contour.core

/** Send-time fitting and APO export use the same immutable editor policy. */
interface EqFitTarget {
    val caps: DeviceCapabilities
    val shelfForm: ShelfForm get() = caps.shelfForm
    val highShelfStepDb: Double?
    fun shownPreamp(profile: Profile): Double
    /** A bound codec may also accept a minimum Q rounded to its native register. */
    fun acceptsQ(type: FilterType, q: Double): Boolean = caps.acceptsQ(type, q)
    fun issues(profile: Profile): List<String>
}

/** What a DAC accepts. The editor greys out values outside the supported ranges. */
data class DeviceCapabilities(
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val bands: Int,
    val gainMinDb: Double,
    val gainMaxDb: Double,
    val qMin: Double,
    val qMax: Double,
    val freqMinHz: Double,
    val freqMaxHz: Double,
    val types: Set<FilterType>,
    /** The device stores the preamp in whole dB only. */
    val preampWholeDb: Boolean,
    /**
     * How the DAC builds a shelf from the band's Q (record `peq.shelfForm`, see [ShelfForm]). What the graph draws and what AUTO preamp computes follow it; the band registers, the coefficient bytes and the Q scales never do.
     * Required: a new caps has to say it.
     */
    val shelfForm: ShelfForm,
    /**
     * Measured Q conventions of the DAC (records `peq.shelfQScale` and `peq.peakQScale`): the register holds intended Q x the scale for that type, so
     * [qMin] and [qMax] are the base register range. [qRange] applies the scale and the optional intended shelf limit. 1.0 = the register is the Q.
     */
    val shelfQScale: Double = 1.0,
    val peakQScale: Double = 1.0,
    /** The rate the DSP runs the biquad coefficients Contour sends at (record `peq.coefficientRateHz`); WalkPlay only, see the WalkPlay coefficient encoder. */
    val coefficientRateHz: Double = Q30Biquad.DESIGN_FS,
    /** A shelf's limits where they are narrower than the device-wide ones (record `peq.shelfGainDb` and `peq.shelfQ`: what a unit was measured to play within tolerance); null = none. */
    val shelfLimits: ShelfLimits? = null,
    /**
     * A band whose biquad overflows signed Q30 is sent with its coefficients wrapped to int32, as devicePEQ's quantizer and byte split do, instead of being refused. Only for a DAC that
     * plays the registers and not the coefficient bytes, and only where that was measured to be right (the Protocol Max, see Protocol Max); false everywhere else. The Protocol Micro and the Echo-A play the bytes, so a wrapped
     * one would be a different filter. The TRN Black Pearl plays the registers like the Max: since 1.9.9 its record has `peq.wrapQ30` (its shelves fit the registers within 0.07 dB on firmware 0.6 while the coefficient bytes
 * miss by up to 1.4 dB, dac-lab runs 2026-10-25-trn-black-pearl-01/-02; audit contour-refs/audit-limits-2026-12-14), so a high-shelf boost such as TREBLE BOOST is no longer refused there; the wrapped
 * bands were measured on the TRN (firmware 0.6) and on the Tanchjim SPACE II (firmware 1.3, also `peq.wrapQ30`), on a test rig and after a replug (dac-lab runs 2026-12-14-trn-black-pearl-03/-04, 2026-12-14-tanchjim-space-ii-02/-05); the Moondrop Dawn Pro 2 has the same flag in its record, passed through MoondropCodec (run 2026-12-14-moondrop-dawn-pro-2-02).
     */
    val wrapQ30: Boolean = false,
    /**
     * The gain register of a shelf over the gain the DAC plays (record `peq.shelfGainScale`): the AFUL EMBER-01 plays a shelf at twice its register (+5 dB stored, +10 dB played; dac-lab run
     * 2026-12-04-aful-ember-01-06-mac-eqtest), so its register holds half of the intended gain. 1.0 = the register is the gain (every other DAC). The editor, the graph and AUTO work on the intended gain.
     */
    val shelfGainScale: Double = 1.0,
    /** For this model only, encode an undefined auxiliary slope shelf using RBJ Q. */
    val qShelfFallback: Boolean = false,
    /** A high shelf alone passed the undefined-slope test on the Protocol Max. */
    val qHighShelfFallback: Boolean = false,
    /** Intended Q on scaled shelves only. All other types keep the base register limits. */
    val shelfQMaxOverride: Double? = null,
) {
    /** The register-over-intended gain factor for a band of [type]. */
    fun gainScale(type: FilterType): Double = if (type.isShelf) shelfGainScale else 1.0

    /** The gain a band of [type] may have: the device range, narrowed to [shelfLimits] for a shelf. */
    fun gainRange(type: FilterType): ClosedFloatingPointRange<Double> =
        if (type.isShelf && shelfLimits != null) maxOf(gainMinDb, shelfLimits.gainMinDb)..minOf(gainMaxDb, shelfLimits.gainMaxDb) else gainMinDb..gainMaxDb

    /** The register-over-intended Q factor for a band of [type]: shelves and peaks have their own, pass filters play the register as Q. */
    fun qScale(type: FilterType): Double = when {
        type.isShelf -> shelfQScale
        type == FilterType.PEAK -> peakQScale
        else -> 1.0
    }

    /** The base register range divided by the scale, with any independent intended shelf ceiling. */
    fun qRange(type: FilterType): ClosedFloatingPointRange<Double> {
        val scale = qScale(type)
        val top = if (type.isShelf && shelfQMaxOverride != null) shelfQMaxOverride else qMax / scale
        val r = qMin / scale..top
        return if (type.isShelf && shelfLimits != null) maxOf(r.start, shelfLimits.qMin)..minOf(r.endInclusive, shelfLimits.qMax) else r
    }

    /** The one Q a shelf has where [shelfLimits] narrow it to a single value (the Fosi DS3: 0.71, the unit plays its own shelf Q whatever is sent); null where a shelf's Q is a range. */
    fun fixedShelfQ(type: FilterType): Double? =
        if (type.isShelf && shelfLimits != null) qRange(type).takeIf { it.start == it.endInclusive }?.start else null

    /**
     * Whether a band of [type] with [q] can be sent: [q] inside [qRange], or a shelf within [FIXED_SHELF_Q_SLACK] of a [fixedShelfQ] - the 0.70 the built-in and most imported
     * profiles give a Butterworth shelf is the DS3's 0.71, sent as that Q (owner 12.12.2026: "niech Contour sam przestawia Q 0,70 na 0,71"). A shelf further off is still refused.
     */
    fun acceptsQ(type: FilterType, q: Double): Boolean =
        q.isFinite() && (q in qRange(type) || fixedShelfQ(type)?.let { kotlin.math.abs(q - it) <= FIXED_SHELF_Q_SLACK } == true)

    companion object {
        /** How far a shelf's Q may be from a DAC's single shelf Q and still be that Q: 0.70, 0.707 and 0.72 are 0.71. */
        const val FIXED_SHELF_Q_SLACK = 0.011
    }
}

/** Shelf limits narrower than the device's own: gain in dB and the INTENDED Q (not the register Q). */
data class ShelfLimits(val gainMinDb: Double, val gainMaxDb: Double, val qMin: Double, val qMax: Double)
