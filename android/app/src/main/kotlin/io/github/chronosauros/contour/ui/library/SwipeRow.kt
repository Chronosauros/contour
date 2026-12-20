package io.github.chronosauros.contour.ui.library

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.ProfileHit
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.SwipeFeel
import io.github.chronosauros.contour.ui.kit.layoutSign
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.rememberShadowSteps
import io.github.chronosauros.contour.ui.steppedShadow
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** How far past a settled-open strip a drag must go before it fires the strip's first action. */
private val FULL_MARGIN = 24.dp

/**
 * Gestures on a single row. The open strip and the side caught mid-slide are distinct.
 * [surface] is the row's own colour (opaque: the strips lie under it); [shape] its corners in the block.
 */
@Composable
internal fun SwipeRow(
    modifier: Modifier = Modifier,
    p: Profile?,
    current: Boolean,
    onDac: Boolean,
    /** After ON DAC when the DAC holds a simplified version: "SIMPLIFIED 10 TO 8 BANDS" ([simplifiedNote]). */
    onDacNote: String? = null,
    row: LibraryRowState,
    onOpen: (StripSide) -> Unit,
    onPress: (RowPress) -> Unit,
    onDelete: () -> Unit = {},
    coords: HashMap<String, Rect>,
    shape: Shape,
    hairline: Boolean,
    surface: Color,
    /** The block's colour: what a sliding row reveals around the action pills. */
    under: Color = pal.surface,
    nudge: Int = 0,
    onSwipe: () -> Unit = {},
    /** The shelf form of the attached DAC ([ShelfForm]): the curve of the row is drawn in it. */
    shelfForm: ShelfForm,
    /** An active row's motion in REORDER ([Reorder]); null for the archive and the empty slot. */
    fx: RowFx? = null,
    /** The first row of the block (its top corners are the block's). */
    first: Boolean = false,
    /** TalkBack: Move up / Move down (null at the ends). */
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    hit: ProfileHit? = null,
) {
    val open = row.open
    val reorder = row.reorder
    val dim = row.kind == RowKind.ARCHIVED
    val c = pal
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    // Modifier.offset mirrors in RTL. Convert the finger once at input.
    val sign = layoutSign()
    val reveal = with(density) { ACTION_WIDTH.toPx() }
    val hop = with(density) { 20.dp.toPx() }
    var width by remember { mutableIntStateOf(1) }
    var offset by remember { mutableFloatStateOf(0f) } // negative = the right strip is showing, positive = the left one
    var anim by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var nudging by remember { mutableStateOf(false) }
    var fullSwipeStart by remember { mutableStateOf<Float?>(null) }
    val fullMargin = with(density) { FULL_MARGIN.toPx() }

    // the full-action point of a strip (owner 13.10.2026: 55 % alone fired too easily): 55 % of the row, but always past
    // the settled-open strip by a margin, so on a narrow phone an open strip is never armed and a small drag cannot fire it
    fun fullAt() = maxOf(0.55f * width, reveal + fullMargin)

    fun animateTo(target: Float) {
        anim?.cancel()
        anim = scope.launch { animate(offset, target) { v, _ -> offset = v } }
    }

    val resting = rememberUpdatedState(when (open) {
        StripSide.NONE -> 0f
        StripSide.RIGHT -> -reveal
        StripSide.LEFT -> reveal
    })
    LaunchedEffect(open, reveal) {
        if (offset != resting.value || anim?.isActive == true) animateTo(resting.value)
    }

    // Arming the full swipe is a threshold the finger crosses (owner 14.11.2026): the snap of the bowstring when it arms ([SwipeFeel] draws the tension on
    // the way), a soft tick when the finger takes it back while still dragging (not when the drag ends, which also disarms).
    LaunchedEffect(fullMargin, reveal) {
        var was = false
        snapshotFlow { fullSwipeArmed(abs(offset), fullAt(), fullSwipeStart) }.distinctUntilChanged().collectLatest { armed ->
            if (armed) haptics.swipeSnap() else if (was && fullSwipeStart != null) haptics.threshold(false)
            was = armed
        }
    }

    // the swipe hint: the closed row hops left twice, a small bounce, and the pill at the edge peeks out (it stands popped in while [nudging], ActionsLayer.peek)
    LaunchedEffect(nudge) {
        if (nudge == 0 || reorder || open != StripSide.NONE || offset != 0f || anim?.isActive == true) return@LaunchedEffect
        anim = scope.launch {
            nudging = true
            try {
                val back = spring<Float>(dampingRatio = 0.5f, stiffness = Spring.StiffnessMediumLow)
                animate(0f, -hop, animationSpec = tween(170, easing = FastOutSlowInEasing)) { v, _ -> offset = v }
                animate(offset, 0f, animationSpec = back) { v, _ -> offset = v }
                delay(70)
                animate(offset, -hop * 0.55f, animationSpec = tween(140, easing = FastOutSlowInEasing)) { v, _ -> offset = v }
                animate(offset, 0f, animationSpec = back) { v, _ -> offset = v }
            } finally {
                nudging = false
            }
        }
    }

    val rowNow = rememberUpdatedState(row)
    val swipe = rememberUpdatedState(onSwipe)
    val press = rememberUpdatedState(onPress)
    val delete = rememberUpdatedState(onDelete)
    val setOpen = rememberUpdatedState(onOpen)
    val name = p?.name ?: "empty_slot"
    // the accessibility words of the row (the semantics block below is not composable)
    val rowDescription = when {
        p == null -> stringResource(R.string.library_row_new)
        dim -> stringResource(R.string.library_row_archived, p.name)
        else -> stringResource(R.string.library_row_normal, p.name)
    }
    val tapLabel = stringResource(when {
        p == null -> R.string.library_row_create
        dim -> R.string.library_action_restore_description
        else -> R.string.library_row_select
    })
    val editLabel = stringResource(R.string.library_row_edit)
    val deleteLabel = stringResource(R.string.library_action_delete_description)
    val moveUpLabel = stringResource(R.string.library_move_up)
    val moveDownLabel = stringResource(R.string.library_move_down)
    val shadowAlpha = c.shadowAlpha
    // one set of shadow bitmaps for every card (the breathing shadow below), not a new one per frame (Theme.kt, ShadowSteps)
    val cardShadow = rememberShadowSteps(RoundedCornerShape(Radii.L), c.shadow)
    val gapPx = with(density) { Reorder.GAP_DP.dp.toPx() }
    val rCard = with(density) { Radii.L.toPx() }
    val rowId = p?.id ?: NEW_SLOT_ID
    DisposableEffect(rowId, coords) { onDispose { coords.remove(rowId) } }

    Box(
        modifier
            .fillMaxWidth()
            // REORDER: an 8 dp gap opens under every card; the dragged card is placed above the others
            .let {
                if (fx == null) it else it.layout { m, cs ->
                    val pl = m.measure(cs)
                    layout(pl.width, pl.height + (gapPx * fx.apart).roundToInt()) { pl.place(0, 0, zIndex = fx.z) }
                }
            }
            .height(ROW_H)
            .onSizeChanged { width = it.width }
            .onGloballyPositioned { coords[rowId] = it.boundsInWindow() }
            .let {
                if (fx == null) it.clip(shape) else it
                    .graphicsLayer {
                        translationY = fx.dy
                        rotationZ = fx.rot
                        scaleX = fx.sx
                        scaleY = fx.sy
                        transformOrigin = TransformOrigin(fx.pivotX, 0.5f)
                    }
                    // the card's own shadow: RAISED when apart, breathing to HERO, HERO while dragged
                    .steppedShadow(
                        cardShadow,
                        radiusDp = { 6f + 8f * fx.shadow },
                        offsetYDp = { 2f + 3f * fx.shadow },
                        alpha = { 0.55f * shadowAlpha * fx.apart },
                    )
                    // the block's corners on its first row, a card's (Radii.L) corners when apart
                    .graphicsLayer {
                        val a = fx.apart
                        val top = if (first) rCard else rCard * a
                        val bottom = rCard * a
                        this.shape = RoundedCornerShape(top, top, bottom, bottom)
                        clip = true
                    }
            }
            // the block under the row: the revealed strips show it around their pills
            .background(under)
            .pointerInput(rowId, sign, reorder, reveal) {
                if (reorder) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val slop = viewConfiguration.touchSlop
                    // the strip the row stands open on (a row caught mid-slide counts as open)
                    val side0 = rowNow.value.sideAtDown(offset, nudging)
                    val wasOpen = side0 != StripSide.NONE
                    var dragSide = side0
                    var total = Offset.Zero
                    // 0 = still undecided, 1 = up (tap), 2 = drag (ours), 3 = not ours
                    val phase = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull 3
                            if (ch.changedToUp()) return@withTimeoutOrNull if (ch.isConsumed) 3 else 1
                            if (ch.isConsumed) return@withTimeoutOrNull 3
                            total += ch.positionChange().let { Offset(it.x * sign, it.y) }
                            if (total.getDistance() > slop) {
                                val horizontal = abs(total.x) > abs(total.y)
                                dragSide = rowNow.value.dragSide(side0, towardStart = total.x < 0)
                                return@withTimeoutOrNull if (horizontal && dragSide != StripSide.NONE) {
                                    ch.consume()
                                    2
                                } else {
                                    3
                                }
                            }
                        }
                        @Suppress("UNREACHABLE_CODE")
                        3
                    }
                    when (phase) {
                        null -> { // long press
                            haptics.longPress()
                            press.value(rowNow.value.longPress)
                            do {
                                val ev = awaitPointerEvent()
                                ev.changes.forEach { it.consume() }
                            } while (ev.changes.any { it.pressed })
                        }
                        1 -> press.value(rowNow.value.tap(side0))
                        2 -> {
                            anim?.cancel()
                            swipe.value()
                            // A short reveal may settle past 55% on a narrow row. An active drag must extend
                            // beyond its starting reveal to arm; settling and closing cannot fire the action.
                            fullSwipeStart = when {
                                !rowNow.value.canSwipeDelete -> null
                                wasOpen -> abs(offset)
                                else -> 0f
                            }
                            val lo = if (dragSide == StripSide.RIGHT) -width.toFloat() else 0f
                            val hi = if (dragSide == StripSide.LEFT) width.toFloat() else 0f
                            var x = offset + total.x
                            val tension = if (rowNow.value.canSwipeDelete) SwipeFeel(haptics) else null
                            tension?.start(abs(offset))
                            val move = {
                                val distance = abs(x)
                                val shown = if (tension == null && distance > reveal)
                                    reveal + (distance - reveal) * 0.25f else distance
                                offset = (if (x < 0) -shown else shown).coerceIn(lo, hi)
                                tension?.move(abs(offset), fullAt(), fullSwipeArmed(abs(offset), fullAt(), fullSwipeStart))
                            }
                            var released = false
                            val fireFull = try {
                                move()
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                                    if (ch.changedToUp()) { released = true; break }
                                    if (!ch.pressed || ch.isConsumed) return@awaitEachGesture
                                    x += ch.positionChange().x * sign
                                    ch.consume()
                                    move()
                                }
                                fullSwipeArmed(abs(offset), fullAt(), fullSwipeStart)
                            } finally {
                                fullSwipeStart = null
                                if (!released) offset = resting.value
                            }
                            when (swipeEnd(abs(offset), reveal, fireFull)) {
                                SwipeEnd.RUN_FIRST -> {
                                    setOpen.value(StripSide.NONE)
                                    anim?.cancel()
                                    offset = 0f
                                    haptics.commit()
                                    delete.value()
                                }
                                SwipeEnd.OPEN -> {
                                    setOpen.value(dragSide)
                                    animateTo(if (dragSide == StripSide.RIGHT) -reveal else reveal)
                                }
                                SwipeEnd.CLOSE -> {
                                    setOpen.value(StripSide.NONE)
                                    animateTo(0f)
                                }
                            }
                        }
                        else -> Unit
                    }
                    // a touch that lands mid-hop settles the row instead of leaving it ajar
                    if (phase != 2 && rowNow.value.open == StripSide.NONE && offset != 0f && anim?.isActive != true) animateTo(0f)
                }
            }
            .semantics(mergeDescendants = true) {
                selected = current
                contentDescription = rowDescription
                onClick(label = tapLabel) {
                    press.value(rowNow.value.tap(StripSide.NONE))
                    !rowNow.value.reorder
                }
                if (p != null) onLongClick(label = editLabel) {
                    press.value(rowNow.value.longPress)
                    !rowNow.value.reorder
                }
                val moves = listOfNotNull(
                    onMoveUp?.let { CustomAccessibilityAction(moveUpLabel) { it(); true } },
                    onMoveDown?.let { CustomAccessibilityAction(moveDownLabel) { it(); true } },
                )
                customActions = if (!row.canDelete) moves else moves + CustomAccessibilityAction(deleteLabel) {
                    setOpen.value(StripSide.NONE)
                    delete.value()
                    true
                }
            }
            .testTag("row_$name"),
    ) {
        if (p != null) {
            val runDelete = {
                setOpen.value(StripSide.NONE)
                offset = 0f
                delete.value()
            }
            ActionsLayer(
                mirrored = true,
                offset = { -offset },
                enabled = row.acceptsTouch(StripSide.LEFT),
                name = name,
                onRun = runDelete,
                modifier = Modifier.matchParentSize(),
            )
            ActionsLayer(
                offset = { offset },
                peek = { nudging },
                enabled = row.acceptsTouch(StripSide.RIGHT),
                name = name,
                onRun = runDelete,
                modifier = Modifier.matchParentSize(),
            )
        }
        LibraryRowFace(
            hit = hit,
            p = p,
            name = name,
            current = current,
            dim = dim,
            onDac = onDac,
            onDacNote = onDacNote,
            shelfForm = shelfForm,
            surface = surface,
            hairline = hairline,
            fx = fx,
            offset = { offset },
        )
    }
}
