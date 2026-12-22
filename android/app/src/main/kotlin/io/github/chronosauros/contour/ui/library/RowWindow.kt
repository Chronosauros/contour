package io.github.chronosauros.contour.ui.library

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Radii
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** A row of the index: one quiet block of 64 dp rows, the lines between them across its full width (owner 25.11.2026). */
internal val ROW_H = Reorder.ROW_DP.dp
/** The icon column of a row. */
internal val ICON_COL = 40.dp
internal val ROW_PAD = 16.dp
internal val SIDE = Grid.SIDE
internal val BLOCK = RoundedCornerShape(Radii.L)

/**
 * The block's own drawing: its shadow and its surface, under one alpha ([glue]: 1 = glued into the block, 0 = the cards are apart). Drawn in the block's draw scope, so no child
 * of the block's full height is measured for it (a child has fixed constraints, and Compose cannot hold a height over 262 143 px in them: about 1 560 rows).
 */
internal fun DrawScope.drawBlockSurface(shadow: DrawScope.() -> Unit, surface: Color, glue: Float) {
    if (glue <= 0f) return
    val outline = BLOCK.createOutline(size, layoutDirection, this)
    if (glue >= 1f) {
        shadow()
        drawOutline(outline, surface)
        return
    }
    // between the two, as the graphicsLayer alpha of the box that used to hold it: the shadow and the surface are one picture with one alpha, and - as that layer was -
    // cut at the block's own bounds (the shadow outside them is away while the block is part way; the owner's REORDER was tuned with that, so it stays)
    drawIntoCanvas { canvas ->
        val paint = Paint().apply { alpha = glue }
        canvas.saveLayer(Rect(0f, 0f, size.width, size.height), paint)
        shadow()
        drawOutline(outline, surface)
        canvas.restore()
    }
}

/** The layout id of the empty slot in a block's [RowWindow]; the id of a row is its index. */
internal const val SLOT_ID = -1
/** A block with up to this many rows composes all of them (a normal library is exactly what it was); a bigger one only a window ([rememberRowWindow]). */
private const val ALL_ROWS = 48
/** The window moves in steps of this many rows, so a scroll recomposes the block only now and then. */
private const val WINDOW_STEP = 8
/** Rows composed beyond the screen's rows on each side (after the step rounding). */
private const val WINDOW_MARGIN = 10

/** The rows [lo] until [hi] of a block are composed. */
@Immutable
internal data class RowRange(val lo: Int, val hi: Int)

/**
 * Which rows of the block that is the list item [itemKey], at [itemIndex] (with [count] rows), to compose: the rows on the screen, [WINDOW_MARGIN] more on each side, in steps of [WINDOW_STEP].
 * The band on screen is taken from the list's layout (the block's offset, the viewport; before the first layout the list's scroll offset and the screen's height), widened by the list's content padding -
 * rows under the top padding are still visible - and, as the rows' pitch differs while REORDER parts the cards (64 dp up to 72 dp), by the pitch of the closest packing at the top
 * and of the widest at the bottom, so no visible row can be missing. A block above the first visible item shows its last rows, one below the screen its first.
 */
@Composable
internal fun rememberRowWindow(listState: LazyListState, itemKey: Any, itemIndex: Int, count: Int, fixedPitch: Boolean = false): State<RowRange> {
    val density = LocalDensity.current
    val screenPx = LocalConfiguration.current.screenHeightDp * density.density
    val rowPx = with(density) { if (fixedPitch) ROW_H.roundToPx().toFloat() else ROW_H.toPx() }
    val pitchPx = if (fixedPitch) rowPx else rowPx + with(density) { Reorder.GAP_DP.dp.toPx() }
    return remember(listState, itemKey, itemIndex, count, rowPx, pitchPx, screenPx) {
        derivedStateOf {
            if (count <= ALL_ROWS) return@derivedStateOf RowRange(0, count)
            val info = listState.layoutInfo
            val viewport = info.viewportSize.height.takeIf { it > 0 } ?: screenPx.toInt()
            // by key: when an item above the block comes or goes (the report cards when REORDER toggles) the block's index changes before the list has laid out again
            val me = info.visibleItemsInfo.firstOrNull { it.key == itemKey }
            val screenRows = ceil(viewport / rowPx).toInt() + 2
            val first: Int
            val last: Int
            when {
                me != null -> {
                    val a = (-me.offset - info.beforeContentPadding).toFloat()
                    val b = (-me.offset + viewport + info.afterContentPadding).toFloat()
                    first = floor(a / pitchPx).toInt() - 1
                    last = ceil(b / rowPx).toInt() + 1
                }
                // before the first layout (a list that is restored after the activity was recreated knows where it stands, but has laid nothing out yet): the block is the first
                // visible item, scrolled by the offset
                listState.firstVisibleItemIndex == itemIndex -> {
                    val a = listState.firstVisibleItemScrollOffset.toFloat()
                    first = floor(a / pitchPx).toInt() - 1
                    last = ceil((a + viewport) / rowPx).toInt() + 1
                }
                listState.firstVisibleItemIndex > itemIndex -> { first = count - screenRows; last = count }
                else -> { first = 0; last = screenRows }
            }
            val lo = (first.coerceAtLeast(0) / WINDOW_STEP) * WINDOW_STEP - WINDOW_MARGIN
            val hi = ((last.coerceAtMost(count) + WINDOW_STEP - 1) / WINDOW_STEP) * WINDOW_STEP + WINDOW_MARGIN
            RowRange(lo.coerceAtLeast(0), hi.coerceAtMost(count))
        }
    }
}

/** The indexes of the rows to compose, ascending: the window and, outside it, the row of [extra] (the dragged card; -1 for none). */
internal fun composedRows(window: RowRange, extra: Int, count: Int): List<Int> {
    val hi = window.hi.coerceAtMost(count)
    val lo = window.lo.coerceAtMost(hi)
    val rows = ArrayList<Int>(hi - lo + 1)
    if (extra in 0 until lo) rows.add(extra)
    for (i in lo until hi) rows.add(i)
    if (extra in hi until count) rows.add(extra)
    return rows
}

/**
 * The rows of a block, each at its place, whatever rows are composed: row i stands at y(i) = the heights of the rows above, a row being [ROW_H] plus the gap REORDER opens under it
 * (round(gap * apart), as the row's own layout reports it), the empty slot ([SLOT_ID]) after the last row. The height is reported by [layout] alone - no child, [Modifier.height] or
 * spacer holds it, as every one of them would pass it through Constraints, which cannot hold a height over 262 143 px. [apartOf] is how far row i has come apart (null: no gaps,
 * the archive); every row from [Reorder.STAGGER_CAP] on moves as the row at that index does, so y(i) is a sum of that many terms, not of all the rows.
 */
@Composable
internal fun RowWindow(modifier: Modifier, count: Int, apartOf: ((Int) -> Float)?, content: @Composable () -> Unit) {
    val gapPx = with(LocalDensity.current) { Reorder.GAP_DP.dp.toPx() }
    Layout(content, modifier) { measurables, cs ->
        val w = cs.maxWidth
        val rc = Constraints(maxWidth = w)
        val rowH = ROW_H.roundToPx()
        fun gap(i: Int) = if (apartOf == null) 0 else (gapPx * apartOf(i)).roundToInt()
        val head = minOf(count, Reorder.STAGGER_CAP)
        val above = IntArray(head + 1)
        for (k in 0 until head) above[k + 1] = above[k] + gap(k)
        val tail = if (count > Reorder.STAGGER_CAP) gap(Reorder.STAGGER_CAP) else 0
        fun y(i: Int) = i * rowH + if (i <= head) above[i] else above[head] + (i - head) * tail
        val placed = measurables.map { (it.layoutId as Int) to it.measure(rc) }
        val slotH = placed.firstOrNull { it.first == SLOT_ID }?.second?.height ?: 0
        layout(w, y(count) + slotH) {
            for ((id, pl) in placed) pl.place(0, if (id == SLOT_ID) y(count) else y(id))
        }
    }
}

/** The corners of a row inside its block: the block's own on its first and last row, square between them. */
internal fun rowShape(first: Boolean, last: Boolean): Shape = RoundedCornerShape(
    topStart = if (first) Radii.L else 0.dp, topEnd = if (first) Radii.L else 0.dp,
    bottomStart = if (last) Radii.L else 0.dp, bottomEnd = if (last) Radii.L else 0.dp,
)
