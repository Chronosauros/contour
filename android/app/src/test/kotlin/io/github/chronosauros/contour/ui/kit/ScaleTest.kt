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
}
