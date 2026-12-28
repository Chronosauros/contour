package io.github.chronosauros.contour.ui.kit

import kotlin.test.Test
import kotlin.test.assertEquals

class SliderFillTest {
    @Test fun theFillGoesFromANubToTheWholeTrack() {
        assertEquals(96, sliderFill(96, 604, 0f))
        assertEquals(350, sliderFill(96, 604, 0.5f))
        assertEquals(604, sliderFill(96, 604, 1f))
    }

    @Test fun aSliderNarrowerThanItIsTallIsFilledAndNeverThrows() {
        for (width in 0..96) for (pos in listOf(0f, 0.3f, 1f)) assertEquals(width, sliderFill(96, width, pos))
        assertEquals(24, sliderFill(96, 24, 1f))
        assertEquals(0, sliderFill(96, 0, 0f))
    }

    @Test fun theFreqFillGoesFromNothingToTheWholeTrack() {
        assertEquals(0, edgeFill(604, Scale.FREQ.toPos(20.0)))
        assertEquals(302, edgeFill(604, 0.5f))
        assertEquals(604, edgeFill(604, Scale.FREQ.toPos(20_000.0)))
        assertEquals(0, edgeFill(0, 0.5f))
    }
}
