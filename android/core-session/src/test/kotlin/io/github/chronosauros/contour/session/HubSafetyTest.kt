@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json

class HubSafetyTest {
    @Test fun asymmetricSerialCannotInheritConsentOrHideNewIdentity() = runTest {
        for ((before, after) in listOf("known" to null, "known" to " ", null to "revealed")) {
            val f = HubFixture(this)
            val a = f.usb("fiio-ka15").copy(serial = before)
            f.attach(a, f.fiio())
            val ticket = f.setting()
            f.show()
            val b = f.usb("fiio-ka15", "new", true).copy(serial = after)
            f.show(b.copy(permitted = false, serial = null))
            assertIs<HubState.AwaitingReturn>(f.state)
            val cold = f.fiio()
            f.attach(b, cold)
            assertIs<VerificationResult.NotConfirmed>(ticket.awaitVerification())
            assertEquals(after?.takeIf { it.isNotBlank() }, f.read.unit.serial)
            assertTrue(cold.writes.isEmpty())
        }
    }

    @Test fun sameHandleWithoutDepartureDoesNotCountAndTimeoutIsFinal() = runTest {
        val f = HubFixture(this)
        val e = f.usb("fiio-ka15")
        val link = f.fiio()
        f.attach(e, link)
        val epoch = f.epoch
        val ticket = f.setting()
        f.show(e)
        f.show(e.copy(serial = "descriptor-now-available"))
        assertIs<HubState.AwaitingReturn>(f.state)
        assertEquals(1, f.opens.size)
        f.show()
        advanceTimeBy(ticket.departure.withinMs.toLong() - 1)
        assertNotNull(f.store.read())
        advanceTimeBy(1)
        runCurrent()
        assertIs<VerificationResult.NotConfirmed>(ticket.awaitVerification())
        assertNull(f.store.read())
        assertIs<HubState.Disconnected>(f.state)
        f.show(e)
        assertEquals(epoch + 1, f.epoch)
        assertNull(f.connected.reconciled)
        assertEquals(1, link.writes.size)
    }

    @Test fun twoAnonymousUnitsAreAmbiguousOnAttachAndOnReturn() = runTest {
        val f = HubFixture(this)
        val a = f.usb("fiio-ka15", "first")
        val b = f.usb("fiio-ka15", "second")
        f.show(a, b)
        assertIs<HubState.Ambiguous>(f.state)
        assertTrue(f.opens.isEmpty())
        val link = f.fiio()
        f.attach(a, link)
        val old = f.epoch
        val ticket = f.setting()
        f.show()
        f.show(b, a)
        assertIs<VerificationResult.NotConfirmed>(ticket.awaitVerification())
        assertIs<HubState.Ambiguous>(f.state)
        assertEquals(1, f.opens.size)
        assertNull(f.store.read())
        assertFailsWith<WriteRefusedException> { f.send.writeSetting("uac", 0, old, true) }
        f.show(a)
        assertNull(f.connected.reconciled)
        assertEquals(1, link.writes.size)
    }

    @Test fun resolverTiesOnOneHandleAreAlsoAmbiguous() = runTest {
        val base = DeviceCatalog(::resourceText)
        val retro = base.entry("snowsky-retro-nano")!!
        val catalog = DeviceCatalog {
            if (it == "catalog/index.json") Json.encodeToString(CatalogIndex(2, listOf(retro, retro.copy(id = "twin"))))
            else resourceText(it)
        }
        val f = HubFixture(this, catalog = catalog)
        f.show(retroNano)
        assertIs<HubState.Ambiguous>(f.state)
        f.show(HubFixture(this).usb(retro.id))
        assertIs<HubState.Ambiguous>(f.state)
        assertTrue(f.opens.isEmpty())
    }

    @Test fun wrongSerialOrDifferentModelEndsWaitAndOpensCold() = runTest {
        for (replacement in listOf("fiio-ka15", "fiio-ja11")) {
            val f = HubFixture(this)
            val a = f.usb("fiio-ka15").copy(serial = "one")
            f.attach(a, f.fiio())
            val epoch = f.epoch
            val ticket = f.setting()
            val next = f.usb(replacement, "return").copy(serial = "two")
            val fresh = f.fiio(replacement)
            f.attach(next, fresh)
            assertIs<VerificationResult.NotConfirmed>(ticket.awaitVerification())
            assertEquals(epoch + 1, f.epoch)
            assertEquals(replacement, f.read.unit.recordId)
            assertEquals("two", f.read.unit.serial)
            assertNull(f.connected.reconciled)
            assertNull(f.store.read())
            assertTrue(fresh.writes.isEmpty())
        }
    }

    @Test fun wrongDs3BankCannotProveADeclaredModeChange() = runTest {
        val f = HubFixture(this)
        f.attach(f.usb("fosi-audio-ds3"), FosiTestLink())
        val ticket = f.setting("usb-mode")
        f.show()
        f.attach(f.usb("fosi-audio-ds3", "unexpected"), FosiTestLink())
        assertIs<VerificationResult.NotConfirmed>(ticket.awaitVerification())
        assertEquals("usb-hid", f.read.unit.routeId)
        assertNull(f.store.read())
    }

    @Test fun differentSlotAfterReturnIsAMismatch() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb("fiio-ka15"), link)
        val ticket = f.setting()
        link.active++
        f.attach(f.usb("fiio-ka15", "new", true), link)
        assertIs<VerificationResult.Mismatch>(ticket.awaitVerification())
        assertNull(f.store.read())
    }

    @Test fun usbEvenBeforePermissionPreemptsBluetoothAndBtDoesNotStealAPlannedReturn() = runTest {
        val f = HubFixture(this)
        f.map(retroNano, DeviceLink.BtRfcomm(PolymorphicFamilyContractTest.RetroReads()))
        f.show(retroNano)
        assertEquals("bt-rfcomm", f.read.unit.routeId)
        val usb = f.usb("fiio-ka15")
        f.show(retroNano, usb.copy(permitted = false))
        assertIs<HubState.NeedsPermission>(f.state)
        assertEquals(listOf(retroNano.id), f.closes)
        val link = f.fiio()
        f.map(usb, DeviceLink.UsbHid(link))
        f.show(retroNano, usb)
        assertEquals("fiio-ka15", f.read.unit.recordId)
        val ticket = f.setting()
        f.show(retroNano)
        assertIs<HubState.AwaitingReturn>(f.state)
        f.show(usb, retroNano)
        assertIs<VerificationResult.Verified>(ticket.awaitVerification())
        assertEquals(1, f.opens.count { it == retroNano.id })
        f.show(retroNano)
        assertEquals("bt-rfcomm", f.read.unit.routeId)
        val ds3 = f.usb("fosi-audio-ds3").copy(productName = null, permitted = false)
        f.show(ds3, retroNano)
        assertEquals(ds3, assertIs<HubState.NeedsPermission>(f.state).endpoint)
        assertEquals(retroNano.id, f.closes.last())
    }

    @Test fun releaseDoesNotOpenABetaRecord() = runTest {
        val f = HubFixture(this, catalog = betaCatalog(), channel = ReleaseChannel.RELEASE)
        f.show(f.usb("jcally-pj3"))
        assertIs<HubState.Disconnected>(f.state)
        assertTrue(f.opens.isEmpty())
    }

    @Test fun saveDeadlineReportsWhetherTheReturnedEndpointNeededPermission() = runTest {
        for (permission in listOf(false, true)) {
            val f = HubFixture(this)
            val link = KtTestLink()
            val e = f.usb("jcally-jm12")
            f.attach(e, link)
            val ticket = f.save()
            f.show()
            if (permission) f.show(e.copy(permitted = false))
            advanceTimeBy(ticket.departure.withinMs.toLong())
            runCurrent()
            val result = assertIs<VerificationResult.NotConfirmed>(ticket.awaitVerification())
            assertEquals(if (permission) NotConfirmedKind.PERMISSION else NotConfirmedKind.TIMEOUT, result.kind)
            assertEquals(ticket.departure.withinMs / 1000, result.waitedSeconds)
            assertEquals(1, link.tx.count { it.second == 0x53 })
            assertNull(f.store.read())
        }
    }

    @Test fun verificationReadFailureCannotConfirmOrRepeatSave() = runTest {
        val f = HubFixture(this)
        val link = KtTestLink()
        val e = f.usb("jcally-jm12")
        f.attach(e, link)
        val ticket = f.save()
        val silent = object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray = throw LinkTimeoutException("No readback")
        }
        f.show()
        f.attach(e, silent)
        val result = assertIs<VerificationResult.NotConfirmed>(ticket.awaitVerification())
        assertEquals(NotConfirmedKind.SILENT, result.kind)
        assertNull(result.waitedSeconds)
        assertIs<HubState.Error>(f.state)
        assertNull(f.store.read())
        assertEquals(1, link.tx.count { it.second == 0x53 })
    }

    @Test fun ambiguousSelectionIsAReadOnlySnapshotAndDoesNotGrantWriteAccess() = runTest {
        val f = HubFixture(this)
        val a = f.usb("fiio-ka15", "first")
        val b = f.usb("fiio-ka15", "second")
        val link = f.fiio()
        f.map(b, DeviceLink.UsbHid(link))
        f.show(a, b)
        val choices = assertIs<HubState.Ambiguous>(f.state)
        val preview = f.hub.readSelected(b.id, choices.epoch)
        assertTrue(preview.readOnly)
        assertEquals(listOf(b.id), f.opens)
        assertEquals(f.opens, f.closes)
        val now = assertIs<HubState.Ambiguous>(f.state)
        assertFailsWith<WriteRefusedException> { f.send.writeSetting("uac", 1, now.epoch, true) }
        assertTrue(link.writes.isEmpty())
        f.show(b)
        assertFalse(f.read.readOnly)
        assertFailsWith<WriteRefusedException> { f.hub.readSelected(b.id, choices.epoch) }
    }

    @Test fun ambiguityInsideTerminalTransferStillDeliversNotConfirmed() = runTest {
        val f = HubFixture(this)
        val e = f.usb("fiio-ka15")
        val link = f.fiio()
        f.attach(e, object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                val reply = link.request(reportId, payload, timeoutMs, matches)
                if (link.writes.isNotEmpty()) awaitCancellation()
                return reply
            }
        })
        val epoch = f.epoch
        val attempt = async { f.send.writeSetting("uac", 1, epoch, true) }
        runCurrent()
        assertIs<HubState.AwaitingReturn>(f.state)
        f.show(e, f.usb("fiio-ka15", "second"))
        assertIs<HubState.Ambiguous>(f.state)
        assertIs<VerificationResult.NotConfirmed>(assertIs<SendResult.Completed>(attempt.await()).verification)
        assertNull(f.store.read())
        assertEquals(1, link.writes.size)
    }

    @Test fun disappearingDuringReturnVerificationCancelsReadAndSettlesOnce() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb("fiio-ka15"), link)
        val ticket = f.setting()
        f.attach(f.usb("fiio-ka15", "returned", true), object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray = awaitCancellation()
        })
        assertIs<HubState.Connecting>(f.state)
        f.show()
        assertIs<VerificationResult.NotConfirmed>(ticket.awaitVerification())
        assertEquals(1, f.store.clears)
        assertIs<HubState.Disconnected>(f.state)
        assertEquals(f.opens, f.closes)
    }

    private val retroNano = AttachedEndpoint(PhysicalEndpointId("wireless"), TransportKind.BT_RFCOMM,
        permitted = true, name = "RETRO NANO", sdpUuid = "00001101-0000-1000-8000-00805f9b34fb")
}
