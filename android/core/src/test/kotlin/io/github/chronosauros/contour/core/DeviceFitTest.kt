package io.github.chronosauros.contour.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The one rule above every DAC family: a profile over the band count (or with a shelf the DAC lacks) is simplified at send time and passes the family's own checks. */
class DeviceFitTest {
    private fun profile(bands: List<Band>, preamp: Double? = null) = Profile("p", "Test", bands = bands, preampDb = preamp, createdAt = 0, updatedAt = 0)

    /** An AutoEQ-like profile of [n] bands made only of types [caps] offers; frequencies and Q kept inside the DAC's limits. */
    private fun autoEq(caps: DeviceCapabilities, n: Int, cutsOnly: Boolean = false): List<Band> {
        val shelves = FilterType.LOW_SHELF in caps.types && FilterType.HIGH_SHELF in caps.types
        val lo = maxOf(caps.freqMinHz, 30.0)
        val hi = minOf(caps.freqMaxHz, 12000.0)
        val gains = doubleArrayOf(2.5, -1.8, 3.1, -2.2, 1.4, -3.0, 2.0, -1.2, 2.7, -2.4, 1.1, -0.9)
        val peaks = if (shelves) n - 2 else n
        val out = ArrayList<Band>()
        if (shelves) out += Band("b0", FilterType.LOW_SHELF, maxOf(caps.freqMinHz, 100.0), 2.5, 0.7)
        for (i in 0 until peaks) {
            val f = exp(ln(lo * 1.5) + (ln(hi / 1.5) - ln(lo * 1.5)) * i / (peaks - 1).coerceAtLeast(1))
            out += Band("b${out.size}", FilterType.PEAK, Math.round(f).toDouble(), gains[(i + 1) % gains.size], 1.2)
        }
        if (shelves) out += Band("b${out.size}", FilterType.HIGH_SHELF, minOf(caps.freqMaxHz, 10000.0), -2.0, 0.7)
        return if (!cutsOnly) out else out.map { it.copy(gainDb = -abs(it.gainDb)) }
    }

    private val families = listOf(
        "HI_MAX" to DeviceTarget.HI_MAX, "MICRO" to DeviceTarget.MICRO, "ECHO_A" to DeviceTarget.ECHO_A, "DAWN_PRO_2" to DeviceTarget.DAWN_PRO_2,
        "FREEDSP_MINI" to DeviceTarget.FREEDSP_MINI, "MOONDROP_DUSK" to DeviceTarget.MOONDROP_DUSK, "MOONDROP_MAY" to DeviceTarget.MOONDROP_MAY,
        "ALLEGRO_MINI" to DeviceTarget.ALLEGRO_MINI, "JCALLY_JM12" to DeviceTarget.JCALLY_JM12, "KIWI_EARS_AD1" to DeviceTarget.KIWI_EARS_AD1,
        "MOONDROP_CHU_II_DSP" to DeviceTarget.MOONDROP_CHU_II_DSP, "FIIO_JA11" to DeviceTarget.FIIO_JA11, "KA15" to DeviceTarget.KA15,
        "MAX" to DeviceTarget.MAX, "TRN" to DeviceTarget.TRN, "EPZ_TP65" to DeviceTarget.EPZ_TP65, "AFUL_EMBER_01" to DeviceTarget.AFUL_EMBER_01,
        "SPACE_2" to DeviceTarget.SPACE_2, "NICEHCK_OCTAVE" to DeviceTarget.NICEHCK_OCTAVE, "MELODY" to DeviceTarget.MELODY, "K13" to DeviceTarget.K13,
    )

    @Test fun `every family simplifies a longer profile into one its own checks accept`() {
        val exercised = ArrayList<String>()
        for ((name, target) in families) {
            val caps = target.caps
            val p = profile(autoEq(caps, caps.bands + 2, cutsOnly = name == "EPZ_TP65")) // the TP65 keeps its preamp at 0 dB: cuts only
            val out = DeviceFit.forSend(target, p)
            if (target.readOnly) { // not written in this build: the refusal is the DAC's own, never a simplified profile
                assertTrue(out is DeviceFit.Out.Refused, "$name read only: $out")
                continue
            }
            assertTrue(out is DeviceFit.Out.Simplified, "$name: $out")
            out as DeviceFit.Out.Simplified
            assertEquals(caps.bands + 2, out.from, name)
            assertTrue(out.to <= caps.bands, "$name: ${out.to} bands")
            assertEquals(emptyList(), target.issues(out.profile), "$name: the simplified profile passes the family's checks")
            assertEquals(emptyList(), DeviceFit.blockIssues(target, p), "$name: HOLD TO SEND is open")
            // the planner still refuses the long profile on its own: the swap happens above it
            assertTrue(target.issues(p).isNotEmpty(), name)
            exercised += name
        }
        println("EQ simplified exercised: $exercised")
        for (must in listOf("HI_MAX", "MICRO", "FIIO_JA11", "KA15", "MOONDROP_DUSK", "NICEHCK_OCTAVE")) assertTrue(must in exercised, "$must was not exercised: $exercised")
    }

    @Test fun `a profile that fits is the same object`() {
        for ((name, target) in families) {
            val caps = target.caps
            val p = profile(autoEq(caps, caps.bands.coerceAtMost(8)))
            if (target.issues(p).isNotEmpty()) continue // its own refusal (read only, preamp): not the case under test
            val out = DeviceFit.forSend(target, p)
            assertTrue(out is DeviceFit.Out.AsIs, "$name: $out")
            assertSame(p, out.profile, name)
            assertEquals(emptyList(), DeviceFit.blockIssues(target, p), name)
        }
    }

    @Test fun `shelves on a DAC without shelves become peaks and pass the checks`() {
        // the Octave offers PEAK only in a release; in the Beta (AddedDacs.OCTAVE_SHELF_TESTER) it offers shelves, so it is not the case under test there
        for (target in listOfNotNull(DeviceTarget.NICEHCK_OCTAVE.takeUnless { AddedDacs.OCTAVE_SHELF_TESTER }, DeviceTarget.ALLEGRO_MINI)) {
            val caps = target.caps
            assertTrue(FilterType.LOW_SHELF !in caps.types && FilterType.PEAK in caps.types, "${caps.name} offers PEAK only here")
            if (target.readOnly) continue
            val shelved = listOf(Band("b0", FilterType.LOW_SHELF, 100.0, 3.0, 0.7), Band("b1", FilterType.PEAK, 400.0, -2.0, 1.0), Band("b2", FilterType.PEAK, 1500.0, 2.0, 1.5), Band("b3", FilterType.HIGH_SHELF, 9000.0, -2.5, 0.7))
            val p = profile(shelved)
            assertTrue(target.issues(p).isNotEmpty(), "${caps.name}: the planner refuses the shelves")
            assertEquals(emptyList(), DeviceFit.blockIssues(target, p), "${caps.name}: not a block")
            val out = DeviceFit.forSend(target, p)
            assertTrue(out is DeviceFit.Out.Simplified, "${caps.name}: $out")
            assertTrue(out.profile.bands.all { it.type == FilterType.PEAK })
            assertEquals(emptyList(), target.issues(out.profile))
        }
    }

    @Test fun `a band below the frequency range of the DAC is fitted and not a block`() {
        val target = DeviceTarget.ALLEGRO_MINI
        if (target.readOnly) return
        val caps = target.caps
        assertTrue(caps.freqMinHz > 30.0, "the Allegro Mini takes from ${caps.freqMinHz} Hz")
        for (n in listOf(10, 5)) {
            val bands = autoEq(caps, n).toMutableList()
            bands[1] = bands[1].copy(freqHz = 30.0)
            val p = profile(bands)
            assertTrue(target.issues(p).isNotEmpty(), "$n bands: the planner refuses the 30 Hz band")
            assertEquals(emptyList(), DeviceFit.blockIssues(target, p), "$n bands: HOLD TO SEND is open")
            val out = DeviceFit.forSend(target, p)
            assertTrue(out is DeviceFit.Out.Simplified, "$n bands: $out")
            assertEquals(emptyList(), target.issues(out.profile), "$n bands")
            assertTrue(out.profile.bands.size <= caps.bands && out.profile.bands.all { it.freqHz >= caps.freqMinHz })
        }
        // gain and Q outside the limits are still a block, with the editor's row (a frequency problem on the same profile is not in the list)
        val bands = autoEq(caps, 10).toMutableList()
        bands[1] = bands[1].copy(freqHz = 30.0)
        bands[4] = bands[4].copy(gainDb = caps.gainMaxDb + 3)
        val gainIssues = DeviceFit.blockIssues(target, profile(bands))
        assertEquals(1, gainIssues.size, "$gainIssues")
        assertTrue(gainIssues[0].startsWith("Band 5:") && "gain" in gainIssues[0], gainIssues[0])
        val qIssues = DeviceFit.blockIssues(target, profile(autoEq(caps, 10).mapIndexed { i, b -> if (i == 6) b.copy(q = caps.qMax + 5) else b }))
        assertTrue(qIssues.size == 1 && qIssues[0].startsWith("Band 7:"), "$qIssues")
        assertTrue(DeviceFit.forSend(target, profile(bands)) is DeviceFit.Out.Refused)
    }

    @Test fun `blockIssues names a band over a limit with its editor row and keeps the other reasons`() {
        val caps = DeviceTarget.HI_MAX.caps
        val bands = autoEq(caps, 10).toMutableList()
        bands[3] = bands[3].copy(gainDb = 14.0)
        val issues = DeviceFit.blockIssues(DeviceTarget.HI_MAX, profile(bands))
        assertEquals(1, issues.size, "$issues")
        assertTrue(issues[0].startsWith("Band 4:") && "14 dB" in issues[0], issues[0]) // the band count is not in the list any more
        assertTrue(DeviceTarget.blockLabel(issues).startsWith("BAND 4"), DeviceTarget.blockLabel(issues))
        val badType = DeviceFit.blockIssues(DeviceTarget.HI_MAX, profile(autoEq(caps, 10).mapIndexed { i, b -> if (i == 5) b.copy(type = FilterType.LOW_PASS) else b }))
        assertTrue(badType.isNotEmpty() && badType.first().startsWith("Band 6:"), "$badType")
    }

    @Test fun `eight enabled bands and two disabled on an eight band DAC are sent without a fit`() {
        // WalkPlay counts the enabled bands only: the profile goes as it is
        for (target in listOf(DeviceTarget.HI_MAX, DeviceTarget.MICRO)) {
            val caps = target.caps
            val eight = autoEq(caps, caps.bands)
            val p = profile(eight + listOf(Band("x1", FilterType.PEAK, 1234.0, 1.0, 1.0, enabled = false), Band("x2", FilterType.PEAK, 4321.0, 1.0, 1.0, enabled = false)))
            assertEquals(emptyList(), DeviceFit.blockIssues(target, p))
            assertSame(p, DeviceFit.forSend(target, p).profile)
        }
        // the 1.6 families and the FiiOs count every band: the disabled ones are left out, no message
        val dusk = DeviceTarget.MOONDROP_DUSK
        val nine = autoEq(dusk.caps, dusk.caps.bands)
        val withOff = profile(nine + Band("x1", FilterType.PEAK, 1234.0, 1.0, 1.0, enabled = false))
        assertTrue(dusk.issues(withOff).isNotEmpty())
        assertEquals(emptyList(), DeviceFit.blockIssues(dusk, withOff))
        val outDusk = DeviceFit.forSend(dusk, withOff)
        assertTrue(outDusk is DeviceFit.Out.EnabledOnly, "$outDusk")
        assertEquals(nine, outDusk.profile.bands)
        val ja = DeviceTarget.FIIO_JA11
        val five = profile(autoEq(ja.caps, 5) + Band("x", FilterType.PEAK, 777.0, 1.0, 1.0, enabled = false))
        if (ja.issues(profile(autoEq(ja.caps, 5))).isEmpty()) {
            assertEquals(emptyList(), DeviceFit.blockIssues(ja, five))
            assertTrue(DeviceFit.forSend(ja, five) is DeviceFit.Out.EnabledOnly)
        }
    }

    private fun bandsOf(text: String): List<Band> = text.trim().split(' ').mapIndexed { i, t ->
        val (type, rest) = t.split('@')
        val (f, g, q) = rest.split('/')
        Band("b$i", when (type) { "LO" -> FilterType.LOW_SHELF; "HI" -> FilterType.HIGH_SHELF; else -> FilterType.PEAK }, f.toDouble(), g.toDouble(), q.toDouble())
    }

    @Test fun `a shelf the fit makes too steep for the FreeDSP Mini is fitted again and the DAC's own limit stays a refusal`() {
        val target = DeviceTarget.FREEDSP_MINI
        if (target.readOnly) return
        // corpus profiles whose first fit gave a shelf the Mini's safety check refused, while the profile's own shelf is sendable
        val fixable = listOf(
            "LO@87/1.2/0.7 PE@63/-1.9/1.26 PE@296/1.6/3.2 PE@334/2.6/0.91 PE@1205/2.1/2.49 PE@1421/2.6/0.71 PE@2673/-2.1/2.14 PE@3017/-5.0/0.51 PE@3601/4.1/3.6 HI@10016/0.9/0.7",
            "LO@114/0.6/0.7 PE@51/2.5/1.57 PE@241/-1.2/1.76 PE@948/5.4/3.08 PE@2768/-4.4/2.07 PE@3407/-5.7/1.17 PE@4687/1.6/0.59 PE@5615/-4.1/1.06 PE@8129/2.8/0.58 HI@11638/3.7/0.7",
            "LO@84/2.9/0.7 PE@157/-3.2/0.61 PE@186/0.7/1.71 PE@531/5.8/0.53 PE@685/0.9/3.43 PE@2314/0.6/1.37 PE@7419/0.9/3.49 PE@9842/5.6/3.35 PE@11432/-3.9/2.39 HI@9445/5.6/0.7",
        )
        for (text in fixable) {
            val p = profile(bandsOf(text))
            val out = DeviceFit.forSend(target, p)
            assertTrue(out is DeviceFit.Out.Simplified, "$text: $out")
            assertEquals(emptyList(), target.issues(out.profile))
        }
        // its own HIGH SHELF (+5.3 dB at 8664 Hz, Q 0.7) is refused by the Mini on its own: the profile is not sendable, simplified or not
        val own = profile(bandsOf("LO@82/0.8/0.7 PE@50/-3.4/1.66 PE@187/-4.5/1.57 PE@279/-1.8/0.55 PE@773/4.5/1.07 PE@2555/-0.1/3.42 PE@2992/-1.9/0.9 PE@3652/5.3/1.86 PE@5869/-2.8/2.43 HI@8664/5.3/0.7"))
        assertTrue(target.issues(profile(listOf(own.bands.last()))).isNotEmpty())
        assertTrue(DeviceFit.forSend(target, own) is DeviceFit.Out.Refused)
    }

    @Test fun `the record of a simplified send stays when the write is verified or not confirmed yet and comes back only when nothing landed`() {
        val keep = DeviceFit.RecordAfter.KEEP
        // simplified or enabled-only send: verified, not confirmed (SAVE sent, the DAC reads back later) -> the new record stays
        assertEquals(keep, DeviceFit.recordAfterSend(changed = true, verified = true, notConfirmed = false))
        assertEquals(keep, DeviceFit.recordAfterSend(changed = true, verified = false, notConfirmed = true))
        // refused before the write, a write error, a read-back that differs -> the earlier record comes back
        assertEquals(DeviceFit.RecordAfter.RESTORE, DeviceFit.recordAfterSend(changed = true, verified = false, notConfirmed = false))
        // a send that went as it is: the record is forgotten once it landed, left alone when it did not
        assertEquals(DeviceFit.RecordAfter.FORGET, DeviceFit.recordAfterSend(changed = false, verified = true, notConfirmed = false))
        assertEquals(DeviceFit.RecordAfter.FORGET, DeviceFit.recordAfterSend(changed = false, verified = false, notConfirmed = true))
        assertEquals(DeviceFit.RecordAfter.NONE, DeviceFit.recordAfterSend(changed = false, verified = false, notConfirmed = false))
    }

    @Test fun `contentKey is stable and follows the sound`() {
        val a = profile(autoEq(DeviceTarget.HI_MAX.caps, 10))
        assertEquals(DeviceFit.contentKey(a), DeviceFit.contentKey(a.copy(id = "other", name = "Renamed", updatedAt = 5)))
        assertNotEquals(DeviceFit.contentKey(a), DeviceFit.contentKey(a.copy(bands = a.bands.mapIndexed { i, b -> if (i == 2) b.copy(gainDb = b.gainDb + 0.1) else b })))
        assertNotEquals(DeviceFit.contentKey(a), DeviceFit.contentKey(a.copy(preampDb = -3.0)))
        assertEquals(DeviceFit.contentKey(a), DeviceFit.contentKey(a.copy(bands = a.bands + Band("off", FilterType.PEAK, 500.0, 5.0, 1.0, enabled = false))))
    }
    @Test fun `the simplification of a send says from how many bands to how many and the error the fit logged`() {
        val target = DeviceTarget.HI_MAX
        val caps = target.caps
        val p = profile(autoEq(caps, caps.bands + 2))
        val out = DeviceFit.forSend(target, p) as DeviceFit.Out.Simplified
        val s = DeviceFit.simplification(p, out.profile, caps.shelfForm)!!
        assertEquals(out.from, s.from)
        assertEquals(out.to, s.to)
        assertTrue(s.fewer)
        // the same grid and form as the fit: the preview shows the number the send logged
        assertEquals(out.maxErrorDb, s.maxErrorDb, 1e-9)
        assertEquals(out.rmsErrorDb, s.rmsErrorDb, 1e-9)
        // a send of the enabled bands only leaves a record too, but the DAC plays the same curve: no simplification
        val withOff = profile(autoEq(caps, caps.bands) + Band("off", FilterType.PEAK, 1000.0, 3.0, 1.0, false))
        val trimmed = withOff.copy(bands = withOff.bands.filter { it.enabled }) // what an EnabledOnly send writes and records
        assertEquals(null, DeviceFit.simplification(withOff, trimmed, caps.shelfForm))
    }
}
