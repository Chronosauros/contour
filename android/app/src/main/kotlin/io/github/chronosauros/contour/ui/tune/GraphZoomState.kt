package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.model.AppModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

private const val GLIDE_MS = 420
private const val OPEN_MS = 240
private const val CLOSE_MS = 520
/** The graph waits this long after the finger, so three short nudges in a row are one look at the open part. */
private const val CLOSE_AFTER_MS = 1000L
private val EASING = CubicBezierEasing(0.65f, 0f, 0.35f, 1f)

/**
 * What the graph is zoomed in on, shared with the new FREQ slider. [auto]: GRAPH ZOOM on AUTO, the window stays around the frequency by itself; with it off the scale
 * stays flat. [lowestHz]: the lowest frequency of the DAC, which may be under the graph's 20 Hz.
 */
@Stable
internal class GraphZoomState(lowestHz: Double, hz: Double, val auto: Boolean, returns: Boolean) {
    val lo = octaves(minOf(lowestHz, Dsp.FMIN))
    var window by mutableStateOf(ZoomWindow.around(octaves(hz), lo = lo))
    /** 0 = the whole flat scale, 1 = zoomed in. */
    var amount by mutableFloatStateOf(if (auto && !returns) 1f else 0f)
        private set

    /** A finger has a node or the slider: nothing glides under it. */
    var held by mutableStateOf(false)
        private set
    private var pokes by mutableIntStateOf(0)

    /** Go back to the whole scale after the finger (KEEP ZOOM AFTER DRAG off). */
    var returns by mutableStateOf(returns)

    val axis: FreqAxis by derivedStateOf { FreqAxis.zoomed(window, amount) }

    /** What the slider covers for a drag that goes on now: the window, or null for the whole scale. */
    val open: ZoomWindow? get() = if (auto) window else null

    /** Where [hz] is on the slider, 0..1. */
    fun fill(hz: Double): Float {
        val x = octaves(hz)
        val flat = (x - lo) / (OCTAVES - lo)
        return (flat + (window.onSlider(x, lo).coerceIn(0.0, 1.0) - flat) * amount).toFloat().coerceIn(0f, 1f)
    }

    fun hold(on: Boolean) { held = on }

    /** The slider is touched at [hz]: with [returns] the graph opens around it now. */
    fun touch(hz: Double) {
        if (!auto) return
        if (returns && amount == 0f) window = ZoomWindow.around(octaves(hz), lo = lo)
        pokes++
    }

    /** The old slider moved the value: the window stands while it is well inside, and goes along near an end. */
    fun follow(hz: Double) {
        if (!auto) return
        touch(hz)
        val x = octaves(hz)
        val w = window
        val edge = 0.16 * w.width
        window = when {
            x > w.to - edge -> ZoomWindow.inside(x + edge - w.width, w.width, lo)
            x < w.from + edge -> ZoomWindow.inside(x - edge, w.width, lo)
            else -> return
        }.let { moved -> ZoomWindow.widthAt(x).let { wide -> ZoomWindow.inside(moved.from + (moved.width - wide) * 0.05 * 0.5, moved.width + (wide - moved.width) * 0.05, lo) } }
    }

    /** The end of a drag of the new slider at [x]. The window brings the value back to the middle when it stands near an end. */
    private var homeFor by mutableStateOf<Double?>(null)
    fun release(x: Double) {
        held = false
        val p = window.onSlider(x, lo)
        homeFor = if (auto && p !in 0.15..0.85) x else null
    }

    private suspend fun glide(to: ZoomWindow) {
        val a = window
        if (Math.abs(a.from - to.from) + Math.abs(a.width - to.width) < 1e-6) return
        animate(0f, 1f, animationSpec = tween(GLIDE_MS, easing = EASING)) { t, _ -> window = if (t >= 1f) to else ZoomWindow(a.from + (to.from - a.from) * t, a.width + (to.width - a.width) * t) }
    }

    /** Runs until cancelled. [frequency] reads the selected band's id and frequency. */
    suspend fun run(frequency: () -> Pair<String, Double>?) {
        snapshotFlow { Triple(held, frequency(), homeFor) }.collectLatest { (held, now, home) ->
            if (held || now == null) return@collectLatest
            val x = octaves(now.second)
            val p = window.onSlider(x, lo)
            if (auto && (home != null || p !in 0.1..0.9)) glide(ZoomWindow.around(x, lo = lo))
            homeFor = null
        }
    }

    suspend fun runReturns() = snapshotFlow { Triple(returns, pokes, held) }.collectLatest { (returns, pokes, held) ->
        if (!auto) return@collectLatest
        if (!returns) { if (amount < 1f) animate(amount, 1f, animationSpec = tween(OPEN_MS)) { v, _ -> amount = v }; return@collectLatest }
        if (pokes > 0 && amount < 1f) animate(amount, 1f, animationSpec = tween(OPEN_MS)) { v, _ -> amount = v }
        if (held) return@collectLatest
        delay(CLOSE_AFTER_MS)
        animate(amount, 0f, animationSpec = tween(CLOSE_MS, easing = EASING)) { v, _ -> amount = v }
    }
}

/** The [GraphZoomState] of Tune, or null with GRAPH ZOOM off and the old slider. */
@Composable
internal fun rememberGraphZoom(model: AppModel, auto: Boolean, linked: Boolean, returns: Boolean): GraphZoomState? {
    if (!auto && !linked) return null
    fun band() = model.current?.bands?.getOrNull(model.selectedBand)
    val lowest = model.protocol.caps.freqMinHz
    val state = remember(lowest, auto) { GraphZoomState(lowest, band()?.freqHz ?: 1000.0, auto, returns) }
    state.returns = returns
    LaunchedEffect(state) { state.run { band()?.let { it.id to it.freqHz } } }
    LaunchedEffect(state) { state.runReturns() }
    return state
}
