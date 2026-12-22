package io.github.chronosauros.contour.ui.tune

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DeviceCapabilities
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.ui.Palette
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.GRID_F
import io.github.chronosauros.contour.ui.kit.GRID_LIMIT_DB
import io.github.chronosauros.contour.ui.kit.gridDb
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sqrt

internal const val NUMBERED_BANDS = 10
private val LOG_SPAN = ln(Dsp.FMAX / Dsp.FMIN)
private fun fraction(f: Double) = ln(f.coerceIn(Dsp.FMIN, Dsp.FMAX) / Dsp.FMIN) / LOG_SPAN

/**
 * Frequency labels. 2K and 5K between 1K and 10K (u/dla8 on Reddit, 15.11.2026: "it feels so cramped"; owner's pick 25.11.2026 of three: 1.8.0's 100 / 1K /
 * 10K, + 2K and 5K, + 2K / 4K / 6K): they sit on grid lines that are already there, so the node and slider haptics tick on them.
 */
private val LABEL_F = listOf(100.0 to "100", 1000.0 to "1K", 2000.0 to "2K", 5000.0 to "5K", 10_000.0 to "10K")

internal data class PlotRange(val lo: Double, val hi: Double) {
    fun including(other: PlotRange) = PlotRange(minOf(lo, other.lo), maxOf(hi, other.hi))

    fun fit(vararg samples: DoubleArray?, ceiling: Double? = null): PlotRange {
        var low = 0.0
        var high = if (ceiling != null && ceiling >= 12) ceiling + 1 else 0.0
        for (values in samples) if (values != null) for (value in values) {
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
internal class NodeLevels(bands: List<Band>, form: ShelfForm, private val selected: Int, private val curve: DoubleArray?) {
    private val dots = bands.size > NUMBERED_BANDS
    val db = DoubleArray(bands.size)

    init {
        if (curve == null) {
            for (i in bands.indices) db[i] = bands[i].gainDb
        } else {
            val centres = if (dots) doubleArrayOf(bands.getOrNull(selected)?.freqHz ?: Dsp.FMIN)
                else DoubleArray(bands.size) { bands[it].freqHz }
            val exact = runCatching { Dsp.responseDb(bands, form, Dsp.FreqGrid(centres)) }.getOrNull()
            for (i in bands.indices) {
                if (dots && i != selected) continue // The curve already covers every dot in the range.
                val band = bands[i]
                db[i] = exact?.get(if (dots) 0 else i) ?: interpolate(band) { it }
                if (!band.enabled) {
                    val own = runCatching { Dsp.bandDb(band, form, Dsp.FreqGrid(doubleArrayOf(band.freqHz)))[0] }.getOrNull()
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
        val index = fraction(band.freqHz) * samples.lastIndex
        val j = index.toInt().coerceIn(0, samples.lastIndex - 1)
        val start = project(samples[j])
        return start + (project(samples[j + 1]) - start) * (index - j)
    }
}

internal class PlotMap(w: Float, h: Float, private val dpPx: Float, val range: PlotRange) {
    val left = 40 * dpPx
    val top = 14 * dpPx
    val right = (w - 14 * dpPx).coerceAtLeast(left + 1)
    val bottom = (h - 26 * dpPx).coerceAtLeast(top + 1)
    val dbPerPx = (range.hi - range.lo) / (bottom - top)

    fun x(f: Double) = (left + (right - left) * fraction(f)).toFloat()
    fun y(g: Double) = (top + (range.hi - g.coerceIn(range.lo, range.hi)) / dbPerPx).toFloat()
    fun f(x: Float) = Dsp.FMIN * exp(((x - left) / (right - left)).coerceIn(0f, 1f) * LOG_SPAN)
    fun g(y: Float) = range.hi - (y.coerceIn(top, bottom) - top) * dbPerPx

    fun trace(path: Path, values: DoubleArray, back: DoubleArray? = null, fill: Boolean = false) {
        val step = (right - left) / values.lastIndex
        path.reset()
        path.moveTo(left, y(values[0]))
        for (i in 1..values.lastIndex) path.lineTo(left + i * step, y(values[i]))
        if (back != null) {
            for (i in back.indices.reversed()) path.lineTo(left + i * step, y(back[i]))
        } else if (fill) {
            path.lineTo(right, y(0.0))
            path.lineTo(left, y(0.0))
        }
        if (fill || back != null) path.close()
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
        fun range(caps: DeviceCapabilities) = PlotRange(minOf(-12.0, caps.gainMinDb), maxOf(12.0, caps.gainMaxDb))
    }
}

internal fun DrawScope.drawAxes(map: PlotMap, c: Palette, measurer: TextMeasurer) {
    val style = Type.graph.copy(color = c.textDim)
    for (f in GRID_F) {
        val x = map.x(f)
        drawLine(c.grid, Offset(x, 0f), Offset(x, map.bottom + 6.dp.toPx()), 1.dp.toPx())
    }
    val (lo, hi) = map.range
    val every = if (hi - lo > 42) 12 else 6
    for (g in gridDb(lo, hi)) {
        val y = map.y(g)
        val zero = g == 0.0
        drawLine(if (zero) c.textMute else c.grid, Offset(map.left - 4.dp.toPx(), y),
            Offset(size.width, y), if (zero) 1.5.dp.toPx() else 1.dp.toPx())
        if (g.toInt() % every != 0) continue
        val label = if (zero) "0 dB" else if (g > 0) "+${g.toInt()}" else g.toInt().toString()
        val t = measurer.measure(label, style)
        drawText(t, topLeft = Offset(map.left - 8.dp.toPx() - t.size.width, y - t.size.height / 2f))
    }
    for ((f, label) in LABEL_F) {
        val t = measurer.measure(label, style)
        drawText(t, topLeft = Offset(map.x(f) - t.size.width / 2f, size.height - 8.dp.toPx() - t.firstBaseline))
    }
}
