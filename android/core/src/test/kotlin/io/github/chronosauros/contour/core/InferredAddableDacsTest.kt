package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.InferredAddableDacs
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two tester switches of the ADD offer for WalkPlay DACs (Contour 1.9.3): the inferred product ids of issues #41, #42, #51 and #53 ([InferredAddableDacs]) and SchemeNo15
 * ([AddedDacs.SCHEME15_TESTER]). On: added with the template of their scheme and its band count only. Off (what a release sets for a DAC nobody confirmed): report only, as in 1.9.2.
 */
class InferredAddableDacsTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private val vid = 0x3302
    // The KEYX's HID descriptor (issue 23): report 0x4B, 63 bytes each way. #41 and #42 have a second report 0x54 the probe does not use.
    private val descriptor = ("05 0C 09 01 A1 01 85 03 15 00 25 03 75 01 95 02 09 E9 09 EA 81 02 75 01 95 02 09 CD 09 CF 81 02 75 01 95 04 81 01 " +
        "06 01 FF 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 85 54 75 08 95 3F 09 03 81 03 95 3F 09 04 91 02 C0")
        .split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun plan() = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, descriptor)), false))
    private fun read(bands: Int) = UnknownRead.Result(UnknownProbe.Family.WALKPLAY, vid, true, null, 0, "Custom", 0.0, bands,
        List(bands) { UnknownRead.Band(it, "PEAK", 100L * (it + 1), 0.0, 1.0, true) }, true, null, emptyList(), emptyList())

    @Test fun `the inferred ids are added with their scheme's template and band count while the switch is on, and are report only when it is off`() {
        assertTrue(InferredAddableDacs.WALKPLAY_INFERRED_TESTER, "Contour Beta 1.9.3-test1 offers them")
        for (pid in InferredAddableDacs.SCHEME_11) {
            assertEquals(AddedDac.Kind.WALKPLAY_ECHO, AddedDacs.templateFor(read(8), plan(), "YUANDAO", pid)?.kind, "%04X".format(pid))
            assertNull(AddedDacs.templateFor(read(10), plan(), "YUANDAO", pid), "10 bands on an inferred SchemeNo11 id")
            assertNull(AddedDacs.templateFor(read(8), plan(), "YUANDAO", pid, inferred = false), "switch off")
        }
        for (pid in InferredAddableDacs.SCHEME_16) {
            val a = assertNotNull(AddedDacs.templateFor(read(10), plan(), "Kart Aura Pro", pid))
            assertEquals(AddedDac.Kind.WALKPLAY_MAX, a.kind); assertEquals(10, a.bands)
            assertNull(AddedDacs.templateFor(read(8), plan(), "Kart Aura Pro", pid), "8 bands on an inferred SchemeNo16 id")
            assertNull(AddedDacs.templateFor(read(10), plan(), "Kart Aura Pro", pid, inferred = false), "switch off")
        }
        // hand-written beside the generated lists, never inside them: a library that lists one later moves it there through the generator
        val inferred = InferredAddableDacs.SCHEME_11 + InferredAddableDacs.SCHEME_16 + InferredAddableDacs.SCHEME_18
        assertTrue((inferred intersect (AddableDacs.SCHEME_11 + AddableDacs.SCHEME_15 + AddableDacs.SCHEME_16 + AddableDacs.SCHEME_18)).isEmpty())
    }

    /** Litz 3302:39A4 (issue #53): SchemeNo18 by its neighbours, so the Max's path with 10 bands and PEAK alone, as the generated SchemeNo18 ids (AFUL EMBER-01 played shelves at twice their gain). */
    @Test fun `the inferred SchemeNo18 id is added with 10 bands and PEAK only while the switch is on, and is report only when it is off`() {
        val name = "ES9039Q2M+SGM8262*2"
        assertEquals(setOf(0x39A4), InferredAddableDacs.SCHEME_18)
        val a = assertNotNull(AddedDacs.templateFor(read(10), plan(), name, 0x39A4))
        assertEquals(AddedDac.Kind.WALKPLAY_MAX, a.kind); assertEquals(10, a.bands)
        assertEquals(setOf(FilterType.PEAK), a.offeredTypes)
        val t = assertNotNull(DeviceTarget.forAdded(a))
        assertEquals(setOf(FilterType.PEAK), t.caps.types); assertEquals(10, t.caps.bands)
        val shelf = Profile("bass", "BASS BOOST", bands = listOf(Band("a", FilterType.LOW_SHELF, 105.0, 5.0, 0.7)), preampDb = null, createdAt = 0, updatedAt = 0)
        assertEquals(listOf("Band 1: outside $name supported types/ranges"), t.issues(shelf))
        assertNull(AddedDacs.templateFor(read(8), plan(), name, 0x39A4), "8 bands on an inferred SchemeNo18 id")
        assertNull(AddedDacs.templateFor(read(10), plan(), name, 0x39A4, inferred = false), "switch off: report only, as in 1.9.2")
    }

    @Test fun `SchemeNo15 is added only while its switch is on`() {
        assertTrue(AddedDacs.SCHEME15_TESTER, "Contour Beta 1.9.3-test1 offers it")
        assertEquals(AddedDac.Kind.WALKPLAY_SCHEME15, AddedDacs.templateFor(read(8), plan(), "Truthear KEYX", 0x4362)?.kind)
        assertNull(AddedDacs.templateFor(read(8), plan(), "Truthear KEYX", 0x4362, scheme15 = false), "switch off: report only")
    }
}
