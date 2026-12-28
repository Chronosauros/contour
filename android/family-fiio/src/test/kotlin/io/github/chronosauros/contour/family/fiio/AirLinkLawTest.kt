package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The registers a band is sent as on the Air Link. A wrong inverse would show only as NOT VERIFIED or a refused read on the unit. */
class AirLinkLawTest {
    private val codec = FiioCodec(bound("fiio-air-link").config)

    @Test fun `every register the unit can hold is shown as a band that is sent as the same register`() {
        for (hz in (20..AirLinkLaw.topRegister step 61) + AirLinkLaw.topRegister) {
            assertEquals(hz, AirLinkLaw.registerHz(AirLinkLaw.hz(hz)), "$hz Hz")
            for (q in (AirLinkLaw.MIN_Q..AirLinkLaw.MAX_Q step 58) + AirLinkLaw.MAX_Q) {
                val shown = AirLinkLaw.shownPeakQ(hz, q)
                assertTrue(shown in AirLinkLaw.range(AirLinkLaw.hz(hz)), "$hz Hz, register $q shown as $shown")
                assertEquals(q, AirLinkLaw.peakRegister(hz, shown), "$hz Hz, register $q shown as $shown")
            }
        }
    }

    @Test fun `the law is what the unit was measured to play`() {
        // register Hz and Q, played Hz and Q (run 2026-12-25-fiio-air-link-13-mac-law)
        for ((hz, q, playedHz, playedQ) in listOf(listOf(4000.0, 200.0, 3980.1, 1.94), listOf(8000.0, 200.0, 7972.2, 1.699), listOf(12000.0, 200.0, 12079.0, 1.356),
            listOf(16000.0, 500.0, 15928.4, 2.42), listOf(16000.0, 1000.0, 15929.0, 4.64), listOf(14000.0, 1590.0, 14044.0, 8.909), listOf(19000.0, 500.0, 19000.0, 1.366))) {
            assertTrue(abs(AirLinkLaw.centreHz(hz) - playedHz) < hz * 0.0006, "$hz plays at ${AirLinkLaw.centreHz(hz)}")
            assertTrue(abs(AirLinkLaw.peakQ(hz.toInt(), q.toInt()) / playedQ - 1) < 0.01, "$hz Q $q plays ${AirLinkLaw.peakQ(hz.toInt(), q.toInt())}")
        }
    }

    @Test fun `whole bands come back as they were sent, and only the top of the range moves`() {
        val bands = listOf(Band("a", FilterType.PEAK, 100.0, 3.0, 1.0), Band("b", FilterType.PEAK, 8000.0, -6.0, 2.0), Band("c", FilterType.PEAK, 16000.0, -12.0, 7.0),
            Band("d", FilterType.HIGH_SHELF, 12000.0, 4.0, 0.71), Band("e", FilterType.LOW_PASS, 20000.0, 0.0, 0.71))
        val plan = codec.planOnExplicitSend(codec.padToDeviceCount(bands), -3.0, 160, true)
        // cuts, then the pass filter and the unused bands, then boosts: the filters have no headroom between them
        assertEquals(listOf(-6.0, -12.0) + List(6) { 0.0 } + listOf(3.0, 4.0), plan.expected.bands.map { it.gainTenths / 10.0 })
        assertEquals(FiioRegisters(8, 100, 30, 100, 0), plan.expected.bands[8])
        val back = codec.importExact(plan.expected).bands
        for ((sent, read) in bands.map { b -> b to back.single { it.type == b.type && it.freqHz == b.freqHz && it.gainDb == b.gainDb } }) assertEquals(listOf(sent.type, sent.freqHz, sent.gainDb, sent.q), listOf(read.type, read.freqHz, read.gainDb, read.q))
    }

    @Test fun `an EQ another tool left at the edges can be read`() {
        fun reply(index: Int, hz: Int, q: Int) = (listOf(0xBB, 0x0B, 0, 0, 0x15, 8, index, 0xFF, 0x88, hz shr 8, hz and 255, q shr 8, q and 255, 0) + listOf(0, 0xEE)).map { it.toByte() }.toByteArray()
        val read = listOf(20000 to 10, 20000 to 25, 20 to 1000, 16000 to 1599).mapIndexed { i, (hz, q) -> codec.parseBand(reply(i, hz, q), i, 4) }
        val bands = codec.importExact(FiioSnapshot("FIIO Air Link", 160, 4, 60, read)).bands
        assertEquals(listOf(20000.0, 20000.0, 20.0), bands.take(3).map { it.freqHz })
    }
}
