package io.github.chronosauros.contour.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EqSimplifyTest {
    private val caps = TestDac.HI_MAX.caps

    private fun band(i: Int, type: FilterType, f: Double, g: Double, q: Double, on: Boolean = true) = Band("b$i", type, f, g, q, on)

    private fun pk(i: Int, f: Double, g: Double, q: Double = 1.0, on: Boolean = true) = band(i, FilterType.PEAK, f, g, q, on)

    private fun tenBands(): List<Band> = listOf(
        band(0, FilterType.LOW_SHELF, 105.0, 3.5, 0.7),
        pk(1, 40.0, -2.0, 1.2), pk(2, 160.0, 2.4, 1.5), pk(3, 330.0, -1.9, 2.0), pk(4, 700.0, 1.1, 1.0),
        pk(5, 1500.0, -2.6, 2.5), pk(6, 3100.0, 3.8, 3.0), pk(7, 5200.0, -4.1, 4.0), pk(8, 7600.0, 2.2, 2.0),
        band(9, FilterType.HIGH_SHELF, 10000.0, -2.5, 0.7),
    )

    @Test fun `nothing to do returns null`() {
        assertNull(EqSimplify.simplify(tenBands().take(8), 8, caps))
        assertNull(EqSimplify.simplify(tenBands().take(3), 8, caps))
        val eightOn = tenBands().take(8) + tenBands().drop(8).map { it.copy(enabled = false) }
        assertEquals(10, eightOn.size)
        assertNull(EqSimplify.simplify(eightOn, 8, caps))
    }

    @Test fun `ten bands become eight inside the limits and rounded`() {
        val r = assertNotNull(EqSimplify.simplify(tenBands(), 8, caps))
        assertEquals(8, r.bands.size)
        assertEquals(10, r.fromBands)
        assertEquals(8, r.toBands)
        for (b in r.bands) {
            assertTrue(b.enabled)
            assertTrue(b.type in caps.types, "$b")
            assertTrue(b.freqHz in caps.freqMinHz..caps.freqMaxHz, "$b")
            assertTrue(b.gainDb in caps.gainRange(b.type), "$b")
            assertTrue(b.q in caps.qRange(b.type), "$b")
            assertEquals(Math.rint(b.freqHz), b.freqHz, "$b")
            assertEquals(Math.round(b.gainDb * 10) / 10.0, b.gainDb, "$b")
            assertEquals(Math.round(b.q * 100) / 100.0, b.q, "$b")
        }
        assertEquals(r.bands.map { it.id }.toSet().size, 8)
        assertTrue(r.maxErrorDb.isFinite() && r.rmsErrorDb <= r.maxErrorDb)
    }

    @Test fun `disabled bands are not in the result`() {
        val input = tenBands().mapIndexed { i, b -> if (i == 4) b.copy(enabled = false) else b } + pk(10, 900.0, 1.0)
        val r = assertNotNull(EqSimplify.simplify(input, 8, caps))
        assertEquals(8, r.bands.size)
        assertEquals(10, r.fromBands)
        assertTrue(r.bands.none { it.id == "b4" })
    }

    @Test fun `hangout file with five empty filters goes from ten to eight without an error`() {
        val text = checkNotNull(javaClass.getResource("/txt/hangout-10-filters.txt")).readText()
        val bands = ApoText.parseImport(text).bands
        assertEquals(10, bands.size)
        val r = assertNotNull(EqSimplify.simplify(bands, 8, caps))
        assertEquals(8, r.bands.size)
        assertTrue(r.maxErrorDb < 0.05, "max error ${r.maxErrorDb}")
    }

    @Test fun `pass filters pass through unchanged and count`() {
        val withPass = caps.copy(types = caps.types + setOf(FilterType.LOW_PASS, FilterType.HIGH_PASS))
        val lp = band(20, FilterType.LOW_PASS, 16000.0, 0.0, 0.71)
        val hp = band(21, FilterType.HIGH_PASS, 25.0, 0.0, 0.71)
        val r = assertNotNull(EqSimplify.simplify(tenBands() + lp + hp, 8, withPass))
        assertEquals(8, r.bands.size)
        assertTrue(lp in r.bands && hp in r.bands)
        assertEquals(6, r.bands.count { !it.type.isPass })
        // only pass filters fill the budget: nothing to reduce into
        val passes = List(8) { band(30 + it, FilterType.LOW_PASS, 1000.0 + it, 0.0, 0.71) }
        assertNull(EqSimplify.simplify(passes + pk(50, 500.0, 2.0), 8, withPass))
    }

    @Test fun `a band outside the caps gives null`() {
        assertNull(EqSimplify.simplify(tenBands().mapIndexed { i, b -> if (i == 3) b.copy(gainDb = 12.0) else b }, 8, caps))
        assertNull(EqSimplify.simplify(tenBands().mapIndexed { i, b -> if (i == 3) b.copy(q = 50.0) else b }, 8, caps))
        // a frequency outside the DAC's range is no refusal: the band is fitted into it
        val high = assertNotNull(EqSimplify.simplify(tenBands().mapIndexed { i, b -> if (i == 3) b.copy(freqHz = 25000.0) else b }, 8, caps))
        assertTrue(high.bands.all { it.freqHz <= 20000.0 })
        // a pass filter is never moved: out of range it is refused
        val withPass = caps.copy(types = caps.types + FilterType.HIGH_PASS)
        assertNull(EqSimplify.simplify(tenBands() + band(20, FilterType.HIGH_PASS, 5.0, 0.0, 0.7), 8, withPass))
        assertNull(EqSimplify.simplify(tenBands().mapIndexed { i, b -> if (i == 3) b.copy(gainDb = Double.NaN) else b }, 8, caps))
        assertNull(EqSimplify.simplify(tenBands().mapIndexed { i, b -> if (i == 3) b.copy(type = FilterType.LOW_PASS) else b }, 8, caps))
        val peakOnly = TestDac.NICEHCK_OCTAVE.caps
        assertNull(EqSimplify.simplify(tenBands().map { it.copy(type = FilterType.PEAK) }, 10, peakOnly.copy(types = setOf(FilterType.LOW_PASS))), "no PEAK offered")
    }

    @Test fun `shelves on a DAC without shelves are fitted as peaks even when the count fits`() {
        val peakOnly = TestDac.NICEHCK_OCTAVE.caps.copy(types = setOf(FilterType.PEAK), bands = 10)
        val r = assertNotNull(EqSimplify.simplify(tenBands(), 10, peakOnly))
        assertEquals(10, r.bands.size)
        assertTrue(r.bands.all { it.type == FilterType.PEAK })
        assertEquals(tenBands().map { it.id }, r.bands.map { it.id })
        assertTrue(r.maxErrorDb < 3.0, "max error ${r.maxErrorDb}")
        // only peaks and they fit: nothing to do
        assertNull(EqSimplify.simplify(tenBands().filter { it.type == FilterType.PEAK }, 10, peakOnly))
    }

    @Test fun `a frequency below what the DAC takes is moved into the range even when the count fits`() {
        val allegro = TestDac.ALLEGRO_MINI.caps
        assertTrue(allegro.freqMinHz > 30.0)
        val five = listOf(pk(0, 30.0, 4.0, 1.0), pk(1, 200.0, -2.0, 1.0), pk(2, 1000.0, 3.0, 1.0), pk(3, 4000.0, -3.0, 2.0), pk(4, 9000.0, 2.0, 1.0))
        val r = assertNotNull(EqSimplify.simplify(five, 5, allegro))
        assertEquals(5, r.bands.size)
        assertTrue(r.bands.all { it.freqHz >= allegro.freqMinHz }, "${r.bands}")
        // the target is the whole 20 Hz - 20 kHz curve: the bass the DAC cannot reach was in it (the 30 Hz boost is not what a 40 Hz band can copy exactly, but the error is the one of the curve)
        assertTrue(r.maxErrorDb < 3.5, "max error ${r.maxErrorDb}")
        assertNull(EqSimplify.simplify(five.map { it.copy(freqHz = it.freqHz.coerceAtLeast(60.0)) }, 5, allegro), "all inside: nothing to do")
    }

    @Test fun `a value the fit leaves on a limit of the DAC is moved one step inside it`() {
        // wide boosts that add up past +-10 dB, a Q the fit wants below the lowest, a frequency at the ends: every kind of limit, lower and upper
        val dusk = TestDac.MOONDROP_DUSK.caps
        val cases = listOf(
            listOf(pk(0, 300.0, 9.5, 0.2), pk(1, 330.0, 9.5, 0.2), pk(2, 2000.0, -9.0, 0.2), pk(3, 2200.0, -9.0, 0.2), pk(4, 9000.0, 2.0, 1.0)),
            listOf(pk(0, 20.0, 6.0, 1.0), pk(1, 21.0, 6.0, 1.0), pk(2, 20000.0, -6.0, 1.0), pk(3, 19900.0, -6.0, 1.0), pk(4, 1000.0, 1.0, 1.0)),
            listOf(pk(0, 100.0, -9.8, 10.0), pk(1, 110.0, -9.8, 10.0), pk(2, 1000.0, 9.8, 10.0), pk(3, 1100.0, 9.8, 10.0), pk(4, 5000.0, 1.0, 1.0)),
        )
        var checked = 0
        for (bands in cases) for (maxBands in listOf(2, 3, 4)) {
            val r = EqSimplify.simplify(bands, maxBands, dusk) ?: continue
            for (b in r.bands) {
                val gr = dusk.gainRange(b.type)
                val qr = dusk.qRange(b.type)
                assertTrue(b.gainDb > gr.start && b.gainDb < gr.endInclusive, "gain on a limit: $b")
                assertTrue(b.q > qr.start && b.q < qr.endInclusive, "Q on a limit: $b")
                assertTrue(b.freqHz > 20.0 && b.freqHz < 20000.0, "frequency on a limit: $b")
                checked++
            }
        }
        assertTrue(checked > 10)
    }

    @Test fun `same input gives the same output`() {
        val a = EqSimplify.simplify(tenBands(), 8, caps)
        val b = EqSimplify.simplify(tenBands(), 8, caps)
        assertEquals(a, b)
        val c = EqSimplify.simplify(tenBands() + pk(10, 900.0, 1.0) + pk(11, 2300.0, -1.0), 9, caps)
        assertEquals(c, EqSimplify.simplify(tenBands() + pk(10, 900.0, 1.0) + pk(11, 2300.0, -1.0), 9, caps))
        assertEquals(9, c?.bands?.size)
    }

    @Test fun `two close peaks merge into one close curve`() {
        val bands = listOf(pk(0, 1000.0, 3.0, 2.0), pk(1, 1100.0, 3.0, 2.0), pk(2, 100.0, -2.0, 1.0))
        val r = assertNotNull(EqSimplify.simplify(bands, 2, caps))
        assertEquals(2, r.bands.size)
        assertTrue(r.maxErrorDb < 0.5, "max error ${r.maxErrorDb}")
        assertTrue(abs(r.bands.first { it.id == "b0" || it.id == "b1" }.freqHz - 1050.0) < 150.0)
    }

    @Test fun tenHertzIsInRangeWhileErrorStillStartsAtTwenty() {
        val low = listOf(pk(0, 10.0, -3.0), pk(1, 15.0, -2.0))
        val chu = TestDac.MOONDROP_CHU_II_DSP.caps
        assertEquals(10.0, chu.freqMinHz)
        assertNull(EqSimplify.simplify(low, 2, chu))
        assertNotNull(EqSimplify.simplify(low, 2, chu.copy(freqMinHz = 20.0)))
        val grid = Dsp.logFreqs(128)
        assertEquals(20.0, grid.first(), 1e-8)
        assertEquals(20000.0, grid.last(), 1e-8)
        val response = Dsp.responseDb(low, chu.shelfForm, Dsp.FreqGrid(grid))
        val rms = kotlin.math.sqrt(response.sumOf { it * it } / grid.size)
        assertEquals(rms, assertNotNull(EqSimplify.curveError(low, emptyList(), chu.shelfForm)).second, 1e-9)
    }
}
