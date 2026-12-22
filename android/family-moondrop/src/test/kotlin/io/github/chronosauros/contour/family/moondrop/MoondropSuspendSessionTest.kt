package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.*

class MoondropSuspendSessionTest {
    private val dawn = loadModel(false)
    private val mini = loadModel(true)
    private val profile = Profile("p", "EQ", bands = listOf(Band("1", FilterType.PEAK, 500.0, -2.7, 1.0)),
        preampDb = -5.0, createdAt = 0, updatedAt = 0)

    private fun sync(block: suspend () -> Unit) {
        var done: Result<Unit>? = null
        block.startCoroutine(object : Continuation<Unit> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) { done = result }
        })
        checkNotNull(done).getOrThrow()
    }

    private suspend fun WriteGuard.send(bank: MoondropTestLink, state: DacState, plan: WritePlan.Ready): GuardedWriteOutcome =
        applyWrite(ActionToken(1, state.unit, plan.slot.index, plan.fingerprint), 1, state.unit,
            bank.device.record.transports.single(), "android", plan, state, session)

    @Test fun guardedDawnHonoursActiveBankAndSkipsIdentical() = sync {
        for (index in listOf(7, 9)) {
            val bank = MoondropTestLink(dawn, index)
            val guard = bank.guard()
            val state = guard.session.readState()
            val slot = SlotRef(index, SlotKind.USER)
            assertEquals(slot, state.activeSlot)
            assertIs<WritePlan.Rejected>(guard.session.planWrite(profile, SlotRef(16 - index, SlotKind.USER), state))
            val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, slot, state))
            assertEquals(8, guard.session.asPlayed(plan, 96000).size)
            val done = assertIs<GuardedWriteOutcome.Completed>(guard.send(bank, state, plan))
            val read = assertIs<VerificationResult.Verified>(done.verification).state
            assertEquals(slot, read.activeSlot)
            assertEquals(13, done.applied.framesSent)
            assertEquals("010f0107", bank.writes.first())
            assertEquals(listOf("01230200fb", "010302ccff", "010100"), bank.writes.takeLast(3))
            assertEquals(listOf(160) + List(8) { 35 } + listOf(60, 65, 65, 200), bank.pauses)
            val again = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, slot, read))
            assertEquals(GuardedWriteOutcome.SkippedIdentical, guard.send(bank, read, again))
            assertEquals(13, bank.writes.size)
        }
    }

    @Test fun shortOutputCanReadButCannotPlanAWrite() = sync {
        for (device in listOf(dawn, mini)) {
            val bank = MoondropTestLink(device, 7)
            val short = object : ReportLink by bank {
                override val capabilities = LinkCapabilities(false, false) { _, kind ->
                    if (kind == ReportKind.INPUT) 63 else 6
                }
            }
            val stateful = MoondropFamilyDriver.openSession(device, DeviceLink.UsbHid(short))
            val current = stateful.readState()
            assertTrue(current.readOnly)
            assertIs<WritePlan.Rejected>(stateful.planWrite(profile, current.activeSlot!!, current))
            assertTrue(bank.writes.isEmpty())
        }
    }

    @Test fun noWritesOnStockChangedBankOrStalePlan() = sync {
        val bank = MoondropTestLink(dawn, 1)
        val guard = bank.guard()
        val stock = guard.session.readState()
        assertEquals("The DAC is on EQ index 1, one of its own presets. Switch the DAC to its PEQ mode " +
            "(EQ index 7 or 9): HOLD TO SEND writes the EQ the DAC is on.", stock.notices.single())
        val slot = SlotRef(9, SlotKind.USER)
        assertIs<WritePlan.Rejected>(guard.session.planWrite(profile, slot, stock))
        bank.index = 9
        val state = guard.session.readState()
        assertTrue(state.notices.isEmpty())
        val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, slot, state))
        assertFailsWith<IllegalArgumentException> { guard.send(bank, state, plan.copy()) }
        bank.index = 7
        assertFailsWith<IllegalArgumentException> { guard.send(bank, state, plan) }
        assertTrue(bank.writes.isEmpty())
    }

    @Test fun dawnPreGainOnlyOnActiveUserBankWithNoSave() = sync {
        for (d in listOf(dawn, mini)) {
            val bank = MoondropTestLink(d, if (d.freedspMini) 7 else 9)
            val guard = bank.guard()
            val state = guard.session.readState()
            val route = d.record.transports.single()
            suspend fun change(id: String) = guard.writeSetting(
                ActionToken(1, d.unit, bank.index, WriteGuard.settingFingerprint(id, -1)),
                1, d.unit, route, "android", id, -1, state, guard.session)
            for (id in listOf("global-gain", "eq-index")) {
                assertFailsWith<WriteRefusedException> { change(id) }
            }
            if (d.freedspMini) {
                assertFailsWith<WriteRefusedException> { change("pre-gain") }
                val slot = requireNotNull(state.activeSlot)
                assertFailsWith<UnsupportedOperationException> {
                    guard.selectSlot(ActionToken(1, d.unit, 7, WriteGuard.slotFingerprint(slot)),
                        1, d.unit, route, "android", slot, state, guard.session)
                }
                assertTrue(bank.writes.isEmpty())
            } else {
                val result = assertIs<GuardedWriteOutcome.Completed>(change("pre-gain"))
                assertIs<VerificationResult.Verified>(result.verification)
                assertEquals(listOf("012302e6ff"), bank.writes)
            }
        }
    }

    @Test fun miniPreGainOrderingAndFinalVerification() = sync {
        for (gain in listOf(-5.0, -1.0, -2.0)) {
            val bank = MoondropTestLink(mini, 7)
            val guard = bank.guard()
            val state = guard.session.readState()
            assertEquals("Contour writes to Custom EQ (slot 7) only", state.notices.single())
            val slot = requireNotNull(state.activeSlot)
            val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile.copy(preampDb = gain), slot, state))
            val result = assertIs<GuardedWriteOutcome.Completed>(guard.send(bank, state, plan))
            assertEquals(gain, assertIs<VerificationResult.Verified>(result.verification).state.preampDb)
            assertEquals(if (gain == -2.0) 11 else 12, result.applied.framesSent)
            val events = bank.events.drop(20)
            val lower = if (gain < -2) listOf("0123", "8023") else emptyList()
            val raise = if (gain > -2) listOf("0123") else emptyList()
            assertEquals(lower + List(8) { "0109" } + "010a" + List(8) { "8009" } + raise +
                listOf("8023", "0101", "0104", "800c") + List(8) { "8009" } + "8023", events)
        }
    }

    @Test fun miniChangedFillStopsBeforeFirstMutation() = sync {
        val bank = MoondropTestLink(mini, 7)
        val guard = bank.guard()
        val state = guard.session.readState()
        val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, state.activeSlot!!, state))
        bank.rows[1][27]++
        assertFailsWith<IllegalArgumentException> { guard.send(bank, state, plan) }
        assertTrue(bank.writes.isEmpty())
    }

    @Test fun miniRefusesBadSlotIncompleteReadAndPreflightWithoutMutations() = sync {
        val bank = MoondropTestLink(mini, 3)
        val session = MoondropSuspendSession(mini, bank)
        assertFailsWith<IllegalArgumentException> { session.writeMini(profile.bands, true, 1.0) }
        assertFailsWith<IllegalArgumentException> { session.writeMini(profile.bands, false) }
        assertTrue(bank.events.isEmpty())
        assertFailsWith<WriteRefused> { session.writeMini(profile.bands, true, -1.0) }
        bank.index = 7
        bank.silent = 4
        assertFailsWith<WriteRefused> { session.writeMini(profile.bands, true, -1.0) }
        assertEquals(listOf(50), bank.pauses)
        assertTrue(bank.writes.isEmpty())
    }

    @Test fun corruptCoefficientAfterSaveIsNeverVerified() = sync {
        for (d in listOf(dawn, mini)) {
            val bank = MoondropTestLink(d, 7).also { it.corruptAt = 3 }
            val guard = bank.guard()
            val state = guard.session.readState()
            val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, state.activeSlot!!, state))
            val done = assertIs<GuardedWriteOutcome.Completed>(guard.send(bank, state, plan))
            assertIs<VerificationResult.Mismatch>(done.verification)
            assertTrue(bank.saved)
        }
    }
}
