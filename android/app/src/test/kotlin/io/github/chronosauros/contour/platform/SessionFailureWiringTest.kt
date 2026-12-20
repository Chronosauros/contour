@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.session.*
import kotlin.test.*
import io.github.chronosauros.contour.platform.bt.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.*

internal class SessionFailureWiringTest : AppSessionFixture() {
    private fun TestScope.captured(name: String) {
        start(name)
        device.reset.ask()
        device.reset.confirm()
        flush()
        assertEquals(ResetUi.Captured, device.reset.ui)
        assertFalse(device.reset.sent)
    }

    private fun failed(id: Int, sent: Boolean, retry: Boolean = false) {
        val ui = assertIs<ResetUi.Failed>(device.reset.ui)
        assertEquals(UiText.res(id), ui.reason)
        assertEquals(sent, ui.sent)
        assertEquals(retry, ui.canRestore)
    }

    @Test fun refusedRfcommOffersRetryAndDisappearsWithOutputOrUsb() = wiring {
        val output = BtOutput(1, "RETRO NANO", "paired")
        var rows = listOf(output)
        var attempts = 0
        val radio = object : BtRadio {
            override fun start(changed: () -> Unit) {}
            override fun stop() {}
            override fun outputs() = rows
            override fun needsPermission() = false
            override suspend fun connect(output: BtOutput, uuid: UUID, current: () -> Boolean,
                                         register: (() -> Unit) -> Unit): AndroidRfcommLink {
                attempts++
                val socket = TestSocket()
                socket.peer.close()
                assertTrue(socket.closed.await(2, TimeUnit.SECONDS))
                return socket.link
            }
        }
        val host = AndroidBtHost(catalog, ReleaseChannel.REVIEW, backgroundScope, radio, { "unit" }) {
            app.simulate(TransportKind.BT_RFCOMM, it)
        }
        start(null, bluetooth = host)
        try {
            host.setForeground(true)
            host.start()
            flush()
            assertEquals(1, attempts)
            assertEquals(catalog.record("snowsky-retro-nano").name, device.bluetoothRefusedName)
            assertTrue(device.tapToConnect)
            assertTrue(device.connect())
            assertNull(host.refusedDeviceName.value)
            assertNull(device.bluetoothRefusedName)
            flush()
            assertEquals(2, attempts)
            assertNotNull(device.bluetoothRefusedName)
            rows = emptyList()
            host.refresh()
            flush()
            assertNull(device.bluetoothRefusedName)
            assertFalse(device.tapToConnect)
            rows = listOf(output)
            host.refresh()
            flush()
            assertNotNull(device.bluetoothRefusedName)
            val usb = catalog.record("crinear-protocol-micro").transports.single().usb!!
            app.simulate(TransportKind.USB_HID, listOf(AttachedEndpoint(PhysicalEndpointId("usb"),
                TransportKind.USB_HID, false, usb.vid, usb.pid, usb.productName)))
            flush()
            assertNull(host.refusedDeviceName.value)
            assertNull(device.bluetoothRefusedName)
            assertIs<HubState.NeedsPermission>(device.state.hub)
        } finally {
            host.stop()
        }
    }

    @Test fun savedCopyAloneDoesNotImplyResetWasSent() = wiring {
        captured("melody")
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
        failed(R.string.reset_failure_no_dac, false)
        assertNotNull(assertIs<ResetUi.Failed>(device.reset.ui).backupFile)
    }

    @Test fun permissionLostAfterCaptureCannotSendAnything() = wiring {
        captured("melody")
        val usb = device.record!!.transports.single().usb!!
        val before = tx
        app.simulate(TransportKind.USB_HID, listOf(AttachedEndpoint(PhysicalEndpointId("changed"),
            TransportKind.USB_HID, false, usb.vid, usb.pid, usb.productName)))
        flush()
        failed(R.string.reset_failure_no_permission, false)
        assertEquals(before, tx)
    }

    @Test fun busyBeforeClearNeverClaimsToHaveSentReset() = wiring {
        captured("micro")
        device.read()
        device.reset.confirm()
        flush()
        failed(R.string.reset_failure_busy_nothing_sent, false)
        assertEquals(0, sends)
    }

    @Test fun disconnectAfterSuccessfulResetRevokesRestore() = wiring {
        captured("micro")
        device.reset.confirm()
        flush()
        assertIs<ResetUi.Result>(device.reset.ui)
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
        failed(R.string.reset_failure_not_connected_kept, true)
    }

    @Test fun diskFailureStopsBeforeClear() = wiring {
        start("micro", backups = object : BackupStore {
            override fun save(recordId: String, bytes: ByteArray) = error("No space")
            override fun read(recordId: String): ByteArray? = null
        })
        device.reset.ask()
        device.reset.confirm()
        flush()
        failed(R.string.reset_failure_copy_unsaved, false)
        assertNull(assertIs<ResetUi.Failed>(device.reset.ui).backupFile)
        assertEquals(0, sends)
    }

    @Test fun resetNeedsAPhysicalReturnAndRejectsLateRestore() = wiring {
        captured("melody")
        noReturn = true
        device.reset.confirm()
        advanceTimeBy(60_001)
        flush()
        assertEquals(ResetUi.Running(ResetUi.Step.REPLUG), device.reset.ui)
        assertNull(device.reset.returned)
        device.reset.replug(null)
        flush()
        failed(R.string.reset_failure_not_replugged, true)
        val before = tx
        device.reset.restore()
        flush()
        failed(R.string.reset_failure_not_replugged_kept, true)
        assertEquals(before, tx)
    }

    @Test fun readFailureAfterReplugIsNotATimeoutWaitingForReplug() = wiring {
        captured("melody")
        device.reset.confirm()
        flush()
        beforeRead = { throw LinkTimeoutException("no reply") }
        advanceTimeBy(121)
        flush()
        assertEquals(ResetUi.Running(ResetUi.Step.REPLUG), device.reset.ui)
        device.reset.replug(assertNotNull(device.reset.returned))
        flush()
        failed(R.string.reset_failure_read_after, true)
    }

    @Test fun walkPlayChangesAndBusyRestoreRetryUseSameCopy() = wiring {
        captured("micro")
        device.reset.confirm()
        flush()
        assertTrue(assertIs<ResetUi.Result>(device.reset.ui).changes.isNotEmpty())
        device.read()
        device.reset.restore()
        failed(R.string.reset_failure_busy_kept, true, true)
        flush()
        device.reset.restore()
        flush()
        val restored = assertIs<ResetUi.Restored>(device.reset.ui)
        assertTrue(restored.ok)
        assertTrue(restored.lines.isNotEmpty())
    }

    @Test fun timeoutAfterSaveShowsTheWindowUntilAFreshRead() = wiring {
        start("dusk")
        noReturn = true
        val p = model.create(listOf(Band("peak", FilterType.PEAK, 1000.0, -3.0, 1.0)), null)
        device.sender.send(p)
        flush()
        val wait = assertIs<HubState.AwaitingReturn>(device.state.hub)
        advanceTimeBy(wait.departure.withinMs.toLong() + 1)
        flush()
        val text = UiText.res(R.string.reason_not_confirmed_timeout, wait.departure.withinMs / 1000)
        assertEquals(text, device.sender.failure)
        assertEquals(text, device.interruptedSend)
        assertFalse(device.interruptedReadAgain)
        link!!.attach(app)
        flush()
        assertTrue(device.interruptedReadAgain)
    }

    @Test fun detachDuringComparisonWarnsWithoutVerifyingRam() = wiring {
        start("micro")
        device.sender.toggleAb(assertNotNull(model.current))
        flush()
        assertTrue(device.abBypassed)
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
        assertEquals(UiText.res(R.string.reason_dac_detached), device.sender.abRestoreFailure)
    }

    @Test fun stuckSlotSurfacesTheActualAndRequestedNumbers() = wiring {
        start("airlink-stuck")
        val requested = device.pickerSlots.first()
        device.editor.tapSlot(requested)
        flush()
        assertEquals(UiText.res(R.string.error_switch_failed,
            UiText.res(R.string.failure_slot_numbers, 1, requested)), device.error)
    }

    @Test fun uneditableBandRefusesTheWholeImportEvenWithOtherGoodBands() = wiring {
        start("ds3")
        val source = assertNotNull(device.snapshot)
        val issue = "Band 2: bandwidth must be finite and above 0 octaves (read 0.0)"
        fun rejected(message: String): UiText {
            val raw = source.raw.copy(bands = listOf(Band("1", FilterType.PEAK, 400.0, 1.0, 1.0)),
                importIssues = listOf(message))
            val read = DacRead(raw, source.target, 0)
            assertNull(read.importProfile)
            return read.refusalText(assertIs<DacImport.Rejected>(read.importExact()))
        }
        for (channel in ReleaseChannel.entries) {
            Proven.releaseChannel = channel
            assertEquals(UiText.res(R.string.ds3_bandwidth, "2"), rejected(issue))
            val expected = if (channel == ReleaseChannel.REVIEW) UiText.Core("Incomplete read")
                else UiText.res(R.string.dac_import_not_exact)
            assertEquals(expected, rejected("Incomplete read"))
        }
    }
}
