@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.session.HubState
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.tune.*
import io.github.chronosauros.contour.usb.DacSimulation
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

internal class Ds3PresetTest : AppSessionFixture() {
    private val presetNames = listOf("JAZZ", "POP", "ROCK", "CLASIC", "R&B", "3A Game", "FPS")
    private val customNames = listOf("Custom1", "Custom2", "Custom3")
    /** Every DS3 command that changes something, as (command, slot). */
    private val written = mutableListOf<Pair<Int, Int>>()

    private fun TestScope.plug(name: String = "ds3") {
        start(name)
        onRequest = {
            val command = it[1].toInt() and 255
            if (command in setOf(0x80, 0x8C, 0x8D, 0x92, 0x93, 0x96, 0x9B, 0x9D, 0xA0, 0xA2, 0xA4))
                written += command to (it[2].toInt() and 255)
        }
    }

    private fun TestScope.tap(slot: Int) {
        written.clear()
        device.editor.tapSlot(slot)
        flush()
        assertNull(device.error)
    }

    private fun button(): UiText {
        val p = assertNotNull(model.current)
        return tuneButton(tunePlayback(p, device, device.sender), sendStatus(p, device, device.sender), emptyList())
            .label(device)
    }

    private fun TestScope.eqOn() {
        device.settings.writeSetting("eq-switch", 1) {}
        flush()
        advanceTimeBy(301)
        flush()
    }

    @Test fun rowShowsTheSevenFactoryPresetsAndTheThreeCustomSlots() = wiring {
        plug()
        assertEquals((0..9).toList(), device.pickerSlots)
        assertEquals(presetNames + customNames, device.pickerSlots.map { device.slotName(it) })
    }

    @Test fun uac1ShowsTheSameRow() = wiring {
        plug("ds3-uac1")
        assertEquals((0..9).toList(), device.pickerSlots)
        tap(6)
        assertEquals(listOf(0x92 to 6), written)
        assertEquals(UiText.res(R.string.hold_choose_slot), button())
    }

    @Test fun aPresetFoundAtConnectIsShownAndHasNoDestination() = wiring {
        plug()
        assertEquals(0, device.chosenSlot)
        assertNull(device.destinationSlot())
        assertEquals("JAZZ", assertNotNull(model.current).name)
        assertEquals(UiText.res(R.string.hold_choose_slot), button())
    }

    @Test fun tappingAPresetSelectsItShowsItsCurveAndWritesNoEq() = wiring {
        plug()
        eqOn()
        tap(6)
        assertEquals(listOf(0x92 to 6), written)
        val shown = assertNotNull(model.current)
        assertEquals("FPS", shown.name)
        assertEquals(assertNotNull(device.snapshot).bands.map { it.copy(id = "") }, shown.bands.map { it.copy(id = "") })
        assertEquals(6, device.chosenSlot)
        assertNull(device.destinationSlot())
        assertTrue(device.sender.isOnDac(shown))
        assertTrue(tunePlayback(shown, device, device.sender).highlightSlot)
        assertEquals(UiText.res(R.string.hold_choose_slot), button())
    }

    @Test fun sendAndRenameAreRefusedOnAPreset() = wiring {
        plug()
        tap(3)
        val profile = model.create(listOf(Band("peak", FilterType.PEAK, 450.0, -2.0, 1.0)), -2.0)
        written.clear()
        device.sender.send(profile)
        flush()
        assertNotNull(device.sender.failure)
        assertFalse(device.canRenameSlot(3))
        device.renameSlot(3, "BASS")
        flush()
        val epoch = device.connectionEpoch
        for (kind in listOf(SlotKind.STOCK, SlotKind.USER)) {
            val send = launch {
                runCatching { app.send.send(profile, SlotRef(3, kind), expectedEpoch = epoch, explicitUserAction = true) }
            }
            flush()
            assertTrue(send.isCompleted)
            val rename = launch {
                runCatching { app.hub.slots.rename(SlotRef(3, kind), "BASS", epoch, explicitUserAction = true) }
            }
            flush()
            assertTrue(rename.isCompleted)
        }
        assertEquals(emptyList(), written)
    }

    @Test fun afterAPresetACustomSlotTakesTheSendAndOnlyIt() = wiring {
        plug()
        tap(2)
        tap(8)
        assertEquals(listOf(0x92 to 8), written)
        assertEquals(8, device.destinationSlot())
        val profile = model.create(listOf(Band("peak", FilterType.PEAK, 450.0, -2.0, 1.0)), -2.0, name = "Bass")
        written.clear()
        device.sender.send(profile)
        flush()
        advanceTimeBy(301)
        flush()
        assertTrue(device.sender.isOnDac(profile), "error ${device.sender.failure}")
        assertEquals(setOf(8), written.filter { it.first in setOf(0x8C, 0x8D, 0x92) }.map { it.second }.toSet())
        // Back on a preset after a send, the tapped preset still takes no EQ.
        tap(2)
        assertEquals(2, device.chosenSlot)
        assertNull(device.destinationSlot())
        assertEquals(UiText.res(R.string.hold_choose_slot), button())
        device.read()
        flush()
        assertNull(device.destinationSlot())
    }

    @Test fun openingAPresetAgainAddsNoProfile() = wiring {
        plug()
        for (on in listOf(false, true)) {
            if (on) eqOn()
            tap(0)
            tap(1)
            val count = model.profiles.size
            tap(0)
            tap(1)
            assertEquals(count, model.profiles.size, "EQ on $on")
            assertEquals("POP", assertNotNull(model.current).name)
            tap(1)
            assertEquals(count, model.profiles.size)
            assertEquals(emptyList(), written)
        }
    }

    @Test fun theRememberedSlotIsOfferedOnlyOnThePresetTheConnectionFound() {
        assertEquals(7, slotPill(playing = null, preset = 0, found = 0) { 7 })
        assertEquals(3, slotPill(playing = null, preset = 3, found = 0) { 7 })
        assertEquals(0, slotPill(playing = null, preset = 0, found = null) { 7 })
        assertEquals(0, slotPill(playing = null, preset = 0, found = 0) { null })
        assertEquals(8, slotPill(playing = 8, preset = null, found = null) { 7 })
        assertEquals(7, slotPill(playing = null, preset = null, found = null) { 7 })
    }

    @Test fun otherCatalogDevicesDeclareNoSelectablePreset() {
        val declared = catalog.entries.associate { it.id to catalog.bind(it.id, ReleaseChannel.REVIEW).selectableStockSlots }
        assertEquals((0..6).toSet(), declared["fosi-audio-ds3"])
        assertEquals(listOf("fosi-audio-ds3"), declared.filterValues { it.isNotEmpty() }.keys.toList())
    }
}
