package io.github.chronosauros.contour.ui.library

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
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

private val ICON = 20.dp
/** The icon's top inside its pill: its middle 10 dp above the row's middle, as before 14.12.2026. */
private val ICON_TOP = ROW_H / 2 - 10.dp - ICON / 2 - PILL_INSET
/** The label's top inside its pill: 5 dp under the row's middle. */
private val LABEL_TOP = ROW_H / 2 + 5.dp - PILL_INSET
/** The spring a pill pops in and out with (variant C of contour-refs/releases/1.9.9/icons-sketch): a small overshoot, about 0.3 s. */
private val POP = spring<Float>(dampingRatio = 0.65f, stiffness = 1000f)

/** One delete pill on either edge. A closed strip must never intercept row taps. */
@Composable
internal fun ActionsLayer(
    offset: () -> Float,
    enabled: Boolean,
    name: String,
    onRun: () -> Unit,
    modifier: Modifier = Modifier,
    mirrored: Boolean = false,
    /** The swipe hint is running: the pill at the edge stands popped in, so the hint's 20 dp hop shows its edge as the old hint showed the icons. */
    peek: () -> Boolean = { false },
) {
    val c = pal
    val density = LocalDensity.current
    val slot = with(density) { ACTION_WIDTH.toPx() }
    val inset = with(density) { PILL_INSET.roundToPx() }
    val pop = remember { Animatable(0f) }
    LaunchedEffect(slot) {
        snapshotFlow { -offset() >= (slot - inset) / 2 || peek() }.distinctUntilChanged().collectLatest { shown ->
            pop.animateTo(if (shown) 1f else 0f, POP)
        }
    }
    val label = stringResource(R.string.library_action_delete_description)
    Layout(
        modifier = modifier,
        content = {
            Box(
                Modifier
                    .graphicsLayer {
                        alpha = pop.value.coerceIn(0f, 1f)
                        scaleX = 0.8f + 0.2f * pop.value
                        scaleY = scaleX
                    }
                    .clip(PILL)
                    .drawBehind { drawRect(c.text) }
                    .then(if (enabled) Modifier.clickable(onClick = onRun) else Modifier)
                    .semantics { if (enabled) contentDescription = label else hideFromAccessibility() }
                    .testTag("row_${name}_delete"),
            ) {
                Icon(Icons.Outlined.Delete, contentDescription = null, tint = c.bg,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = ICON_TOP).size(ICON))
                Text(
                    stringResource(R.string.library_action_delete),
                    style = Type.segment,
                    color = c.bg,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = LABEL_TOP).wrapContentWidth(unbounded = true),
                )
            }
        },
    ) { measurables, cs ->
        val width = maxOf(slot, -offset()).roundToInt() - inset
        val pill = measurables.single().measure(Constraints.fixed(width, (cs.maxHeight - 2 * inset).coerceAtLeast(0)))
        layout(cs.maxWidth, cs.maxHeight) {
            pill.placeRelative(if (mirrored) 0 else cs.maxWidth - width, inset)
        }
    }
}
