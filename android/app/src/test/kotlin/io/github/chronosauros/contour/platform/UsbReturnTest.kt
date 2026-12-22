@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.session.*
import kotlin.test.*
import kotlinx.coroutines.test.advanceTimeBy

internal class UsbReturnTest : AppSessionFixture() {
    @Test fun modeChangeOpensTheOtherBankWhileOrdinarySettingsKeepTheEditor() = wiring {
        start("ds3")
        device.editor.tapSlot(8)
        flush()
        val primary = model.create(listOf(Band("peak", FilterType.PEAK, 131.0, -2.0, 1.0)), 0.0)
        device.sender.send(primary)
        advanceTimeBy(301)
        flush()
        assertTrue(device.sender.isOnDac(primary))
        val draft = model.create(listOf(Band("other", FilterType.PEAK, 900.0, 1.0, 1.0)), -1.0)
        var result: SettingWriteOutcome? = null
        device.settings.writeSetting("filter", 1) { result = it }
        advanceTimeBy(301)
        flush()
        assertEquals(SettingWriteOutcome.Verified, result)
        assertEquals(draft, model.current)
        model.choose(primary.id)
        flush()
        for ((mode, hz) in listOf(1 to 32.0, 0 to 131.0)) {
            result = null
            device.settings.writeSetting("usb-mode", mode, confirmed = true) { result = it }
            advanceTimeBy(301)
            flush()
            assertTrue(device.settings.pending)
            assertIs<HubState.AwaitingReturn>(device.state.hub)
            advanceTimeBy(150)
            flush()
            assertEquals(SettingWriteOutcome.Verified, result)
            assertEquals(if (mode == 1) "usb-hid-uac1" else "usb-hid", device.connected?.unit?.routeId)
            val chosen = assertNotNull(model.current)
            assertEquals(hz, chosen.bands.first().freqHz)
            assertTrue(device.sender.isOnDac(chosen))
        }
    }

    @Test fun plannedUsbReturnAsksOncePerEnumerationEvenWithoutProductName() = wiring {
        start("ds3")
        device.editor.tapSlot(8)
        flush()
        noReturn = true
        val asked = mutableListOf<AttachedEndpoint>()
        device.onPermission = { asked.add(it) }
        device.settings.writeSetting("usb-mode", 1, confirmed = true) {}
        advanceTimeBy(301)
        flush()
        assertIs<HubState.AwaitingReturn>(device.state.hub)
        val usb = TransportKind.USB_HID
        val wrong = AttachedEndpoint(PhysicalEndpointId("old"), usb, false, 0x152a, 0x889b)
        app.simulate(usb, listOf(wrong))
        flush()
        assertTrue(asked.isEmpty())
        val returned = AttachedEndpoint(PhysicalEndpointId("new"), usb, false, 0x20b1, 0x80d5)
        app.simulate(usb, listOf(returned))
        flush()
        assertEquals(returned, device.permission)
        device.requestReplugPermission()
        device.onPermission = { asked.add(it) }
        assertEquals(listOf(returned), asked)
        val next = returned.copy(id = PhysicalEndpointId("next"), productName = "Fosi Audio DS3")
        app.simulate(usb, listOf(next))
        flush()
        assertEquals(listOf(returned, next), asked)
        app.simulate(usb, listOf(returned))
        flush()
        assertEquals(listOf(returned, next), asked)
        assertEquals(1, opens)
    }

    @Test fun knownDacSaveRequestsPermissionOnceOnReturn() = wiring {
        start("jm12")
        noReturn = true
        val asked = mutableListOf<AttachedEndpoint>()
        device.onPermission = { asked.add(it) }
        device.settings.writeSetting("eq-switch", 0, confirmed = true) {}
        advanceTimeBy(301)
        flush()
        assertIs<HubState.AwaitingReturn>(device.state.hub)
        val id = catalog.record("jcally-jm12").transports.single().usb!!
        val endpoint = AttachedEndpoint(PhysicalEndpointId("return"), TransportKind.USB_HID, false,
            id.vid, id.pid, id.productName)
        app.simulate(endpoint.transport, listOf(endpoint))
        flush()
        device.requestReplugPermission()
        assertEquals(listOf(endpoint), asked)
        assertEquals(1, opens)
    }
}
