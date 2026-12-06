package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.FiioRegisters
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.NativeSession
import io.github.chronosauros.contour.core.native.NativeState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A TEST DAC (added after TEST EQ) READS what it does not offer: the read decodes every type of the family the template knows (FiiO 0-6, KT 0, 3 and 4), only the offer and the plan are PEAK. A slot that holds a shelf
 * shows as it is, as a FROM DAC profile; a send with a shelf is refused with the sentence for a type that is not offered; nothing is ever turned into a PEAK. The owner's Tiny A, USER3 with a HIGH SHELF: the slot scan ended
 * with "Unsupported native filter type 2; never coerce to PK" and a KT unit with a shelf in its current EQ would have been refused the same way (02.12.2026).
 */
class AddedShelfReadTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private fun peaks() = Profile("id", "t", bands = listOf(
        Band("a", FilterType.PEAK, 105.0, 4.0, 0.9), Band("b", FilterType.PEAK, 1000.0, -3.0, 2.0), Band("c", FilterType.PEAK, 8000.0, 2.5, 1.2)), preampDb = 0.0, createdAt = 0, updatedAt = 0)
    private fun tenBands(special: (Int) -> FiioRegisters?) = List(10) { i -> special(i) ?: FiioRegisters(i, 100 * (i + 1), 0, 100, 0) }
    private fun withLowPass() = peaks().copy(bands = peaks().bands + Band("s", FilterType.LOW_PASS, 5000.0, 0.0, 0.7))

    @Test fun `a FiiO USER3 that holds a HIGH SHELF is scanned and read as it is, shows as a FROM DAC profile, a pass filter send is refused and a PEAK send is VERIFIED`() {
        val t = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0999, "SNOWSKY TINY B", 10)))
        assertEquals(AddedDac.OFFERED_TYPES, t.caps.types, "PEAK and both shelves are offered, no pass filter")
        val port = NativeIntegrationTest.FiioPort(t)
        port.state = port.state.copy(count = 10, bands = tenBands { i -> if (i == 2) FiioRegisters(2, 8000, -30, 70, 2) else null }) // band 3 is a HIGH SHELF, -3.0 dB, 8 kHz
        val session = NativeSession(t, port)
        // the connect read and the scan of the USER slots: none of them aborts
        val connect = session.read() as NativeState.Fiio
        assertEquals(10, connect.raw.count)
        for (slot in t.fiio!!.userSlots.sorted()) {
            val s = session.readSlot(slot, explicitUserAction = true)
            assertEquals(slot, s.slot)
            // the slot's EQ opens as a FROM DAC profile with the shelf as it is
            val eq = s.importExact()
            assertEquals(FilterType.HIGH_SHELF, eq.bands[2].type); assertEquals(8000.0, eq.bands[2].freqHz); assertEquals(-3.0, eq.bands[2].gainDb)
            assertEquals(FilterType.PEAK, eq.bands[0].type)
        }
        // a profile with a LOW PASS is refused with the sentence for a type that is not offered, by the target and by the planner
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"))
        assertFailsWith<IllegalArgumentException> { NativeSession(t, NativeIntegrationTest.FiioPort(t)).write(withLowPass(), true) }
        // and a PEAK send is written and read back as VERIFIED
        val ok = NativeSession(t, NativeIntegrationTest.FiioPort(t)).write(peaks(), true)
        assertTrue(ok.verified, ok.reason)
    }

    @Test fun `a code that no type of the family has is still not readable - it fails, it is never coerced`() {
        val t = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0999, "SNOWSKY TINY B", 10)))
        val port = NativeIntegrationTest.FiioPort(t)
        port.state = port.state.copy(count = 10, bands = tenBands { i -> if (i == 1) FiioRegisters(1, 1000, 0, 100, 9) else null })
        assertFailsWith<IllegalArgumentException> { NativeSession(t, port).read() }
    }

    @Test fun `a KT unit with a LOW SHELF in its current EQ connects, shows as a FROM DAC profile, refuses a pass filter send and takes a PEAK send VERIFIED`() {
        val t = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0113, "Kiwi Ears AD1 Pro", 5, 48000)))
        val model = requireNotNull(t.ktMicro)
        assertEquals(AddedDac.OFFERED_TYPES, t.caps.types, "PEAK and both shelves are offered, no pass filter")
        val unit = AddedAd1ProTest.Ad1Pro(1)
        unit.regs[0x2B] = byteArrayOf(0xDC.toByte(), 0x05, 3, 0) // band 2: type 3 = LOW SHELF
        val snapshot = KtMicroSession(model, unit).read()
        assertEquals(listOf(0, 0, 3, 0, 0), snapshot.bands.map { it.nativeType })
        val state = FamilyState.Allegro(model, snapshot)
        val eq = state.importExact()
        assertTrue(eq.bands.any { it.type == FilterType.LOW_SHELF }, "the shelf shows as it is")
        assertTrue(eq.bands.filter { it.type != FilterType.LOW_SHELF }.all { it.type == FilterType.PEAK })
        assertFalse(state.holds(peaks()))
        // a LOW PASS send is refused with the sentence for a type that is not offered; the plan refuses it as well
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"))
        assertFailsWith<IllegalArgumentException> { KtMicroCodec.compile(withLowPass(), snapshot, model.sendEqEnabled) }
        // a PEAK send replaces the shelf and is VERIFIED; the switch stays 1
        val plan = KtMicroCodec.compile(peaks(), snapshot, model.sendEqEnabled)
        KtMicroSession(model, unit).write(peaks(), explicitHold = true, eqEnabled = model.sendEqEnabled)
        val back = KtMicroSession(model, unit).read()
        assertTrue(KtMicroCodec.mismatches(plan, back).isEmpty(), KtMicroCodec.mismatches(plan, back).joinToString())
        assertEquals(listOf(0, 0, 0, 0, 0), back.bands.map { it.nativeType })
        assertEquals(1, unit.switchBit)
    }

    @Test fun `the supported records read and write exactly as before - the Tiny A, the Allegro Mini and the JM12 keep their types`() {
        assertEquals(DeviceTarget.TINY_A.fiio!!.typeCodes.keys, DeviceTarget.TINY_A.caps.types)
        for (record in listOf(DeviceTarget.ALLEGRO_MINI, DeviceTarget.JCALLY_JM12, DeviceTarget.KIWI_EARS_AD1, DeviceTarget.MOONDROP_CHU_II_DSP)) {
            val m = requireNotNull(record.ktMicro)
            assertEquals(m.nativeTypes, m.readTypes)
        }
    }
}
