package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.model.AppSession
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.delay

/**
 * The line under a slot name (owner 22.12.2026, sketch "Krzywa"). It ripples while the slot is read, takes the shape of the
 * slot's own EQ for a moment when it arrives and goes. If the slot holds the profile on screen it settles into the short
 * orange line that says so. One line for both, so they can never stand in each other's place.
 */
internal class SlotLine(held: Boolean) {
    /** 0 = no line and the name in the middle, 1 = the line is out and the name stands a little higher. */
    val shown = Animatable(if (held) 1f else 0f)
    /** From the ripple (0) to the EQ of the slot (1). */
    private val shape = Animatable(0f)
    /** From a drawing (0) to the orange line (1). */
    private val mark = Animatable(if (held) 1f else 0f)
    private var curve = FloatArray(POINTS)
    var rippling by mutableStateOf(false)
        private set
    private var arriving = false
    private val path = Path()

    suspend fun settle(loading: Boolean, held: Boolean, eq: () -> FloatArray?) {
        if (loading) {
            arriving = true
            rippling = true
            mark.snapTo(0f)
            shape.snapTo(0f)
            shown.animateTo(1f, tween(250, easing = EASE))
            return
        }
        if (arriving) {
            // Null: the read was interrupted, there is nothing to show yet.
            eq()?.let {
                curve = it
                shape.animateTo(1f, tween(340, easing = SPRINGY))
                delay(510)
            }
            arriving = false
        }
        if (held) {
            shown.animateTo(1f, tween(200, easing = EASE))
            mark.animateTo(1f, tween(300, easing = EASE))
        } else shown.animateTo(0f, tween(300, easing = EASE))
        rippling = false
        if (!held) mark.snapTo(0f)
    }

    fun DrawScope.draw(ripple: State<Float>?, color: Color, accent: Color, narrow: Boolean) {
        val out = shown.value
        if (out <= 0f) return
        val m = mark.value
        val s = shape.value
        val width = lerp((if (narrow) 16f else 30f) + (if (narrow) 2f else 10f) * s, if (narrow) 11f else 15f, m).dp.toPx()
        val y0 = size.height / 2 + 12.dp.toPx()
        val phase = ripple?.value ?: 0f
        path.rewind()
        for (i in 0 until POINTS) {
            val x = i / (POINTS - 1f)
            val wave = 2.1f * sin((x * 1.6f - phase) * 2 * PI).toFloat() * sin(PI * x).toFloat()
            val y = (wave * (1f - s.coerceAtMost(1f)) - curve[i] * s) * (1f - m)
            val at = Offset(size.width / 2 + (x - 0.5f) * width, y0 + y.dp.toPx())
            if (i == 0) path.moveTo(at.x, at.y) else path.lineTo(at.x, at.y)
        }
        drawPath(path, lerp(color, accent, m), alpha = out,
            style = Stroke(lerp(2f, 2.5f, m).dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private const val POINTS = 25
private const val HEIGHT = 4.5f
private val GRID = Dsp.FreqGrid(Dsp.logFreqs(POINTS))
private val EASE = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
private val SPRINGY = CubicBezierEasing(0.34f, 1.6f, 0.64f, 1f)

/** The response of [bands] as offsets in dp: 3 dB or more fills the height, so an ordinary EQ still has a shape this small. */
internal fun slotShape(bands: List<Band>, form: ShelfForm): FloatArray? = try {
    val db = Dsp.responseDb(bands, form, GRID)
    val top = maxOf(3.0, db.maxOf { abs(it) })
    FloatArray(POINTS) { (db[it] / top * HEIGHT).toFloat() }
} catch (_: IllegalArgumentException) { null }

@Composable
internal fun rememberSlotLine(epoch: Long, loading: Boolean, held: Boolean, eq: () -> FloatArray?): SlotLine {
    val line = remember(epoch) { SlotLine(held) }
    val shape = rememberUpdatedState(eq)
    LaunchedEffect(line, loading, held) { line.settle(loading, held) { shape.value() } }
    return line
}

/** The clock of the ripple. It runs only while a slot is on its way. */
@Composable
internal fun SlotLine.ripple(): State<Float>? = if (!rippling) null else
    rememberInfiniteTransition(label = "slot-ripple").animateFloat(0f, 1f,
        infiniteRepeatable(tween(740, easing = LinearEasing)), label = "slot-ripple")

/** The names of a DAC that was just plugged in come in one after another, from the slot that plays outwards. */
internal class SlotEntrance(private val at: Animatable<Float, *>, private val from: Int, private val total: Float,
                            private val step: Float) {
    private fun time(i: Int) = at.value * total - abs(i - from) * step
    fun alpha(i: Int) = (time(i) / 140f).coerceIn(0f, 1f)
    /** Offset in dp. */
    fun offset(i: Int) = -5f * (1f - EASE.transform((time(i) / 300f).coerceIn(0f, 1f)))
}

/** Neighbour pages stay composed. What greets the person waits until its page is on the screen. */
internal val LocalPageShown = compositionLocalOf { true }

@Composable
internal fun rememberSlotEntrance(epoch: Long, count: Int, playing: Int, device: AppSession): SlotEntrance {
    val step = if (count > 5) 30f else 90f
    val from = playing.coerceAtLeast(0)
    val total = 300f + step * maxOf(from, count - 1 - from)
    val at = remember(epoch) { Animatable(if (device.slotsSeen == epoch) 1f else 0f) }
    val shown = LocalPageShown.current
    LaunchedEffect(at, shown) {
        if (!shown) return@LaunchedEffect
        device.slotsSeen = epoch
        at.animateTo(1f, tween(total.toInt(), easing = LinearEasing))
    }
    return remember(at, from, total) { SlotEntrance(at, from, total, step) }
}
