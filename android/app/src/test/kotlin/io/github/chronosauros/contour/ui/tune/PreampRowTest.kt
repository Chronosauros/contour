package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.FilterType.*
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.platform.realCatalog
import io.github.chronosauros.contour.session.*
import kotlin.test.*

/** The number of the PREAMP row, from the real records as a release has them. */
class PreampRowTest {
    private fun release(body: (DeviceEditors) -> Unit) = Proven.asReleaseChannel(ReleaseChannel.RELEASE) { body(DeviceEditors(realCatalog(), ReleaseChannel.RELEASE)) }
    private fun eq(vararg bands: Band, preamp: Double? = null) = Profile("p", "p", bands = bands.toList(), preampDb = preamp, createdAt = 0, updatedAt = 0)
    private fun ls(hz: Int, db: Double) = Band("l$hz", LOW_SHELF, hz.toDouble(), db, 0.71)
    private fun hs(hz: Int, db: Double) = Band("h$hz", HIGH_SHELF, hz.toDouble(), db, 0.71)
    private fun pk(hz: Int, db: Double, q: Double = 1.0) = Band("p$hz", PEAK, hz.toDouble(), db, q)
    private fun DeviceEditorSpec.row(p: Profile) = Param.PREAMP.number(preampRow(p), preampStep >= 1.0)
    private fun DeviceEditorSpec.sheet(p: Profile) = Param.PREAMP.edit(preampRow(p), preampStep >= 1.0)

    /** Found on 31.12.2026 while the 2.0.4 screens were recorded: the row was cut off at "-1.703125". */
    @Test fun theEmbersShelfLeavesNoTail() = release { editors ->
        val ember = editors["aful-ember-01"]
        fun warm(hz: Int, db: Double, preamp: Double? = null) = eq(ls(hz, db), pk(2050, -3.0, 1.3), hs(6000, 2.0), preamp = preamp)
        assertEquals("0", ember.row(warm(105, 4.5)))
        // the shelf's register holds +6.703125 dB, 1.703125 more than the DAC's own 5 dB
        assertEquals(-1.703125, ember.shownPreamp(warm(123, 6.7)))
        assertEquals("-1.7", ember.row(warm(123, 6.7)))
        assertEquals("-2.7", ember.row(warm(123, 6.7, -2.0)))
        assertEquals("-2.7", ember.sheet(warm(123, 6.7, -2.0)))
        assertEquals("-3", ember.row(warm(123, 8.0)))
    }

    /** One EQ for every other DAC of 2.0.4 on which the exact level had a tail, by what makes it. */
    @Test fun noOtherDacShowsATail() = release { editors ->
        fun check(id: String, reads: String, vararg bands: Band) {
            val e = editors[id]; val p = eq(*bands)
            val exact = Param.PREAMP.number(e.shownPreamp(p), e.preampStep >= 1.0)
            assertTrue(exact.substringAfter('.', "").length > 1, "$id: the exact level reads $exact, this EQ checks nothing")
            assertEquals(reads, e.row(p), id)
        }
        // all ten bands taken: a boosted shelf turned round in place of the cut band
        check("crinear-protocol-max", "-18.8", pk(83, -2.0), hs(1959, 8.5), pk(3814, 5.1), hs(86, 5.3), pk(549, 7.4), hs(10593, 0.1), pk(532, 3.0), pk(261, -4.2), hs(6846, -3.4), ls(60, -5.5))
        check("tanchjim-space-ii", "-19.3", ls(8588, -0.6), ls(6863, 0.8), hs(11437, 7.1), hs(5835, 7.2), hs(4866, 4.3), pk(418, -3.0), pk(10247, -7.1), ls(30, -1.2), ls(1317, -3.4), pk(4745, -6.4))
        // a HIGH SHELF boost that does not fit Q30 goes out as a low one
        check("epz-tp65", "-7.8", hs(125, 2.4), ls(3520, 5.4))
        check("letshuoer-lc01", "-8.6", hs(25, 4.9), hs(27, 2.7))
        check("audiocular-aura-pro", "-13.1", hs(1972, 4.7), hs(197, 7.4))
        check("tanchjim-space-pro", "-11.9", hs(1159, -6.9), hs(4357, 6.3), hs(105, 5.6))
        check("tanchjim-space-pro-at", "-15.1", ls(56, 8.5), hs(285, 5.2), hs(1471, 8.9))
        // SchemeNo11 with a HIGH SHELF off its whole dB, as in a profile made for another DAC
        check("crinear-protocol-micro", "-0.8", hs(290, -3.2))
        check("moondrop-echo-a", "-0.9", hs(2388, -2.1))
        check("hi-max", "-0.8", hs(1229, -6.2))
        check("kinera-celest-ruyi-pro", "-0.1", hs(5810, -2.9))
        check("moondrop-quark2", "-0.9", hs(564, -6.1))
        check("simgot-eg280", "-0.1", hs(1431, -4.9))
        check("tanchjim-ola-ii-dsp", "+1.8", hs(22, -4.8))
    }

    /** A stored preamp the DAC would refuse reads in full: the row, the editor and the refusal name one number. */
    @Test fun aRefusedPreampStaysAsItIsStored() = release { editors ->
        val ember = editors["aful-ember-01"]
        assertEquals("-30.123", ember.row(eq(pk(1000, 3.0), preamp = -30.123)))
        assertEquals("-30.123", ember.sheet(eq(pk(1000, 3.0), preamp = -30.123)))
        // 0.1 dB and whole-dB DACs keep their own reading
        assertEquals("-6.3", editors["fiio-ja11"].row(eq(pk(1000, 3.0), preamp = -6.3)))
        assertEquals("-7", editors["fiio-ka15"].row(eq(pk(1000, 3.0), preamp = -6.3)))
    }
}
