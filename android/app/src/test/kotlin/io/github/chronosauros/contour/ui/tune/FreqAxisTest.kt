package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DacDsp
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FreqAxisTest {
    private val windows = List(20) { ZoomWindow.around(it * 0.5) }
    private val all = listOf(FreqAxis.FLAT) + windows.map { FreqAxis.zoomed(it) } + windows.map { FreqAxis.zoomed(it, 0.4f) }

    @Test fun flatIsThePlainLogarithmicScale() {
        for (f in doubleArrayOf(20.0, 31.5, 100.0, 1000.0, 4321.0, 20_000.0))
            assertEquals(ln(f / 20) / ln(1000.0), FreqAxis.FLAT.position(f).toDouble(), 1e-5)
        assertEquals(1f, FreqAxis.FLAT.stretch(1000.0), 1e-2f)
    }

    @Test fun everyScaleRunsFrom20To20kAndBack() {
        for ((n, axis) in all.withIndex()) {
            assertEquals(0f, axis.position(20.0), 1e-6f)
            assertEquals(1f, axis.position(20_000.0), 1e-6f)
            for (i in 1 until CurveGrid.size) assertTrue(axis.sample(i) > axis.sample(i - 1), "$n $i")
            for (f in doubleArrayOf(20.0, 63.0, 250.0, 999.0, 3000.0, 11_500.0, 19_999.0, 20_000.0))
                assertTrue(abs(axis.frequency(axis.position(f)) / f - 1) < 1e-4, "$n $f")
        }
    }

    @Test fun theCurveSamplesHoldTheOnesTheRestOfTheAppUses() {
        val grid = Dsp.DISPLAY_GRID.freqs
        for (i in grid.indices) assertTrue(abs(CurveGrid.grid.freqs[2 * i] / grid[i] - 1) < 1e-12)
        assertTrue(CurveGrid.grid.freqs.last() < 48_000)
    }

    /** The curves reach the edge of the card, 14 dp past 20 kHz, wherever the window is. */
    @Test fun theCurvesReachTheEdge() {
        for ((n, axis) in all.withIndex()) assertTrue(axis.sample(CurveGrid.size - 1) >= 1 + 14f / 325, "$n")
    }

    /** Above ten bands a node is a dot on the sampled line: it must sit on the curve wherever the scale puts it. */
    @Test fun aDotSitsOnTheCurveOnEveryScale() {
        val dsp = DacDsp(ShelfForm.SLOPE)
        val bands = List(12) { Band(id = "b$it", type = FilterType.PEAK, freqHz = 30.0 * Math.pow(1.75, it.toDouble()), gainDb = if (it % 2 == 0) 5.0 else -4.0, q = 1.2) }
        val curve = Dsp.responseDb(bands, dsp, CurveGrid.grid)
        val levels = NodeLevels(bands, dsp, 0, curve)
        for ((n, axis) in all.withIndex()) {
            val map = PlotMap(996f, 678f, 2.625f, PlotRange(-12.0, 12.0), axis, strip = true)
            val points = map.positions(bands, levels)
            for ((i, b) in bands.withIndex()) {
                val exact = Dsp.responseDb(bands, dsp, Dsp.FreqGrid(doubleArrayOf(b.freqHz)))[0]
                assertEquals(map.y(exact), points[i].y, 0.5f, "$n $i")
                assertEquals(map.x(b.freqHz), points[i].x, 1e-3f)
                assertTrue(abs(map.f(points[i].x) / b.freqHz - 1) < 1e-3)
            }
        }
    }

    /** On the flat scale exactly the labels the owner picked; wherever the window goes, none stand on each other and there are always some. */
    @Test fun labelsNeverStandOnEachOther() {
        val half = FloatArray(LABELS.size) { LABELS[it].text.length * 3.4f }
        fun shown(bits: Long) = LABELS.indices.filter { bits shr it and 1L != 0L }
        assertEquals(LABELS.filter { it.always }.map { it.text }, shown(labelsThatFit(FreqAxis.FLAT, 325f, half, 1f, 0L)).map { LABELS[it].text })
        var last = 0L
        for (step in (0..500) + (500 downTo 0)) {
            val axis = FreqAxis.zoomed(ZoomWindow.around(step * 0.02))
            last = labelsThatFit(axis, 325f, half, 1f, last)
            val on = shown(last).sortedBy { LABELS[it].hz }
            assertTrue(on.size in 5..14, "$step: ${on.map { LABELS[it].text }}")
            on.zipWithNext { a, b -> assertTrue(325 * (axis.position(LABELS[b].hz) - axis.position(LABELS[a].hz)) >= half[a] + half[b] + 4.9f, "$step ${LABELS[a].text} ${LABELS[b].text}") }
            assertEquals(last, labelsThatFit(axis, 325f, half, 1f, last), "a scale at rest keeps its labels")
        }
    }
}
