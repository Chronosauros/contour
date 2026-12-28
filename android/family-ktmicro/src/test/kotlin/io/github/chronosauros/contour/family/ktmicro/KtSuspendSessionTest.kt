package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.*

class KtSuspendSessionTest {
    private val model = KtRecords.load("jcally-jm12")
    private val profile = Profile("test", "KT", bands = listOf(Band("a", FilterType.PEAK, 1000.0, -3.0, 0.8)),
        preampDb = 0.0, createdAt = 0, updatedAt = 0)

    private fun exercise(block: suspend () -> Unit) {
        var completion: Result<Unit>? = null
        block.startCoroutine(object : Continuation<Unit> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) { completion = result }
        })
        checkNotNull(completion).getOrThrow()
    }

    @Test fun readChecksClosingEnableAndTreatsFlagsAsOptional() = exercise {
        val rig = KtTestLink().apply { silentFlags = true }
        val state = KtSuspendSession(model, rig).read()
        assertNull(state.digitalGain)
        assertNotNull(state.writeBlocker)
        assertEquals(listOf(0x24) + (0x26..0x2f) + listOf(0x66, 0x24, 1), rig.tx.map { it.first })
        val changed = KtTestLink().apply { changeEnable = true }
        assertFailsWith<IllegalArgumentException> { KtSuspendSession(model, changed).write(profile, true) }
        assertTrue(changed.tx.all { it.second == 0x52 })
    }

    @Test fun noTransferWithoutConsent() = exercise {
        val rig = KtTestLink()
        val session = KtSuspendSession(model, rig)
        assertFailsWith<IllegalArgumentException> { session.write(profile, false) }
        assertFailsWith<IllegalArgumentException> { session.writeSwitch(true, false) }
        assertFailsWith<IllegalArgumentException> { session.writeGlobalGain(12, false) }
        assertFailsWith<IllegalArgumentException> { session.captureForReset(false, 0) }
        assertTrue(rig.tx.isEmpty())
    }

    @Test fun timeoutAndWrongAckBothStopBeforeSave() = exercise {
        val rig = KtTestLink().apply { silentWrite = true }
        val error = assertFailsWith<LinkTimeoutException> { KtSuspendSession(model, rig).write(profile, true) }
        assertEquals("KT write acknowledgement missing at 0x24; send stopped", error.message)
        assertEquals(15, rig.tx.size)
        val wrong = KtTestLink().apply { ack = 1 }
        assertFailsWith<IllegalArgumentException> { KtSuspendSession(model, wrong).writeSwitch(true, true) }
        assertEquals(0x24 to 0x57, wrong.tx.last())
    }

    @Test fun unsavedAnalogGainRequiresImmediateReadback() = exercise {
        val rig = KtTestLink()
        val result = KtSuspendSession(model, rig).writeGlobalGain(12, true, save = false)
        assertTrue(result.verified && !result.pending)
        assertEquals(listOf(0x3b to 0x57), rig.tx.filter { it.second != 0x52 })
        assertEquals(0x3b to 0x52, rig.tx.last())
    }

    @Test fun resetTicketIsSingleUseAndNeverSaves() = exercise {
        val device = KtRecords.load("kiwi-ears-allegro-mini")
        val rig = KtTestLink()
        val session = KtSuspendSession(device, rig)
        val flow = KtResetFlow(device)
        flow.begin(session.captureForReset(true, 101))
        assertFailsWith<IllegalArgumentException> { flow.confirm(false) }
        val ticket = flow.confirm(true)
        assertFailsWith<IllegalArgumentException> { KtSuspendSession(device, rig, "different").factoryClear(ticket) }
        assertTrue(session.factoryClear(ticket).acknowledged)
        assertFailsWith<IllegalArgumentException> { session.factoryClear(ticket) }
        assertEquals(listOf(0 to 0x43), rig.tx.filter { it.second != 0x52 })
        assertEquals(listOf(3000), rig.pauses)
    }

    @Test fun unknownUserBankNeverBecomesWritableAndUnverifiedPlaybackIsNotPredicted() = exercise {
        val unknown = KtFamilyDriver.bind(model.record.copy(slots = model.record.slots.copy(user = emptySet())))
        val noBank = KtFamilyDriver.openSession(unknown, DeviceLink.UsbHid(KtTestLink()))
        val state = noBank.readState()
        assertNull(state.activeSlot)
        assertIs<WritePlan.Rejected>(noBank.planWrite(profile, SlotRef(0, SlotKind.USER), state))
        val pro = KtFamilyDriver.openSession(KtRecords.load("kiwi-ears-ad1-pro"), DeviceLink.UsbHid(KtTestLink()))
        val read = pro.readState()
        val plan = assertIs<WritePlan.Ready>(pro.planWrite(profile, requireNotNull(read.activeSlot), read))
        assertFailsWith<IllegalArgumentException> { pro.asPlayed(plan, 48000) }
    }

    /** These DACs have no preamp. AUTO on a boost, or a preamp saved for another DAC, must plan the same frames as 0 dB. */
    @Test fun boostsAndASavedPreampPlanLikeZeroPreamp() = exercise {
        val boosted = profile.copy(bands = listOf(Band("a", FilterType.PEAK, 5054.0, 4.0, 3.45), Band("b", FilterType.PEAK, 60.0, 6.0, 0.7)))
        for (id in listOf("jcally-jm12", "kiwi-ears-allegro-mini", "kiwi-ears-ad1", "kiwi-ears-ad1-pro", "moondrop-chu-ii-dsp")) {
            val session = KtFamilyDriver.openSession(KtRecords.load(id), DeviceLink.UsbHid(KtTestLink()))
            val state = session.readState()
            val slot = requireNotNull(state.activeSlot)
            val zero = assertIs<WritePlan.Ready>(session.planWrite(boosted, slot, state), id)
            for (preamp in listOf(null, -6.0)) {
                val plan = session.planWrite(boosted.copy(preampDb = preamp), slot, state)
                assertEquals(zero.fingerprint, assertIs<WritePlan.Ready>(plan, "$id preamp $preamp: $plan").fingerprint)
            }
            assertIs<WritePlan.Rejected>(session.planWrite(boosted.copy(preampDb = Double.NaN), slot, state), id)
        }
    }

    @Test fun alternateLayoutUsesOnlyItsOwnBandAndSwitchRegisters() = exercise {
        val added = object : KtModelSpec by model {
            override val registers = KtRegisterMap.kt3016
            override val added = true
            override val globalGainUserSteps: IntRange? = null
        }
        val rig = KtTestLink()
        val session = KtSuspendSession(added, rig)
        assertFailsWith<IllegalArgumentException> { session.writeGlobalGain(12, true) }
        val outcome = session.write(profile, true)
        assertTrue(outcome.pending && !outcome.verified)
        assertEquals(listOf(0x34, 0x37, 0x38, 0x3b, 0x3c, 0x3d, 0x3f, 0x39, 0x3a, 0x35, 0x36),
            rig.tx.filter { it.second == 0x57 }.map { it.first })
        assertTrue(rig.tx.none { it.first in 0x24..0x2f || it.first == 0x3e })
    }

    @Test fun guardRegistersDepartureAndOnlyFreshReadCanConfirm() = exercise {
        val rig = KtTestLink()
        val route = model.record.transports.single()
        var departure: Departure.Planned? = null
        fun open(epoch: Long) = WriteGuard(KtFamilyDriver, model, DeviceLink.UsbHid(rig), epoch, model.unit, route,
            "android", registerDeparture = { departure = it })
        val guard = open(1)
        val state = guard.session.readState()
        val slot = requireNotNull(state.activeSlot)
        val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, slot, state))
        val token = ActionToken(1, model.unit, slot.index, plan.fingerprint)
        rig.beforeSave = { assertEquals(plan.plannedDeparture, departure) }
        val result = guard.applyWrite(token, 1, model.unit, route, "android", plan, state, guard.session)
        assertIs<GuardedWriteOutcome.AwaitingReturn>(result)
        assertTrue(rig.pauses.isEmpty())
        assertIs<VerificationResult.NotConfirmed>(guard.session.verifyWrite(plan, state))
        rig.disconnected = false
        assertFailsWith<LinkClosedException> { guard.session.readState() }
        val fresh = open(2).session
        val back = fresh.readState()
        assertIs<VerificationResult.Verified>(fresh.verifyWrite(plan, back))
        rig.regs.getValue(0x26)[0] = 0
        assertIs<VerificationResult.Mismatch>(fresh.verifyWrite(plan, fresh.readState()))
        assertIs<VerificationResult.NotConfirmed>(fresh.verifyWrite(plan, back))
    }
}
