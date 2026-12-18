package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.test.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope

class InterruptedConfirmationTest {
    @Test fun coldReadEndingInSilenceDoesNotConfirmEvenMatchingEq() = runTest {
        val process = Job()
        val f = HubFixture(this, processScope = backgroundScope + process)
        val link = KtTestLink()
        val endpoint = f.usb("jcally-jm12").copy(localUnitKey = "key-a")
        f.attach(endpoint, link)
        f.save()
        val expected = assertNotNull(f.store.read())
        process.cancel()
        val cold = HubFixture(this, f.store)
        link.disconnected = false
        cold.attach(endpoint.copy(id = PhysicalEndpointId("return")), object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                if (payload.first().toInt() == 0x3b) throw LinkTimeoutException("Silent global gain")
                return link.request(reportId, payload, timeoutMs, matches)
            }
        })
        assertEquals(expected.expectedFingerprint, cold.read.fingerprint)
        assertEquals(NotConfirmedKind.SILENT, assertIs<VerificationResult.NotConfirmed>(cold.connected.reconciled).kind)
        assertNull(f.store.read())
        assertEquals(1, link.tx.count { it.second == 0x53 })
        cold.hub.close()
    }

    @Test fun anEarlierTimeoutDoesNotPoisonALaterCompleteComparison() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        var lostEcho = false
        f.attach(f.usb("fiio-ka15"), object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                val response = link.request(reportId, payload, timeoutMs, matches)
                if (payload.first() == 0xaa.toByte() && payload[4].toInt() == 0x19) {
                    lostEcho = true
                    throw LinkTimeoutException("Silent SAVE")
                }
                return response
            }
        })
        val result = assertIs<SendResult.Completed>(f.send.send(fullCurve, f.slot, f.epoch, true))
        assertTrue(lostEcho)
        assertEquals(1, link.writes.count { it.first == 0x19 })
        assertEquals(f.read, assertIs<VerificationResult.Verified>(result.verification).state)
        f.hub.close()
    }

    @Test fun failedRestoreIsNotRelabelledByASuccessfulRefresh() = runTest {
        val f = HubFixture(this)
        val link = f.walk().apply { gain = -3 }
        f.attach(f.usb("crinear-protocol-micro"), link)
        val copy = f.hub.reset.captureBackup(f.epoch, true)
        f.hub.reset.factoryClear(copy, f.epoch, true)
        link.drop = 3 // Lost preamp OUT. All subsequent reads, including the refresh, succeed.
        val result = f.hub.reset.restore(copy, f.epoch, true)
        assertFalse(result.ok)
        assertEquals(0.0, f.read.preampDb)
        assertIs<ResetState.Invalidated>(f.hub.uiState.value.reset)
        f.hub.close()
    }

    @Test fun independentStereoReadbackAfterAnOptionalHidTimeout() = runTest {
        val f = HubFixture(this)
        val id = "aful-ember-01"
        val link = f.walk(id)
        f.attach(f.usb(id), object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                if (payload[1].toInt() == 2) throw LinkTimeoutException("Optional mic reading")
                return link.request(reportId, payload, timeoutMs, matches)
            }
        })
        assertNull(f.read.settings["mic"])
        val result = assertIs<SendResult.Completed>(f.hub.settings.write("volume", -47, f.epoch, true))
        assertIs<VerificationResult.Verified>(result.verification)
        assertEquals(-47, f.read.settings["volume"])
        f.hub.close()
    }

    @Test fun restoreNamesUnreadRowsAndStillRestoresAnIndependentlyReadDifference() = runTest {
        val f = HubFixture(this, channel = ReleaseChannel.REVIEW)
        val raw = f.fiio()
        val link = object : ReportLink by raw {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                if (raw.writes.count { it.first == 0x19 } == 3 && payload[0] == 0xbb.toByte() &&
                    payload[4].toInt() in setOf(0x0c, 0x0e)) throw LinkTimeoutException("Unread row")
                return raw.request(reportId, payload, timeoutMs, matches)
            }
        }
        val route = InterruptionRoute("fiio-ka15", Operation.RESTORE)
        f.attach(route.endpoint(f, "start"), link)
        val change = f.send.writeSetting("filter", 2, f.epoch, true)
        assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(change).verification)
        ReadFlow(f.hub).read(f.epoch)
        val copy = route.prepare(f, DeviceLink.UsbHid(link))
        raw.writes.clear()
        val result = f.hub.reset.restore(assertNotNull(copy), f.epoch, true)
        assertFalse(result.ok)
        assertTrue("VOLUME STEPS: NOT restored: no reply" in result.lines, result.lines.toString())
        assertTrue("BRIGHTNESS: NOT restored: no reply" in result.lines, result.lines.toString())
        assertTrue("VOLUME: NOT restored: VOLUME STEPS" in result.lines, result.lines.toString())
        assertTrue("FILTER: restored" in result.lines)
        assertEquals(listOf(3 to 2), raw.writes.filter { it.first in setOf(2, 3, 0x0c, 0x0e) })
        assertIs<ResetState.Invalidated>(f.hub.uiState.value.reset)
        f.hub.close()
    }

    @Test fun emberShortStereoReadDoesNotRepeatEitherChannel() = runTest {
        interruptedStereoRead(timeout = false)
        interruptedStereoRead(timeout = true)
    }

    private suspend fun TestScope.interruptedStereoRead(timeout: Boolean) {
        val f = HubFixture(this)
        val id = "aful-ember-01"
        val raw = f.walk(id)
        val sets = mutableListOf<Int>()
        f.attach(f.usb(id), object : ReportLink by raw {
            override suspend fun classRequest(req: ClassRequest): Int {
                if (!req.input) sets += req.value
                if (req.input && sets.isNotEmpty() && req.value == 0x0202) {
                    if (timeout) throw LinkTimeoutException("Silent right channel")
                    return 0
                }
                return raw.classRequest(req)
            }
        })
        val result = assertIs<SendResult.Completed>(f.hub.settings.write("volume", -47, f.epoch, true))
        assertEquals(listOf(0x0201, 0x0202), sets)
        assertEquals(NotConfirmedKind.SILENT, assertIs<VerificationResult.NotConfirmed>(result.verification).kind)
        f.hub.close()
    }

    @Test fun spaceVolumeRetriesExactlyOnceOnAnActualDifferentValue() = runTest {
        val f = HubFixture(this)
        val id = "tanchjim-space-ii"
        val raw = f.walk(id) // The double always reads volume zero.
        f.attach(f.usb(id), raw)
        assertEquals(0, f.read.settings["volume"])
        val result = assertIs<SendResult.Completed>(f.hub.settings.write("volume", 31, f.epoch, true))
        assertIs<VerificationResult.Mismatch>(result.verification)
        assertEquals(listOf(0x85, 0x04, 0x85, 0x04), raw.sent.map { it[1].toInt() and 255 })
        f.hub.close()
    }

    @Test fun spaceVolumeSaveIsNotRepeatedOnSilence() = runTest {
        noSettingRetry("tanchjim-space-ii", "volume", 31, listOf(0x85, 0x04))
    }

    @Test fun emberFilterIsNotRepeatedOnSilence() = runTest {
        noSettingRetry("aful-ember-01", "ember-filter", 4, listOf(0x11))
    }

    private suspend fun TestScope.noSettingRetry(
        id: String, setting: String, value: Int, commands: List<Int>,
    ) {
        val f = HubFixture(this)
        val link = f.walk(id)
        var gets = 0
        f.attach(f.usb(id), object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                if (link.sent.isNotEmpty()) {
                    gets++
                    throw LinkTimeoutException("Silent readback")
                }
                return link.request(reportId, payload, timeoutMs, matches)
            }
        })
        val result = assertIs<SendResult.Completed>(f.hub.settings.write(setting, value, f.epoch, true, true))
        assertEquals(commands, link.sent.map { it[1].toInt() and 255 })
        assertEquals(3, gets)
        assertEquals(NotConfirmedKind.SILENT, assertIs<VerificationResult.NotConfirmed>(result.verification).kind)
        f.hub.close()
    }
}
