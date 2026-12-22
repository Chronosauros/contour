@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

class SessionRunnerTest {
    @Test fun detachCancelsSuspendedTransferAndRejectsQueuedActionAndOldToken() = runTest {
        val f = HubFixture(this)
        val a = f.usb("fiio-ka15")
        val link = f.fiio()
        var hang = false
        var cancelled = false
        f.attach(a, object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                if (hang) try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
                return link.request(reportId, payload, timeoutMs, matches)
            }
        })
        val epoch = f.epoch
        val slot = f.slot
        val old = f.hub.run(epoch) { c ->
            f.hub.token(c, ExpectedState(slot.index, WriteGuard.settingFingerprint("uac", 1)), true)
        }
        hang = true
        val read = async { ReadFlow(f.hub).read(epoch) }
        runCurrent()
        val queued = async {
            assertFailsWith<WriteRefusedException> { f.send.send(curve, slot, epoch, true) }.code
        }
        runCurrent()
        assertFalse(queued.isCompleted)
        f.show()
        assertTrue(cancelled && read.isCancelled)
        assertEquals(0, testScheduler.currentTime)
        assertEquals(listOf(a.id), f.closes)
        assertEquals(WriteRefusalCode.EPOCH_MISMATCH, queued.await())
        val fresh = f.fiio()
        f.attach(a, fresh)
        assertEquals(epoch + 1, f.epoch)
        val count = fresh.events.size
        assertEquals(WriteRefusalCode.EPOCH_MISMATCH, assertFailsWith<WriteRefusedException> {
            f.send.writeSetting("uac", 1, epoch, true)
        }.code)
        f.hub.run(f.epoch) { c ->
            assertEquals(WriteRefusalCode.EPOCH_MISMATCH, assertFailsWith<WriteRefusedException> {
                c.guard.writeSetting(old, c.epoch, c.unit, c.candidate.route, "android", "uac", 1,
                    f.read, c.guard.session)
            }.code)
        }
        assertEquals(count, fresh.events.size)
        assertTrue(link.writes.isEmpty())
        assertNull(f.store.read())
    }

    @Test fun queuedSettingNeverFollowsAnActiveSlotChangeInTheSameEpoch() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        var hold = false
        val gate = CompletableDeferred<Unit>()
        f.attach(f.usb("fiio-ka15"), object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                if (hold) gate.await()
                return link.request(reportId, payload, timeoutMs, matches)
            }
        })
        hold = true
        val epoch = f.epoch
        val initial = f.slot
        val refresh = async { ReadFlow(f.hub).read(epoch) }
        runCurrent()
        val setting = async {
            assertFailsWith<WriteRefusedException> { f.send.writeSetting("uac", 1, epoch, true) }.code
        }
        runCurrent()
        link.active++
        gate.complete(Unit)
        assertNotEquals(initial, refresh.await().activeSlot)
        assertEquals(WriteRefusalCode.SLOT_MISMATCH, setting.await())
        assertTrue(link.writes.isEmpty())
        assertEquals(0, f.store.writes)
    }

    @Test fun unplannedDepartureDuringPersistentWriteClearsJournalAndCancelsIo() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        val e = f.usb("fiio-ka15")
        f.attach(e, object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                val back = link.request(reportId, payload, timeoutMs, matches)
                if (link.writes.isNotEmpty()) awaitCancellation()
                return back
            }
        })
        val operation = async { f.send.send(curve, f.slot, f.epoch, true) }
        runCurrent()
        assertNotNull(f.store.read())
        assertTrue(link.writes.isNotEmpty())
        f.show()
        assertTrue(operation.isCancelled)
        assertEquals(listOf(e.id), f.closes)
        assertIs<HubState.Disconnected>(f.state)
        assertNull(f.store.read())
    }

    @Test fun wholeWriteIncludingPauseAndReadbackPrecedesQueuedRead() = runTest {
        val f = HubFixture(this)
        val raw = f.fiio()
        val pause = CompletableDeferred<Unit>()
        var stop = false
        var pauses = 0
        f.attach(f.usb("fiio-ka15"), object : ReportLink by raw {
            override suspend fun pause(ms: Int) {
                if (stop) {
                    pauses++
                    pause.await()
                }
                raw.pause(ms)
            }
        })
        stop = true
        val epoch = f.epoch
        val first = async { f.send.send(curve.copy(name = "FLAT"), f.slot, epoch, true) }
        runCurrent()
        assertEquals(1, pauses)
        assertNotNull(f.store.read())
        val before = raw.events.size
        val second = async { ReadFlow(f.hub).read(epoch) }
        runCurrent()
        assertFalse(second.isCompleted)
        assertEquals(before, raw.events.size)
        pause.complete(Unit)
        val outcome = assertIs<SendResult.Completed>(first.await())
        val state = assertIs<VerificationResult.Verified>(outcome.verification, outcome.verification.toString()).state
        assertEquals(state.fingerprint, second.await().fingerprint)
        assertNull(f.store.read())
        assertEquals(1, raw.writes.count { it.first == 25 })
    }

    @Test fun openingCanBeCancelledAndLateLinkIsClosedWithoutAnyReads() = runTest {
        val f = HubFixture(this)
        val one = f.usb("fiio-ka15")
        val late = f.fiio()
        val gate = CompletableDeferred<Unit>()
        f.beforeOpen = { withContext(NonCancellable) { gate.await() } }
        f.attach(one, late)
        val opening = assertIs<HubState.Connecting>(f.state)
        f.beforeOpen = {}
        f.attach(f.usb("fiio-ka15", "replacement"), f.fiio())
        gate.complete(Unit)
        runCurrent()
        assertTrue(late.events.isEmpty())
        assertEquals(listOf(one.id), f.closes)
        assertEquals(opening.epoch + 1, f.epoch)
        f.hub.close()
        assertEquals(f.opens, f.closes)
    }

    @Test fun readPreservesRegistersBeyondEditorAndNeverMutates() = runTest {
        val f = HubFixture(this)
        val raw = KtTestLink()
        f.attach(f.usb("jcally-jm12"), raw)
        assertTrue(f.read.bands.all { it.freqHz == 0.0 && it.q == 0.0 })
        assertEquals(f.read, ReadFlow(f.hub).read(f.epoch))
        assertTrue(raw.tx.all { it.second == 0x52 })
        assertEquals(0, f.store.writes)
    }

    @Test fun noGestureForbiddenSlotAndNonFiniteRowsNeverReachIo() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb("fiio-ka15"), link)
        val count = link.events.size
        assertFailsWith<WriteRefusedException> { f.send.send(curve, f.slot, f.epoch, false) }
        assertFailsWith<WriteRefusedException> { f.send.writeSetting("uac", 1, f.epoch, false) }
        for (slot in listOf(SlotRef(1, SlotKind.STOCK), SlotRef(10, SlotKind.BYPASS))) {
            assertIs<SendResult.Rejected>(f.send.send(curve, slot, f.epoch, true))
        }
        val invalid = curve.copy(bands = curve.bands + curve.bands.first().copy(enabled = false, q = Double.NaN))
        assertIs<SendResult.Rejected>(f.send.send(invalid, f.slot, f.epoch, true))
        assertEquals(count, link.events.size)
        assertEquals(0, f.store.writes)
    }

    @Test fun readOnlyAlternateCannotWriteAndGuardRefusalClearsIntent() = runTest {
        val f = HubFixture(this)
        val link = f.fiio("fiio-jiezi")
        f.attach(f.usb("fiio-jiezi", alternate = true), link)
        assertTrue(f.read.readOnly)
        val before = link.events.size
        assertEquals(WriteRefusalCode.READ_ONLY_TRANSPORT, assertFailsWith<WriteRefusedException> {
            f.send.writeSetting("volume", 1, f.epoch, true)
        }.code)
        assertEquals(before, link.events.size)
        assertEquals(1, f.store.writes)
        assertNull(f.store.read())
    }
}
