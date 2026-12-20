package io.github.chronosauros.contour.ui.library

/** Left and right are layout-relative. A drag towards the start reveals the right strip. */
internal enum class StripSide { NONE, LEFT, RIGHT }

internal data class OpenStrip(val id: String, val side: StripSide)

internal fun OpenStrip?.sideFor(id: String) = if (this?.id == id) side else StripSide.NONE

internal fun OpenStrip?.change(id: String, side: StripSide): OpenStrip? = when {
    side != StripSide.NONE -> OpenStrip(id, side)
    this?.id == id -> null
    else -> this
}

internal enum class RowPress { CHOOSE, RESTORE, CREATE, EDIT, CLOSE, IGNORE }
internal enum class RowKind { ACTIVE, ARCHIVED, EMPTY }

internal data class LibraryRowState(
    val kind: RowKind,
    val reorder: Boolean = false,
    val open: StripSide = StripSide.NONE,
) {
    val canDelete get() = !reorder && kind != RowKind.EMPTY
    val canSwipeDelete get() = !reorder && kind == RowKind.ACTIVE

    fun acceptsTouch(side: StripSide) = canDelete && side != StripSide.NONE && open == side

    // A row caught mid-slide counts as open for the gesture only. The hint is a leftward hop.
    fun sideAtDown(offset: Float, nudging: Boolean) = when {
        open != StripSide.NONE -> open
        offset < -1f && !nudging -> StripSide.RIGHT
        offset > 1f -> StripSide.LEFT
        else -> StripSide.NONE
    }

    fun tap(atDown: StripSide) = when {
        reorder -> RowPress.IGNORE
        atDown != StripSide.NONE -> RowPress.CLOSE
        kind == RowKind.EMPTY -> RowPress.CREATE
        kind == RowKind.ARCHIVED -> RowPress.RESTORE
        else -> RowPress.CHOOSE
    }

    val longPress get() = if (reorder || kind == RowKind.EMPTY) RowPress.IGNORE else RowPress.EDIT

    /** An open row keeps its side. NONE leaves the drag to the pager. */
    fun dragSide(atDown: StripSide, towardStart: Boolean) = when {
        !canDelete -> StripSide.NONE
        atDown != StripSide.NONE -> atDown
        towardStart -> StripSide.RIGHT
        else -> StripSide.LEFT
    }

    // TalkBack offers moves on active cards in both modes.
    fun canMoveUp(index: Int) = kind == RowKind.ACTIVE && index > 0
    fun canMoveDown(index: Int, lastIndex: Int) = kind == RowKind.ACTIVE && index < lastIndex
}

internal enum class SwipeEnd { RUN_FIRST, OPEN, CLOSE }

internal fun swipeEnd(shown: Float, strip: Float, armed: Boolean) = when {
    armed -> SwipeEnd.RUN_FIRST
    shown > strip / 2 -> SwipeEnd.OPEN
    else -> SwipeEnd.CLOSE
}
