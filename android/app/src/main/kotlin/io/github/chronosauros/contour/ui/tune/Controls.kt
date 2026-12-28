package io.github.chronosauros.contour.ui.tune

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.asString
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.kit.LiftGuard
import io.github.chronosauros.contour.ui.kit.MIRROR_VALUE_SLIDERS
import io.github.chronosauros.contour.ui.kit.edgeFill
import io.github.chronosauros.contour.ui.kit.placeFill
import io.github.chronosauros.contour.ui.kit.sliderFill
import io.github.chronosauros.contour.ui.kit.sliderSign
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.LocalPagerLock
import io.github.chronosauros.contour.ui.kit.QFeel
import io.github.chronosauros.contour.ui.kit.Scale
import io.github.chronosauros.contour.ui.kit.FreqFeel
import io.github.chronosauros.contour.ui.kit.GainFeel
import io.github.chronosauros.contour.ui.kit.detectHorizontalDragWithEnds
import io.github.chronosauros.contour.ui.kit.holdsPager
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

private const val SPEED_FINE = 0.25f // dp per ms
private const val SPEED_FAST = 1.8f

/** PREAMP's speed ramp: 0 at or below [SPEED_FINE], 1 at or above [SPEED_FAST], smooth between. */
internal fun speedRamp(speedDp: Float): Float {
    val t = ((speedDp - SPEED_FINE) / (SPEED_FAST - SPEED_FINE)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

/** From [a] at [s] = 0 to [b] at 1, evenly in ratio: each step of speed multiplies the gain by the same amount. */
internal fun ratioLerp(a: Float, b: Float, s: Float): Float = a * (b / a).pow(s)

/**
 * FREQ / GAIN / Q drag, ported from EQ Sweep's Bands table (owner 03.10: refined further there). The value moves
 * a fixed amount per dp of finger travel, whatever the slider's width - an octave per 60 dp (FREQ), 1 dB per
 * 10 dp (GAIN), a factor of 2 per 80 dp (Q) - times a multiplier by smoothed finger speed: a slow finger (at or
 * below 0.25 dp/ms) gets 0.1 (0.1 dB per 10 dp; FREQ at most [Scale.fineMax] Hz a dp, so the top octave stays
 * adjustable), easing gently into 1.25 at a normal 0.6 dp/ms (-10 to +10 dB in about 160 dp) and 1.5 at a quick
 * 1.2 dp/ms. Replaces 26.09's fill-relative gain (0.1 - 2.2 of the track over 0.25 - 1.8 dp/ms).
 */
internal class BandDrag(private val param: Param, initial: Double, private val scale: Scale = param.scale!!) {
    private var raw = initial
    private var speed = 0f

    /** The smoothed finger speed in dp per ms; [io.github.chronosauros.contour.ui.kit.GainFeel] takes it (owner 14.11.2026). */
    val speedDp: Float get() = speed

    /** The last [move] pushed past an end of the scale. */
    var pastEnd = false
        private set

    val value: Double get() = scale.quantize(raw)

    fun move(dxDp: Float, dtMs: Long): Double {
        speed = 0.6f * speed + 0.4f * (abs(dxDp) / dtMs.coerceAtLeast(1L))
        val slow = scale.fineMax?.takeIf { param == Param.FREQ }
            ?.let { minOf(SLOW, it * 60.0 / (raw * ln(2.0))) } ?: SLOW
        val gain = if (speed <= 0.6f) {
            blend(slow, 1.25, ((speed - 0.25f) / (0.6f - 0.25f)).coerceIn(0f, 1f).pow(1.15f))
        } else {
            blend(1.25, 1.5, (speed - 0.6f) / (1.2f - 0.6f))
        }
        val dx = dxDp * gain
        val next = when (param) {
            Param.FREQ -> raw * 2.0.pow(dx / 60.0)
            Param.GAIN -> raw + dx / 10.0
            Param.Q -> raw * 2.0.pow(dx / 80.0)
            Param.PREAMP -> error("PREAMP has its own drag")
        }
        pastEnd = next < scale.min || next > scale.max
        raw = next.coerceIn(scale.min, scale.max)
        return value
    }

    private fun blend(from: Double, to: Double, progress: Float): Double {
        val t = progress.coerceIn(0f, 1f).toDouble()
        return from + (to - from) * t * t * (3 - 2 * t)
    }

    private companion object {
        const val SLOW = 0.1
    }
}

/**
 * A tall horizontal slider with RELATIVE drag: touch-down never moves the value, the drag moves it by the
 * distance moved, scaled by finger speed ([BandDrag]). The value is the light fill in a pressed-in track;
 * at the minimum the fill is a square nub, on FREQ nothing ([edgeFill]: its scale has the whole track). Quantized; haptics: GAIN by [GainFeel], FREQ by [FreqFeel], Q by [QFeel] (owner 14.11.2026, haptics design).
 * Lifting the finger off a value keeps that value ([LiftGuard]). Horizontal drags inside it never reach the pager.
 *
 * [scale] is the connected DAC's range: the drag stops at its ends and ticks at its marks (1.6.5 dragged on the default scale whatever the DAC, so GAIN
 * stopped at +-10 dB on a DAC that takes -24..+12, and a value beyond +-10 jumped to it at the first touch). [owner] names what the value belongs to
 * (the band): when it changes under a finger - another finger picked another band - the drag in progress ends instead of writing into the new one.
 */
@Composable
fun RelSlider(param: Param, value: Double, onChange: (Double) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, scale: Scale = param.scale!!, owner: Any? = null, gainStep: Double? = null) {
    val haptics = LocalHaptics.current
    val pagerLock = LocalPagerLock.current
    val p = pal
    val v = rememberUpdatedState(value)
    val change = rememberUpdatedState(onChange)
    val shape = RoundedCornerShape(Radii.M)
    val description = stringResource(R.string.slider_description, param.label.asString())
    // -1 on a right-to-left phone: the slider is mirrored there, a finger moving left raises the value ([io.github.chronosauros.contour.ui.kit.MIRROR_VALUE_SLIDERS])
    val sign = sliderSign()
    // FREQ: a line at each label between the ends, 100, 1K and 10K (owner 28.12.2026)
    val marks = remember(param, scale) { if (param == Param.FREQ) scale.innerLabels() else emptyList() }
    val fillEnd = remember { Path() }
    Box(
        modifier
            .testTag("slider_${param.name.lowercase()}")
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), scale.min.toFloat()..scale.max.toFloat())
                if (!enabled) disabled()
                setProgress { requested ->
                    if (!enabled || !requested.isFinite()) false else {
                        val next = scale.quantize(requested.toDouble().coerceIn(scale.min, scale.max))
                        if (next != value) onChange(next)
                        true
                    }
                }
            }
            .then(if (enabled) Modifier.holdsPager(pagerLock) else Modifier)
            .pointerInput(param, enabled, scale.min, scale.max, owner, sign, gainStep) {
                if (!enabled) return@pointerInput
                val guard = LiftGuard<Double>(density, param.name)
                var drag = BandDrag(param, v.value, scale)
                // Drag haptics by parameter: [GainFeel], [FreqFeel], [QFeel] (rounds 1, 2 and 4 of the haptics design, 14.11.2026).
                val gainFeel = if (param == Param.GAIN) GainFeel(haptics, scale) else null
                val freqFeel = if (param == Param.FREQ) FreqFeel(haptics, scale) else null
                val qFeel = if (param == Param.Q) QFeel(haptics, scale) else null
                detectHorizontalDragWithEnds(
                    onDown = { if (gainFeel != null || freqFeel != null || qFeel != null) haptics.grab() },
                    onStart = { down ->
                        drag = BandDrag(param, v.value, scale)
                        gainFeel?.start(v.value)
                        freqFeel?.start(v.value)
                        qFeel?.start(v.value)
                        guard.start(down.uptimeMillis, down.position, v.value)
                    },
                    onEnd = { up -> if (up != null) guard.release(up)?.let { change.value(it) } },
                ) { ch, dx ->
                    ch.consume()
                    val next = drag.move(sign * dx / density, ch.uptimeMillis - ch.previousUptimeMillis).onGainGrid(gainStep)
                    if (next != guard.lastValue) change.value(next)
                    guard.move(ch.uptimeMillis, ch.position, next)
                    // no haptics while the finger lifts ([LiftGuard.settling])
                    if (!guard.settling(ch.uptimeMillis)) {
                        gainFeel?.move(next, drag.pastEnd, drag.speedDp)
                        freqFeel?.move(next, drag.pastEnd, drag.speedDp)
                        qFeel?.move(next, drag.pastEnd, drag.speedDp)
                    }
                }
            }
            .clip(shape)
            .background(p.track)
            .sink(shape)
            .drawBehind { marks.forEach { drawMark(it, p.textDim, 0.28f) } },
    ) {
        Box(
            Modifier
                .layout { m, c ->
                    val h = c.maxHeight
                    val pos = scale.toPos(v.value)
                    val shown = if (param == Param.FREQ) edgeFill(c.maxWidth, pos) else sliderFill(h, c.maxWidth, pos)
                    // never narrower than a nub, so its corners keep their shape: the part that does not show lies past the low end, where the track clips it
                    val w = maxOf(shown, minOf(h, c.maxWidth))
                    val pl = m.measure(Constraints.fixed(w, h))
                    // the fill starts at the slider's low end whatever the layout direction ([placeFill])
                    layout(c.maxWidth, h) { placeFill(pl, shown - w) }
                }
                .lift(shape, Lift.RAISED)
                .background(p.fill, shape),
        )
        // the same lines where the fill covers them, in a colour that shows on it, cut to the fill's rounded end
        if (marks.isNotEmpty()) Box(
            Modifier.matchParentSize().drawBehind {
                val shown = edgeFill(size.width.toInt(), scale.toPos(v.value)).toFloat()
                val from = shown - maxOf(shown, minOf(size.height, size.width))
                val mirrored = MIRROR_VALUE_SLIDERS && layoutDirection == LayoutDirection.Rtl
                val r = CornerRadius(Radii.M.toPx())
                fillEnd.reset()
                fillEnd.addRoundRect(
                    if (mirrored) RoundRect(size.width - shown, 0f, size.width - from, size.height, r)
                    else RoundRect(from, 0f, shown, size.height, r),
                )
                clipPath(fillEnd) { marks.forEach { drawMark(it, p.surface, 0.24f) } }
            },
        )
    }
}

/** One faint line down the whole slider at [pos] of its scale, on the side the scale starts from. */
private fun DrawScope.drawMark(pos: Float, color: Color, alpha: Float) {
    val x = size.width * if (MIRROR_VALUE_SLIDERS && layoutDirection == LayoutDirection.Rtl) 1f - pos else pos
    drawLine(color, Offset(x, 0f), Offset(x, size.height), 1.5.dp.toPx(), alpha = alpha)
}
