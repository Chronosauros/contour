@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json

internal suspend fun refused(code: WriteRefusalCode, action: suspend () -> Unit) {
    assertEquals(code, assertFailsWith<WriteRefusedException> { action() }.code)
}

class QueueScanTest {
    private class PauseLink(val raw: ReportLink) : ReportLink by raw {
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun request(
            reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
        ): ByteArray {
            gate?.await()
            return raw.request(reportId, payload, timeoutMs, matches)
        }
    }

    @Test fun coalesceDuringWriteAndGapAndRequireEveryGesture() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        val block = PauseLink(link)
        f.attach(f.usb("fiio-ka15"), block)
        val queue = f.hub.settings
        val epoch = f.epoch
        refused(PLATFORM_BLOCKED) { queue.write("filter", 1, epoch, false) }
        block.gate = CompletableDeferred()
        fun tap(value: Int) = async { queue.write("filter", value, epoch, true) }
        val first = tap(1)
        runCurrent()
        assertEquals(BusyKind.SETTING, f.hub.uiState.value.busy)
        val second = tap(2)
        val third = tap(3)
        runCurrent()
        assertNull(second.await())
        block.gate!!.complete(Unit)
        runCurrent()
        assertIs<SendResult.Completed>(first.await())
        val last = tap(2)
        runCurrent()
        assertNull(third.await())
        assertEquals(1, link.writes.size)
        advanceTimeBy(300)
        runCurrent()
        assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(last.await()).verification)
        assertEquals(listOf(3 to 1, 3 to 2), link.writes)
        assertIs<SendResult.SkippedIdentical>(queue.write("filter", 2, epoch, true))
        assertEquals(2, link.writes.size)
    }

    @Test fun quietFilterAndReconnectingSetting() = runTest {
        val f = HubFixture(this)
        val id = "aful-ember-01"
        val link = f.walk(id)
        f.attach(f.usb(id), link)
        val q = f.hub.settings
        val filter = "ember-filter"
        val cap = f.hub.uiState.value.capabilities!!.settings.single { it.spec.id == filter }
        assertTrue(cap.writable && cap.quietAudioRequired)
        refused(PLATFORM_BLOCKED) { q.write(filter, 4, f.epoch, true) }
        assertTrue(link.sent.isEmpty())
        val done = assertIs<SendResult.Completed>(q.write(filter, 4, f.epoch, true, true))
        assertIs<VerificationResult.Verified>(done.verification)
        assertEquals(4, f.read.settings[filter])
        assertEquals(5, link.filter)
        val dac = f.fiio()
        f.attach(f.usb("fiio-ka15"), dac)
        val ticket = assertIs<SendResult.AwaitingReturn>(q.write("uac", 1, f.epoch, true))
        f.show()
        f.attach(f.usb("fiio-ka15", "alt", true), dac)
        assertIs<VerificationResult.Verified>(ticket.awaitVerification())
        assertEquals(listOf(32 to 1), dac.writes)
    }

    @Test fun pendingTapCannotFollowDetachOrSlotChange() = runTest {
        for (detach in listOf(false, true)) {
            val f = HubFixture(this)
            val link = f.fiio()
            val block = PauseLink(link)
            f.attach(f.usb("fiio-ka15"), block)
            val epoch = f.epoch
            block.gate = CompletableDeferred()
            val read = async { ReadFlow(f.hub).read(epoch) }
            runCurrent()
            val tap = async {
                refused(if (detach) EPOCH_MISMATCH else SLOT_MISMATCH) {
                    f.hub.settings.write("filter", 1, epoch, true)
                }
            }
            runCurrent()
            if (detach) {
                f.show()
                assertTrue(tap.isCompleted && read.isCancelled)
                f.attach(f.usb("fiio-ka15", "new"), link)
                refused(EPOCH_MISMATCH) { f.hub.settings.write("filter", 1, epoch, true) }
            } else {
                link.active++
                block.gate!!.complete(Unit)
                read.await()
            }
            tap.await()
            assertTrue(link.writes.isEmpty())
        }
    }

    @Test fun ds3OnlyReadsActiveBankAndLocalLabelsNeverSelectOrExposeIdentity() = runTest {
        val f = HubFixture(this)
        val link = FosiTestLink()
        f.attach(f.usb("fosi-audio-ds3", "os-handle").copy(serial = "raw-serial"), link)
        val slots = f.hub.slots
        val ledger = slots.scan(f.epoch)
        assertEquals(setOf(7), ledger.fingerprints.keys)
        val name = slots.renameLocal(7, "Live", f.epoch)
        val json = Json.encodeToString(name)
        assertFalse("os-handle" in json || "raw-serial" in json)
        assertEquals(name, Json.decodeFromString<SlotLedger>(json))
        assertEquals("Live", slots.scan(f.epoch, true).names[7])
        val other = SlotRef(8, SlotKind.USER)
        refused(PLATFORM_BLOCKED) { slots.selectSlot(other, f.epoch, false) }
        refused(SLOT_NOT_USER) { slots.selectSlot(SlotRef(1, SlotKind.STOCK), f.epoch, true) }
        assertTrue(link.commands.none { it in setOf(0x92, 0x8c, 0x8d) })
        assertIs<VerificationResult.Verified>(slots.selectSlot(other, f.epoch, true))
        assertEquals(other, f.slot)
        assertEquals(1, link.commands.count { it == 0x92 })
    }

    @Test fun consentedScanSelectsOnlyUsersAndRestoresStart() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb("fiio-ka15"), link)
        val slots = f.hub.slots
        slots.scan(f.epoch)
        assertTrue(link.writes.isEmpty())
        assertEquals(setOf(7, 8, 9), slots.scan(f.epoch, true).fingerprints.keys)
        assertEquals(listOf(22 to 8, 22 to 9, 22 to 7), link.writes)
        assertEquals(7, f.slot.index)
    }

    @Test fun detachMidScanNeverSelectsOnReplacementOrStoresPartialResults() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb("fiio-ka15"), object : ReportLink by link {
            override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                matches: (ByteArray) -> Boolean): ByteArray {
                if (link.active == 8) awaitCancellation()
                return link.request(reportId, payload, timeoutMs, matches)
            }
        })
        val scan = async { f.hub.slots.scan(f.epoch, true) }
        runCurrent()
        assertEquals(8, link.active)
        val next = f.fiio()
        f.attach(f.usb("fiio-ka15", "new"), next)
        assertTrue(scan.isCancelled && next.writes.isEmpty())
        assertEquals(listOf(22 to 8), link.writes)
        assertNull(f.ledger.read("fiio-ka15", "usb-hid"))
        assertIs<SlotScanState.Idle>(f.hub.uiState.value.scan)
    }
}
