package io.github.chronosauros.contour.ui.library

import androidx.compose.animation.core.Animatable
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
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.Profile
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
    onButton: (RowButton) -> Boolean,
    coords: HashMap<String, Rect>,
    shape: Shape,
    hairline: Boolean,
    surface: Color,
    /** The block's colour: what a sliding row reveals around the action pills. */
    under: Color = pal.surface,
    nudge: Int = 0,
    onSwipe: () -> Unit = {},
    saved: List<Band>? = null,
    /** The shelf form of the attached DAC ([ShelfForm]): the curve of the row is drawn in it. */
    shelfForm: ShelfForm,
    /** An active row's motion in REORDER ([Reorder]); null for the archive and the empty slot. */
    fx: RowFx? = null,
    /** The first row of the block (its top corners are the block's). */
    first: Boolean = false,
    /** TalkBack: Move up / Move down (null at the ends). */
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
) {
    val open = row.open
    val edited = row.edited
    val reorder = row.reorder
    val dim = row.kind == RowKind.ARCHIVED
    // Keep the action lists stable across EQ edits so unchanged rows can skip composition.
    val rowActions = row.kind.right
    val leftActions = row.kind.left
    val c = pal
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    // A right-to-left phone mirrors the row, as Material's swipe-to-dismiss does (start to end, end to start): ARCHIVE / DELETE stand at the
    // left edge behind a rightward swipe, SAVE / RESTORE at the right edge behind a leftward one. [offset] is in the layout's direction
    // ([Modifier.offset] flips it), so a finger's x is turned once at the input and everything below - the strips, the full swipe, the haptics,
    // the hint - stays as written: "left" and "right" in this code are the layout's start and end.
    val sign = layoutSign()
    val reveal = with(density) { (ACTION_WIDTH * rowActions.size).toPx() }
    val revealLeft = if (leftActions.isEmpty()) 0f else with(density) { (ACTION_WIDTH * leftActions.size).toPx() }
    val hop = with(density) { 20.dp.toPx() }
    var width by remember { mutableIntStateOf(1) }
    var offset by remember { mutableFloatStateOf(0f) } // negative = the right strip is showing, positive = the left one
    var anim by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var nudging by remember { mutableStateOf(false) }
    var fullSwipeStart by remember { mutableStateOf<Float?>(null) }
    // 0..1: past the full-action point the first action takes over the whole revealed width (one per strip)
    val arm = remember { Animatable(0f) }
    val armLeft = remember { Animatable(0f) }
    val revealNow = rememberUpdatedState(reveal)
    val revealLeftNow = rememberUpdatedState(revealLeft)
    val fullMargin = with(density) { FULL_MARGIN.toPx() }

    // the full-action point of a strip (owner 13.10.2026: 55 % alone fired too easily): 55 % of the row, but always past
    // the settled-open strip by a margin, so on a narrow phone an open strip is never armed and a small drag cannot fire it
    fun fullAt(strip: Float) = maxOf(0.55f * width, strip + fullMargin)

    fun animateTo(target: Float) {
        anim?.cancel()
        anim = scope.launch { animate(offset, target) { v, _ -> offset = v } }
    }

    val resting = rememberUpdatedState(when (open) {
        StripSide.NONE -> 0f
        StripSide.RIGHT -> -reveal
        StripSide.LEFT -> revealLeft
    })
    LaunchedEffect(open, reveal, revealLeft) {
        if (offset != resting.value || anim?.isActive == true) animateTo(resting.value)
    }

    // Arming the full swipe is a threshold the finger crosses (owner 14.11.2026): the snap of the bowstring when it arms ([SwipeFeel] draws the tension on
    // the way), a soft tick when the finger takes it back while still dragging (not when the drag ends, which also disarms).
    LaunchedEffect(fullMargin) {
        var was = false
        snapshotFlow { fullSwipeArmed(-offset, fullAt(revealNow.value), fullSwipeStart) }.distinctUntilChanged().collectLatest { armed ->
            if (armed) haptics.swipeSnap() else if (was && fullSwipeStart != null) haptics.threshold(false)
            was = armed
            arm.animateTo(if (armed) 1f else 0f, spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMedium))
        }
    }
    LaunchedEffect(fullMargin) {
        var was = false
        snapshotFlow { fullSwipeArmed(offset, fullAt(revealLeftNow.value), fullSwipeStart) }.distinctUntilChanged().collectLatest { armed ->
            if (armed) haptics.swipeSnap() else if (was && fullSwipeStart != null) haptics.threshold(false)
            was = armed
            armLeft.animateTo(if (armed) 1f else 0f, spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMedium))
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
    val runButton = rememberUpdatedState(onButton)
    val setOpen = rememberUpdatedState(onOpen)
    val name = p?.name ?: "empty_slot"
    // the accessibility words of the row (the semantics block below is not composable)
    val rtl = sign < 0f
    val rowDescription = when {
        p == null -> stringResource(if (rtl) R.string.library_row_new_rtl else R.string.library_row_new)
        dim -> stringResource(if (edited) R.string.library_row_archived_edited else R.string.library_row_archived, p.name)
        rtl -> stringResource(if (edited) R.string.library_row_normal_edited_rtl else R.string.library_row_normal_rtl, p.name)
        else -> stringResource(if (edited) R.string.library_row_normal_edited else R.string.library_row_normal, p.name)
    }
    val tapLabel = stringResource(if (p == null) R.string.library_row_create else R.string.library_row_select)
    val editLabel = stringResource(R.string.library_row_edit)
    val buttons = row.accessibilityButtons
    val actionDescriptions = buttons.map { button ->
        val action = remember(button) { button.appearance() }
        stringResource(action.descriptionRes)
    }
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
            .pointerInput(rowId, sign, reorder, reveal, revealLeft) {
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
                            fullSwipeStart = if (wasOpen) abs(offset) else 0f
                            val lo = if (dragSide == StripSide.RIGHT) -width.toFloat() else 0f
                            val hi = if (dragSide == StripSide.LEFT) width.toFloat() else 0f
                            var x = offset + total.x
                            val right = dragSide == StripSide.RIGHT
                            // the tension of the swipe follows the row: how far it is towards the full-action point, and how far it moved
                            val tension = SwipeFeel(haptics)
                            val feelTension = {
                                val shownNow = if (right) -offset else offset
                                val fullPx = fullAt(if (right) revealNow.value else revealLeftNow.value)
                                tension.move(shownNow, fullPx, fullSwipeArmed(shownNow, fullPx, fullSwipeStart))
                            }
                            tension.start(abs(offset))
                            var released = false
                            val fireFull = try {
                                offset = x.coerceIn(lo, hi)
                                feelTension()
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                                    if (ch.changedToUp()) { released = true; break }
                                    if (!ch.pressed || ch.isConsumed) return@awaitEachGesture
                                    x += ch.positionChange().x * sign
                                    ch.consume()
                                    offset = x.coerceIn(lo, hi)
                                    feelTension()
                                }
                                fullSwipeArmed(if (dragSide == StripSide.RIGHT) -offset else offset,
                                    fullAt(if (dragSide == StripSide.RIGHT) revealNow.value else revealLeftNow.value), fullSwipeStart)
                            } finally {
                                fullSwipeStart = null
                                if (!released) offset = resting.value
                            }
                            val shown = if (dragSide == StripSide.RIGHT) -offset else offset
                            val strip = if (dragSide == StripSide.RIGHT) revealNow.value else revealLeftNow.value
                            when (swipeEnd(shown, strip, fireFull)) {
                                SwipeEnd.RUN_FIRST -> {
                                    setOpen.value(StripSide.NONE)
                                    anim?.cancel()
                                    offset = 0f
                                    scope.launch { arm.snapTo(0f); armLeft.snapTo(0f) }
                                    if (dragSide == StripSide.RIGHT) {
                                        haptics.commit()
                                        runButton.value(rowNow.value.kind.right.first())
                                    } else if (rowNow.value.kind.left.firstOrNull()?.let(runButton.value) == true) {
                                        haptics.commit()
                                    }
                                }
                                SwipeEnd.OPEN -> {
                                    setOpen.value(dragSide)
                                    animateTo(if (dragSide == StripSide.RIGHT) -strip else strip)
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
                customActions = moves + buttons.mapIndexed { index, a ->
                    CustomAccessibilityAction(actionDescriptions[index]) {
                        setOpen.value(StripSide.NONE)
                        runButton.value(a)
                        true
                    }
                }
            }
            .testTag("row_$name"),
    ) {
        if (leftActions.isNotEmpty()) ActionsLayer(
            actions = leftActions,
            mirrored = true,
            offset = { -offset },
            arm = { armLeft.value },
            enabled = row.acceptsTouch(StripSide.LEFT),
            live = !row.fadeChanges,
            name = name,
            onRun = { a ->
                setOpen.value(StripSide.NONE)
                offset = 0f
                runButton.value(a)
            },
            modifier = Modifier.matchParentSize(),
        )
        ActionsLayer(
            actions = rowActions,
            offset = { offset },
            arm = { arm.value },
            peek = { nudging },
            enabled = row.acceptsTouch(StripSide.RIGHT),
            name = name,
            onRun = { a ->
                setOpen.value(StripSide.NONE)
                offset = 0f
                runButton.value(a)
            },
            modifier = Modifier.matchParentSize(),
        )
        LibraryRowFace(
            p = p,
            name = name,
            current = current,
            edited = edited,
            dim = dim,
            onDac = onDac,
            onDacNote = onDacNote,
            saved = saved,
            shelfForm = shelfForm,
            surface = surface,
            hairline = hairline,
            fx = fx,
            offset = { offset },
        )
    }
}
