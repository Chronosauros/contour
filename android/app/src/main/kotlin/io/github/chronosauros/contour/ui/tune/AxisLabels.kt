package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.ui.Palette
import io.github.chronosauros.contour.ui.Type
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs

/** A frequency under the graph. [always]: on the flat scale too; the others come where the scale is stretched. */
internal class AxisLabel(val hz: Double, val text: String, val always: Boolean)

/**
 * In the order they get their place. On the flat scale 2K and 5K stand between 1K and 10K (u/dla8 on Reddit, 15.11.2026: "it feels so cramped"; owner's pick
 * 25.11.2026 of three: 1.8.0's 100 / 1K / 10K, + 2K and 5K, + 2K / 4K / 6K): they sit on grid lines that are already there, so the node and slider haptics
 * tick on them. 20K names the edge of the grey strip (owner 28.12.2026), so only the graph with the strip has it ([PLAIN_LABELS]).
 */
internal val LABELS = listOf(10_000 to "10K", 1000 to "1K", 100 to "100", 20_000 to "20K", 5000 to "5K", 2000 to "2K").map { (f, t) -> AxisLabel(f.toDouble(), t, true) } +
    listOf(
        50 to "50", 200 to "200", 500 to "500", 20 to "20", 15_000 to "15K", 12_000 to "12K", 8000 to "8K", 3000 to "3K", 4000 to "4K", 6000 to "6K", 7000 to "7K",
        30 to "30", 1500 to "1.5K", 700 to "700", 70 to "70", 150 to "150", 400 to "400", 300 to "300",
    ).map { (f, t) -> AxisLabel(f.toDouble(), t, false) }

/** The labels of the flat scale without the strip: the ADD sheet's curve. */
internal val PLAIN_LABELS = FloatArray(LABELS.size) { if (LABELS[it].always && LABELS[it].hz < 20_000) 1f else 0f }

/**
 * Which of [LABELS] fit on [axis], drawn [width] wide with half the text widths [half], as bits: each needs room beside the ones before it, the extra ones a stretched scale too.
 * A label that is there ([last]) stays a little longer than it takes to come, so a finger resting at the limit does not make it blink. [dp] is one dp in px.
 */
internal fun labelsThatFit(axis: FreqAxis, width: Float, half: FloatArray, dp: Float, last: Long): Long {
    var shown = 0L
    for ((i, label) in LABELS.withIndex()) {
        val there = last shr i and 1L != 0L
        if (!label.always && axis.stretch(label.hz) < if (there) 1.25f else 1.4f) continue
        val x = width * axis.position(label.hz)
        val gap = (if (there) 5 else 7) * dp
        if ((0 until i).none { shown shr it and 1L != 0L && abs(x - width * axis.position(LABELS[it].hz)) < half[i] + half[it] + gap }) shown = shown or (1L shl i)
    }
    return shown
}

private const val FADE_MS = 160

/**
 * How strongly each of [LABELS] shows on a graph [widthPx] wide with the grey strip. Which ones show follows the scale; one that comes or goes fades, on its own time, as names on a
 * map do. At rest a label is there or it is not.
 */
@Composable
internal fun labelAlphas(axis: State<() -> FreqAxis>, widthPx: Int, measurer: TextMeasurer): State<FloatArray> {
    val dp = LocalDensity.current.density
    val half = remember(measurer, dp) { FloatArray(LABELS.size) { measurer.measure(LABELS[it].text, Type.graph).size.width / 2f } }
    val width = widthPx - (PlotMap.LEFT + PlotMap.RIGHT).value * dp
    fun strengths(shown: Long) = FloatArray(LABELS.size) { if (shown shr it and 1L != 0L) 1f else 0f }
    var shown by remember { mutableLongStateOf(0L) }
    val alphas = remember { mutableStateOf(strengths(0L)) }
    LaunchedEffect(half, width) {
        if (width <= 0f) return@LaunchedEffect
        shown = labelsThatFit(axis.value(), width, half, dp, shown)
        alphas.value = strengths(shown)
        snapshotFlow { labelsThatFit(axis.value(), width, half, dp, shown) }.collectLatest { fits ->
            shown = fits
            val from = alphas.value
            val to = strengths(fits)
            if (!from.contentEquals(to)) animate(0f, 1f, animationSpec = tween(FADE_MS, easing = LinearEasing)) { t, _ ->
                alphas.value = FloatArray(LABELS.size) { from[it] + (to[it] - from[it]) * t }
            }
        }
    }
    return alphas
}

/** The frequency labels of the graph, each as strong as [alphas] says. */
internal fun DrawScope.drawLabels(map: PlotMap, alphas: FloatArray, c: Palette, measurer: TextMeasurer) {
    for ((i, label) in LABELS.withIndex()) {
        if (alphas[i] <= 0.01f) continue
        val t = measurer.measure(label.text, Type.graph)
        drawText(t, color = c.textDim, alpha = alphas[i], topLeft = Offset(map.x(label.hz) - t.size.width / 2f, map.labelsY - t.firstBaseline))
    }
}
