@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.device.VerificationResult
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.ui.UiText
import kotlin.test.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy

internal class Gen1LibraryTest : AppSessionFixture() {
    private fun TestScope.select(index: Int) {
        var result: SettingWriteOutcome? = null
        device.settings.writeSetting("preset", index) { result = it }
        advanceTimeBy(301)
        flush()
        assertEquals(SettingWriteOutcome.Verified, result)
        assertEquals(index, device.snapshot?.slot)
    }

    private suspend fun TestScope.restartWithFreshLibrary() {
        val cable = assertNotNull(link)
        app.dispose()
        val before = tx
        start(null, cable = cable)
        assertEquals(10, tx - before)
        assertNull(device.state.verification)
        assertNull(model.lastSentId)
    }

    @Test fun coldCustomFindsBassBoostWithoutALinkOrReceipt() = wiring {
        start("dusk")
        val bass = model.profiles.single { it.name == "Low" }
        assertEquals(FilterType.LOW_SHELF, bass.bands.single().type)
        device.sender.send(bass)
        advanceTimeBy(401)
        flush()
        assertIs<VerificationResult.Verified>(device.state.verification)
        restartWithFreshLibrary()
        val p = assertNotNull(model.current)
        assertEquals("Low", p.name)
        assertEquals(3, model.profiles.size)
        assertTrue(device.sender.isOnDac(p))
        assertTrue(p.id in device.sender.onDacIds)
    }

    @Test fun unknownCustomIsImportedOnceAndOnlyTrailingFactoryBandsAreRemoved() = wiring {
        start("dusk")
        val bands = listOf(Band("peak", FilterType.PEAK, 854.0, -3.2, 1.0),
            Band("zero", FilterType.PEAK, 2333.0, 0.0, 1.0))
        device.sender.send(model.create(bands, null))
        advanceTimeBy(401)
        flush()
        assertIs<VerificationResult.Verified>(device.state.verification)
        restartWithFreshLibrary()
        val p = assertNotNull(model.current)
        assertEquals(4, model.profiles.size)
        assertEquals("FROM DAC", p.subtitle)
        assertTrue(model.isDefaultName(p.name))
        assertEquals(0.0, p.preampDb)
        assertEquals(listOf(854.0, 2333.0), p.bands.map { it.freqHz })
        assertEquals(listOf(-3.0, 0.0), p.bands.map { it.gainDb })
        assertEquals(9, device.snapshot!!.raw.bands.size)
        assertTrue(device.sender.isOnDac(p))
        select(1)
        assertFalse(device.sender.isOnDac(p))
        assertTrue(device.sender.isOnDac(assertNotNull(model.current)))
        select(0)
        assertEquals(p.id, model.currentId)
        assertEquals(5, model.profiles.size)
    }

    @Test fun deletedCustomLinkCannotReopenTheDeletedProfile() = wiring {
        start("dusk")
        select(0)
        val p = assertNotNull(model.current)
        val read = assertNotNull(device.snapshot)
        assertEquals(p.id, device.profiles.link(read))
        model.setArchived(p.id, true)
        flush()
        val before = model.profiles.toList()
        val current = model.currentId
        model.pageRequest = null
        model.notice = null
        // The read after a plug-in says nothing, a tap does.
        device.editor.connected(read)
        assertNull(model.notice)
        assertFalse(device.editor.openFromDac())
        assertEquals(UiText.res(R.string.library_in_deleted, p.name), model.notice?.text)
        assertEquals(before, model.profiles.toList())
        assertEquals(current, model.currentId)
        assertNull(model.pageRequest)
        assertTrue(p.id in device.sender.onDacIds)
        assertNotEquals(p.id, model.currentId)
        assertEquals(false, model.current?.archived)
        assertEquals(true, model.byId(p.id)?.archived)
    }

    @Test fun tappingASlotWhoseEqIsDeletedSaysWhereItIs() = wiring {
        start("ka15")
        val slots = device.pickerSlots.take(2)
        for (slot in slots) { device.editor.tapSlot(slot); flush() }
        val deleted = assertNotNull(model.current)
        device.editor.tapSlot(slots[0])
        flush()
        val open = assertNotNull(model.current)
        assertNotEquals(deleted.id, open.id)
        model.setArchived(deleted.id, true)
        flush()
        val before = model.profiles.toList()
        model.notice = null
        device.editor.tapSlot(slots[1])
        flush()
        assertEquals(slots[1], device.playingSlot)
        assertEquals(open.id, model.currentId)
        assertEquals(before, model.profiles.toList())
        assertEquals(UiText.res(R.string.library_in_deleted, deleted.name), model.notice?.text)
        // Restored, the same tap opens it and says nothing about DELETED.
        model.setArchived(deleted.id, false)
        flush()
        model.notice = null
        device.editor.tapSlot(slots[1])
        flush()
        assertEquals(deleted.id, model.currentId)
        assertNull(model.notice)
    }

    @Test fun allFiveDuskTablesReopenThePlayingCopyAndPreserveUnsentEdits() = wiring {
        start("dusk")
        val original = assertNotNull(model.current)
        model.rename(original.id, "DUSK")
        flush()
        for (index in 2..5) {
            select(index)
            val preset = assertNotNull(model.current)
            assertEquals(device.slotLabels[index], preset.name)
            assertTrue(device.sender.isOnDac(preset))
            assertNull(device.playingSlot)
            assertEquals(0, device.destinationSlot())
        }
        select(1)
        assertEquals(original.id, model.currentId)
        assertEquals("DUSK", model.current?.name)
        assertTrue(device.sender.isOnDac(assertNotNull(model.current)))
        model.setBand(0, original.bands.first().copy(gainDb = -1.0))
        flush()
        assertFalse(device.sender.isOnDac(assertNotNull(model.current)))
        select(2)
        select(1)
        assertNotEquals(original.id, model.currentId)
        assertEquals(-1.0, model.byId(original.id)?.bands?.first()?.gainDb)
        assertTrue(device.sender.isOnDac(assertNotNull(model.current)))
    }

    @Test fun mayWithNoPublishedCurveNeverImportsCustomFromBehindAPreset() = wiring {
        start("may")
        assertTrue(assertNotNull(device.snapshot).bands.isEmpty())
        assertEquals(3, model.profiles.size)
        assertTrue(device.sender.onDacIds.isEmpty())
        assertFalse(device.settings.rows.single { it.id == "preset" }.writeEnabled)
    }
}
