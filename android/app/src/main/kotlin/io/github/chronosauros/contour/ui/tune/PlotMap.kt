package io.github.chronosauros.contour.ui.tune

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DeviceCapabilities
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.DacDsp
import io.github.chronosauros.contour.ui.DarkPalette
import io.github.chronosauros.contour.ui.Palette
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.GRID_F
import io.github.chronosauros.contour.ui.kit.GRID_LIMIT_DB
import io.github.chronosauros.contour.ui.kit.gridDb
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

internal const val NUMBERED_BANDS = 10
/** The lines between those of [GRID_F] that come where the scale is stretched. */
private val FINE_F = doubleArrayOf(30.0, 40.0, 60.0, 70.0, 80.0, 90.0, 150.0, 300.0, 400.0, 600.0, 700.0, 800.0, 900.0, 1500.0, 3000.0, 4000.0, 6000.0, 7000.0, 8000.0, 9000.0,
    12_000.0, 15_000.0)

internal data class PlotRange(val lo: Double, val hi: Double) {
    fun including(other: PlotRange) = PlotRange(minOf(lo, other.lo), maxOf(hi, other.hi))

    fun fit(vararg samples: DoubleArray?, ceiling: Double? = null): PlotRange {
        var low = 0.0
        var high = if (ceiling != null && ceiling >= 12) ceiling + 1 else 0.0
        // a curve goes on past 20 kHz, into the grey strip: that part does not move the range
        for (values in samples) if (values != null) for (i in 0..minOf(values.lastIndex, CurveGrid.LAST)) {
            val value = values[i]
            if (value < low) low = value
            if (value > high) high = value
        }
        return PlotRange(
            minOf(lo, floor((low - 1) / 6) * 6).coerceAtLeast(-GRID_LIMIT_DB),
            maxOf(hi, ceil((high + 1) / 6) * 6).coerceAtMost(GRID_LIMIT_DB),
        )
    }
}

@Composable
internal fun animatedRange(target: PlotRange, dragging: Boolean = false): State<PlotRange> {
    val shown = remember { mutableStateOf(target) }
    val extent = remember(dragging) { mutableStateOf(shown.value) }
    LaunchedEffect(target, dragging) {
        val goal = if (dragging) extent.value.including(target) else target
        extent.value = goal
        fun next(a: Double, b: Double) = if (abs(a - b) < 0.03) b else a + (b - a) * 0.28
        while (shown.value != goal) {
            withFrameNanos {
                val current = shown.value
                shown.value = PlotRange(next(current.lo, goal.lo), next(current.hi, goal.hi))
            }
        }
    }
    return shown
}

// Only numbered nodes need an exact centre grid. Dots follow the sampled line.
internal class NodeLevels(bands: List<Band>, dsp: DacDsp, private val selected: Int, private val curve: DoubleArray?) {
    private val dots = bands.size > NUMBERED_BANDS
    val db = DoubleArray(bands.size)

    init {
        if (curve == null) {
            for (i in bands.indices) db[i] = bands[i].gainDb
        } else {
            val centres = if (dots) doubleArrayOf(bands.getOrNull(selected)?.freqHz ?: Dsp.FMIN)
                else DoubleArray(bands.size) { bands[it].freqHz }
            val exact = runCatching { Dsp.responseDb(bands, dsp, Dsp.FreqGrid(centres)) }.getOrNull()
            for (i in bands.indices) {
                if (dots && i != selected) continue // The curve already covers every dot in the range.
                val band = bands[i]
                db[i] = exact?.get(if (dots) 0 else i) ?: interpolate(band) { it }
                if (!band.enabled) {
                    val own = runCatching { Dsp.bandDb(band, dsp, Dsp.FreqGrid(doubleArrayOf(band.freqHz)))[0] }.getOrNull()
                    db[i] += own?.takeIf { it.isFinite() } ?: band.gainDb
                }
            }
        }
    }

    // Clip the line endpoints before interpolating, just as on the canvas.
    fun y(map: PlotMap, band: Band, i: Int): Float =
        if (curve != null && dots && i != selected) interpolate(band) { map.y(it).toDouble() }.toFloat()
        else map.y(db[i])

    private inline fun interpolate(band: Band, project: (Double) -> Double): Double {
        val samples = requireNotNull(curve)
        val index = fraction(band.freqHz) * CurveGrid.LAST
        val j = index.toInt().coerceIn(0, CurveGrid.LAST - 1)
        val start = project(samples[j])
        return start + (project(samples[j + 1]) - start) * (index - j)
    }
}

/**
 * Where a frequency and a gain are on a graph of [w] x [h] px, on the frequency scale [axis].
 * [strip]: the curves go on past 20 kHz to the edge, under the grey strip; without it they end at 20 kHz.
 */
internal class PlotMap(private val w: Float, h: Float, private val dpPx: Float, val range: PlotRange, private val axis: FreqAxis = FreqAxis.FLAT, val strip: Boolean = false) {
    val left = LEFT.value * dpPx
    val top = 14 * dpPx
    val right = (w - RIGHT.value * dpPx).coerceAtLeast(left + 1)
    val bottom = (h - 26 * dpPx).coerceAtLeast(top + 1)
    /** The baseline of the frequency labels. */
    val labelsY = h - 8 * dpPx
    val dbPerPx = (range.hi - range.lo) / (bottom - top)

    fun x(f: Double) = left + (right - left) * axis.position(f)
    fun stretch(f: Double) = axis.stretch(f)
    fun y(g: Double) = (top + (range.hi - g.coerceIn(range.lo, range.hi)) / dbPerPx).toFloat()
    fun f(x: Float) = axis.frequency((x - left) / (right - left))
    fun g(y: Float) = range.hi - (y.coerceIn(top, bottom) - top) * dbPerPx

    fun trace(path: Path, values: DoubleArray, back: DoubleArray? = null, fill: Boolean = false) {
        fun at(i: Int) = left + (right - left) * axis.sample(i)
        var last = CurveGrid.LAST
        if (strip) while (last < values.lastIndex && at(last) < w) last++
        path.reset()
        path.moveTo(left, y(values[0]))
        for (i in 1..last) path.lineTo(at(i), y(values[i]))
        if (back != null) {
            for (i in last downTo 0) path.lineTo(at(i), y(back[i]))
        } else if (fill) {
            path.lineTo(at(last), y(0.0))
            path.lineTo(left, y(0.0))
        }
        if (fill || back != null) path.close()
    }

    /** The line of [values], [half] px to each side, runs through [field]. */
    fun meets(values: DoubleArray, field: Rect, half: Float): Boolean = (0..CurveGrid.LAST).any { i ->
        left + (right - left) * axis.sample(i) in field.left - half..field.right + half && y(values[i]) in field.top - half..field.bottom + half
    }

    fun positions(bands: List<Band>, levels: NodeLevels): Array<Offset> {
        val points = Array(bands.size) { Offset(x(bands[it].freqHz), levels.y(this, bands[it], it)) }
        if (bands.size > NUMBERED_BANDS) return points
        val spacing = 20 * dpPx
        fun separation(dy: Float) = if (abs(dy) >= spacing) 0f else sqrt(spacing * spacing - dy * dy)
        repeat(6) {
            for (i in points.indices) for (j in i + 1 until points.size) {
                val delta = points[j] - points[i]
                val gap = separation(delta.y) - abs(delta.x)
                if (gap <= 0f) continue
                val shift = Offset(if (delta.x < 0) -gap / 2 else gap / 2, 0f)
                points[i] -= shift
                points[j] += shift
            }
        }
        val minX = 14 * dpPx
        if (points.all { it.x in minX..right }) return points

        // Carry edge displacement through the row, skipping vertically clear neighbours.
        val order = points.indices.sortedBy { points[it].x }
        fun pack(indices: List<Int>, edge: Float, direction: Float) {
            for ((k, i) in indices.withIndex()) {
                var x = maxOf(direction * points[i].x, direction * edge)
                for (n in 0 until k) {
                    val other = points[indices[n]]
                    val dx = separation(points[i].y - other.y)
                    if (dx > 0f) x = maxOf(x, direction * other.x + dx)
                }
                points[i] = points[i].copy(x = (direction * x).coerceIn(minX, right))
            }
        }
        pack(order, minX, 1f)
        pack(order.asReversed(), right, -1f)
        return points
    }

    companion object {
        /** The plot stands this far from the card's edges: room for the gain labels, and for the last node. */
        val LEFT = 40.dp
        val RIGHT = 14.dp

        fun range(caps: DeviceCapabilities) = PlotRange(minOf(-12.0, caps.gainMinDb), maxOf(12.0, caps.gainMaxDb))
    }
}

/** The grid and the gain labels. The lines stop at the grey strip when the graph has one. */
internal fun DrawScope.drawAxes(map: PlotMap, c: Palette, measurer: TextMeasurer) {
    val style = Type.graph.copy(color = c.textDim)
    val end = if (map.strip) map.right else size.width
    fun line(f: Double, alpha: Float) {
        if (alpha <= 0.02f) return
        val x = map.x(f)
        drawLine(c.grid, Offset(x, 0f), Offset(x, map.bottom + 6.dp.toPx()), 1.dp.toPx(), alpha = alpha)
    }
    // a range squeezed by another one keeps its lines fainter: they stand close there
    for (f in GRID_F) line(f, ((map.stretch(f) - 0.25f) / 0.3f).coerceIn(0.35f, 1f))
    for (f in FINE_F) line(f, 0.75f * smooth((map.stretch(f) - 1.3) / 0.8).toFloat())
    val (lo, hi) = map.range
    val every = if (hi - lo > 42) 12 else 6
    for (g in gridDb(lo, hi)) {
        val y = map.y(g)
        val zero = g == 0.0
        drawLine(if (zero) c.textMute else c.grid, Offset(map.left - 4.dp.toPx(), y),
            Offset(end, y), if (zero) 1.5.dp.toPx() else 1.dp.toPx())
        if (g.toInt() % every != 0) continue
        val label = if (zero) "0 dB" else if (g > 0) "+${g.toInt()}" else g.toInt().toString()
        val t = measurer.measure(label, style)
        drawText(t, topLeft = Offset(map.left - 8.dp.toPx() - t.size.width, y - t.size.height / 2f))
    }
}

/** Past 20 kHz: nothing to tune there, so the curve goes on dimmed to the edge of the card instead of ending in the air (owner 28.12.2026). */
internal fun DrawScope.drawStrip(map: PlotMap, c: Palette) {
    // sunken is almost the page colour on the light page, as with the shade above the preamp limit
    if (c == DarkPalette) drawRect(c.sunken, Offset(map.right, 0f), Size(size.width - map.right, size.height), alpha = 0.72f)
    else drawRect(c.track, Offset(map.right, 0f), Size(size.width - map.right, size.height), alpha = 0.78f)
}
