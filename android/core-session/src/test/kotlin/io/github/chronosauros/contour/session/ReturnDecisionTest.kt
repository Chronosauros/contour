@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Drive the public hub with ordered snapshots, including observations inside suspended I/O. */
class ReturnDecisionTest {
    private val radio = AttachedEndpoint(PhysicalEndpointId("wireless"), TransportKind.BT_RFCOMM,
        permitted = true, name = "RETRO NANO", sdpUuid = "00001101-0000-1000-8000-00805f9b34fb")

    @Test fun missingAndOriginalHandleDependOnTheWholeSnapshot() = runTest {
        for (sighting in Sighting.entries) {
            val f = HubFixture(this)
            val usb = f.usb("fiio-ka15")
            val link = f.fiio()
            f.map(usb, DeviceLink.UsbHid(link))
            f.show(usb, radio)
            val ticket = f.setting()
            when (sighting) {
                Sighting.ORIGINAL -> f.show(usb)
                Sighting.UNRESOLVED -> f.show(usb.copy(vid = 0, pid = 0))
                Sighting.ABSENT -> f.show()
                Sighting.KNOWN_RADIO -> f.show(radio)
            }
            assertNull(assertIs<HubState.AwaitingReturn>(f.state).needsPermission)
            f.show(usb)
            if (!sighting.countsAsDetach) {
                assertIs<HubState.AwaitingReturn>(f.state)
                assertEquals(listOf(usb.id), f.opens)
                assertNotNull(f.store.read())
                f.show()
                f.show(usb)
            }
            assertIs<VerificationResult.Verified>(ticket.awaitVerification(), sighting.name)
            assertEquals(listOf(usb.id, usb.id), f.opens)
            assertEquals(listOf(32 to 1), link.writes)
        }
    }

    private enum class Sighting(val countsAsDetach: Boolean) {
        ORIGINAL(false), UNRESOLVED(false), ABSENT(true), KNOWN_RADIO(true)
    }

    @Test fun withheldDescriptorAndResolvedUsbBothWaitForPermission() = runTest {
        for (withheld in listOf(true, false)) {
            val f = HubFixture(this)
            val link = f.fiio()
            val back = f.usb("fiio-ka15", "back", alternate = true)
            val denied = back.copy(permitted = false, productName = if (withheld) null else back.productName)
            f.attach(f.usb("fiio-ka15"), link)
            val ticket = f.setting()
            f.show()
            f.show(denied)
            f.show(denied)
            assertEquals(denied, assertIs<HubState.AwaitingReturn>(f.state).needsPermission)
            assertEquals(FailureCode.PERMISSION_REQUIRED, f.hub.uiState.value.failure?.code)
            assertEquals(1, f.opens.size)
            assertNotNull(f.store.read())
            f.attach(back, link)
            assertIs<VerificationResult.Verified>(ticket.awaitVerification())
            assertEquals(listOf(32 to 1), link.writes)
            assertEquals(1, f.store.clears)
        }
    }

    @Test fun differentIdentityOrTwoMatchingDevicesEndTheWait() = runTest {
        val catalog = DeviceCatalog(::resourceText)
        val devices = HubFixture(this, catalog = catalog)
        val old = devices.usb("fiio-ka15").copy(serial = "a", localUnitKey = "key")
        val back = devices.usb("fiio-ka15", "back", true).copy(serial = "a", localUnitKey = "key")
        val other = devices.usb("fiio-ja11")
        val different = "A different device returned"
        val rows = listOf(
            listOf(old, back) to "Multiple possible devices",
            listOf(back.copy(serial = "b")) to different,
            listOf(back.copy(localUnitKey = "other")) to different,
            listOf(other) to different,
            listOf(other.copy(permitted = false)) to different,
            listOf(radio.copy(id = PhysicalEndpointId("new-radio"))) to different,
        )
        for ((snapshot, reason) in rows) {
            val f = HubFixture(this, catalog = catalog)
            val link = f.fiio()
            f.map(old, DeviceLink.UsbHid(link))
            f.show(old, radio)
            val ticket = f.setting()
            val fresh = f.fiio(if (snapshot.first().id == other.id) "fiio-ja11" else "fiio-ka15")
            val next = snapshot.first()
            f.map(next, if (next.transport == TransportKind.BT_RFCOMM)
                DeviceLink.BtRfcomm(PolymorphicFamilyContractTest.RetroReads()) else DeviceLink.UsbHid(fresh))
            f.show(*snapshot.toTypedArray())
            assertEquals(VerificationResult.NotConfirmed(reason), ticket.awaitVerification())
            when {
                snapshot.size == 2 -> assertEquals(snapshot, assertIs<HubState.Ambiguous>(f.state).endpoints)
                !next.permitted -> assertEquals(HubState.NeedsPermission(next), f.state)
                else -> {
                    assertNull(f.connected.reconciled)
                    assertEquals(next.id, f.opens.last())
                }
            }
            assertTrue(fresh.writes.isEmpty())
            assertEquals(listOf(32 to 1), link.writes)
            assertEquals(1, f.store.clears)
        }
    }

    @Test fun returnDuringOrAfterTerminalTransferOpensOnlyAfterRetirement() = runTest {
        for (early in listOf(true, false)) {
            val f = HubFixture(this)
            val old = f.usb("fiio-ka15")
            val back = f.usb("fiio-ka15", "next", true)
            val link = f.fiio()
            val resume = CompletableDeferred<Unit>()
            f.map(back, DeviceLink.UsbHid(link))
            f.attach(old, object : ReportLink by link {
                override suspend fun request(
                    reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
                ): ByteArray {
                    val reply = link.request(reportId, payload, timeoutMs, matches)
                    if (link.writes.isNotEmpty()) resume.await()
                    return reply
                }
            })
            val states = mutableListOf<HubState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                f.hub.state.collect { states += it }
            }
            val first = f.connected
            val send = async { f.setting() }
            runCurrent()
            val waiting = assertIs<HubState.AwaitingReturn>(f.state)
            f.show()
            if (early) f.show(back)
            assertEquals(waiting, f.state)
            assertEquals(listOf(old.id), f.opens)
            assertTrue(f.closes.isEmpty())
            resume.complete(Unit)
            val ticket = send.await()
            if (!early) f.show(back)
            assertIs<VerificationResult.Verified>(ticket.awaitVerification())
            assertEquals(listOf(first, waiting, HubState.Connecting(first.epoch + 1, f.read.unit), f.connected), states)
            assertEquals(listOf(old.id, back.id), f.opens)
            assertEquals(listOf(old.id), f.closes)
            assertEquals(listOf(32 to 1), link.writes)
            collector.cancel()
        }
    }

    @Test fun duringVerificationAmbiguityWinsAndOnlyTheSameTargetCanContinue() = runTest {
        val changed = "Device changed during verification"
        for ((event, failure) in listOf("repeat" to null, "detach" to changed, "permission" to changed,
            "two" to "Multiple possible devices")) {
            val f = HubFixture(this)
            val link = f.fiio()
            val back = f.usb("fiio-ka15", "next", true)
            f.attach(f.usb("fiio-ka15"), link)
            val ticket = f.setting()
            val resume = CompletableDeferred<Unit>()
            f.beforeOpen = { resume.await() }
            f.attach(back, link)
            val opening = assertIs<HubState.Connecting>(f.state)
            when (event) {
                "repeat" -> f.show(back)
                "detach" -> f.show()
                "permission" -> f.show(back.copy(permitted = false))
                "two" -> f.show(back, f.usb("fiio-ka15", "second", true))
            }
            if (failure == null) {
                assertEquals(opening, f.state)
                assertNotNull(f.store.read())
                resume.complete(Unit)
                assertIs<VerificationResult.Verified>(ticket.awaitVerification())
            } else {
                assertEquals(VerificationResult.NotConfirmed(failure), ticket.awaitVerification())
                assertEquals(opening.epoch + 1, f.hub.runner.epoch)
            }
            assertEquals(2, f.opens.size)
            assertEquals(1, f.store.clears)
            assertEquals(listOf(32 to 1), link.writes)
        }
    }

    @Test fun snapshotDeadlineIsExclusiveEvenBeforeTheTimerRuns() = runTest {
        // The bus clock can cross the deadline while the timer is still queued on the lane.
        for (offset in listOf(-1L, 0L, 1L)) {
            var now = 100L
            val f = HubFixture(this)
            val hub = DeviceHub(f.catalog, ReleaseChannel.BETA, "android", f, Clock { now }, f.store, backgroundScope)
            val old = f.usb("fiio-ka15")
            val back = f.usb("fiio-ka15", "next", true)
            val link = f.fiio()
            f.map(old, DeviceLink.UsbHid(link))
            f.map(back, DeviceLink.UsbHid(link))
            hub.onEndpointsChanged(listOf(old))
            runCurrent()
            val epoch = assertIs<HubState.Connected>(hub.state.value).epoch
            val ticket = assertIs<SendResult.AwaitingReturn>(SendFlow(hub).writeSetting("uac", 1, epoch, true))
            hub.onEndpointsChanged(emptyList())
            runCurrent()
            now += ticket.departure.withinMs + offset
            hub.onEndpointsChanged(listOf(back))
            runCurrent()
            val result = ticket.awaitVerification()
            if (offset < 0) assertIs<VerificationResult.Verified>(result)
            else assertEquals(VerificationResult.NotConfirmed("No unambiguous return in time",
                NotConfirmedKind.TIMEOUT, ticket.departure.withinMs / 1000), result)
            assertEquals(epoch + 1, assertIs<HubState.Connected>(hub.state.value).epoch)
            assertEquals(listOf(32 to 1), link.writes)
            assertEquals(1, f.store.clears)
        }
    }

    @Test fun timerUsesTheLastPermissionSnapshotAndSettlesOnlyOnce() = runTest {
        for ((permission, kind) in listOf(false to NotConfirmedKind.TIMEOUT, true to NotConfirmedKind.PERMISSION)) {
            val f = HubFixture(this)
            val usb = f.usb("fiio-ka15")
            val link = f.fiio()
            f.attach(usb, link)
            val ticket = f.setting()
            f.show()
            if (permission) f.show(usb.copy(permitted = false))
            advanceTimeBy(ticket.departure.withinMs.toLong() - 1)
            runCurrent()
            assertNotNull(f.store.read())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(VerificationResult.NotConfirmed("No unambiguous return in time",
                kind, ticket.departure.withinMs / 1000), ticket.awaitVerification())
            if (permission) assertIs<HubState.NeedsPermission>(f.state) else assertIs<HubState.Disconnected>(f.state)
            f.show(usb)
            assertNull(f.connected.reconciled)
            assertEquals(1, f.store.clears)
            assertEquals(listOf(32 to 1), link.writes)
        }
    }

    @Test fun removingLocalRecordEndsWaitBeforeAmbiguousSelection() = runTest {
        val f = HubFixture(this)
        val base = f.catalog.record("jcally-jm12")
        val usb = UsbIdSpec(65534, 1, "Local test", matchByName = true)
        val route = TransportSpec(TransportKind.USB_HID, Stage.REPORT, false, usb)
        val row = base.copy(id = "user-added:test", name = usb.productName!!, stage = Stage.REPORT,
            transports = listOf(route), tested = TestedEvidence(), settings = emptyList(),
            driver = JsonObject(base.driver + ("userAdded" to JsonPrimitive(true))))
        val endpoint = AttachedEndpoint(PhysicalEndpointId("local"), route.kind, true, usb.vid, usb.pid, usb.productName)
        val link = KtTestLink()
        f.map(endpoint, DeviceLink.UsbHid(link))
        f.hub.onEndpointsChanged(listOf(endpoint), RuntimeDeviceOverlay(f.catalog, ReleaseChannel.BETA, listOf(row)))
        runCurrent()
        val ticket = f.save()
        val pair = listOf(f.usb("fiio-ka15"), f.usb("fiio-ka15", "second"))
        f.hub.onEndpointsChanged(pair, RuntimeDeviceOverlay(f.catalog, ReleaseChannel.BETA))
        assertEquals(VerificationResult.NotConfirmed("Device removed"), ticket.awaitVerification())
        assertEquals(pair, assertIs<HubState.Ambiguous>(f.state).endpoints)
        assertEquals(1, link.tx.count { it.second == 0x53 })
        assertEquals(1, f.store.clears)
    }

    @Test fun resetNeedsAbsenceBeforeComparisonAndPermissionLossDoesNotCount() = runTest {
        for (absent in listOf(false, true)) {
            val f = HubFixture(this, channel = ReleaseChannel.REVIEW)
            val old = f.usb("fiio-ka15")
            val link = f.fiio()
            f.attach(old, link)
            val flow = f.hub.reset
            val copy = flow.captureBackup(f.epoch, true)
            assertIs<ResetState.AwaitingReplug>(flow.factoryClear(copy, f.epoch, true))
            val denied = old.copy(permitted = false)
            f.show(denied)
            f.show(old)
            // The original handle leaves even the previous permission prompt unchanged.
            assertEquals(denied, assertIs<HubState.AwaitingReturn>(f.state).needsPermission)
            assertEquals(1, f.opens.size)
            if (absent) f.show()
            f.attach(f.usb("fiio-ka15", "new"), link)
            if (absent) {
                assertIs<ResetState.ReadyToRestore>(f.hub.uiState.value.reset)
                assertNull(f.hub.uiState.value.verification)
                assertEquals(0, f.store.clears)
            } else {
                assertIs<ResetState.Invalidated>(f.hub.uiState.value.reset)
                assertEquals(VerificationResult.NotConfirmed("A different device returned"),
                    f.hub.uiState.value.verification)
                assertEquals(1, f.store.clears)
            }
            assertEquals(1, link.writes.count { it.first == 33 })
        }
    }

    @Test fun resetWithoutReplugComparesOnTheSameHandle() = runTest {
        val f = HubFixture(this)
        val link = f.walk()
        f.attach(f.usb("crinear-protocol-micro"), link)
        val flow = f.hub.reset
        val epoch = f.epoch
        val copy = flow.captureBackup(epoch, true)
        assertIs<ResetState.ReadyToRestore>(flow.factoryClear(copy, epoch, true))
        assertEquals(epoch, f.epoch)
        assertEquals(1, f.opens.size)
        assertTrue(f.closes.isEmpty())
        assertNull(f.hub.uiState.value.verification)
    }
}
