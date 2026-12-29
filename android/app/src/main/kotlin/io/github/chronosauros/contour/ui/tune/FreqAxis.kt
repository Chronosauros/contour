package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.core.Dsp
import kotlin.math.exp
import kotlin.math.ln

private val LOG_SPAN = ln(Dsp.FMAX / Dsp.FMIN)

/** Where [f] is between 20 Hz (0) and 20 kHz (1) on the plain logarithmic scale. */
internal fun fraction(f: Double) = ln(f.coerceIn(Dsp.FMIN, Dsp.FMAX) / Dsp.FMIN) / LOG_SPAN

/**
 * The samples of the graph's curves: [Dsp.DISPLAY_GRID] with a sample between each two, because a stretched part of the scale draws them further apart, and
 * a little over an octave past 20 kHz for the grey strip at the card's edge.
 */
internal object CurveGrid {
    /** The sample at 20 kHz. */
    const val LAST = 2 * (Dsp.DISPLAY_POINTS - 1)
    private val PAST = (LAST * ln(2.2) / LOG_SPAN).toInt()
    val grid = Dsp.FreqGrid(DoubleArray(LAST + 1 + PAST) { Dsp.FMIN * exp(LOG_SPAN * it / LAST) })
    val size: Int get() = grid.size
}

/**
 * The graph's frequency scale: the position of every [CurveGrid] sample across the plot, 0 at 20 Hz and 1 at 20 kHz. [FLAT] is the plain logarithmic
 * scale; [zoomed] draws the part in a [ZoomWindow] wider and the rest narrower, so the whole range stays in view.
 */
internal class FreqAxis private constructor(private val at: FloatArray) {
    /** The position of the curve sample [i]. */
    fun sample(i: Int): Float = at[i]

    fun position(f: Double): Float {
        val index = fraction(f) * CurveGrid.LAST
        val j = index.toInt().coerceIn(0, CurveGrid.LAST - 1)
        return at[j] + (at[j + 1] - at[j]) * (index - j).toFloat()
    }

    /** The frequency at [position], held inside 20 Hz - 20 kHz. */
    fun frequency(position: Float): Double {
        val p = position.coerceIn(0f, 1f)
        var lo = 0
        var hi = CurveGrid.LAST
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (at[mid] <= p) lo = mid else hi = mid
        }
        val part = (p - at[lo]) / (at[hi] - at[lo])
        return Dsp.FMIN * exp((lo + part) / CurveGrid.LAST * LOG_SPAN)
    }

    /** How much wider than on the flat scale the plot is drawn around [f]: 1 = the same. */
    fun stretch(f: Double): Float {
        val j = (fraction(f) * CurveGrid.LAST).toInt().coerceIn(1, CurveGrid.LAST - 1)
        return (at[j + 1] - at[j - 1]) * CurveGrid.LAST / 2
    }

    companion object {
        val FLAT = FreqAxis(FloatArray(CurveGrid.size) { (it.toDouble() / CurveGrid.LAST).toFloat() })

        /** The scale zoomed in on [window]; [amount] 0 = still the flat one, 1 = all the way. */
        fun zoomed(window: ZoomWindow, amount: Float = 1f): FreqAxis = if (amount <= 0f) FLAT else FreqAxis(FloatArray(CurveGrid.size) {
            val flat = it.toDouble() / CurveGrid.LAST
            (flat + (window.onGraph(flat * OCTAVES) - flat) * amount).toFloat()
        })
    }
}

/** 0 at or below 0, 1 at or above 1, smooth between. */
internal fun smooth(x: Double): Double = x.coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
