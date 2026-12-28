@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

class PendingWriteJournalTest {
    @Test fun processDeathAfterSaveReconcilesOnlyOnceThroughAColdRead() = runTest {
        for (scenario in listOf("equal", "mismatch", "different", "late", "key", "no-key")) {
            val store = MemoryStore()
            val oldProcess = Job()
            val before = HubFixture(this, store, processScope = backgroundScope + oldProcess)
            val usb = before.usb("jcally-jm12").copy(serial = "private-unit",
                localUnitKey = if (scenario == "no-key") null else "installation-key")
            val link = KtTestLink()
            before.attach(usb, link)
            val ticket = before.save()
            assertEquals(1, link.tx.count { it.second == 0x53 })
            val entry = assertNotNull(store.read())
            assertEquals(PendingKind.PROFILE, entry.kind)
            assertEquals(ticket.departure.expected.fingerprint, entry.expectedFingerprint)
            assertFalse(store.json!!.contains("private-unit"))
            oldProcess.cancel()
            if (scenario == "late") advanceTimeBy(entry.returnWithinMs.toLong())
            if (scenario == "mismatch") link.regs.getValue(0x26)[0] = 1
            link.disconnected = false
            link.tx.clear()
            val after = HubFixture(this, store)
            if (scenario == "different") {
                val other = after.fiio()
                after.attach(after.usb("fiio-ka15"), other)
                assertTrue(other.writes.isEmpty())
            } else {
                val back = if (scenario == "key") usb.copy(localUnitKey = "other", serial = "another") else usb
                after.attach(back, link)
                assertTrue(link.tx.isNotEmpty() && link.tx.all { it.second == 0x52 })
            }
            when (scenario) {
                "equal" -> assertIs<VerificationResult.Verified>(after.connected.reconciled)
                "mismatch" -> assertIs<VerificationResult.Mismatch>(after.connected.reconciled)
                else -> assertIs<VerificationResult.NotConfirmed>(after.connected.reconciled)
            }
            assertNull(store.read())
            assertEquals(1, store.clears)
            ReadFlow(after.hub).read(after.epoch)
            assertNull(after.connected.reconciled)
            assertEquals(1, store.writes)
        }
    }

    @Test fun coldSettingChecksDeclaredAlternateRouteSlotAndValueWithoutTransmittingASet() = runTest {
        val f = HubFixture(this)
        f.attach(f.usb("fosi-audio-ds3"), FosiTestLink())
        f.setting("usb-mode")
        val encoded = assertNotNull(f.store.json)
        for (slot in listOf(7, 8)) {
            val restart = HubFixture(this, MemoryStore().apply { json = encoded })
            val read = FosiTestLink(1).apply { active = slot }
            restart.attach(restart.usb("fosi-audio-ds3", alternate = true), read)
            if (slot == 7) assertIs<VerificationResult.Verified>(restart.connected.reconciled)
            else assertIs<VerificationResult.Mismatch>(restart.connected.reconciled)
            assertTrue(0x9b !in read.commands)
            assertNull(restart.store.read())
        }
        f.hub.close()
    }

    @Test fun journalFailureStopsBeforeTxAndRepeatedIdenticalPlanSkipsFlash() = runTest {
        val f = HubFixture(this)
        val link = KtTestLink()
        val endpoint = f.usb("jcally-jm12")
        f.attach(endpoint, link)
        f.store.full = true
        val before = link.tx.size
        assertFailsWith<IllegalStateException> { f.save() }
        assertEquals(before, link.tx.size)
        f.store.full = false
        val ticket = f.save()
        link.disconnected = false
        f.show()
        f.show(endpoint)
        assertIs<VerificationResult.Verified>(ticket.awaitVerification())
        fun writes() = link.tx.count { it.second != 0x52 }
        val count = writes()
        val source = curve.copy(bands = curve.bands + curve.bands.single().copy(id = "unused", enabled = false))
        assertIs<SendResult.SkippedIdentical>(f.send.send(source, f.slot, f.epoch, true))
        assertEquals(2, source.bands.size)
        assertEquals(count, writes())
        assertNull(f.store.read())
    }

    @Test fun twinsAtRestartConsumeTheIntentWithoutLaterConfirmingEitherUnit() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        val a = f.usb("fiio-ka15")
        f.attach(a, link)
        f.setting()
        val restart = HubFixture(this, MemoryStore().apply { json = f.store.json })
        restart.show(a, restart.usb("fiio-ka15", "twin"))
        assertIs<VerificationResult.NotConfirmed>(assertIs<HubState.Ambiguous>(restart.state).reconciled)
        assertNull(restart.store.read())
        restart.attach(a, link)
        assertNull(restart.connected.reconciled)
        assertEquals(1, link.writes.size)
        f.hub.close()
    }

    @Test fun ktSettingUsesSettingReadbackAfterSaveAndClearsJournal() = runTest {
        val f = HubFixture(this)
        val link = KtTestLink()
        val e = f.usb("jcally-jm12")
        f.attach(e, link)
        val ticket = f.setting("eq-switch")
        assertEquals(PendingKind.SETTING, f.store.read()?.kind)
        f.show()
        link.disconnected = false
        f.show(e)
        assertIs<VerificationResult.Verified>(ticket.awaitVerification())
        assertEquals(1, link.tx.count { it.second == 0x53 })
        assertNull(f.store.read())
    }

    @Test fun immediateMismatchClearsJournalAndPublishesActualRead() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb("fiio-ka15"), link)
        link.drift = 2
        val result = assertIs<SendResult.Completed>(f.send.send(curve.copy(name = "FLAT"), f.slot, f.epoch, true))
        assertEquals(assertIs<VerificationResult.Mismatch>(result.verification).readBack, f.read)
        assertNull(f.store.read())
    }
}
