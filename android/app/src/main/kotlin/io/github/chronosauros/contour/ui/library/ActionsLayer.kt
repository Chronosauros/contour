package io.github.chronosauros.contour.ui.library

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.pal
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

internal val ACTION_WIDTH = 96.dp
/** The pills behind a row stand this far inside its top and bottom edge. */
private val PILL_INSET = 6.dp
private val PILL = RoundedCornerShape(Radii.L)

/** A button behind a swipe: [labelRes] under its icon, [descriptionRes] its accessibility action. */
internal class RowAction(@StringRes val labelRes: Int, val tag: String, val icon: ImageVector, @StringRes val descriptionRes: Int)

internal fun RowButton.appearance() = when (this) {
    RowButton.ARCHIVE -> RowAction(R.string.library_action_archive, "archive", Icons.Outlined.Archive, R.string.library_action_archive_description)
    RowButton.DELETE -> RowAction(R.string.library_action_delete, "delete", Icons.Outlined.Delete, R.string.library_action_delete_description)
    RowButton.SAVE -> RowAction(R.string.library_action_save, "overwrite_sent", Icons.Outlined.Save, R.string.library_action_save_description)
    RowButton.RESTORE -> RowAction(R.string.library_action_restore, "restore_sent", Icons.Outlined.Restore, R.string.library_action_restore_description)
    RowButton.UNARCHIVE -> RowAction(R.string.library_action_unarchive, "restore", Icons.Outlined.Unarchive, R.string.library_action_unarchive_description)
    RowButton.SAVE_ALL -> RowAction(R.string.library_action_save_all, "sync", Icons.Rounded.Sync, R.string.library_action_save_all_description)
}

private val ICON = 20.dp
/** The icon's top inside its pill: its middle 10 dp above the row's middle, as before 14.12.2026. */
private val ICON_TOP = ROW_H / 2 - 10.dp - ICON / 2 - PILL_INSET
/** The label's top inside its pill: 5 dp under the row's middle. */
private val LABEL_TOP = ROW_H / 2 + 5.dp - PILL_INSET
/** The spring a pill pops in and out with (variant C of contour-refs/releases/1.9.9/icons-sketch): a small overshoot, about 0.3 s. */
private val POP = spring<Float>(dampingRatio = 0.65f, stiffness = 1000f)

/**
 * The row's actions behind the sliding content. Since 1.9.9 (owner 14.12.2026, variant C "po kolei"; before, the icons flew in from the row's side
 * gap, which the Library has not had since variant D of 16.11.2026): each pill stands in its final place at the row's edge, under the row, with its
 * icon above its label in its own colours, and pops in - fades in and grows from 0.8 to 1 on the [POP] spring - when the row's edge passes its
 * middle, the edge one first; sliding back pops them out the other way. Dragged past the open strip the pills widen with what is revealed, and
 * past the full-action point the first one takes the whole width while the others fade. [offset] is how far the row has slid away from this strip
 * (negative = revealed). [mirrored] is the strip on the left edge: the same layout flipped. [live] says whether the actions would change anything:
 * null = always (ARCHIVE / DELETE), true = they would, false = they would not (the whole strip fades). The pills stand [PILL_INSET] inside the
 * row's top and bottom edge.
 */
@Composable
internal fun ActionsLayer(
    actions: List<RowButton>,
    offset: () -> Float,
    arm: () -> Float,
    enabled: Boolean,
    name: String,
    onRun: (RowButton) -> Unit,
    modifier: Modifier = Modifier,
    mirrored: Boolean = false,
    live: Boolean? = null,
    /** The swipe hint is running: the pill at the edge stands popped in, so the hint's 20 dp hop shows its edge as the old hint showed the icons. */
    peek: () -> Boolean = { false },
) {
    val c = pal
    val density = LocalDensity.current
    val n = actions.size
    val g = remember(density, n) { Geo(density, n) }
    val fade = if (live == false) 0.35f else 1f
    val vInset = with(density) { PILL_INSET.roundToPx() }
    // one pop per pill: 1 once the row's edge has passed the pill's middle, back to 0 when it slides back over it
    val pops = remember(n) { List(n) { Animatable(0f) } }
    pops.forEachIndexed { i, pop ->
        LaunchedEffect(pop, g) {
            snapshotFlow { g.revealed(offset()) >= g.popAt(i) || (i == n - 1 && peek()) }.distinctUntilChanged().collectLatest { shown ->
                pop.animateTo(if (shown) 1f else 0f, POP)
            }
        }
    }
    Layout(
        modifier = modifier,
        content = {
            actions.forEachIndexed { i, button ->
                val a = remember(button) { button.appearance() }
                val bg = if (i == n - 1) c.text else c.surface2
                val fg = if (i == n - 1) c.bg else c.text
                val label = stringResource(a.descriptionRes)
                Box(
                    Modifier
                        .graphicsLayer {
                            val p = pops[i].value
                            alpha = p.coerceIn(0f, 1f) * g.rest(i, arm()) * fade
                            scaleX = 0.8f + 0.2f * p
                            scaleY = scaleX
                        }
                        .clip(PILL)
                        .drawBehind { drawRect(bg) }
                        // Only an open strip's pills take touches. Since 1.9.9 the pills stand at full size under a closed row too, and a
                        // disabled clickable still swallows the down and the up, so a tap over a hidden pill never reached the row: about half
                        // of every row ignored taps (1.9.9-1.9.11, Discord 16.12.2026).
                        .then(if (enabled) Modifier.clickable { onRun(button) } else Modifier)
                        // Closed strip: no node for a screen reader - the row offers the same actions itself (customActions) - instead of an
                        // unnamed, disabled button at each edge (Google Play pre-launch report 1.8.3: "This item may not have a label readable by
                        // screen readers"); open strip: the button with the action's name.
                        .semantics { if (enabled) contentDescription = label else hideFromAccessibility() }
                        .testTag("row_${name}_${a.tag}"),
                ) {
                    Icon(a.icon, contentDescription = null, tint = fg, modifier = Modifier.align(Alignment.TopCenter).padding(top = ICON_TOP).size(ICON))
                    // a pill narrower than its label (the fading ones of an armed strip) cuts it at its edges instead of wrapping it
                    Text(
                        stringResource(a.labelRes),
                        style = Type.segment,
                        color = fg,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = LABEL_TOP).wrapContentWidth(unbounded = true),
                    )
                }
            }
        },
    ) { measurables, cs ->
        val w = cs.maxWidth
        val h = cs.maxHeight
        val o = offset()
        val ar = arm()
        val pills = (0 until n).map { i ->
            measurables[i].measure(Constraints.fixed(g.pillWidth(i, o, ar).roundToInt().coerceAtLeast(0), (h - 2 * vInset).coerceAtLeast(0)))
        }
        layout(w, h) {
            // laid out as for the right edge, then flipped for the left one; placed relative, so on a right-to-left phone the whole layer
            // mirrors with the row (the end strip at the left edge, the start strip at the right)
            for (i in 0 until n) {
                val left = g.pillLeft(i, w, o, ar)
                pills[i].placeRelative((if (mirrored) w - (left + pills[i].width) else left).roundToInt(), vInset)
            }
        }
    }
}

/** The geometry of [ActionsLayer]: where the pills stand, from the row's offset and the full-action arm. The row has no resting gap: nothing shows at rest. */
private class Geo(d: Density, val n: Int) {
    private val slot = with(d) { ACTION_WIDTH.toPx() }
    private val open = slot * n
    private val inset = with(d) { PILL_INSET.toPx() }

    /** How much of the strip the row has uncovered. */
    fun revealed(o: Float) = -o.coerceAtMost(0f)

    /** The width the pills are laid out across: the open strip while the row covers part of it, then what is revealed. */
    private fun span(o: Float) = maxOf(revealed(o), open)

    /** The revealed width at which pill [i] pops in: the row's edge at the pill's middle, so the pill at the screen edge comes first. */
    fun popAt(i: Int) = open - slot * i - (inset + (slot - inset) / 2)

    /** Past the full-action point only the first pill stays. */
    fun rest(i: Int, ar: Float) = if (i == 0) 1f else 1f - ar

    private fun slotWidth(i: Int, o: Float, ar: Float): Float {
        val r = span(o)
        if (n == 1) return r
        val first = r / n + (r - r / n) * ar
        return if (i == 0) first else (r - first) / (n - 1)
    }

    fun pillLeft(i: Int, w: Int, o: Float, ar: Float): Float {
        var x = w - span(o)
        for (k in 0 until i) x += slotWidth(k, o, ar)
        return x + inset
    }

    fun pillWidth(i: Int, o: Float, ar: Float) = slotWidth(i, o, ar) - inset
}
