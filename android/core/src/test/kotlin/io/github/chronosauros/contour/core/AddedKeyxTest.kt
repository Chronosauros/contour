package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.WalkPlaySession
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Truthear KEYX of issue 23 (3302:4362, WalkPlay SchemeNo15, firmware 0.8, slot 23) simulated from the frames of its report (https://github.com/Chronosauros/contour/issues/23): the original read and TEST EQ, then a send through the supported record
 * with PEAK and both shelves. The expected band frames of the send are computed outside Contour, from the RBJ formulas at 96 000 Hz (contour-refs, community-batch-2026-12-03, gh-23/expected_frames.py).
 */
class AddedKeyxTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private val vid = 0x3302
    private val pid = 0x4362
    private val name = "Truthear KEYX"

    private companion object {
        fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
        fun hex(b: ByteArray): String = b.copyOf(b.indexOfLast { it.toInt() != 0 } + 1).joinToString(" ") { "%02X".format(it) }
        /** The band replies of the report, from the band index on (`80 09 00 00 i ..`); the ninth comes from past the table (type 0): the KEYX has eight bands. */
        val BANDS = listOf(
            "00 00 00 BB E4 97 3F 27 AA 55 86 00 3D 8E 3A D9 55 AA 79 45 DE D9 C5 50 05 00 01 B3 FE 02 00 17",
            "01 00 00 0E 8B 8E 42 9C EB 1A 89 F2 25 83 36 64 14 E5 76 01 4F EE C6 54 0B 40 01 CC 04 02 00 17",
            "02 00 00 56 07 35 41 B1 51 0B 8B 58 D8 DF 37 4F AE F4 74 51 20 EB C6 A0 0F F3 01 99 02 02 00 17",
            "03 00 00 47 D9 2E 3F 5E 9D 2A 8D 68 C5 83 3B A2 62 D5 72 51 61 4D C5 7C 15 E6 04 CC FC 02 00 17",
            "04 00 00 00 00 00 40 01 95 6B 80 15 1E 95 3F FF 6A 94 7F EB E1 6A C0 64 00 00 01 00 00 02 00 17",
            "05 00 00 00 00 00 40 01 95 6B 80 15 1E 95 3F FF 6A 94 7F EB E1 6A C0 64 00 00 01 00 00 02 00 17",
            "06 00 00 00 00 00 40 01 95 6B 80 15 1E 95 3F FF 6A 94 7F EB E1 6A C0 64 00 00 01 00 00 02 00 17",
            "07 00 00 00 00 00 40 01 95 6B 80 15 1E 95 3F FF 6A 94 7F EB E1 6A C0 64 00 00 01 00 00 02 00 17",
            "08 00 00 50 05 54 0B A0 0F 7C 15 64 00 64 00 64 00 64 00 00 01 40 01 00 01 B3 FE 02 02 00 00 17",
        )
    }

    private val descriptor = unhex("05 0C 09 01 A1 01 85 03 15 00 25 03 75 01 95 02 09 E9 09 EA 81 02 75 01 95 02 09 CD 09 CF 81 02 75 01 95 04 81 01 " +
        "06 01 FF 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 85 54 75 08 95 3F 09 03 81 03 95 3F 09 04 91 02 C0")
    private fun plan() = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, descriptor)), false, audioProtocols = listOf(0x20)))

    /** The unit, as a ProbePort (the check and the test) and as a NativePort (the app's session): it answers with the report's frames and keeps a band write and a preamp byte for byte. */
    private class Keyx : ProbePort, NativePort {
        override val deviceKey = "keyx"
        val bands = BANDS.map { b -> ByteArray(63).also { unhex("80 09 00 00 $b").copyInto(it) } }.toMutableList()
        var preamp = -6
        /** Every write frame (the bytes after the report id, zeros trimmed), in order. */
        val writes = ArrayList<String>()
        private fun answer(d: ByteArray): ByteArray? {
            val cmd = d[1].toInt() and 255
            if (d[0].toInt() == WalkPlay.WRITE) {
                writes += hex(d)
                if (cmd == WalkPlay.CMD_PEQ) bands[d[4].toInt()] = d.copyOf().also { it[0] = 0x80.toByte(); it[2] = 0 }
                if (cmd == WalkPlay.CMD_GLOBAL_GAIN) preamp = d[4].toInt()
                return null
            }
            return when (cmd) {
                WalkPlay.CMD_VERSION -> ByteArray(63).also { unhex("80 0C 00 30 2E 38").copyInto(it) }
                WalkPlay.CMD_GLOBAL_GAIN -> ByteArray(63).also { unhex("80 03 02 00 00 FF FF").copyInto(it); it[4] = preamp.toByte() }
                WalkPlay.CMD_PEQ -> bands.getOrNull(d[4].toInt())?.copyOf()
                else -> null
            }
        }
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? = answer(wire.copyOfRange(1, wire.size))?.takeIf(match)
        override fun pause(ms: Long) {}
        override fun guard() {}
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) { answer(payload) }
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray =
            answer(payload)?.takeIf(matches) ?: throw java.io.IOException("Native request timed out or returned invalid state")
    }

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    private fun profile(vararg bands: Band, preamp: Double? = -6.0) = Profile("id", "t", bands = bands.toList(), preampDb = preamp, createdAt = 0, updatedAt = 0)
    /** The EQ of the report as its tool set it (`probe.bands`). */
    private val reportEq = profile(Band("a", FilterType.PEAK, 1360.0, -1.3, 1.0), Band("b", FilterType.PEAK, 2900.0, 4.8, 1.25), Band("c", FilterType.PEAK, 4000.0, 2.6, 1.95), Band("d", FilterType.PEAK, 5500.0, -3.2, 4.9))
    private fun added(): TestDac = assertNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, vid, pid, name, 8)))

    @Test fun `the KEYX record keeps the frames of issue 23 - read, TEST EQ and a send of PEAK and both shelves with the expected frames, VERIFIED`() {
        val unit = Keyx()
        assertEquals(TestDac.TRUTHEAR_KEYX, TestDac.findDevice(vid, pid, name))
        val read = UnknownRead.read(plan(), unit)
        assertEquals("0.8", read.firmware); assertEquals(23, read.slot); assertEquals(-6.0, read.preampDb); assertEquals(8, read.bands.size); assertTrue(read.complete)
        val store = MemoryStore()
        val original = unit.bands.map { hex(it) }
        val test = UnknownTest.run(UnknownTest.Consent.fromTap(), plan(), unit, store, name, pid)
        assertTrue(test.passed, test.reason); assertTrue(store.files.isEmpty())
        assertEquals(original, unit.bands.map { hex(it) }, "the test leaves the unit as it was")

        assertNull(AddedDacs.templateFor(read, plan(), name, pid, scheme15 = true))
        AddedDacs.set(listOf(AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, vid, pid, name, 8)))
        val t = assertNotNull(TestDac.findDevice(vid, pid, name))
        assertFalse(t.isTest); assertFalse(t.readOnly); assertFalse(t.emulatesHighShelf)
        assertEquals(listOf("dac-filter", "work-mode", "gain-mode", "balance", "mic"), t.settings.map { it.id })
        assertEquals(name, t.caps.name); assertEquals(8, t.caps.bands); assertEquals(AddedDac.OFFERED_TYPES + setOf(FilterType.LOW_PASS, FilterType.HIGH_PASS), t.caps.types)
        assertEquals(-18.0..12.0, t.caps.gainRange(FilterType.PEAK)); assertEquals(-30.0, t.preampMin); assertEquals(0.0, t.preampMax)

        val eq = profile(Band("a", FilterType.LOW_SHELF, 105.0, 5.0, 0.7), Band("b", FilterType.PEAK, 1000.0, -3.0, 2.0), Band("c", FilterType.HIGH_SHELF, 9000.0, -4.0, 0.7), preamp = -5.0)
        assertTrue(t.issues(eq).isEmpty(), t.issues(eq).toString())
        unit.writes.clear()
        val r = WalkPlaySession(requireNotNull(t.walkplayProfile), unit).write(eq, explicitHold = true)
        assertTrue(r.verified, r.reason)
        // muted (register -40), a stand-in on band 0, bands 1 to 7, the register (-5 is -6 on this unit, so -3), the real band 0, the commit
        assertEquals(listOf("p D8", "0", "1", "2", "3", "4", "5", "6", "7", "p FD", "0", "01 0A 04 00 00 FF FF", "01 01 01"), unit.writes.map {
            when { it.startsWith("01 09") -> it.substring(12, 14).toInt(16).toString(); it.startsWith("01 03") -> "p" + it.removePrefix("01 03 02 00"); else -> it }
        })
        assertEquals(-6, r.readback?.preampDb)
        // what the editor, the slider, a typed value, an import and AUTO hold: even dB, down
        val editor = editorsFor(io.github.chronosauros.contour.device.ReleaseChannel.RELEASE)["truthear-keyx"]
        assertEquals(2.0, editor.preampStep); assertEquals(-8.0, editor.heldPreamp(-7.0)); assertEquals(-6.0, editor.shownPreamp(eq))
        for (db in listOf(editor.shownPreamp(eq.copy(preampDb = null)), requireNotNull(editor.manualForAuto(eq.bands)))) assertEquals(0.0, kotlin.math.abs(db % 2.0), "AUTO $db")
        // AUTO cuts twice the boost (only half of the preamp is in front of the filters) and is refused below -30, with the number
        for ((gain, auto) in listOf(6.0 to -12.0, -6.0 to 0.0, 15.0 to -30.0))
            assertEquals(auto, editor.shownPreamp(profile(Band("a", FilterType.PEAK, 1000.0, minOf(gain, 12.0), 1.0), Band("b", FilterType.PEAK, 1000.0, gain - minOf(gain, 12.0), 1.0), preamp = null)), "AUTO of $gain")
        assertEquals(listOf(SendBlocked.auto(-32, -30)), t.issues(profile(Band("a", FilterType.PEAK, 1000.0, 12.0, 1.0), Band("b", FilterType.PEAK, 1000.0, 4.0, 1.0), preamp = null)))
        // an exported AUTO is the room the filters need where the whole preamp is in front of them, not this unit's -12
        assertTrue(ApoText.formatProfile(profile(Band("a", FilterType.PEAK, 1000.0, 6.0, 1.0), preamp = null), editor).startsWith("Preamp: -6.0 dB\n"))
        val ember = editorsFor(io.github.chronosauros.contour.device.ReleaseChannel.RELEASE)["aful-ember-01"]
        val loud = profile(Band("a", FilterType.PEAK, 1000.0, 8.0, 1.0), preamp = null)
        assertEquals(-3.0, ember.shownPreamp(loud)); assertTrue(ApoText.formatProfile(loud, ember).startsWith("Preamp: -8.0 dB\n"))
        // the profile's own bands byte for byte, with slot 23
        assertEquals("01 09 18 00 00 00 00 D2 A0 1B 40 D9 CD A5 80 28 98 3F 3F AA 6B 5A 7F 8A 00 A5 C0 69 00 FD 00 00 05 01 00 17", unit.writes[10])
        assertEquals("01 09 18 00 01 00 00 1F C9 A4 3F 20 76 B5 82 09 93 EA 3D E0 89 4A 7D D9 A3 70 C2 E8 03 00 02 00 FD 02 00 17", unit.writes[2])
        assertEquals("01 09 18 00 02 00 00 4A C6 A3 2C 2A 14 63 D1 F7 23 30 0E 64 E2 72 4D 31 1F 56 E6 28 23 FD 00 00 FC 03 00 17", unit.writes[3])
    }

    @Test fun `the report's EQ encoded by Contour is what the KEYX holds`() {
        val t = added()
        val plan = assertNotNull(requireNotNull(t.walkplay).plan(reportEq) as? DevicePlan.Ready)
        assertEquals(-6, plan.preampDb); assertEquals(8, plan.bands.size)
        plan.bands.forEachIndexed { i, w ->
            val ours = WalkPlay.bandWriteReport(w, 23).copyOfRange(5, 37); val held = unhex(BANDS[i])
            // index, the 20 coefficient bytes (RBJ at 96 000 Hz), frequency and Q, then type and slot: byte for byte
            assertEquals(hex(held.copyOf(27)), hex(ours.copyOf(27)), "band $i"); assertEquals(hex(held.copyOfRange(29, 32)), hex(ours.copyOfRange(29, 32)), "band $i")
            // the gain register: the tool that wrote the KEYX rounds it down (4.8 dB = 0x04CC), Contour and both libraries to the nearest (0x04CD), 1/256 dB apart
            val gain = reportEq.bands.getOrNull(i)?.gainDb ?: 0.0
            assertEquals(kotlin.math.floor(gain * 256).toInt(), (held[27].toInt() and 255) or (held[28].toInt() shl 8), "band $i")
            assertEquals(kotlin.math.floor(gain * 256 + 0.5).toInt(), w.registers().gain256, "band $i")
        }
        // FROM DAC and back: the registers the KEYX holds are the registers a send of that profile leaves, all eight bands
        val s = WalkPlaySession(requireNotNull(t.walkplayProfile), Keyx()).read()
        val eq = assertNotNull(t.walkplay!!.importExact(s.bands, s.preampDb) as? DacImport.Ready).eq
        assertEquals(4, eq.bands.size, "the spare bands are not bands of the profile")
        assertTrue(t.walkplay!!.matches(profile(*eq.bands.toTypedArray(), preamp = eq.preampDb), s.bands.map { it.registers }, s.preampDb))
    }

    @Test fun `what is not known of a SchemeNo15 is refused before a frame, in the DAC's own name`() {
        val t = added()
        fun issue(vararg b: Band) = t.issues(profile(*b)).single()
        // a shelf boost past signed Q30 goes out wrapped only where the registers were measured to play; here it is a low shelf cut, so it needs a preamp that leaves the room
        assertTrue(t.issues(profile(Band("a", FilterType.HIGH_SHELF, 7000.0, 4.0, 0.7)).copy(preampDb = -4.0)).isEmpty())
        assertEquals("Preamp -3 dB needs device preamp 1 dB (HIGH SHELF adjustment +4 dB), outside -30..0 dB range",
            t.issues(profile(Band("a", FilterType.HIGH_SHELF, 7000.0, 4.0, 0.7)).copy(preampDb = -3.0)).single())
        assertTrue(t.issues(profile(Band("a", FilterType.HIGH_SHELF, 7000.0, 3.9, 0.7))).isEmpty())
        assertEquals("Band 1: outside $name supported types/ranges", issue(Band("a", FilterType.PEAK, 1000.0, 10.1, 1.0)))
        assertEquals("Band 1: type unsupported", issue(Band("a", FilterType.LOW_PASS, 5000.0, 0.0, 0.7)))
        assertTrue(issue(*Array(9) { Band("$it", FilterType.PEAK, 1000.0, 1.0, 1.0) }).startsWith("9 enabled bands; $name has 8"))
    }

    @Test fun `the template is strict about the product id and the band count, and the stored kinds keep their names`() {
        val read = UnknownRead.read(plan(), Keyx())
        for (id in AddableDacs.SCHEME_15) assertEquals(AddedDac.Kind.WALKPLAY_SCHEME15, AddedDacs.templateFor(read, plan(), "Test", id, scheme15 = true)?.kind)
        assertNull(AddedDacs.templateFor(read, plan(), name, 0x4363, scheme15 = true), "a product id no library lists")
        val ten = UnknownRead.Result(UnknownProbe.Family.WALKPLAY, vid, true, null, 0, "Custom", 0.0, 10, List(10) { UnknownRead.Band(it, "PEAK", 100L * (it + 1), 0.0, 1.0, true) }, true, null, emptyList(), emptyList())
        assertNull(AddedDacs.templateFor(ten, plan(), name, pid, scheme15 = true), "ten bands on a SchemeNo15 product id")
        assertTrue((AddableDacs.SCHEME_15 intersect (AddableDacs.SCHEME_11 + AddableDacs.SCHEME_16 + AddableDacs.SCHEME_18)).isEmpty())
        // files/added-dacs.json holds the names: the four of 1.9.x stay, and AddedStore skips an entry whose name it does not know
        assertEquals(listOf("WALKPLAY_ECHO", "WALKPLAY_MAX", "FIIO_TINY", "KT_MICRO", "WALKPLAY_SCHEME15", "CAYIN_RU3"), AddedDac.Kind.entries.map { it.name })
        assertFailsWith<IllegalArgumentException> { AddedDac.Kind.valueOf("A_KIND_OF_A_LATER_VERSION") }
    }
}
