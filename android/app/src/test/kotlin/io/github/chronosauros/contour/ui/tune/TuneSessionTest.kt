package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.setBand
import io.github.chronosauros.contour.platform.AppSessionFixture
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.UiText
import kotlin.test.*

/** Exercise the mapping from a session read to the two signs of playback on Tune. */
internal class TuneSessionTest : AppSessionFixture() {
    private fun expect(label: UiText, marker: Boolean, blocked: Boolean = false, presetActive: Boolean = false) {
        val p = assertNotNull(model.current)
        val playback = tunePlayback(p, device, device.sender)
        val button = tuneButton(playback, sendStatus(p, device, device.sender), emptyList())
        assertEquals(label, button.label(device))
        assertEquals(marker, playback.onDac)
        assertEquals(blocked, button.touch(busy = false, tapToConnect = false) == HoldAction.REJECT)
        assertEquals(presetActive, button is TuneButton.Preset && button.onDac)
    }

    @Test fun noDacThenUsbPermission() = wiring {
        start(null)
        expect(UiText.res(R.string.hold_no_dac), marker = false)
        val usb = catalog.record("crinear-protocol-micro").transports.single().usb!!
        val endpoint = AttachedEndpoint(PhysicalEndpointId("a"), TransportKind.USB_HID, false,
            usb.vid, usb.pid, usb.productName)
        app.simulate(endpoint.transport, listOf(endpoint))
        flush()
        expect(UiText.res(R.string.hold_tap_to_connect), marker = false)
    }

    @Test fun factoryCurveThenUnsentEditWithTheSameProfileId() = wiring {
        start("dusk")
        val p = assertNotNull(model.current)
        assertNull(device.playingSlot)
        assertNotNull(device.destinationSlot())
        expect(UiText.Plain(assertNotNull(device.presetLabel)), marker = true, presetActive = true)
        model.setBand(0, p.bands.first().copy(gainDb = -1.0))
        flush()
        assertEquals(p.id, model.currentId)
        expect(UiText.res(R.string.hold_send), marker = false)
    }

    @Test fun aPresetNameAloneDoesNotProvePlayback() = wiring {
        start("may")
        assertTrue(assertNotNull(device.snapshot).bands.isEmpty())
        expect(UiText.Plain(assertNotNull(device.presetLabel)), marker = false)
    }

    @Test fun unchangedReadStaysMarkedDuringScanButTheButtonDoesNotSayUnplug() = wiring {
        start("micro")
        expect(UiText.res(R.string.hold_on_dac), marker = true)
        device.present(device.state.copy(busy = BusyKind.SCAN))
        expect(UiText.res(R.string.hold_send), marker = true)
        device.present(device.state.copy(busy = BusyKind.READ))
        expect(UiText.res(R.string.hold_saving), marker = true)
    }

    @Test fun readOnlyOverridesAMatchingProfile() = wiring {
        start("micro")
        val caps = assertNotNull(device.caps).copy(canWrite = false, readOnly = true)
        device.present(device.state.copy(capabilities = caps))
        expect(UiText.res(R.string.dac_read_only), marker = true, blocked = true)
    }

    @Test fun slotSelectionReplacesTheFactoryPrompt() = wiring {
        start("ds3")
        expect(UiText.res(R.string.hold_choose_slot), marker = false, blocked = true)
        val slot = device.pickerSlots.first()
        device.editor.tapSlot(slot, device.connectionEpoch)
        flush()
        assertEquals(slot, device.chosenSlot)
        // A selected destination alone does not establish a match for the current profile.
        expect(UiText.res(R.string.hold_send), marker = false)
    }
}
