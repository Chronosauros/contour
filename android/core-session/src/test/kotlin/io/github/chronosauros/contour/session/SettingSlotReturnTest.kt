package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.io.path.createTempDirectory
import kotlin.io.path.pathString
import kotlin.test.*
import kotlinx.coroutines.test.runTest

/** A correlated slot byte outside the JA11 map is neither another bank nor evidence
 * for measuring the mic on USER 3. Allegro Mini has one unnumbered bank and no slot byte to read. */
class SettingSlotReturnTest {
    private enum class Case(val slot: Int, val mic: Int?) {
        MATCH(3, 1), DIFFERENT(3, 0), INVALID(3, 2),
        STOCK(1, 1), STOCK_INVALID(1, 2),
        UNKNOWN(255, 1), UNKNOWN_DIFFERENT(255, 0), UNKNOWN_INVALID(255, 2),
        UNKNOWN_SILENT(255, null), FOREIGN(255, 1),
    }

    @Test fun liveKnownSlotAndMatchingMic() = checkReturn(false, Case.MATCH)
    @Test fun coldKnownSlotAndMatchingMic() = checkReturn(true, Case.MATCH)
    @Test fun liveKnownSlotAndDifferentMic() = checkReturn(false, Case.DIFFERENT)
    @Test fun coldKnownSlotAndDifferentMic() = checkReturn(true, Case.DIFFERENT)
    @Test fun liveKnownSlotAndMissingMic() = checkReturn(false, Case.INVALID)
    @Test fun coldKnownSlotAndMissingMic() = checkReturn(true, Case.INVALID)
    @Test fun liveChangedSlot() = checkReturn(false, Case.STOCK)
    @Test fun coldChangedSlot() = checkReturn(true, Case.STOCK)
    @Test fun liveChangedSlotAndMissingMic() = checkReturn(false, Case.STOCK_INVALID)
    @Test fun coldChangedSlotAndMissingMic() = checkReturn(true, Case.STOCK_INVALID)
    @Test fun liveUnknownSlotAndMatchingMic() = checkReturn(false, Case.UNKNOWN)
    @Test fun coldUnknownSlotAndMatchingMic() = checkReturn(true, Case.UNKNOWN)
    @Test fun liveUnknownSlotAndDifferentMic() = checkReturn(false, Case.UNKNOWN_DIFFERENT)
    @Test fun coldUnknownSlotAndDifferentMic() = checkReturn(true, Case.UNKNOWN_DIFFERENT)
    @Test fun liveUnknownSlotAndMissingMic() = checkReturn(false, Case.UNKNOWN_INVALID)
    @Test fun coldUnknownSlotAndMissingMic() = checkReturn(true, Case.UNKNOWN_INVALID)
    @Test fun liveSilencePrecedesUnknownSlot() = checkReturn(false, Case.UNKNOWN_SILENT)
    @Test fun coldSilencePrecedesUnknownSlot() = checkReturn(true, Case.UNKNOWN_SILENT)
    @Test fun liveForeignUnitIsRejectedBeforeSlotComparison() = checkReturn(false, Case.FOREIGN)
    @Test fun coldForeignUnitIsRejectedBeforeSlotComparison() = checkReturn(true, Case.FOREIGN)
    @Test fun liveGainOnASingleBank() = checkReturn(false, null)
    @Test fun coldGainOnASingleBank() = checkReturn(true, null)

    private class Disk(val journal: InterruptionJournal) : JournalStore by journal {
        var consumed = 0
        override fun clear() {
            if (!journal.crashed && journal.read() != null) consumed++
            journal.clear()
        }
    }

    // Only the two slot bytes and the mic reply on the first return can be faulty.
    // InterruptionWire applies the driver's matcher to the resulting bytes.
    private class Replies(val link: ReportLink, val case: Case) : ReportLink by link {
        var returning = false
        val slots = mutableListOf<Int>()
        var mic: Int? = null

        override suspend fun request(
            reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
        ): ByteArray {
            val rx = link.request(reportId, payload, timeoutMs, matches)
            if (!returning || payload[0] != 0xbb.toByte()) return rx
            return rx.copyOf().apply {
                when (payload[4].toInt()) {
                    0x16 -> {
                        assertEquals(if (case.slot == 1) 1 else 3, this[6].toInt())
                        this[6] = case.slot.toByte()
                        slots += this[6].toInt() and 255
                    }
                    0x12 -> {
                        assertEquals(1, this[6].toInt())
                        this[6] = case.mic?.toByte() ?: throw LinkTimeoutException("No mic reply")
                        mic = this[6].toInt()
                    }
                }
            }
        }
    }

    private fun trace(tag: String, phase: String, attempts: List<Transfer>, readSize: Int) {
        val gets = attempts.count { !it.mutation }
        val mutations = attempts.size - gets
        val saves = attempts.count { it.mutation && it.frame.bytes[4].toInt() in listOf(0x53, 0x19) }
        println("SLOT-IO $tag $phase GET=$gets RX=${attempts.count { !it.mutation && it.replied }} " +
            "SET=${mutations - saves} SAVE=$saves mutations=$mutations")
        for (tx in attempts) println("SLOT-TX $tag $phase ${tx.type} ${tx.frame.reportId} " +
            "${tx.frame.toHexString()} delivered=${tx.delivered} replied=${tx.replied}")
        if (phase != "write") {
            assertEquals(0, mutations)
            assertEquals(readSize, gets)
        }
    }

    private fun checkReturn(cold: Boolean, case: Case?) = runTest {
        val tag = (if (cold) "cold-" else "live-") + (case?.name ?: "GAIN")
        val route = InterruptionRoute(if (case == null) "kiwi-ears-allegro-mini" else "fiio-ja11")
        val id = if (case == null) "global-gain" else "mic"
        val target = if (case == null) 12 else 1
        val expected = SlotRef(if (case == null) 0 else 3, SlotKind.USER)
        val dir = createTempDirectory("setting-slot")
        fun disk() = Disk(InterruptionJournal(dir.resolve("pending.json").pathString))
        val first = disk()
        val writer = HubFixture(this, journalStore = first)
        val hubs = mutableListOf(writer)
        fun restart(store: Disk) = HubFixture(this, journalStore = store).also { hubs += it }
        try {
            val start = route.endpoint(writer, "start")
            val fiio = case?.let { writer.fiio(route.id) }
            val kt = if (case == null) KtTestLink() else null
            val replies = case?.let { Replies(requireNotNull(fiio), it) }
            val wire = InterruptionWire(this, writer.catalog.bind(route.id, ReleaseChannel.BETA)) { error("No cuts") }
            fun record(phase: String) {
                trace(tag, phase, wire.attempts, if (kt != null) 15 else 14)
                wire.arm(null)
            }
            val link = wire.wrap(replies ?: requireNotNull(kt))
            writer.map(start, link)
            writer.show(start)
            val epoch = writer.epoch
            assertEquals(expected, writer.read.activeSlot)
            assertEquals(if (case == null) 13 else 0, writer.read.settings[id])
            record("initial")
            val ticket = writer.setting(id, target)
            val saved = assertNotNull(first.read())
            assertEquals(PendingKind.SETTING, saved.kind)
            assertEquals(id, saved.settingId)
            assertEquals(target, saved.settingValue)
            assertEquals(expected.index, ticket.departure.expected.slot)
            assertEquals(expected.index, saved.slot)
            assertEquals(ticket.departure.expected.fingerprint, saved.expectedFingerprint)
            assertTrue(saved.requiresKey && !start.serial.isNullOrBlank() && !saved.localUnitKey.isNullOrBlank())
            assertTrue(start.localUnitKey == saved.localUnitKey)
            if (kt != null) assertEquals(listOf(0x3b to 0x57, 0 to 0x53), kt.tx.filter { it.second != 0x52 })
            else assertEquals(listOf(0x12 to 1), requireNotNull(fiio).writes)
            assertEquals(if (case == null) 2 else 1, wire.attempts.count { it.mutation })
            record("write")

            if (cold) {
                first.journal.crashed = true
                writer.hub.close()
            } else writer.show()
            val store = if (cold) disk() else first
            val hub = if (cold) restart(store) else writer
            val foreign = case == Case.FOREIGN
            val back = route.endpoint(hub, "return", twin = foreign)
            assertTrue(start.id != back.id && !back.serial.isNullOrBlank() && !back.localUnitKey.isNullOrBlank())
            assertEquals(foreign, start.serial != back.serial)
            assertEquals(foreign, saved.localUnitKey != back.localUnitKey)
            assertEquals(saved, store.read())
            val elapsed = hub.clock.nowMs() - saved.startedAtMs
            assertTrue(elapsed in 0L until saved.returnWithinMs.toLong())
            kt?.disconnected = false
            if (case?.slot == 1) requireNotNull(fiio).active = 1
            replies?.returning = true
            hub.map(back, link)
            hub.show(back)
            val connected = hub.connected
            val result = if (cold) assertNotNull(connected.reconciled) else ticket.awaitVerification()
            val ui = hub.hub.uiState.value
            val state = connected.dacState
            val pending = store.read()
            println("SLOT-RESULT $tag expected=${saved.slot} device=${fiio?.active} slots=${replies?.slots} " +
                "micRX=${replies?.mic} window=${saved.returnWithinMs} elapsed=$elapsed " +
                "verdict=${result::class.simpleName} kind=${(result as? VerificationResult.NotConfirmed)?.kind} " +
                "snapshot=${state != null} slot=${state?.activeSlot?.index} $id=${state?.settings?.get(id)} " +
                "reconciled=${connected.reconciled != null} ui=${ui.failure?.code} revision=${ui.readRevision} " +
                "pending=${pending != null} consumed=${store.consumed}")
            assertSame(connected, ui.hub)
            assertSame(result, ui.verification)
            assertEquals(foreign, connected.unit.serial != start.serial)
            if (!cold) {
                assertEquals(epoch + 1, hub.epoch)
                assertNull(connected.reconciled)
            }
            assertNull(pending)
            assertEquals(1, store.consumed)
            if (case != null) {
                assertEquals(if (case.slot == 1) 1 else 3, fiio?.active)
                assertEquals(listOf(case.slot, case.slot), assertNotNull(replies).slots.toList())
                assertEquals(case.mic, replies.mic)
                val attempts = wire.attempts
                assertEquals(14, attempts.size)
                assertEquals(2, attempts.count { it.frame.bytes[4].toInt() == 0x16 && it.replied })
                assertEquals(case.mic != null, attempts.single { it.frame.bytes[4].toInt() == 0x12 }.replied)
                assertEquals(if (case.mic == null) 13 else 14, attempts.count { it.replied })
            }

            // Keep the recovery traffic separate even when the captured verdict is wrong.
            record("return")
            replies?.returning = false
            val fresh = ReadFlow(hub.hub).read(hub.epoch)
            record("fresh")
            val revision = hub.hub.uiState.value.readRevision
            println("SLOT-FRESH $tag revision=${ui.readRevision}->$revision slot=${fresh.activeSlot?.index} " +
                "$id=${fresh.settings[id]} pending=${store.read() != null}")
            assertEquals(ui.readRevision + 1, revision)
            // HubState can conflate equal reads. The revisioned UI publishes the fresh object.
            assertNotSame(state, fresh)
            assertSame(fresh, assertIs<HubState.Connected>(hub.hub.uiState.value.hub).dacState)
            assertEquals(fresh, hub.read)
            assertEquals(fiio?.active ?: 0, fresh.activeSlot?.index)
            assertEquals(target, fresh.settings[id])
            assertNull(hub.connected.reconciled)
            assertNull(store.read())
            hub.hub.close()
            assertEquals(1, store.consumed)

            val nextDisk = disk()
            val next = restart(nextDisk)
            val again = route.endpoint(next, "again")
            next.map(again, link)
            next.show(again)
            record("restart")
            val last = next.hub.uiState.value
            println("SLOT-RESTART $tag slot=${next.read.activeSlot?.index} $id=${next.read.settings[id]} " +
                "reconciled=${next.connected.reconciled != null} ui=${last.failure?.code} pending=${nextDisk.read() != null}")
            assertEquals(target, next.read.settings[id])
            assertNull(next.connected.reconciled)
            assertNull(last.verification)
            assertNull(last.failure)
            assertNull(nextDisk.read())
            assertEquals(0, nextDisk.consumed)
            checkVerdict(case, cold, result, ui, state)
        } finally {
            hubs.forEach { it.hub.close() }
            dir.toFile().deleteRecursively()
        }
    }

    private fun checkVerdict(
        case: Case?, cold: Boolean, result: VerificationResult, ui: SessionUiState, state: DacState?,
    ) {
        val operation = if (cold) BusyKind.READ else BusyKind.VERIFY
        when (case) {
            null, Case.MATCH -> {
                assertSame(assertNotNull(state), assertIs<VerificationResult.Verified>(result).state)
                assertNull(ui.failure)
            }
            Case.DIFFERENT, Case.STOCK, Case.STOCK_INVALID -> {
                val mismatch = assertIs<VerificationResult.Mismatch>(result)
                assertSame(assertNotNull(state), mismatch.readBack)
                assertEquals(if (case.slot == 1) "Slot differs" else "Setting differs", mismatch.reason)
                assertEquals(SessionFailure(FailureCode.MISMATCH, operation), ui.failure)
            }
            else -> {
                val unconfirmed = assertIs<VerificationResult.NotConfirmed>(result)
                val silent = case == Case.UNKNOWN_SILENT
                assertEquals(if (silent) NotConfirmedKind.SILENT else NotConfirmedKind.UNKNOWN, unconfirmed.kind)
                if (case == Case.FOREIGN) {
                    assertEquals(if (cold) "Cannot identify the previous device" else "A different device returned",
                        unconfirmed.reason)
                }
                // A rejected live return starts ordinary discovery on the other unit.
                if (case == Case.FOREIGN && !cold) assertNull(ui.failure)
                else assertEquals(SessionFailure(FailureCode.NOT_CONFIRMED, operation), ui.failure)
                if (!cold && case != Case.FOREIGN) {
                    assertNull(state)
                    assertNull(ui.capabilities)
                    return
                }
            }
        }
        // A cold read describes the current device even when the previous action is unconfirmed.
        val current = assertNotNull(state)
        if (case == null) {
            assertEquals(SlotRef(0, SlotKind.USER), current.activeSlot)
            assertEquals(12, current.settings["global-gain"])
        } else {
            assertEquals(case.slot.takeUnless { it == 255 }, current.activeSlot?.index)
            assertEquals(case.mic?.takeIf { it in 0..1 }, current.settings["mic"])
            if (case.slot == 255) assertFalse(assertNotNull(ui.capabilities).settings.single { it.spec.id == "mic" }.writable)
        }
    }
}
