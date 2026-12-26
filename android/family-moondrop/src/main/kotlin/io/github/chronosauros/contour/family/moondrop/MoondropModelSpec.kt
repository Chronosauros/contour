package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.core.DacDsp
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm

interface MoondropModelSpec {
    val productName: String
    val productIds: Set<Int>
    val bandCount: Int
    val reportId: Int
    val writableIndex: Int
    val writableIndexes: Set<Int>
    val minGainDb: Double
    val maxGainDb: Double
    val minQ: Double
    val maxQ: Double
    val shelfQScale: Double
    val shelfForm: ShelfForm
    /** The rate the DAC computes its filters at while a phone plays ([DacDsp]), for the graph and AUTO only. */
    val curveRateHz: Double get() = Dsp.FS
    val dsp: DacDsp get() = DacDsp(shelfForm, curveRateHz)
    val minFrequencyHz: Double
    val maxFrequencyHz: Double
    val preGainMinDb: Double
    val preGainMaxDb: Double
    val globalGainMinDb: Double
    val globalGainMaxDb: Double
    val reportBytes: Int
    val hardwareVerified: Boolean
    val freedspMini: Boolean
    val wrapQ30: Boolean
    val qShelfFallback: Boolean
    val writesBlocked: Boolean
    val types: Set<FilterType> get() = MoondropCodec.TYPES.values.toSet()
    val nativeTypes: Set<Int> get() = MoondropCodec.TYPES.keys
    fun isWritable(index: Int) = index in writableIndexes
}

internal fun Int.hexByte() = (this and 255).toString(16).padStart(2, '0')
internal fun Byte.hexByte() = toInt().hexByte()
