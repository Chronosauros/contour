package io.github.chronosauros.contour.core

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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The TANCHJIM OLA II DSP of issue 159 (3302:C20C, WalkPlay, firmware 0.1, slot 0) simulated from the frames of its report (https://github.com/Chronosauros/contour/issues/159):
 * the read, TEST EQ with the very frames the report recorded, then a send through its record. devicePEQ notes that an Ola II went silent after bands of 0 Hz and Q 0, so no such band may leave.
 */
class AddedOlaIiTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private val vid = 0x3302
    private val pid = 0xC20C
    private val name = "TANCHJIM-OLA II DSP"

    private companion object {
        fun unhex(s: String): ByteArray = s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
        /** The band replies of the report, from the band index on; the ninth comes from past the table. */
        val BANDS = listOf(
            "00 00 00 42 56 0C 40 E8 77 5F 80 9F 5E 94 3F 18 88 A0 7F 1E 4B 5F C0 32 00 80 00 00 02 02",
            "01 00 00 E5 6D 1D 40 F2 79 F8 80 8D 40 FF 3E 0E 86 07 7F 8D 51 E3 C0 27 02 4D 02 00 02 02",
            "02 00 00 CB 18 0F 40 AF C7 F1 80 6D 1A 25 3F 51 38 0E 7F C8 CC CB C0 E2 02 9A 03 33 01 02",
            "03 00 00 5E 00 40 3F 6E 9B 88 86 E4 A8 C0 3A 92 64 77 79 BE 56 FF C5 99 05 1A 01 80 FD 02",
            "04 00 00 92 FB 8F 40 B7 20 0B 85 A2 FB B5 3C 49 DF F4 7A CD 08 BA C2 7F 0B B3 03 00 03 02",
            "05 00 00 1B FC FD 3D 43 D2 4B 96 A4 9C 7B 2E BD 2D B4 69 41 67 86 D3 85 0D B3 00 00 FE 02",
            "06 00 00 15 6C 9E 40 61 90 A9 8D A3 C4 51 3A 9F 6F 56 72 47 CF 0F C5 75 16 00 04 E6 01 02",
            "07 00 00 18 79 1C 3C BC 8C 1F B4 4C 32 1E 32 44 73 E0 4B 9C 54 C5 D1 70 30 00 03 00 FB 02",
            "08 00 00 32 00 27 02 E2 02 99 05 7F 0B 85 0D 75 16 70 30 80 00 4D 02 80 00 00 02 02 02 00",
        )
    }

    private val descriptor = unhex("05 0C 09 01 A1 01 85 03 15 00 25 03 75 01 95 02 09 E9 09 EA 81 02 75 01 95 02 09 CD 09 CF 81 02 75 01 95 04 81 01 " +
        "06 01 FF 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 85 54 75 08 95 3F 09 03 81 03 95 3F 09 04 91 02 C0")
    private fun plan() = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, descriptor)), false, audioProtocols = listOf(0x20)))

    /** The unit for the check, the test and the app's session: it answers with the report's frames and keeps a band write and a preamp byte for byte. */
    private class OlaIi : ProbePort, NativePort {
        override val deviceKey = "ola-ii"
        val bands = BANDS.map { b -> ByteArray(63).also { unhex("80 09 00 00 $b").copyInto(it) } }.toMutableList()
        var preamp = 0
        val writes = ArrayList<ByteArray>()
        private fun answer(d: ByteArray): ByteArray? {
            val cmd = d[1].toInt() and 255
            if (d[0].toInt() == WalkPlay.WRITE) {
                writes += d.copyOf()
                if (cmd == WalkPlay.CMD_PEQ) bands[d[4].toInt()] = d.copyOf().also { it[0] = 0x80.toByte(); it[2] = 0 }
                if (cmd == WalkPlay.CMD_GLOBAL_GAIN) preamp = d[4].toInt()
                return null
            }
            return when (cmd) {
                WalkPlay.CMD_VERSION -> ByteArray(63).also { unhex("80 0C 00 30 2E 31").copyInto(it) }
                WalkPlay.CMD_GLOBAL_GAIN -> ByteArray(63).also { unhex("80 03 02 00").copyInto(it); it[4] = preamp.toByte() }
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

    private fun eq(vararg bands: Band, preamp: Double?) = Profile("id", "t", bands = bands.toList(), preampDb = preamp, createdAt = 0, updatedAt = 0)
    private fun le(b: ByteArray, at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8)

    @Test fun `the Ola II of issue 159 reads, passes TEST EQ with the frames of its report, is known by its record and takes an EQ, with no band of 0 Hz or Q 0`() {
        val unit = OlaIi()
        val read = UnknownRead.read(plan(), unit)
        assertTrue(read.complete); assertEquals("0.1", read.firmware); assertEquals(0, read.slot); assertEquals(0.0, read.preampDb)
        assertEquals(listOf(50, 551, 738, 1433, 2943, 3461, 5749, 12400), read.bands.map { it.f.toInt() })

        val original = unit.bands.map { hex(it) }
        val store = MemoryStore()
        val test = UnknownTest.run(UnknownTest.Consent.fromTap(), plan(), unit, store, name, pid)
        assertTrue(test.passed, test.reason); assertTrue(store.files.isEmpty())
        assertEquals(original, unit.bands.map { hex(it) }, "the test leaves the unit as it was")
        val trial = unit.writes.filter { it[1].toInt() == WalkPlay.CMD_PEQ }.map { hex(it).take(72) }
        assertEquals("010918000000001659c43f24de8c841d98f23bdc21737bcd0e49c4e803000100ff02000000", trial.first() + "00")
        assertEquals("0109180000000042560c40e8775f809f5e943f1888a07f1e4b5fc032008000000202000000", trial.last() + "00")

        // its record came with 2.0.3, so there is nothing to add any more
        assertNull(AddedDacs.templateFor(read, plan(), name, pid, inferred = true))
        val t = assertNotNull(TestDac.findDevice(vid, pid, name))
        assertFalse(t.isTest)
        for (e in listOf(
            eq(Band("a", FilterType.PEAK, 50.0, -3.0, 0.7), Band("b", FilterType.PEAK, 3000.0, 2.0, 1.5), preamp = -2.0),
            eq(Band("a", FilterType.LOW_SHELF, 105.0, 5.0, 0.7), preamp = -5.0),
            eq(preamp = 0.0),
        )) {
            assertTrue(t.issues(e).isEmpty(), t.issues(e).toString())
            unit.writes.clear()
            val r = WalkPlaySession(requireNotNull(t.walkplayProfile), unit).write(e, explicitHold = true)
            assertTrue(r.verified, r.reason)
            val sent = unit.writes.filter { it[1].toInt() == WalkPlay.CMD_PEQ }
            assertEquals((0..7).toList(), sent.map { it[4].toInt() }, "every band once")
            for (b in sent) assertTrue(le(b, 27) in 20..20000 && le(b, 29) > 0, "0 Hz or Q 0: ${hex(b)}")
        }
    }
}
