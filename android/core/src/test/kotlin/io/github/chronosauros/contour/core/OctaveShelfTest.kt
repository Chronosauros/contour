package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.InferredAddableDacs
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The NiceHCK Octave (3302:39C3, WalkPlay SchemeNo18) behind [AddedDacs.OCTAVE_SHELF_TESTER]: PEAK, LOW and HIGH SHELF with the gain register of a shelf at half of the intended gain, as the AFUL EMBER-01 needs
 * (dac-lab run 2026-12-06-aful-ember-01-walkplay-shelves). Nobody has measured an Octave: the two profiles at the end are what its tester listens to.
 */
class OctaveShelfTest {
    private val octave = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, AddedDacs.OCTAVE_PID, "Octave", 10)
    private val litz = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x39A4, "Litz", 10)
    private fun profile(vararg bands: Band, preamp: Double? = 0.0) = Profile("id", "t", bands = bands.toList(), preampDb = preamp, createdAt = 0, updatedAt = 0)
    private fun target(a: AddedDac, switch: Boolean) = assertNotNull(DeviceTarget.forAdded(a, octaveShelf = switch))
    private fun planned(t: DeviceTarget, p: Profile) = t.walkplay!!.plan(p.bands, p.preampDb, t.caps).let { assertNotNull(it as? DevicePlan.Ready, "the profile is sent: $it ${p.bands}") }

    @Test fun `the Octave offers PEAK and both shelves while the switch is true and PEAK alone when it is false - Litz and every other SchemeNo18 stay at PEAK`() {
        assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF), octave.offeredTypes(true))
        assertEquals(setOf(FilterType.PEAK), octave.offeredTypes(false))
        assertEquals(AddedDac.OFFERED_TYPES, target(octave, true).caps.types)
        assertEquals(setOf(FilterType.PEAK), target(octave, false).caps.types)
        // the switch as shipped is the one the property follows
        assertEquals(octave.offeredTypes(AddedDacs.OCTAVE_SHELF_TESTER), octave.offeredTypes)
        // Litz 39A4 (hand-written, InferredAddableDacs) and every other product id of SchemeNo18, either way
        assertTrue(0x39A4 in InferredAddableDacs.SCHEME_18)
        for (pid in AddableDacs.SCHEME_18 + InferredAddableDacs.SCHEME_18) if (pid != AddedDacs.OCTAVE_PID) for (sw in listOf(true, false)) {
            val a = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, pid, "Test", 10)
            assertEquals(setOf(FilterType.PEAK), a.offeredTypes(sw), "%04X".format(pid))
            assertEquals(setOf(FilterType.PEAK), target(a, sw).caps.types, "%04X".format(pid))
            assertEquals(1.0, target(a, sw).caps.shelfGainScale, "%04X".format(pid))
        }
        assertEquals(setOf(FilterType.PEAK), target(litz, true).caps.types)
        // false = as today: a shelf is refused in the DAC's name, PEAK goes
        val shelf = profile(Band("a", FilterType.LOW_SHELF, 500.0, -10.0, 0.707))
        assertEquals(listOf("Band 1: outside Octave supported types/ranges"), target(octave, false).issues(shelf))
        assertTrue(target(octave, true).issues(shelf).isEmpty())
        assertTrue(target(octave, false).issues(profile(Band("a", FilterType.PEAK, 100.0, -10.0, 1.0))).isEmpty())
        // no pass filter in either case
        assertEquals(listOf("Band 1: type unsupported"), target(octave, true).issues(profile(Band("a", FilterType.LOW_PASS, 5000.0, 0.0, 0.7))))
    }

    @Test fun `a shelf of the Octave is written at half of its gain, PEAK 1 to 1, and the read shows the intended gain and the EQ stays the same one`() {
        val t = target(octave, true)
        assertEquals(0.5, t.caps.shelfGainScale); assertEquals(1.0, t.caps.gainScale(FilterType.PEAK))
        for ((type, hz) in listOf(FilterType.LOW_SHELF to 500.0, FilterType.HIGH_SHELF to 6000.0)) for (gain in listOf(-10.0, -5.0, 3.0)) {
            val p = profile(Band("a", type, hz, gain, 0.707))
            val plan = planned(t, p)
            val regs = plan.bands.map { it.registers() }
            assertEquals((gain * 0.5 * 256).toInt(), regs[0].gain256, "$type $gain: the register is half of the intended gain")
            // what the DAC answers: the unit read back as FROM DAC / the connect read of TestWatch
            val replies = plan.bands.map { t.walkplay!!.parseBand(WalkPlay.bandWriteReport(it, 0).also { r -> r[1] = WalkPlay.READ.toByte(); r[3] = 0 }, it.index, t.caps) }
            val read = assertNotNull(t.walkplay!!.importExact(replies, plan.preampDb, t.caps) as? DacImport.Ready, "$type $gain")
            assertEquals(type, read.eq.bands[0].type); assertEquals(gain, read.eq.bands[0].gainDb, 1e-9, "the read shows the intended gain"); assertEquals(0.707, read.eq.bands[0].q, 1e-3, "the Q register is rounded, the read gives the Q back to 3 decimals")
            // EQ STAYED: the profile that was sent matches the registers the DAC holds after the replug (no false LOST from the scale)
            assertTrue(t.walkplay!!.matches(p, regs, plan.preampDb), "$type $gain: EQ STAYED")
        }
        // PEAK: 1 to 1
        val peak = planned(t, profile(Band("a", FilterType.PEAK, 100.0, -10.0, 1.0)))
        assertEquals(-10 * 256, peak.bands[0].registers().gain256)
        // a DAC that gave back a shelf at the full register (the Octave does not double, or the same EQ written without the scale) is another EQ: that is LOST, and it is the only way to it
        val sent = profile(Band("a", FilterType.LOW_SHELF, 500.0, -10.0, 0.707))
        val unscaled = assertNotNull(DeviceProtocol.SCHEME_16.plan(sent.bands, 0.0) as? DevicePlan.Ready)
        assertEquals(-10 * 256, unscaled.bands[0].registers().gain256)
        assertFalse(t.walkplay!!.matches(sent, unscaled.bands.map { it.registers() }, 0))
    }

    @Test fun `the two profiles of the ear test play the same on the Octave if it doubles shelves and 5 dB apart if it does not`() {
        val t = target(octave, true)
        val a = profile(Band("shelf", FilterType.LOW_SHELF, SHELF_HZ, -10.0, SHELF_Q))
        val b = profile(Band("peak", FilterType.PEAK, TONE_HZ, -10.0, PEAK_Q))
        for (p in listOf(a, b)) { assertTrue(t.issues(p).isEmpty()); assertEquals(0, planned(t, p).preampDb) }
        // Contour's own curve at the tone: intended -10 dB for both, within 0.3 dB
        val form = t.caps.shelfForm
        val atA = tone(a, form); val atB = tone(b, form)
        assertEquals(-10.0, atA, 0.3, "A at ${TONE_HZ.toInt()} Hz"); assertEquals(-10.0, atB, 0.3, "B at ${TONE_HZ.toInt()} Hz")
        // the register of A is -5 dB (half of the intended -10), the one of B -10 dB
        assertEquals(-5 * 256, planned(t, a).bands[0].registers().gain256); assertEquals(-10 * 256, planned(t, b).bands[0].registers().gain256)
        // the Octave doubles shelves like the EMBER-01 (the correction fits): the shelf plays its intended -10 dB and A = B. It does not: the shelf plays its register, -5 dB, and A is about 5 dB louder
        val aIfNotDoubled = tone(profile(Band("shelf", FilterType.LOW_SHELF, SHELF_HZ, -5.0, SHELF_Q)), form)
        assertEquals(-5.0, aIfNotDoubled, 0.3)
        assertTrue(abs(atA - atB) < 0.3); assertEquals(5.0, aIfNotDoubled - atB, 0.3)
        // the same profiles in the other shelf form (slope), in case the Octave builds its shelf that way: still within 0.3 dB at the tone
        assertEquals(-10.0, tone(a, ShelfForm.SLOPE), 0.3)
        // every other band is flat: the profiles hold one band and the preamp is 0
        assertEquals(1, a.bands.size); assertEquals(1, b.bands.size); assertEquals(0.0, a.preampDb); assertEquals(0.0, b.preampDb)
        // and the values are exact in the registers (no rounding of Hz, dB or Q)
        val ra = planned(t, a).bands[0].registers(); val rb = planned(t, b).bands[0].registers()
        assertEquals(500, ra.freq); assertEquals(256, ra.q256); assertEquals(100, rb.freq); assertEquals(256, rb.q256)
    }

    /** Contour's own response of [p] at the ear test's tone, in dB (the maths that draws the curve). */
    private fun tone(p: Profile, form: ShelfForm): Double = Dsp.responseDb(p.bands, form, Dsp.FreqGrid(doubleArrayOf(TONE_HZ)))[0]

    private companion object {
        const val TONE_HZ = 100.0
        const val SHELF_HZ = 500.0
        const val SHELF_Q = 0.707
        const val PEAK_Q = 1.0
    }
}
