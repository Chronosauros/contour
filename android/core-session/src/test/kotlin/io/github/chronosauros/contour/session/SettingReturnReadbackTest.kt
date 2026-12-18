package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlin.io.path.createTempDirectory
import kotlin.io.path.pathString
import kotlin.test.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** A live NotConfirmed carries no snapshot. Only an explicit read can re-enable the queue. */
internal suspend fun HubFixture.checkUnconfirmedSetting(
    verdict: VerificationResult, kind: NotConfirmedKind, operation: BusyKind,
    id: String, target: Int, beforeRead: () -> Unit,
) {
    val ui = hub.uiState.value
    println("CHECK $operation $id expected=$kind actual=${verdict::class.simpleName} " +
        "kind=${(verdict as? VerificationResult.NotConfirmed)?.kind} read=${verdict.readBack()?.settings?.get(id)} " +
        "snapshot=${connected.dacState != null} failure=${ui.failure?.code}")
    val result = assertIs<VerificationResult.NotConfirmed>(verdict,
        "$operation $id expected $kind, got ${verdict::class.simpleName}")
    assertEquals(kind, result.kind)
    if (kind == NotConfirmedKind.UNKNOWN) assertEquals("Setting unavailable", result.reason)
    assertEquals(result, ui.verification)
    assertEquals(SessionFailure(FailureCode.NOT_CONFIRMED, operation), ui.failure)
    assertEquals(connected, ui.hub)
    assertNull(connected.dacState)
    assertNull(ui.capabilities)
    assertNull(store.read())
    assertEquals(WriteRefusalCode.SLOT_MISMATCH, assertFailsWith<WriteRefusedException> {
        hub.settings.write(id, target, epoch, true, true)
    }.code)

    beforeRead()
    val current = ReadFlow(hub).read(epoch)
    assertSame(current, read)
    assertEquals(ui.readRevision + 1, hub.uiState.value.readRevision)
    val measured = assertNotNull(current.settings[id])
    assertEquals(SendResult.SkippedIdentical, hub.settings.write(id, measured, epoch, true, true))
    assertEquals(1, store.writes)
    assertEquals(1, store.clears)
}

/** JA11 mic SET needs a new enumeration. A complete 0x12 reply with 2 passes
 * correlation but cannot be decoded as the binary mic setting. */
class SettingReturnReadbackTest {
    private enum class Reply { MATCH, DIFFERENT, INVALID, MIXED, OTHER_SLOT, SILENT, LOST_FIRMWARE, NO_FIRMWARE }

    @Test fun answeredButUndecodableMicIsNotAMismatch() = runTest { verify(Reply.INVALID) }
    @Test fun aChangedVolumeCannotSupplyTheMissingMic() = runTest { verify(Reply.MIXED) }
    @Test fun differentSlotStillCountsWhenMicIsMissing() = runTest { verify(Reply.OTHER_SLOT) }
    @Test fun measuredMicSurvivesReturn() = runTest { verify(Reply.MATCH) }
    @Test fun measuredDifferencePublishesTheActualMic() = runTest { verify(Reply.DIFFERENT) }
    @Test fun unansweredMicIsSilent() = runTest { verify(Reply.SILENT) }
    @Test fun lostFirmwareTakesPrecedenceOverUndecodableMic() = runTest { verify(Reply.LOST_FIRMWARE) }
    @Test fun neverAnsweredFirmwareDoesNotHideTheMic() = runTest { verify(Reply.NO_FIRMWARE) }

    private val route = InterruptionRoute("fiio-ja11")

    private class Replies(private val raw: ReportLink, private val reply: Reply) : ReportLink by raw {
        var returning = false
        override suspend fun request(
            reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
        ): ByteArray {
            val cmd = payload[4].toInt()
            if (payload[0] == 0xbb.toByte()) {
                if (cmd == 0x0b && (reply == Reply.NO_FIRMWARE || returning && reply == Reply.LOST_FIRMWARE))
                    throw LinkTimeoutException("No firmware")
                if (returning && cmd == 0x12 && reply == Reply.SILENT) throw LinkTimeoutException("No mic")
            }
            val rx = raw.request(reportId, payload, timeoutMs, matches)
            if (returning && cmd == 0x12) {
                assertEquals(1, rx[6].toInt())
                rx[6] = when (reply) {
                    Reply.MATCH, Reply.NO_FIRMWARE -> 1
                    Reply.DIFFERENT -> 0
                    else -> 2
                }
                println("MIC $reply RX=${rx.toHexString()}")
            }
            if (returning && cmd == 2 && reply == Reply.MIXED) {
                rx[6] = 7
                println("VOLUME $reply RX=${rx.toHexString()}")
            }
            return rx // InterruptionWire feeds the final bytes to the driver's matcher.
        }
    }

    private suspend fun TestScope.verify(reply: Reply) {
        val f = HubFixture(this)
        val raw = f.fiio(route.id)
        val replies = Replies(raw, reply)
        val wire = InterruptionWire(this, raw.d) { error("Unexpected cut") }
        val link = wire.wrap(replies)
        suspend fun attach(handle: String) {
            val endpoint = route.endpoint(f, handle)
            f.map(endpoint, link)
            f.show(endpoint)
        }
        try {
            attach("start")
            val initial = f.read
            val epoch = f.epoch
            assertEquals(0, initial.settings["mic"])
            assertEquals(0, initial.settings["volume"])
            wire.arm(null)
            val ticket = f.setting("mic")
            assertEquals(initial.activeSlot?.index, ticket.departure.expected.slot)
            assertEquals("mic", assertNotNull(f.store.read()).settingId)
            f.show()
            replies.returning = true
            if (reply == Reply.OTHER_SLOT) raw.active = 1
            attach("return")
            val result = ticket.awaitVerification()
            assertEquals(epoch + 1, f.epoch)
            assertEquals(initial.unit, f.connected.unit)
            assertEquals(result, f.hub.uiState.value.verification)
            assertNull(f.store.read())
            assertEquals(1, f.store.clears)
            val attempts = wire.attempts
            assertTrue(attempts.first().mutation)
            assertTrue(attempts.drop(1).none { it.mutation })
            val mic = attempts.single { !it.mutation && it.frame.bytes[4].toInt() == 0x12 }
            assertEquals(reply != Reply.SILENT, mic.replied)
            println("RETURN $reply epoch=$epoch->${f.epoch} slot=${initial.activeSlot?.index}->${raw.active} " +
                "matched=${mic.replied} result=${result::class.simpleName} settings=${result.readBack()?.settings}")
            for (tx in attempts) println("TX $reply ${tx.type} ${tx.frame.reportId} ${tx.frame.toHexString()} delivered=${tx.delivered}")
            when (reply) {
                Reply.MATCH, Reply.NO_FIRMWARE -> {
                    assertEquals(1, assertIs<VerificationResult.Verified>(result).state.settings["mic"])
                    if (reply == Reply.NO_FIRMWARE) assertFalse(attempts.single { it.frame.bytes[4].toInt() == 0x0b }.replied)
                }
                Reply.DIFFERENT, Reply.OTHER_SLOT -> {
                    val actual = assertIs<VerificationResult.Mismatch>(result).readBack
                    assertSame(actual, f.read)
                    assertEquals(FailureCode.MISMATCH, f.hub.uiState.value.failure?.code)
                    if (reply == Reply.DIFFERENT) assertEquals(0, actual.settings["mic"])
                    else {
                        assertEquals(1, actual.activeSlot?.index)
                        assertNotEquals(initial.activeSlot, actual.activeSlot)
                        assertFalse("mic" in actual.settings)
                    }
                }
                else -> {
                    val kind = if (reply == Reply.SILENT || reply == Reply.LOST_FIRMWARE) NotConfirmedKind.SILENT
                        else NotConfirmedKind.UNKNOWN
                    val count = attempts.size
                    f.checkUnconfirmedSetting(result, kind, BusyKind.VERIFY, "mic", 1) {
                        assertEquals(count, attempts.size)
                        replies.returning = false
                    }
                    assertTrue(attempts.size > count && attempts.drop(count).none { it.mutation })
                    println("FRESH $reply GET=${attempts.size - count} SET=0 SAVE=0")
                }
            }
            assertEquals(listOf(0x12 to 1), raw.writes)
        } finally {
            f.hub.close()
        }
    }

    @Test fun coldReadWithTheSameKeyAndSlotConsumesTheMissingMicOnce() = runTest {
        val dir = createTempDirectory("setting-return")
        val file = dir.resolve("pending.json").pathString
        val disk = InterruptionJournal(file)
        val writer = HubFixture(this, journalStore = disk)
        val reopened = InterruptionJournal(file)
        val cold = HubFixture(this, journalStore = reopened)
        try {
            val raw = writer.fiio(route.id)
            writer.attach(route.endpoint(writer, "start"), raw)
            val ticket = writer.setting("mic")
            disk.crashed = true
            writer.hub.close()
            val entry = assertNotNull(reopened.read())
            val elapsed = cold.clock.nowMs() - entry.startedAtMs
            assertTrue(elapsed in 0L until entry.returnWithinMs.toLong())
            assertEquals(ticket.departure.expected.fingerprint, entry.expectedFingerprint)
            val back = route.endpoint(cold, "cold")
            assertTrue(entry.requiresKey)
            assertEquals(assertNotNull(back.localUnitKey), entry.localUnitKey)
            val replies = Replies(raw, Reply.MIXED).apply { returning = true }
            val wire = InterruptionWire(this, raw.d) { error("Unexpected cut") }
            cold.map(back, wire.wrap(replies))
            cold.show(back)
            assertEquals(entry.slot, cold.slot.index)
            assertFalse("mic" in cold.read.settings)
            assertEquals(7, cold.read.settings["volume"])
            val verdict = VerificationResult.NotConfirmed("Setting unavailable")
            assertEquals(verdict, cold.connected.reconciled)
            assertEquals(verdict, cold.hub.uiState.value.verification)
            assertEquals(FailureCode.NOT_CONFIRMED, cold.hub.uiState.value.failure?.code)
            assertNull(reopened.read())
            println("COLD mic window=${entry.returnWithinMs} elapsed=$elapsed slot=${cold.slot.index} result=$verdict")
            val count = wire.attempts.size
            for (tx in wire.attempts) println("TX COLD ${tx.type} ${tx.frame.reportId} ${tx.frame.toHexString()} delivered=${tx.delivered}")
            replies.returning = false
            assertEquals(1, ReadFlow(cold.hub).read(cold.epoch).settings["mic"])
            assertNull(cold.connected.reconciled)
            assertTrue(wire.attempts.none { it.mutation })
            println("FRESH COLD GET=${wire.attempts.size - count} SET=0 SAVE=0")
            assertEquals(listOf(0x12 to 1), raw.writes)
        } finally {
            writer.hub.close()
            cold.hub.close()
            dir.toFile().deleteRecursively()
        }
    }
}
