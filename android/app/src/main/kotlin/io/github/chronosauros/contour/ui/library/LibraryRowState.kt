package io.github.chronosauros.contour.ui.library

import io.github.chronosauros.contour.ui.library.RowButton.*

/** Left and right are layout-relative. A drag towards the start reveals the right strip. */
internal enum class StripSide { NONE, LEFT, RIGHT }

internal data class OpenStrip(val id: String, val side: StripSide)

internal fun OpenStrip?.sideFor(id: String) = if (this?.id == id) side else StripSide.NONE

internal fun OpenStrip?.change(id: String, side: StripSide): OpenStrip? = when {
    side != StripSide.NONE -> OpenStrip(id, side)
    this?.id == id -> null
    else -> this
}

internal enum class RowButton { ARCHIVE, DELETE, UNARCHIVE, SAVE, RESTORE, SAVE_ALL }
internal enum class RowPress { CHOOSE, CREATE, EDIT, CLOSE, IGNORE }

/** The first button doubles as the full swipe. SAVE comes first, mirroring ARCHIVE. */
internal enum class RowKind(val right: List<RowButton>, val left: List<RowButton> = emptyList()) {
    ACTIVE(listOf(ARCHIVE, DELETE), listOf(SAVE, RESTORE)),
    ARCHIVED(listOf(UNARCHIVE, DELETE)),
    EMPTY(listOf(SAVE_ALL)),
}

internal data class LibraryRowState(
    val kind: RowKind,
    val edited: Boolean = false,
    val reorder: Boolean = false,
    val open: StripSide = StripSide.NONE,
) {
    // SAVE and RESTORE still take taps when faded. The operation reports whether it changed anything.
    val fadeChanges get() = kind.left.isNotEmpty() && !edited

    fun acceptsTouch(side: StripSide) = !reorder && open == side && when (side) {
        StripSide.NONE -> false
        StripSide.LEFT -> kind.left.isNotEmpty()
        StripSide.RIGHT -> kind.right.isNotEmpty()
    }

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
        else -> RowPress.CHOOSE
    }

    val longPress get() = if (reorder || kind == RowKind.EMPTY) RowPress.IGNORE else RowPress.EDIT

    /** An open row keeps its side. NONE leaves the drag to the pager. */
    fun dragSide(atDown: StripSide, towardStart: Boolean) = when {
        reorder -> StripSide.NONE
        atDown != StripSide.NONE -> atDown
        towardStart -> StripSide.RIGHT
        kind.left.isNotEmpty() -> StripSide.LEFT
        else -> StripSide.NONE
    }

    // TalkBack offers moves on active cards in both modes.
    fun canMoveUp(index: Int) = kind == RowKind.ACTIVE && index > 0
    fun canMoveDown(index: Int, lastIndex: Int) = kind == RowKind.ACTIVE && index < lastIndex
    val accessibilityButtons get() = if (reorder) emptyList() else kind.right + kind.left
}

internal enum class SwipeEnd { RUN_FIRST, OPEN, CLOSE }

internal fun swipeEnd(shown: Float, strip: Float, armed: Boolean) = when {
    armed -> SwipeEnd.RUN_FIRST
    shown > strip / 2 -> SwipeEnd.OPEN
    else -> SwipeEnd.CLOSE
}
