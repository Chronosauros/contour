package io.github.chronosauros.contour.ui.library

import io.github.chronosauros.contour.ui.library.RowKind.*
import kotlin.test.*

class LibraryRowStateTest {
    @Test fun actionsByProfile() {
        for (kind in RowKind.entries) {
            val row = LibraryRowState(kind)
            val tap = when (kind) {
                ACTIVE -> RowPress.CHOOSE
                ARCHIVED -> RowPress.RESTORE
                EMPTY -> RowPress.CREATE
            }
            assertEquals(tap, row.tap(StripSide.NONE))
            assertEquals(if (kind == EMPTY) RowPress.IGNORE else RowPress.EDIT, row.longPress)
            assertEquals(kind != EMPTY, row.canDelete)
            assertEquals(kind == ACTIVE, row.canSwipeDelete)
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

    @Test fun onlyTheOpenSideTakesTouches() {
        for (kind in RowKind.entries) for (side in StripSide.entries) {
            val row = LibraryRowState(kind, open = side)
            assertEquals(side == StripSide.RIGHT && kind != EMPTY, row.acceptsTouch(StripSide.RIGHT))
            assertEquals(side == StripSide.LEFT && kind != EMPTY, row.acceptsTouch(StripSide.LEFT))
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

    @Test fun onlyNewSlotLeavesBothDirectionsToThePager() {
        for (kind in RowKind.entries) {
            val row = LibraryRowState(kind)
            assertEquals(if (kind != EMPTY) StripSide.RIGHT else StripSide.NONE, row.dragSide(StripSide.NONE, towardStart = true))
            assertEquals(if (kind != EMPTY) StripSide.LEFT else StripSide.NONE, row.dragSide(StripSide.NONE, towardStart = false))
        }
    }

    @Test fun halfARevealClosesAndOnlyAnOutwardFullDragCommitsTheFirstButton() {
        assertEquals(SwipeEnd.CLOSE, swipeEnd(48f, 96f, armed = false))
        assertEquals(SwipeEnd.OPEN, swipeEnd(49f, 96f, armed = false))
        assertFalse(fullSwipeArmed(220f, 209f, null))
        assertFalse(fullSwipeArmed(220f, 209f, 225f))
        assertFalse(fullSwipeArmed(209f, 209f, 96f))
        assertEquals(SwipeEnd.RUN_FIRST, swipeEnd(210f, 96f, fullSwipeArmed(210f, 209f, 96f)))
    }

    @Test fun reorderLeavesOnlyMovesOnActiveCards() {
        for (kind in RowKind.entries) {
            val row = LibraryRowState(kind, reorder = true, open = StripSide.RIGHT)
            assertEquals(RowPress.IGNORE, row.tap(StripSide.NONE))
            assertEquals(RowPress.IGNORE, row.longPress)
            assertFalse(row.acceptsTouch(StripSide.RIGHT))
            assertEquals(StripSide.NONE, row.dragSide(StripSide.NONE, towardStart = true))
            assertFalse(row.canDelete)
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
