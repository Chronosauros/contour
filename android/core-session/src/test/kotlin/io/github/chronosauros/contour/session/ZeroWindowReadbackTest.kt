package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropTestLink
import kotlin.io.path.createTempDirectory
import kotlin.io.path.pathString
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class ZeroWindowReadbackTest {
    @Test fun louderChannelAloneCannotConfirmInterruptedStereoWriteOnColdStart() = runTest {
        val levels = mutableListOf(-60, -60)
        val sets = mutableListOf<Int>()
        restart("aful-ember-01", { f, id, crash ->
            object : ReportLink by f.walk(id) {
                override suspend fun classRequest(req: ClassRequest): Int {
                    val i = req.value - 0x0201
                    assertEquals(0x0a00, req.index)
                    if (req.input) {
                        val raw = levels[i] * 128
                        req.data[0] = raw.toByte()
                        req.data[1] = (raw shr 8).toByte()
                        return 2
                    }
                    sets += req.value
                    val raw = (req.data[0].toInt() and 255) or (req.data[1].toInt() shl 8)
                    assertEquals(-47 * 128, raw)
                    levels[i] = raw / 128
                    crash()
                }
            }
        }, { f ->
            assertEquals(-60, f.read.settings["volume"])
            f.send.writeSetting("volume", -47, f.epoch, true)
        }) { cold, record ->
            assertEquals(PendingKind.SETTING, record.kind)
            assertEquals("volume", record.settingId)
            assertEquals(-47, record.settingValue)
            assertEquals(listOf(0x0201), sets)
            assertEquals(listOf(-47, -60), levels)
            assertEquals(record.settingValue, cold.read.settings["volume"])
        }
    }

    @Test fun matchingMiniBankAfterEqSaveCannotConfirmOnColdStart() = runTest {
        val writes = mutableListOf<Int>()
        restart("moondrop-freedsp-mini", { f, id, crash ->
            val raw = MoondropTestLink(f.catalog.bind(id, ReleaseChannel.BETA) as MoondropBoundDevice, 7)
            object : ReportLink by raw {
                override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
                    writes += payload[1].toInt()
                    raw.send(reportId, kind, payload)
                    if (raw.saved) crash() // EQ saved, before the offset save or readback.
                }
            }
        }, { f -> f.send.send(curve, f.slot, f.epoch, true) }) { cold, record ->
            assertEquals(PendingKind.PROFILE, record.kind)
            assertEquals(1, writes.count { it == 1 })
            assertEquals(1, writes.last())
            assertFalse(4 in writes)
            assertEquals(record.expectedFingerprint, cold.read.fingerprint)
        }
    }

    private suspend fun TestScope.restart(
        id: String,
        link: (HubFixture, String, suspend () -> Nothing) -> ReportLink,
        send: suspend (HubFixture) -> Unit,
        checkState: (HubFixture, PendingWriteRecord) -> Unit,
    ) {
        val dir = createTempDirectory("zero-window")
        val file = dir.resolve("pending.json").pathString
        val disk = InterruptionJournal(file)
        val process = Job()
        val writer = backgroundScope + process
        val f = HubFixture(this, processScope = writer, journalStore = disk)
        try {
            val raw = link(f, id) {
                assertNotNull(disk.read())
                disk.crashed = true
                process.cancel()
                awaitCancellation()
            }
            val route = InterruptionRoute(id)
            f.attach(route.endpoint(f, "start"), raw)
            val action = writer.async { send(f) }
            action.join()
            assertTrue(action.isCancelled && disk.crashed)
            val fresh = InterruptionJournal(file)
            val record = assertNotNull(fresh.read())
            assertEquals(id, record.recordId)
            assertEquals(0, record.returnWithinMs)
            val cold = HubFixture(this, journalStore = fresh)
            try {
                cold.attach(route.endpoint(cold, "cold"), raw)
                assertEquals(record.startedAtMs, cold.clock.nowMs())
                assertEquals(record.slot, cold.read.activeSlot?.index)
                checkState(cold, record)
                val result = assertIs<VerificationResult.NotConfirmed>(cold.connected.reconciled)
                assertEquals("Write confirmation expired", result.reason)
                assertEquals(result, cold.hub.uiState.value.verification)
                assertNull(fresh.read())
                println("COLD $id window=${record.returnWithinMs} elapsed=${cold.clock.nowMs() - record.startedAtMs} ${result.reason}")
            } finally {
                cold.hub.close()
            }
        } finally {
            process.cancel()
            f.hub.close()
            dir.toFile().deleteRecursively()
        }
    }
}
