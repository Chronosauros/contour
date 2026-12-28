@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.device.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

class ProbeWatchUiTest {
    @Test fun unknownUsbCandidateUsesOnlyGuardedGetAndAlwaysCloses() = runTest {
        for (mode in listOf("match", "silence", "cancel", "detach")) {
            val f = HubFixture(this)
            val e = f.usb("fiio-ka15").copy(pid = 65534, productName = "Unknown")
            val link = f.fiio()
            var requests = 0
            f.attach(e, object : ReportLink by link {
                override val capabilities = LinkCapabilities(false, false) { id, _ ->
                    if (id == link.d.config.reportId) 63 else null
                }
                override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                    matches: (ByteArray) -> Boolean): ByteArray {
                    requests++
                    assertEquals(FrameClass.READ, Families[FamilyId.FIIO].classifyFrame(link.d,
                        WireFrame(TransportKind.USB_HID, reportId, payload)))
                    when (mode) {
                        "silence" -> throw LinkTimeoutException("silent")
                        "cancel", "detach" -> awaitCancellation()
                    }
                    return link.request(reportId, payload, timeoutMs, matches)
                }
            })
            assertIs<HubState.Disconnected>(f.state)
            val result = async { f.hub.probe.probe(e, "fiio-ka15") }
            runCurrent()
            when (mode) {
                "cancel" -> result.cancelAndJoin()
                "detach" -> {
                    f.show()
                    assertTrue(result.isCancelled)
                }
                "silence" -> assertNull(result.await())
                else -> {
                    val probe = assertNotNull(result.await())
                    assertEquals(FamilyId.FIIO, probe.family)
                    assertEquals(listOf(WireDirection.TX, WireDirection.RX), probe.frames.map { it.direction })
                }
            }
            assertEquals(1, requests)
            assertEquals(listOf(e.id), f.closes)
            assertTrue(link.writes.isEmpty())
            assertEquals(0, f.store.writes)
            assertIs<HubState.Disconnected>(f.state)
        }
    }

    @Test fun octaveShelvesWatchOnlyAColdReadAndNeverResend() = runTest {
        for (mismatch in listOf(false, true)) {
            val f = HubFixture(this)
            val id = "nicehck-octave"
            val e = f.usb(id).copy(serial = "test")
            val link = f.walk(id)
            f.attach(e, link)
            val ui = f.hub.uiState
            assertTrue(ui.value.capabilities!!.requiresTesterWatch)
            val shelf = curve.copy(bands = listOf(curve.bands.single().copy(type = FilterType.LOW_SHELF, q = 0.7)))
            val send = assertIs<SendResult.Completed>(f.send.send(shelf, f.slot, f.epoch, true))
            assertIs<VerificationResult.Verified>(send.verification)
            val count = link.sent.size
            assertTrue(count > 0)
            ReadFlow(f.hub).read(f.epoch)
            f.show(e)
            assertEquals(TesterWatchState.AwaitingReplugCheck(false), ui.value.testerWatch)
            f.show()
            assertEquals(TesterWatchState.AwaitingReplugCheck(true), ui.value.testerWatch)
            if (mismatch) link.gain = -4
            val back = e.copy(id = PhysicalEndpointId("return"))
            f.show(back.copy(permitted = false, serial = null))
            f.attach(back, link)
            assertEquals(if (mismatch) TesterWatchState.MismatchAfterReplug else
                TesterWatchState.ConfirmedAfterReplug, ui.value.testerWatch)
            assertEquals(count, link.sent.size)
        }
    }

    @Test fun pj3SaveRebootDoesNotSubstituteForManualCheckAndReplacementCancels() = runTest {
        for (mode in listOf("match", "mismatch", "replacement", "ambiguity")) {
            val f = HubFixture(this, catalog = betaCatalog())
            val e = f.usb("jcally-pj3").copy(serial = "one")
            val link = pj3()
            f.attach(e, link)
            val ui = f.hub.uiState
            assertTrue(ui.value.capabilities!!.requiresTesterWatch)
            val ticket = f.save()
            f.show()
            link.disconnected = false
            f.attach(e.copy(id = PhysicalEndpointId("save")), link)
            assertIs<VerificationResult.Verified>(ticket.awaitVerification())
            assertEquals(TesterWatchState.AwaitingReplugCheck(false), ui.value.testerWatch)
            val mutations = link.tx.count { it.second != 0x52 }
            f.show()
            val back = e.copy(id = PhysicalEndpointId("cold"))
            if (mode == "mismatch") link.regs.getValue(0x35)[0] = 1
            if (mode == "ambiguity") f.show(e, back)
            else f.attach(if (mode == "replacement") back.copy(serial = "two") else back, link)
            assertEquals(when (mode) {
                "match" -> TesterWatchState.ConfirmedAfterReplug
                "mismatch" -> TesterWatchState.MismatchAfterReplug
                else -> TesterWatchState.Cancelled
            }, ui.value.testerWatch)
            assertEquals(mutations, link.tx.count { it.second != 0x52 })
        }
    }

    @Test fun typedErrorsAndCapabilitiesTrackTheCurrentEnumeration() = runTest {
        for (code in WriteRefusalCode.entries) {
            assertEquals(code.name, SessionFailure.from(WriteRefusedException(code, "")).code.name)
        }
        assertEquals(FailureCode.LINK_CLOSED, SessionFailure.from(LinkClosedException("")).code)
        assertEquals(FailureCode.TIMEOUT, SessionFailure.from(LinkTimeoutException("")).code)
        val f = HubFixture(this)
        val ui = f.hub.uiState
        val e = f.usb("fiio-ka15")
        f.show(e.copy(permitted = false))
        assertEquals(FailureCode.PERMISSION_REQUIRED, ui.value.failure?.code)
        f.show(e, e.copy(id = PhysicalEndpointId("twin")))
        assertEquals(FailureCode.AMBIGUOUS, ui.value.failure?.code)
        val link = f.fiio()
        f.attach(e, link)
        assertEquals(f.state, ui.value.hub)
        assertTrue(ui.value.capabilities!!.canWrite)
        assertNull(ui.value.busy)
        val bad = curve.copy(preampDb = Double.NaN)
        assertIs<SendResult.Rejected>(f.send.send(bad, f.slot, f.epoch, true))
        assertEquals(FailureCode.INVALID_PROFILE, ui.value.failure?.code)
        link.drift = 3
        assertIs<SendResult.Completed>(f.send.send(fullCurve, f.slot, f.epoch, true))
        assertIs<VerificationResult.Mismatch>(ui.value.verification)
        assertEquals(FailureCode.MISMATCH, ui.value.failure?.code)
        f.show()
        assertNull(ui.value.capabilities)
        assertNull(ui.value.verification)
    }
}
