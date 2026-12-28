package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.*

/** Issue #96. Synthetic replies use the reported register bytes. No SAVE has been confirmed on hardware. */
class Kt0231hTest {
    private val model = KtRecords.load("jcally-pj3")
    private val hz = listOf(61, 122, 184, 248, 316, 392)
    private val profile = Profile("id", "t", bands = listOf(
        Band("a", FilterType.PEAK, 200.0, 2.0, 1.0),
        Band("b", FilterType.PEAK, 800.0, -3.0, 1.0),
        Band("c", FilterType.PEAK, 3000.0, 1.5, 2.0)),
        preampDb = 0.0, createdAt = 0, updatedAt = 0)

    private fun exercise(block: suspend () -> Unit) {
        var completion: Result<Unit>? = null
        block.startCoroutine(object : Continuation<Unit> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) { completion = result }
        })
        checkNotNull(completion).getOrThrow()
    }

    private fun pj3(switch: Int = 1) = KtTestLink().apply {
        ack = 0x4f
        regs.clear()
        regs[0x01] = byteArrayOf(0, 3, 0, 0)
        regs[0x66] = ByteArray(4)
        regs[0x24] = "2024".encodeToByteArray()
        regs[0x34] = byteArrayOf(switch.toByte(), 0, 0, 0)
        hz.forEachIndexed { index, f ->
            regs[0x35 + 2 * index] = byteArrayOf(0, 0, f.toByte(), (f shr 8).toByte())
            regs[0x36 + 2 * index] = byteArrayOf(0xbc.toByte(), 2, 0, 0)
        }
    }

    private val KtTestLink.written get() = tx.filter { it.second == 0x57 }.map { it.first }
    private fun KtTestLink.value(r: Int) = regs.getValue(r).map { it.toInt() and 255 }
    private fun KtTestLink.checkBands() {
        assertEquals((0x34..0x40).toList(), written)
        assertEquals(1, value(0x34)[0])
        assertEquals(listOf(0x14, 0, 0xc8, 0), value(0x35))
        assertEquals(listOf(0xe8, 3, 0, 0), value(0x36))
        assertEquals(listOf(0x0f, 0, 0xb8, 0x0b), value(0x39))
        assertEquals(listOf(0xd0, 7, 0, 0), value(0x3a))
        assertEquals(listOf(0, 0, 0x64, 0), value(0x3b))
        assertTrue(tx.all { (r, op) -> when (op) {
            0x52 -> r in 0x34..0x40 || r == 1 || r == 0x66
            0x57 -> r in 0x34..0x40
            0x53 -> r == 0
            else -> false
        } })
    }

    private fun ramOnly(): KtBoundDevice {
        val r = model.record
        return KtFamilyDriver.bind(r.copy(persistence = PersistenceSpec(WriteMode.RAM_ONLY),
            settings = r.settings.map { it.copy(reconnectsAfterWrite = false) },
            driver = JsonObject(r.driver + ("reconnectAfterSave" to JsonPrimitive(false)))))
    }

    /** Three boosted bands. PJ3 has no preamp, so AUTO and a saved preamp plan the same frames as 0 dB. */
    @Test fun boostsAndASavedPreampPlanLikeZeroPreamp() = exercise {
        val session = KtFamilyDriver.openSession(model, DeviceLink.UsbHid(pj3()))
        val state = session.readState()
        val slot = requireNotNull(state.activeSlot)
        val plans = listOf(0.0, null, -6.0).map {
            assertIs<WritePlan.Ready>(session.planWrite(profile.copy(preampDb = it), slot, state), "preamp $it").fingerprint
        }
        assertEquals(1, plans.distinct().size)
    }

    @Test fun type8ReadFollowsTheExistingChannelFeature() = exercise {
        val u = pj3().apply { regs.getValue(0x40)[2] = 8 }
        assertFailsWith<IllegalArgumentException> { KtSuspendSession(model, u).read() }
        val enabled = KtFamilyDriver.bind(model.record, setOf("kt-type8-read")).forUnit(model.unit)
        val snapshot = KtSuspendSession(enabled, u).read()
        assertEquals(0, snapshot.bands.last().nativeType)
        assertEquals(8, snapshot.registers.single { it.register == 0x40 }.value[2])
        assertTrue(u.written.isEmpty())
    }

    @Test fun exactLayoutAndRead() = exercise {
        assertEquals(Stage.STABLE, model.record.stage)
        assertTrue(!model.requiresTesterWatch && model.record.tested.hardwareProofs.isNotEmpty())
        assertEquals("KT0231H HIFI Audio", model.productName)
        assertEquals("KT0231H", model.registers.name)
        assertEquals(0x4f, model.registers.writeAck)
        assertEquals(0x66, model.registers.digitalGainRegister)
        assertEquals(0x34, model.registers.enableRegister)
        assertEquals((0x35..0x40).toList(), model.registers.bands.flatMap { listOf(it.gainFrequency, it.qType) })
        assertEquals(6, model.bandCount)
        assertEquals(48000.0, model.designRateHz)
        assertTrue(model.saveOnSend && !model.resetOffered)
        assertNull(model.globalGainUserSteps)
        assertNull(model.record.peq.stored.preamp)
        assertEquals("eq-switch", model.record.settings.single().id)
        val u = pj3()
        val snapshot = KtSuspendSession(model, u).read()
        assertTrue(snapshot.eqEnabled)
        assertNull(snapshot.writeBlocker)
        assertEquals(hz, snapshot.bands.map { it.storedFrequencyHz })
        assertTrue(snapshot.bands.all { it.nativeType == 0 && it.gainTenths == 0 && it.qMilli == 700 })
        assertEquals(((0x34..0x40).toList() + listOf(0x66, 0x34, 1)).map { it to 0x52 }, u.tx)
        assertFailsWith<IllegalArgumentException> { KtSuspendSession(model, u).writeGlobalGain(12, true) }
        assertTrue(u.written.isEmpty())
    }

    @Test fun saveOnlyAfterEveryAckAndFreshReadAfterReturn() = exercise {
        val u = pj3(0)
        val original = u.regs.mapValues { it.value.copyOf() }
        val session = KtSuspendSession(model, u)
        assertFalse(session.read().eqEnabled)
        val result = session.write(profile, true)
        assertTrue(result.pending && !result.verified && result.readback == null)
        u.checkBands()
        assertEquals(0 to 0x53, u.tx.last())
        assertEquals(1, u.tx.count { it.second == 0x53 })
        original.filterKeys { it !in 0x34..0x40 }.forEach { (r, v) -> assertContentEquals(v, u.regs[r]) }
        u.disconnected = false
        assertTrue(KtCodec.mismatches(requireNotNull(session.lastPlan), KtSuspendSession(model, u).read()).isEmpty())
        val on = pj3()
        KtSuspendSession(model, on).write(profile, true)
        assertEquals((0x35..0x40).toList(), on.written)
        val wrong = pj3(0).apply { ack = 3 }
        assertFailsWith<IllegalArgumentException> { KtSuspendSession(model, wrong).write(profile, true) }
        assertEquals(listOf(0x34), wrong.written)
        assertTrue(wrong.tx.none { it.second == 0x53 })
    }

    @Test fun noSaveVerifiesEveryPairInTheSameSession() = exercise {
        val ram = ramOnly()
        assertFalse(ram.saveOnSend)
        val u = pj3(0)
        val session = KtSuspendSession(ram, u)
        val result = session.write(profile, true)
        assertTrue(result.verified && !result.pending)
        u.checkBands()
        assertTrue(u.tx.none { it.second == 0x53 })
        val after = u.tx.drop(u.tx.indexOfLast { it.second == 0x57 } + 1)
        assertTrue(after.all { it.second == 0x52 })
        assertTrue((0x34..0x40).all { it to 0x52 in after })
        assertTrue(KtCodec.mismatches(requireNotNull(session.lastPlan), assertNotNull(result.readback)).isEmpty())
    }

    @Test fun switchOnlyTouches34AndUsesTheConfiguredPersistence() = exercise {
        for (m in listOf(model, ramOnly())) {
            val u = pj3()
            val out = KtSuspendSession(m, u).writeSwitch(false, true)
            assertEquals(m.saveOnSend, out.pending)
            assertEquals(!m.saveOnSend, out.verified)
            assertEquals(listOf(0x34), u.written)
            assertEquals(0, u.value(0x34)[0])
            assertEquals(if (m.saveOnSend) 1 else 0, u.tx.count { it.second == 0x53 })
        }
    }

    @Test fun chorusAndImplausibleRegistersNeverReachAWrite() = exercise {
        for ((reg, value) in listOf(0x3f to byteArrayOf(0xbc.toByte(), 2, 0, 0), 0x37 to ByteArray(4),
            0x40 to ByteArray(4), 0x34 to "ABCD".encodeToByteArray(), 0x35 to byteArrayOf(0, 0, 0xc1.toByte(), 0x5d))) {
            val u = pj3().apply { regs[reg] = value }
            val session = KtSuspendSession(model, u)
            assertFailsWith<IllegalArgumentException> { session.write(profile, true) }
            assertFailsWith<IllegalArgumentException> { session.writeSwitch(false, true) }
            assertTrue(u.tx.all { it.second == 0x52 })
        }
    }

    @Test fun allowListRejectsAdcClearDigitalGainAndForeignMaps() {
        fun classify(r: Int, op: Int, m: KtBoundDevice = model) = KtFamilyDriver.classifyFrame(m,
            WireFrame(TransportKind.USB_HID, 0x4b, byteArrayOf(r.toByte(), 0, 0, 0, op.toByte(), 0, 0, 0, 0, 0)))
        for (r in 0..127) {
            assertEquals(if (r in 0x34..0x40) FrameClass.WRITE_PERSISTENT else FrameClass.FORBIDDEN, classify(r, 0x57))
            assertEquals(FrameClass.FORBIDDEN, classify(r, 0x43))
        }
        assertEquals(FrameClass.FORBIDDEN, classify(0, 0x53, ramOnly()))
        assertFailsWith<IllegalArgumentException> { KtFamilyDriver.bind(model.record.copy(variant = null)) }
        for (key in listOf("globalGainRegister", "clearCommand", "writeAck")) {
            val bad = JsonObject(model.record.driver + (key to JsonPrimitive(3)))
            assertFailsWith<IllegalArgumentException> { KtFamilyDriver.bind(model.record.copy(driver = bad)) }
        }
    }

    @Test fun guardRequiresConsentAndComparesTheActualReadForBothModes() = exercise {
        for (m in listOf(model, ramOnly())) {
            val u = pj3(0)
            val route = m.record.transports.single()
            var departure: Departure.Planned? = null
            fun open(epoch: Long) = WriteGuard(KtFamilyDriver, m, DeviceLink.UsbHid(u), epoch, m.unit,
                route, "android", registerDeparture = { departure = it })
            val guard = open(1)
            val state = guard.session.readState()
            val slot = assertNotNull(state.activeSlot)
            val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, slot, state))
            assertFailsWith<IllegalArgumentException> { guard.session.asPlayed(plan, 48000) }
            suspend fun send(epoch: Long) = guard.applyWrite(ActionToken(epoch, m.unit, slot.index, plan.fingerprint),
                1, m.unit, route, "android", plan, state, guard.session)
            assertFailsWith<WriteRefusedException> { send(0) }
            assertTrue(u.written.isEmpty())
            u.beforeSave = { assertEquals(assertNotNull(plan.plannedDeparture), departure) }
            val result = send(1)
            u.checkBands()
            if (m.saveOnSend) {
                assertIs<GuardedWriteOutcome.AwaitingReturn>(result)
                assertIs<VerificationResult.NotConfirmed>(guard.session.verifyWrite(plan, state))
                assertFailsWith<LinkClosedException> { guard.session.readState() }
                u.disconnected = false
                val fresh = open(2).session
                assertIs<VerificationResult.Verified>(fresh.verifyWrite(plan, fresh.readState()))
                u.regs.getValue(0x40)[0] = 0
                assertIs<VerificationResult.Mismatch>(fresh.verifyWrite(plan, fresh.readState()))
            } else {
                assertNull(departure)
                assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification)
                assertTrue(u.tx.none { it.second == 0x53 })
            }
        }
    }
}
