package io.github.chronosauros.contour.ui.tune

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.core.Band
import kotlinx.coroutines.flow.first

/**
 * When the buttons of [EffectIsland] let the graph show through (owner 29.12.2026): a finger is moving a band - on the graph, with a pinch or on a slider - and the
 * curve or a node is under them. From the first moment that is so until the finger lifts, so they do not flicker at the edge. Without a finger they cover the graph.
 */
@Stable
internal class IslandFade {
    /** The field of the buttons on the graph, in its pixels; null = no buttons. */
    var field by mutableStateOf<Rect?>(null)
    var through by mutableStateOf(false)
        private set
    private var before by mutableStateOf<List<Band>?>(null)

    fun down(bands: List<Band>?) { if (before == null) before = bands }

    fun up() {
        before = null
        through = false
    }

    /** The finger on the screen has moved a band: the same bands, another frequency, gain or Q. A band added, removed or switched off is not a move. */
    fun moves(bands: List<Band>): Boolean {
        val from = before ?: return false
        return from !== bands && from.size == bands.size && from.indices.all { from[it].id == bands[it].id } &&
            from.indices.any { from[it].freqHz != bands[it].freqHz || from[it].gainDb != bands[it].gainDb || from[it].q != bands[it].q }
    }

    fun show() { if (before != null) through = true }
}

/** Watches the graph as it is drawn - its range glides and its scale zooms - while a finger moves a band of it. */
@Composable
internal fun WatchIsland(fade: IslandFade, bands: List<Band>, selected: Int, curve: DoubleArray?, levels: NodeLevels, map: (Float) -> PlotMap?) {
    val density = LocalDensity.current
    val moves = !fade.through && fade.field != null && fade.moves(bands)
    val now: State<() -> Boolean> = rememberUpdatedState {
        val field = fade.field
        val plot = map(density.density)
        field != null && plot != null && with(density) {
            curve != null && plot.meets(curve, field, 1.5.dp.toPx()) || plot.positions(bands, levels).withIndex().any { (i, node) ->
                val r = if (bands.size > NUMBERED_BANDS && i != selected) NODE_RADIUS / 4 else NODE_RADIUS
                val x = node.x - node.x.coerceIn(field.left, field.right)
                val y = node.y - node.y.coerceIn(field.top, field.bottom)
                x * x + y * y < r.toPx() * r.toPx()
            }
        }
    }
    LaunchedEffect(fade, moves) {
        if (!moves) return@LaunchedEffect
        snapshotFlow { now.value() }.first { it }
        fade.show()
    }
}
