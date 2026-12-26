package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*

data class WalkPlayLimits(
    val name: String,
    val bands: Int,
    val gainMinDb: Double,
    val gainMaxDb: Double,
    val qMin: Double,
    val qMax: Double,
    val freqMinHz: Double,
    val freqMaxHz: Double,
    val types: Set<FilterType>,
    val shelfForm: ShelfForm,
    val shelfQScale: Double = 1.0,
    val peakQScale: Double = 1.0,
    val coefficientRateHz: Double = WalkPlayWire.DESIGN_FS,
    val wrapQ30: Boolean = false,
    val shelfGainScale: Double = 1.0,
    val qShelfFallback: Boolean = false,
    val qHighShelfFallback: Boolean = false,
    val shelfQMaxOverride: Double? = null,
    val shelfQMinOverride: Double? = null,
    /** The rate the DAC computes its filters at while a phone plays (record `peqModel.acoustic.curveRateHz`), for AUTO only; [coefficientRateHz] is the one for the bytes. */
    val curveRateHz: Double = Dsp.FS,
) {

    val dsp: DacDsp = DacDsp(shelfForm, curveRateHz)
    fun gainScale(type: FilterType): Double = if (type.isShelf) shelfGainScale else 1.0
    fun qScale(type: FilterType) = when {
        type.isShelf -> shelfQScale
        type == FilterType.PEAK -> peakQScale
        else -> 1.0
    }

    fun qRange(type: FilterType): ClosedFloatingPointRange<Double> {
        val scale = qScale(type)
        val top = if (type.isShelf && shelfQMaxOverride != null) shelfQMaxOverride else qMax / scale
        val bottom = if (type.isShelf && shelfQMinOverride != null) shelfQMinOverride else qMin / scale
        return bottom..top
    }
}

sealed interface WalkPlayPlan {
    data class Ready(val bands: List<WalkPlayWire.BandWrite>, val preampDb: Int) : WalkPlayPlan
    data class Rejected(val issues: List<String>) : WalkPlayPlan
}

object SendBlocked {
    /** [device] is the caps name; [number] is the band's row in the editor, [type] the band as the user set it. */
    fun band(device: String, number: Int, type: FilterType): String {
        val hint = if (type == FilterType.HIGH_SHELF) "Reduce the boost, raise the shelf frequency or adjust Q."
            else "Reduce the boost or adjust frequency/Q."
        return "${device.removePrefix("CrinEar Protocol ")} band $number cannot be represented safely. $hint"
    }

    /** True for the refusal of a band that does not fit signed Q30 ([band]). */
    fun isBandRefusal(issue: String): Boolean = " cannot be represented safely." in issue

    /** AUTO needs [neededDb] of attenuation but the device takes down to [minDb] only. */
    fun auto(neededDb: Int, minDb: Int): String =
        "this EQ needs $neededDb dB; Contour supports down to $minDb dB for this device. Reduce the combined boosts."

    /** AUTO of the AFUL EMBER-01 needs a band of its own for the cut ([EmberHeadroom]) and all [bands] are taken. */
    fun autoNoBand(bands: Int): String =
        "these boosts would distort loud music, and all $bands bands are in use. Turn one band off or reduce the boosts."
}
