@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.AppSessionFixture
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.UiText
import kotlin.test.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*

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
        for ((kind, label) in listOf(BusyKind.READ to reading, BusyKind.SELECT to reading,
            BusyKind.RENAME to saving, BusyKind.VERIFY to saving)) {
            device.present(device.state.copy(busy = kind))
            expect(label, marker = true)
        }
    }

    @Test fun readOnlyOverridesAMatchingProfile() = wiring {
        start("micro")
        val caps = assertNotNull(device.caps).copy(canWrite = false, readOnly = true)
        device.present(device.state.copy(capabilities = caps))
        expect(UiText.res(R.string.dac_read_only), marker = true, blocked = true)
    }

    @Test fun aUac1DacSaysHowToGetUac2() = wiring {
        start("micro")
        val caps = assertNotNull(device.caps).copy(canWrite = false, readOnly = true, uac2Control = "FiiO Control")
        device.present(device.state.copy(capabilities = caps))
        val p = assertNotNull(model.current)
        val issue = "${device.protocol.caps.name} takes an EQ only in UAC 2.0: set UAC version to UAC 2.0 in FiiO Control"
        assertEquals(listOf(issue), device.sendIssues(p))
        assertTrue(tunePlayback(p, device, device.sender).target.showIssue)
        expect(UiText.res(R.string.dac_read_only), marker = true, blocked = true)
    }

    @Test fun slotSelectionReplacesTheFactoryPrompt() = wiring {
        start("ds3")
        expect(UiText.res(R.string.hold_choose_slot), marker = false, blocked = true)
        val slot = 7
        device.editor.tapSlot(slot, device.connectionEpoch)
        flush()
        assertEquals(slot, device.chosenSlot)
        // A selected destination alone does not establish a match for the current profile.
        expect(UiText.res(R.string.hold_send), marker = false)
    }

    private fun label(): UiText {
        val p = assertNotNull(model.current)
        return tuneButton(tunePlayback(p, device, device.sender), sendStatus(p, device, device.sender), emptyList()).label(device)
    }

    /** Every label the button takes while [run] talks to the DAC, repeats left out. */
    private fun TestScope.labels(run: () -> Unit): List<UiText> {
        val seen = mutableListOf<UiText>()
        fun note() { label().let { if (seen.lastOrNull() != it) seen += it } }
        val step: suspend () -> Unit = { delay(1); note() }
        beforeRead = step
        beforeSend = step
        run()
        repeat(4000) { advanceTimeBy(1); flush(); note() }
        beforeRead = {}
        beforeSend = {}
        return seen
    }

    private val saving = UiText.res(R.string.hold_saving)
    private val reading = UiText.res(R.string.dac_footer_reading)

    @Test fun aSlotTapReadsAndNeverSaysSaving() = wiring {
        start("ds3")
        val seen = labels { device.editor.tapSlot(8) }
        assertEquals(8, device.playingSlot)
        assertContains(seen, reading)
        assertFalse(saving in seen, seen.toString())
    }

    @Test fun theConnectReadSaysReading() = wiring {
        start("ds3")
        val cable = assertNotNull(link)
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
        expect(UiText.res(R.string.hold_no_dac), marker = false)
        val seen = labels { cable.attach(app) }
        assertNotNull(device.snapshot)
        assertContains(seen, reading)
        assertFalse(saving in seen, seen.toString())
    }

    @Test fun aSendSaysSavingUntilItsReadBackEnds() = wiring {
        start("ds3")
        device.editor.tapSlot(8)
        flush()
        val p = model.create(listOf(Band("peak", FilterType.PEAK, 131.0, -2.0, 1.0)), 0.0)
        flush()
        val seen = labels { device.sender.send(p) }
        assertTrue(device.sender.isOnDac(p))
        assertContains(seen, saving)
        assertFalse(reading in seen, seen.toString())
    }

    @Test fun aSendThatRestartsTheDacNeverSaysReading() = wiring {
        for (name in listOf("jm12", "dusk")) {
            start(name)
            val epoch = device.connectionEpoch
            val p = model.create(listOf(Band("peak", FilterType.PEAK, 1000.0, -2.0, 1.0)), 0.0)
            flush()
            val hub = mutableSetOf<String>()
            val watch = device.scope.launch { app.hub.state.collect { hub += it::class.simpleName.orEmpty() } }
            val seen = labels { device.sender.send(p) }
            watch.cancel()
            assertTrue(device.sender.isOnDac(p), "$name ${device.sender.failure}")
            assertTrue(device.connectionEpoch > epoch, name)
            assertTrue(hub.containsAll(listOf("AwaitingReturn", "Connecting")), "$name $hub")
            assertContains(seen, saving, name)
            assertFalse(reading in seen, "$name $seen")
            app.dispose()
        }
    }

    @Test fun aSettingThatRestartsTheDacNeverSaysReading() = wiring {
        start("ds3")
        device.editor.tapSlot(8)
        flush()
        var result: SettingWriteOutcome? = null
        val seen = labels { device.settings.writeSetting("usb-mode", 1, confirmed = true) { result = it } }
        assertEquals(SettingWriteOutcome.Verified, result)
        assertContains(seen, saving)
        assertFalse(reading in seen, seen.toString())
    }
}
