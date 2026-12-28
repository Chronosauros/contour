package io.github.chronosauros.contour.ui.kit

import kotlin.test.Test
import kotlin.test.assertEquals

class ScaleTest {
    @Test
    fun singleValueScaleStaysAtItsMinimum() {
        for (scale in listOf(Scale.Q.bounded(0.71, 0.71), Scale.GAIN.bounded(0.71, 0.71))) {
            assertEquals(0f, scale.toPos(0.71))
            assertEquals(0.71, scale.fromPos(1f))
            assertEquals(0.0, scale.perPos(0.71))
            assertEquals(0.71, scale.quantize(1.0))
        }
    }

    @Test
    fun freqMarksStandAt100And1KAnd10K() {
        val at = { hz: Double -> Scale.FREQ.toPos(hz) }
        assertEquals(listOf(at(100.0), at(1000.0), at(10_000.0)), Scale.FREQ.innerLabels())
        val narrow = Scale.FREQ.bounded(100.0, 16_000.0)
        assertEquals(listOf(narrow.toPos(1000.0), narrow.toPos(10_000.0)), narrow.innerLabels())
    }
}
