package io.github.chronosauros.contour.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HardeningCoreTest {
    private fun profile(bands: List<Band>, preamp: Double? = null) =
        Profile("p", "Test", bands = bands, preampDb = preamp, createdAt = 0, updatedAt = 0)

    private val shelf = Band("s", FilterType.LOW_SHELF, 1005.0, 10.0, 6.8716)
    private val peak = Band("p", FilterType.PEAK, 977.0, 10.0, 10.0)
    private fun passes(n: Int) = List(n) { Band("lp$it", FilterType.LOW_PASS, 12000.0, 0.0, 0.71) }

    @Test fun slopeShelfCeiling() {
        val edge = shelf.copy(q = assertNotNull(WalkPlay.shelfQCeiling(shelf.gainDb)))
        val ready = ProtocolMicro.plan(listOf(edge), -22.0) as DevicePlan.Ready
        assertFalse(ProtocolMicro.matches(profile(listOf(shelf), -22.0), ready.bands.map { it.registers() }, ready.preampDb))
        val cuts = List(3) { Band("c$it", FilterType.PEAK, 650.0, -10.0, 0.7) }
        assertTrue(ProtocolMicro.plan(cuts + shelf, null) is DevicePlan.Rejected)
        assertTrue(DeviceFit.blockIssues(DeviceTarget.MICRO, profile(passes(7) + peak + shelf, -22.0)).isNotEmpty())
        assertTrue(DeviceTarget.MOONDROP_DUSK.issues(profile(listOf(shelf))).isNotEmpty())
        // The Mini rounds 6.87 to 1759/256 before designing the coefficients.
        assertTrue(DeviceTarget.FREEDSP_MINI.issues(profile(listOf(edge), -22.0)).isNotEmpty())
        assertTrue(DeviceTarget.KA15.issues(profile(listOf(shelf), -22.0)).isEmpty())
    }

    @Test fun exactShelfQ() {
        // The original 6.8716 case rounded to 6.872, which has no real slope response.
        assertEquals(shelf.q, ApoText.parse(ApoText.format(listOf(shelf), -22.0)).bands.single().q)
        val p = profile(listOf(shelf.copy(q = 6.86967)), -22.0)
        val back = ApoText.parseImport(ApoText.formatProfile(p, ShelfForm.SLOPE))
        assertEquals(p.bands.single().q, back.bands.single().q)
        assertTrue(ProtocolMicro.plan(back.bands, back.preampDb) is DevicePlan.Ready)
    }

    @Test fun overflowIsUnreadable() {
        val huge = "1" + "0".repeat(309)
        val eq = ApoText.parseImport("Preamp: -$huge dB\nFilter 1: ON PK Fc 100 Hz Gain 2 dB Q 1\n" +
            "Filter 2: ON PK Fc $huge Hz Gain 2 dB Q 1\nFilter 3: ON PK Fc 100 Hz Gain $huge dB Q 1\n" +
            "Filter 4: ON PK Fc 100 Hz Gain 2 dB Q $huge")
        assertNull(eq.preampDb)
        assertEquals(100.0, eq.bands.single().freqHz)
        assertEquals(listOf("filters 2, 3, 4 unreadable, skipped", "preamp unreadable, skipped"), eq.notes)
    }

    @Test fun noAliasedFit() {
        val target = DeviceTarget.MICRO
        for (hz in listOf(48000.0, 97000.0)) {
            val p = profile(listOf(peak.copy(freqHz = hz, gainDb = 6.0, q = 1.0)), -6.0)
            assertTrue(DeviceFit.blockIssues(target, p).isNotEmpty())
            assertTrue(DeviceFit.forSend(target, p) is DeviceFit.Out.Refused)
            assertNull(EqSimplify.simplify(p.bands, target.caps.bands, target.caps))
        }
        val apo = ApoText.parseImport("Filter 1: ON HP Fc 97000 Hz Q 1")
        val json = EqByEarJson.parse("""{"bands":[{"type":"HP","fc":97000}]}""")
        for (eq in listOf(apo, json)) {
            assertTrue(eq.bands.isEmpty())
            assertEquals(listOf("filter 1 unreadable, skipped"), eq.notes)
        }
    }

    @Test fun impossibleFitBlocksHold() {
        val full = profile(passes(8) + peak)
        val badPreamp = profile(List(11) { peak.copy(id = "p$it") }, -13.0)
        for ((target, p) in listOf(DeviceTarget.MICRO to full, DeviceTarget.TINY_A to badPreamp)) {
            val reasons = DeviceFit.blockIssues(target, p)
            assertTrue(reasons.isNotEmpty())
            assertEquals(reasons, (DeviceFit.forSend(target, p) as DeviceFit.Out.Refused).issues)
        }
        assertEquals("PREAMP OUT OF RANGE", DeviceTarget.blockLabel(DeviceFit.blockIssues(DeviceTarget.TINY_A, badPreamp)))
    }

    @Test fun peakBetweenGridPoints() {
        val p = profile(passes(7) + peak + peak.copy(id = "p2"), -20.0)
        val fit = DeviceFit.forSend(DeviceTarget.MICRO, p) as DeviceFit.Out.Simplified
        val form = ShelfForm.SLOPE
        val centre = Dsp.FreqGrid(doubleArrayOf(peak.freqHz))
        val error = abs(Dsp.responseDb(p.bands, form, centre).single() - Dsp.responseDb(fit.profile.bands, form, centre).single())
        assertTrue(fit.maxErrorDb >= error)
        assertEquals(fit.maxErrorDb, assertNotNull(DeviceFit.simplification(p, fit.profile, form)).maxErrorDb)
    }

    @Test fun preampOnlyBlocks() {
        val filter = "Filter 1: ON PK Fc 1000 Hz Gain 2 dB Q 1"
        val sides = "Channel: L\n$filter\nChannel: R\n$filter"
        val shared = ApoText.parseImport("Channel: all\nPreamp: -9 dB\n$sides")
        assertEquals(-9.0, shared.preampDb)
        assertTrue(shared.notes.isEmpty())
        val left = ApoText.parseImport("Channel: L\nPreamp: -3 dB\n$sides")
        assertEquals(-3.0, left.preampDb)
        assertTrue(left.notes.single().contains("separate L/R"))
    }

    @Test fun microAutoRoundTrip() = Proven.asChannel(BuildChannel.RELEASE) {
        val target = DeviceTarget.MICRO
        for ((hz, gain) in listOf(20000.0 to 10.0, 15000.0 to 6.0)) {
            val p = profile(listOf(Band("hs", FilterType.HIGH_SHELF, hz, gain, 0.7)))
            val plan = ProtocolMicro.plan(p) as DevicePlan.Ready
            for (text in listOf(ApoText.formatProfile(p, target), ApoText.fileText(p, target))) {
                val eq = ApoText.parseImport(text)
                assertEquals(-gain, eq.preampDb)
                assertEquals(plan, ProtocolMicro.plan(eq.bands, target.fitImportedPreamp(eq.bands, assertNotNull(eq.preampDb))))
            }
        }
    }

    @Test fun malformedFields() {
        for (fields in listOf("Fc 1 000 Hz Gain 2 dB", "Fc 1\u202f000 Hz Gain 2 dB", "Fc 1.5 kHz Gain 2 dB",
            "Fc 100 Hz Gain 1 000 dB", "Fc 100 Hz Gain 2 dB Q1.2.3")) {
            val eq = ApoText.parseImport("Filter 1: ON PK $fields")
            assertTrue(eq.bands.isEmpty(), fields)
            assertEquals(listOf("filter 1 unreadable, skipped"), eq.notes)
        }
    }

    @Test fun trnFitWarning() {
        val trn = DeviceProtocol.TRN
        val held = trn.flatPlan().bands.mapIndexed { i, flat ->
            val w = if (i == 0) flat.copy(freq = 21000.0, gainDb = 2.0, q = 1.0) else flat
            WalkPlay.parseBand(WalkPlay.bandWriteReport(w, 0, WalkPlay.TRN_BAND_LEN))
        }
        val imported = trn.importExact(held, -4) as DacImport.Ready
        val warning = assertNotNull(imported.warning)
        assertTrue("will be fitted" in warning && "blocked" !in warning)
        assertTrue(DeviceFit.forSend(DeviceTarget.TRN, profile(imported.eq.bands, imported.eq.preampDb)) is DeviceFit.Out.Simplified)
    }
}
