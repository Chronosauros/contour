package io.github.chronosauros.contour.ui.library

import io.github.chronosauros.contour.ui.library.RowButton.*
import io.github.chronosauros.contour.ui.library.RowKind.*
import kotlin.test.*

class LibraryRowStateTest {
    @Test fun actionsByProfileAndSavedCopy() {
        data class Case(
            val kind: RowKind, val edited: Boolean, val tap: RowPress, val hold: RowPress,
            val right: List<RowButton>, val left: List<RowButton>, val faded: Boolean,
        )
        val manage = listOf(ARCHIVE, DELETE)
        val recover = listOf(UNARCHIVE, DELETE)
        val changes = listOf(SAVE, RESTORE)
        val cases = listOf(
            Case(ACTIVE, false, RowPress.CHOOSE, RowPress.EDIT, manage, changes, true),
            Case(ACTIVE, true, RowPress.CHOOSE, RowPress.EDIT, manage, changes, false),
            Case(ARCHIVED, false, RowPress.CHOOSE, RowPress.EDIT, recover, emptyList(), false),
            Case(ARCHIVED, true, RowPress.CHOOSE, RowPress.EDIT, recover, emptyList(), false),
            Case(EMPTY, false, RowPress.CREATE, RowPress.IGNORE, listOf(SAVE_ALL), emptyList(), false),
        )
        for (c in cases) {
            val row = LibraryRowState(c.kind, c.edited)
            assertEquals(c.tap, row.tap(StripSide.NONE))
            assertEquals(c.hold, row.longPress)
            assertEquals(c.right, row.kind.right)
            assertEquals(c.left, row.kind.left)
            assertEquals(c.faded, row.fadeChanges)
            assertEquals(c.right + c.left, row.accessibilityButtons)
        }
    }

    @Test fun hiddenButtonsNeverTakeTheRowTapEvenDuringAHintOrSlide() {
        for (kind in RowKind.entries) {
            val row = LibraryRowState(kind)
            assertFalse(row.acceptsTouch(StripSide.RIGHT))
            assertFalse(row.acceptsTouch(StripSide.LEFT))
            assertEquals(StripSide.NONE, row.sideAtDown(-20f, nudging = true))
            assertEquals(StripSide.RIGHT, row.sideAtDown(-20f, nudging = false))
            assertEquals(RowPress.CLOSE, row.tap(StripSide.RIGHT))
        }
    }

    @Test fun onlyTheOpenSideTakesTouchesEvenWhenSaveWouldBeANoOp() {
        for (kind in RowKind.entries) for (side in StripSide.entries) {
            val row = LibraryRowState(kind, open = side)
            assertEquals(side == StripSide.RIGHT, row.acceptsTouch(StripSide.RIGHT))
            assertEquals(side == StripSide.LEFT && kind == ACTIVE, row.acceptsTouch(StripSide.LEFT))
        }
    }

    @Test fun openRowKeepsItsSideAndLongPressStillEdits() {
        val row = LibraryRowState(ACTIVE, open = StripSide.RIGHT)
        val start = row.sideAtDown(0f, nudging = false)
        assertEquals(StripSide.RIGHT, row.dragSide(start, towardStart = false))
        assertEquals(RowPress.CLOSE, row.tap(start))
        assertEquals(RowPress.EDIT, row.longPress)
        // The accessibility click chooses directly, even on an open row.
        assertEquals(RowPress.CHOOSE, row.tap(StripSide.NONE))
    }

    @Test fun onlyOneStripIsOpenAndAStaleCloseCannotDismissAnotherRow() {
        val first = OpenStrip("first", StripSide.LEFT)
        val second = first.change("second", StripSide.RIGHT)
        assertEquals(StripSide.NONE, second.sideFor("first"))
        assertEquals(StripSide.RIGHT, second.sideFor("second"))
        assertEquals(second, second.change("first", StripSide.NONE))
        assertNull(second.change("second", StripSide.NONE))
    }

    @Test fun swipingTowardEndLeavesArchiveAndNewSlotToThePager() {
        for (kind in RowKind.entries) {
            val row = LibraryRowState(kind)
            assertEquals(StripSide.RIGHT, row.dragSide(StripSide.NONE, towardStart = true))
            assertEquals(if (kind == ACTIVE) StripSide.LEFT else StripSide.NONE, row.dragSide(StripSide.NONE, towardStart = false))
        }
    }

    @Test fun halfARevealClosesAndOnlyAnOutwardFullDragCommitsTheFirstButton() {
        assertEquals(SwipeEnd.CLOSE, swipeEnd(96f, 192f, armed = false))
        assertEquals(SwipeEnd.OPEN, swipeEnd(97f, 192f, armed = false))
        assertFalse(fullSwipeArmed(220f, 216f, null))
        assertFalse(fullSwipeArmed(220f, 216f, 225f))
        assertFalse(fullSwipeArmed(216f, 216f, 192f))
        assertEquals(SwipeEnd.RUN_FIRST, swipeEnd(217f, 192f, fullSwipeArmed(217f, 216f, 192f)))
        assertEquals(ARCHIVE, ACTIVE.right.first())
        assertEquals(SAVE, ACTIVE.left.first())
        assertEquals(UNARCHIVE, ARCHIVED.right.first())
        assertEquals(SAVE_ALL, EMPTY.right.first())
    }

    @Test fun reorderLeavesOnlyMovesOnActiveCards() {
        for (kind in RowKind.entries) {
            val row = LibraryRowState(kind, reorder = true, open = StripSide.RIGHT)
            assertEquals(RowPress.IGNORE, row.tap(StripSide.NONE))
            assertEquals(RowPress.IGNORE, row.longPress)
            assertFalse(row.acceptsTouch(StripSide.RIGHT))
            assertEquals(StripSide.NONE, row.dragSide(StripSide.NONE, towardStart = true))
            assertTrue(row.accessibilityButtons.isEmpty())
            assertEquals(kind == ACTIVE, row.canMoveUp(1))
            assertEquals(kind == ACTIVE, row.canMoveDown(1, 2))
        }
        // Move actions are also offered to TalkBack outside reorder.
        for (reorder in listOf(false, true)) {
            val row = LibraryRowState(ACTIVE, reorder = reorder)
            assertFalse(row.canMoveUp(0))
            assertTrue(row.canMoveUp(1))
            assertFalse(row.canMoveDown(2, 2))
            assertTrue(row.canMoveDown(0, 2))
        }
    }
}
