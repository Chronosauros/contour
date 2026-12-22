package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.core.FilterType

/** Implemented by the generated catalogue adapter and the validated v2 record. */
interface Gen1ModelSpec {
    val writeOn: Boolean
    val name: String
    val bandCount: Int
    val minGainDb: Double
    val maxGainDb: Double
    val minQ: Double
    val maxQ: Double
    val minFrequencyHz: Double
    val maxFrequencyHz: Double
    val types: Set<FilterType>
    val presetLabels: Map<Int, String>
    val customIndex: Int
    val factoryFrequenciesHz: List<Int>
    val factoryQ: Double
    val factoryType: FilterType
    val writeGapMs: Long
    val afterCommitMs: Long
    val afterSelectMs: Long

    fun presetName(index: Int): String = presetLabels[index] ?: "preset $index"
}
