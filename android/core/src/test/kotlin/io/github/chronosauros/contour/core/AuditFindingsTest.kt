package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FiioCodec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Cases from the code audit of 10.11.2026 (SYNTHETIC: values chosen to reach the code path, no hardware log behind them).
 * Each one failed on 1.6.5 in the way its name says.
 */
class AuditFindingsTest {
    private fun profile(vararg b: Band, preamp: Double? = null) = Profile("id", "t", bands = b.toList(), preampDb = preamp, createdAt = 0, updatedAt = 0)

    @Test fun onlyOptedInQDevicesCanEncodeSteepShelves() {
        for (code in listOf(WalkPlay.TYPE_LSQ, WalkPlay.TYPE_HSQ)) {
            fun bytes(q: Double, wrap: Boolean, fallback: Boolean) =
                WalkPlay.computeIir(300.0, -12.0, q, code, wrapQ30 = wrap, qShelfFallback = fallback)
            assertContentEquals(bytes(0.71, true, false), bytes(0.71, true, true))
            assertFailsWith<IllegalArgumentException> { bytes(6.0, true, false) }
            assertFailsWith<IllegalArgumentException> { bytes(6.0, false, true) }
            assertFailsWith<IllegalArgumentException> { bytes(Double.NaN, true, true) }
            assertEquals(20, bytes(6.0, true, true).size)
        }
        for (type in listOf(FilterType.LOW_SHELF, FilterType.HIGH_SHELF)) {
            val b = steepShelf.copy(type = type, gainDb = -12.0)
            for (t in listOf(DeviceTarget.TRN, DeviceTarget.SPACE_2, DeviceTarget.DAWN_PRO_2))
                assertEquals(emptyList(), DeviceFit.blockIssues(t, profile(b, preamp = 0.0)), t.caps.name)
            assertTrue(DeviceTarget.AFUL_EMBER_01.issues(profile(b, preamp = 0.0)).isNotEmpty())
        }
        for (p in listOf(DeviceProtocol.SCHEME_15, DeviceProtocol.SCHEME_16, DeviceProtocol.SCHEME_18_SHELVES)) {
            assertTrue(!p.caps.wrapQ30 && !p.caps.qShelfFallback && !p.caps.qHighShelfFallback, p.name)
            assertTrue(!p.caps.acceptsQ(FilterType.HIGH_SHELF, 8.0))
        }
        val shelf = steepShelf.copy(q = 0.71)
        assertEquals(257, WalkPlay.bandWrite(0, shelf, DeviceTarget.SPACE_2.caps).registers().q256)
        assertEquals(182, WalkPlay.bandWrite(0, shelf.copy(type = FilterType.PEAK), DeviceTarget.SPACE_2.caps).registers().q256)
    }

    @Test fun fiioKeepsPreampIndependentAndPadsForeignDisabledFilters() {
        val target = DeviceTarget.MELODY
        val cfg = requireNotNull(target.fiio)
        val codec = FiioCodec(cfg)
        val active = Band("a", FilterType.PEAK, 1000.0, -24.0, 1.0)
        val off = Band("b", FilterType.NOTCH, 8.0, -30.0, 24.0, enabled = false)
        val eq = profile(active, off, preamp = -24.0)
        assertEquals(emptyList(), target.issues(eq))
        val expected = codec.planOnExplicitSend(codec.padToDeviceCount(eq.bands), -24.0, cfg.userSlots.first(), true).expected
        assertEquals(-120, expected.preampTenths)
        assertEquals(-240, expected.bands.first().gainTenths)
        assertEquals(0, expected.bands[1].gainTenths)
        assertEquals(0, expected.bands[1].typeCode)
        assertTrue(target.issues(eq.copy(bands = listOf(off.copy(enabled = true)))).isNotEmpty())
        assertFailsWith<IllegalArgumentException> { codec.planOnExplicitSend(eq.copy(preampDb = -24.1), cfg.userSlots.first(), true) }
    }

    @Test fun scaledQIsLimitedToTheApprovedDevicesAndShelfTypes() {
        for (type in listOf(FilterType.LOW_SHELF, FilterType.HIGH_SHELF)) {
            val band = Band("x", type, if (type == FilterType.LOW_SHELF) 320.0 else 2560.0, -4.0, 8.0)
            val eq = profile(band, preamp = -6.0)
            for (t in listOf(DeviceTarget.KA15, DeviceTarget.TINY_A, DeviceTarget.FIIO_JIEZI, DeviceTarget.SPACE_2, DeviceTarget.DAWN_PRO_2))
                assertTrue(t.issues(eq).isNotEmpty(), t.caps.name)
            for (t in listOf(DeviceTarget.MAX, DeviceTarget.TRN, DeviceTarget.MELODY)) {
                assertEquals(emptyList(), DeviceFit.blockIssues(t, eq), t.caps.name)
                assertTrue(t.issues(profile(band.copy(q = 8.001))).isNotEmpty())
                for (other in listOf(FilterType.PEAK, FilterType.LOW_PASS))
                    assertEquals(0.1..10.0, t.qRange(other))
            }
            for (p in listOf(DeviceProtocol.MAX, DeviceProtocol.TRN)) {
                val write = (p.plan(eq) as DevicePlan.Ready).bands.first()
                assertEquals(2896, write.registers().q256)
                val regs = (p.plan(eq) as DevicePlan.Ready).bands.map { it.registers() }
                assertTrue(!DeviceProtocol.SCHEME_16.matches(eq, regs, -6))
                val decoded = WalkPlay.intendedQ(2896, type, p.caps)
                assertEquals(2896, WalkPlay.bandWrite(0, band.copy(q = decoded), p.caps).registers().q256)
            }
            val codec = FiioCodec(requireNotNull(DeviceTarget.MELODY.fiio))
            fun plan(b: Band) = codec.planOnExplicitSend(listOf(b), -6.0, 160, true).expected
            val held = plan(band)
            assertEquals(1131, held.bands.single().qHundredths)
            assertEquals(held, plan(codec.importExact(held).bands.single()))
            val drift = held.copy(bands = listOf(held.bands.single().copy(qHundredths = 1132)))
            assertEquals(held, plan(codec.importExact(drift).bands.single()))
            assertFailsWith<IllegalArgumentException> {
                codec.importExact(held.copy(bands = listOf(held.bands.single().copy(typeCode = 0))))
            }
            assertFailsWith<IllegalArgumentException> { plan(band.copy(q = 8.001)) }
            for (other in listOf(FilterType.PEAK, FilterType.LOW_PASS))
                assertFailsWith<IllegalArgumentException> { plan(band.copy(type = other, q = 10.01)) }
        }
        assertTrue(!DeviceTarget.K13.caps.acceptsQ(FilterType.PEAK, 8.0))
    }

    @Test fun retroTransportDoesNotBorrowUsbOnlyTypes() {
        assertTrue(FilterType.ALL_PASS in DeviceTarget.RETRO_NANO.caps.types)
        assertTrue(FilterType.ALL_PASS !in DeviceTarget.RETRO_NANO_BT.caps.types)
        assertEquals(1.0, DeviceTarget.RETRO_NANO.preampStep)
        assertEquals(1.0, DeviceTarget.FIIO_JIEZI.preampStep)
        assertEquals(0.1, DeviceTarget.RETRO_NANO_BT.preampStep)
        assertEquals(DeviceTarget.RETRO_NANO, DeviceTarget.RETRO_NANO_BT.ofRecordIdentity)
    }

    /** LOW SHELF +12 dB at Q 6 is inside the Dawn Pro 2's ranges (shelf Q up to 7.07) and has no real slope solution: (A + 1/A)(1/Q - 1) + 2 < 0. */
    private val steepShelf = Band("a", FilterType.LOW_SHELF, 100.0, 12.0, 6.0)

    @Test
    fun dawnUsesRegisterQOnAutoAndManual() {
        assertEquals(emptyList(), DeviceTarget.DAWN_PRO_2.issues(profile(steepShelf)))
        assertEquals(emptyList(), DeviceTarget.DAWN_PRO_2.issues(profile(steepShelf, preamp = 0.0)))
        // an issue found before the preamp is still the one reported
        val alsoOutOfRange = DeviceTarget.DAWN_PRO_2.issues(profile(steepShelf, Band("b", FilterType.PEAK, 1000.0, 12.5, 1.0)))
        assertTrue(alsoOutOfRange.any { it.startsWith("Band 2: gain") }, "$alsoOutOfRange")
    }

    @Test
    fun `a profile that plans cleanly keeps its issues exactly`() {
        val pk = Band("a", FilterType.PEAK, 1000.0, 3.0, 1.0)
        assertEquals(emptyList(), DeviceTarget.DAWN_PRO_2.issues(profile(pk)))
        assertEquals(emptyList(), DeviceTarget.DAWN_PRO_2.issues(profile(pk, preamp = -3.0)))
        assertTrue(DeviceTarget.DAWN_PRO_2.issues(profile(pk, preamp = 1.0)).single().startsWith("Pregain"))
        assertEquals(emptyList(), DeviceTarget.ALLEGRO_MINI.issues(profile(pk)))
    }

    @Test
    fun `a short reply from the Protocol Micro is refused by length, not by an index error`() {
        // 1.6.5: ArrayIndexOutOfBoundsException, shown to the user as "Index 5 out of bounds for length 4".
        val short = byteArrayOf(0x4B, 0x80.toByte(), 0x03, 0x02)
        assertFailsWith<IllegalArgumentException> { WalkPlay.parsePreamp(short) }
        assertFailsWith<IllegalArgumentException> { WalkPlay.parseVersion(short) }
        assertFailsWith<IllegalArgumentException> { WalkPlay.parseSlot(short) }
        // a full report reads as before
        val full = ByteArray(64).also { it[0] = 0x4B; it[4] = '0'.code.toByte(); it[5] = '.'.code.toByte(); it[6] = '2'.code.toByte(); it[36] = 3 }
        assertEquals("0.2", WalkPlay.parseVersion(full))
        assertEquals(3, WalkPlay.parseSlot(full))
        assertEquals(-7, WalkPlay.parsePreamp(ByteArray(64).also { it[5] = (-7).toByte() }))
    }

    @Test
    fun `AUTO preamp gives the same answer when it is asked again, in any order`() {
        // one PEAK band: the maximum is its gain, at its own centre frequency (which AUTO always looks at)
        val a = listOf(Band("a", FilterType.PEAK, 1000.0, 4.2, 1.0))
        val b = listOf(Band("a", FilterType.PEAK, 60.0, 9.6, 2.0))
        val firstA = Preamp.auto(a, ShelfForm.SLOPE)
        val firstB = Preamp.auto(b, ShelfForm.SLOPE)
        assertEquals(-5, firstA)
        assertEquals(-10, firstB)
        repeat(3) {
            assertEquals(firstA, Preamp.auto(a.map { it.copy() }, ShelfForm.SLOPE))
            assertEquals(firstB, Preamp.auto(b, ShelfForm.SLOPE))
        }
        // a disabled band is not part of the answer, and switching it on is a new question
        assertEquals(firstA, Preamp.auto(a + Band("c", FilterType.PEAK, 60.0, 12.0, 1.0, enabled = false), ShelfForm.SLOPE))
        assertTrue(Preamp.auto(a + Band("c", FilterType.PEAK, 60.0, 12.0, 1.0), ShelfForm.SLOPE) <= -12)
        // a value changed by the smallest step is a new question too
        assertEquals(-6, Preamp.auto(listOf(a[0].copy(gainDb = 5.1)), ShelfForm.SLOPE))
        assertEquals(0, Preamp.auto(emptyList(), ShelfForm.SLOPE))
        // an EQ with no real response fails every time it is asked (never a remembered number)
        repeat(2) { assertFailsWith<IllegalArgumentException> { Preamp.auto(listOf(steepShelf), ShelfForm.SLOPE) } }
        assertEquals(firstA, Preamp.auto(a, ShelfForm.SLOPE))
    }
}
