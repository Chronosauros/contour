package io.github.chronosauros.contour.ui.tune

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Constraints
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.asString
import io.github.chronosauros.contour.ui.kit.FreqFeel
import io.github.chronosauros.contour.ui.kit.LiftGuard
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.LocalPagerLock
import io.github.chronosauros.contour.ui.kit.Scale
import io.github.chronosauros.contour.ui.kit.detectHorizontalDragWithEnds
import io.github.chronosauros.contour.ui.kit.edgeFill
import io.github.chronosauros.contour.ui.kit.holdsPager
import io.github.chronosauros.contour.ui.kit.placeFill
import io.github.chronosauros.contour.ui.kit.sliderSign
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink

/**
 * The new FREQ slider (owner 28.12.2026: "wygląda dokładnie tak samo jak ten stary, ale działa w inny sposób"): the bar of [RelSlider], but empty at its low end ([edgeFill], a tester's request) and over the part of the scale the graph is zoomed in on
 * ([GraphZoomState]), or over the whole scale while it is not. The drag is a [ZoomDrag]: the fill goes with the finger, and at an end of the bar the graph and the bar run on. Haptics, the lift-off guard and the accessibility actions
 * are those of [RelSlider].
 */
@Composable
internal fun LinkedSlider(value: Double, onChange: (Double) -> Unit, zoom: GraphZoomState, scale: Scale, enabled: Boolean, owner: Any?, modifier: Modifier = Modifier) {
    val haptics = LocalHaptics.current
    val pagerLock = LocalPagerLock.current
    val p = pal
    val v = rememberUpdatedState(value)
    val change = rememberUpdatedState(onChange)
    val shape = RoundedCornerShape(Radii.M)
    val description = stringResource(R.string.slider_description, Param.FREQ.label.asString())
    val sign = sliderSign()
    val hand = remember(zoom) { Hand() }
    // while the finger stays at an end of the bar
    LaunchedEffect(hand.running) {
        if (!hand.running) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) withFrameNanos { now ->
            val drag = hand.drag
            if (drag != null) {
                drag.run(zoom.open, (now - last) / 1e6)?.let { zoom.window = it }
                hand.show(scale, change.value, now / 1_000_000)
                if (!drag.runs(zoom.open)) hand.running = false
            }
            last = now
        }
    }
    Box(
        modifier
            .testTag("slider_freq")
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), scale.min.toFloat()..scale.max.toFloat())
                if (!enabled) disabled()
                setProgress { requested ->
                    if (!enabled || !requested.isFinite()) false else {
                        val next = scale.quantize(requested.toDouble().coerceIn(scale.min, scale.max))
                        if (next != v.value) change.value(next)
                        true
                    }
                }
            }
            .then(if (enabled) Modifier.holdsPager(pagerLock) else Modifier)
            .pointerInput(enabled, scale.min, scale.max, owner, sign, zoom) {
                hand.stop()
                zoom.hold(false) // a drag that was cut off by a new key ends here
                if (!enabled) return@pointerInput
                hand.feel = FreqFeel(haptics, scale)
                hand.guard = LiftGuard(density, Param.FREQ.name)
                detectHorizontalDragWithEnds(
                    onDown = { haptics.grab(); zoom.touch(v.value) },
                    onStart = { down ->
                        zoom.hold(true)
                        zoom.touch(v.value)
                        hand.drag = ZoomDrag(octaves(v.value), (size.width / density).toDouble(), zoom.lo)
                        hand.feel?.start(v.value)
                        hand.guard?.start(down.uptimeMillis, down.position, v.value)
                    },
                    onEnd = { up ->
                        val drag = hand.drag
                        if (up != null) hand.guard?.release(up)?.let { change.value(it); drag?.x = octaves(it) }
                        hand.stop()
                        if (drag != null) zoom.release(drag.x) else zoom.hold(false)
                    },
                ) { ch, dx ->
                    ch.consume()
                    val drag = hand.drag ?: return@detectHorizontalDragWithEnds
                    val at = if (sign < 0) size.width - ch.position.x else ch.position.x
                    drag.move(zoom.open, (sign * dx / density).toDouble(), ch.uptimeMillis - ch.previousUptimeMillis, (at / density).toDouble())
                    hand.position = ch.position
                    hand.show(scale, change.value, ch.uptimeMillis)
                    hand.running = drag.runs(zoom.open)
                }
            }
            .clip(shape)
            .background(p.track)
            .sink(shape),
    ) {
        Box(
            Modifier
                .layout { m, c ->
                    val h = c.maxHeight
                    val shown = edgeFill(c.maxWidth, zoom.fill(v.value))
                    // never narrower than it is tall, so its corners keep their shape: the part that does not show lies past the low end, where the track clips it
                    val w = maxOf(shown, minOf(h, c.maxWidth))
                    val pl = m.measure(Constraints.fixed(w, h))
                    layout(c.maxWidth, h) { if (shown > 0) placeFill(pl, shown - w) }
                }
                .lift(shape, Lift.RAISED)
                .background(p.fill, shape),
        )
    }
}

/** The finger on the slider, shared by its drag and by the run at an end of the bar. */
private class Hand {
    var drag: ZoomDrag? = null
    var feel: FreqFeel? = null
    var guard: LiftGuard<Double>? = null
    var position = Offset.Zero
    var running by mutableStateOf(false)

    fun show(scale: Scale, change: (Double) -> Unit, timeMs: Long) {
        val d = drag ?: return
        val next = scale.quantize(ZoomDrag.round(hertz(d.x)))
        if (next != guard?.lastValue) change(next)
        guard?.move(timeMs, position, next)
        // no haptics while the finger lifts ([LiftGuard.settling])
        if (guard?.settling(timeMs) != true) feel?.move(next, d.pastEnd, d.speedDp)
    }

    fun stop() {
        running = false
        drag = null
    }
}
