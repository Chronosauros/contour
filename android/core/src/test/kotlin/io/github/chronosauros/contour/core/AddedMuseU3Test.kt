package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The MUSE HiFi U3 of issue 25 (3302:2043) simulated from the frames of its app report (https://github.com/Chronosauros/contour/issues/25; a reply there ends at its last non-zero byte, the rest are zeros): the factory bands, the
 * switch 0x24 = 2 (off), the channel flags 0x01 = 00 02 (one DAC) and 0x66 = 01, which the supported KT DACs do not hold (00 02). The whole way: read, TEST EQ, ADD TO CONTOUR at 24 000 Hz, the tester's send, the read after SAVE.
 */
class AddedMuseU3Test {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private val vid = 0x3302
    private val pid = 0x2043
    private val name = "MUSE HiFi U3"
    private fun unhex(s: String): ByteArray = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }
    private val descriptor = unhex("05 0C 09 01 A1 01 85 01 15 00 25 01 75 01 95 02 09 E9 09 EA 81 02 95 02 09 CD 09 CF 81 02 95 04 81 01 06 01 FF 85 4B 75 08 95 0A 09 01 81 03 95 0A 09 02 91 02 85 54 75 08 95 0A 09 03 81 03 95 0A 09 04 91 02 C0")

    /** The unit: what it plays from (RAM), what SAVE kept, and every frame that changes something. */
    private inner class U3 : ProbePort, NativePort {
        override val deviceKey = "u3"
        val ram = HashMap<Int, ByteArray>()
        var flash: Map<Int, ByteArray> = emptyMap()
        val writes = ArrayList<String>()
        init {
            listOf("24 00 00 00 52 00 02", "26 00 00 00 52 00 00 00 E8 03", "27 00 00 00 52 00 C3 02", "28 00 00 00 52 00 00 00 D0 07", "29 00 00 00 52 00 C3 02", "2A 00 00 00 52 00 00 00 88 13",
                "2B 00 00 00 52 00 C3 02", "2C 00 00 00 52 00 00 00 40 1F", "2D 00 00 00 52 00 C3 02", "2E 00 00 00 52 00 00 00 10 27", "2F 00 00 00 52 00 C3 02", "04 00 00 00 52 00 31 2E 30 2E",
                "66 00 00 00 52 00 01", "01 00 00 00 52 00 00 02").forEach { rx -> unhex(rx).let { ram[it[0].toInt()] = it.copyOf(10).copyOfRange(6, 10) } }
        }
        fun replug() { ram.clear(); flash.forEach { (r, v) -> ram[r] = v.copyOf() } }
        private fun answer(d: ByteArray, matches: (ByteArray) -> Boolean): ByteArray? {
            val reg = d[0].toInt() and 255
            val out = d.copyOf()
            if (d[4].toInt() == KtMicroCodec.WRITE) { writes += hex(d); ram[reg] = d.copyOfRange(6, 10); byteArrayOf(3, 0, 0, 0).copyInto(out, 6) }
            else (ram[reg] ?: return null).copyInto(out, 6)
            return out.takeIf(matches)
        }
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? = answer(wire.copyOfRange(1, wire.size), match)
        override fun pause(ms: Long) {}
        override fun guard() {}
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray = answer(payload, matches) ?: throw java.io.IOException("no answer")
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
            writes += hex(payload)
            if (payload[4].toInt() == KtMicroCodec.SAVE) flash = ram.mapValues { it.value.copyOf() }
        }
    }

    private val store = object : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    @Test fun `the U3 of issue 25 is read, tested, added at 24000 Hz, takes the tester's send and reads back equal after SAVE and a replug`() {
        val unit = U3()
        val plan = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(2, descriptor)), false))
        val read = UnknownRead.read(plan, unit)
        assertTrue(read.complete); assertEquals(listOf(1000L, 2000L, 5000L, 8000L, 10000L), read.bands.map { it.f })
        assertTrue(UnknownTest.run(UnknownTest.Consent.fromTap(), plan, unit, store, name, pid).passed)
        // the row is the beta's ([KtDesignRates.U3_TESTER]): the whole way is the beta's, so it is asked with the switch on, whatever this build says
        assertEquals("design rate 24000 Hz: from the chip name KT02H20, not measured on this product id", KtDesignRates.note(vid, pid, name, read.bands.map { it.f.toInt() }, u3Tester = true))
        val added = assertNotNull(AddedDacs.templateFor(read, plan, name, pid, u3Tester = true))
        assertEquals(24000, added.designRateHz)
        AddedDacs.set(listOf(added))
        val target = assertNotNull(DeviceTarget.forAdded(added, u3Tester = true)) // what findDevice makes of the entry with the switch on
        val model = requireNotNull(target.ktMicro)

        // what the tester sends: PEAK -12 dB at 1000 Hz, Q 3. The register is 500, the number WalkPlay's own page writes for 1000 Hz on this product (class KT02H20: freqs / 2)
        val profile = Profile("id", "t", bands = listOf(Band("a", FilterType.PEAK, 1000.0, -12.0, 3.0)), preampDb = 0.0, createdAt = 0, updatedAt = 0)
        assertTrue(target.issues(profile).isEmpty())
        unit.writes.clear()
        val session = KtMicroSession(model, unit)
        assertTrue(session.write(profile, explicitHold = true, eqEnabled = model.sendEqEnabled).pending)
        val off = listOf("00 00 64 00", "E8 03 00 00") // a band that is not used: 0 dB
        assertEquals(listOf("24 00 00 00 57 00 03 00 00 00", "26 00 00 00 57 00 88 FF F4 01", "27 00 00 00 57 00 B8 0B 00 00") +
            (0x28..0x2F).map { "%02X 00 00 00 57 00 ".format(it) + off[it % 2] } + "00 00 00 00 53 00 00 00 00 00", unit.writes)

        // SAVE, the DAC leaves the bus, comes back from its flash: the read proves the write, and 0x66 is what it was
        unit.replug()
        val back = KtMicroSession(model, unit).read()
        assertTrue(KtMicroCodec.mismatches(requireNotNull(session.lastPlan), back).isEmpty()); assertTrue(back.eqEnabled)
        assertEquals(1000.0, model.intendedFrequency(back.bands[0].storedFrequencyHz))
        assertEquals("01 00 00 00", hex(unit.ram.getValue(0x66)))
        assertNull(unit.writes.firstOrNull { it.startsWith("66") })
        // the read after SAVE compares 0x66 too: a unit that changed it is not VERIFIED
        unit.ram[0x66] = ByteArray(4)
        assertTrue(KtMicroCodec.mismatches(requireNotNull(session.lastPlan), KtMicroSession(model, unit).read()).single().startsWith("register 0x66"))
        // a gain that is not known (0x01 silent, 0x66 = 01) is refused: no ADD TO CONTOUR, and no frame from the codec
        val silent = U3().also { it.ram.remove(0x01) }
        assertNull(AddedDacs.templateFor(UnknownRead.read(plan, silent), plan, name, pid, u3Tester = true))
        assertFailsWith<IllegalArgumentException> { KtMicroSession(model, silent).write(profile, explicitHold = true, eqEnabled = model.sendEqEnabled) }
        assertTrue(silent.writes.isEmpty())
        // a supported record still refuses a digital gain that is not zero: only an added DAC leaves it as found
        val jm12 = requireNotNull(DeviceTarget.JCALLY_JM12.ktMicro)
        assertFailsWith<IllegalArgumentException> { KtMicroCodec.compile(profile, KtMicroSession(jm12, U3()).read(), jm12.sendEqEnabled) }
    }

    @Test fun `the U3 row is the beta's, with U3_TESTER off the U3 is report only unless the tone probe opens it as a unit of unknown rate`() {
        val plan = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(2, descriptor)), false))
        val read = UnknownRead.read(plan, U3())
        val regs = read.bands.map { it.f.toInt() }
        for (probe in listOf(false, true)) {
            // the row: 24 000 Hz from the chip name, whatever the other switch says
            val row = assertNotNull(KtDesignRates.rateFor(vid, pid, name, regs, ktRateTester = probe, u3Tester = true))
            assertEquals(24000, row.hz); assertEquals(KtDesignRates.Basis.CHIP_NAME, row.basis)
            assertEquals(24000, assertNotNull(AddedDacs.templateFor(read, plan, name, pid, ktRateTester = probe, u3Tester = true)).designRateHz)
        }
        // no row, no probe: the test and the report only, the note says the rate is not known
        assertNull(KtDesignRates.rateFor(vid, pid, name, regs, ktRateTester = false, u3Tester = false))
        assertNull(AddedDacs.templateFor(read, plan, name, pid, ktRateTester = false, u3Tester = false))
        assertEquals("design rate unknown for this product id: report only", KtDesignRates.note(vid, pid, name, regs, ktRateTester = false, u3Tester = false))
        // no row, the probe on: a unit of unknown rate, 24 000 Hz assumed
        val assumed = assertNotNull(KtDesignRates.rateFor(vid, pid, name, regs, ktRateTester = true, u3Tester = false))
        assertEquals(24000, assumed.hz); assertEquals(KtDesignRates.Basis.ASSUMED, assumed.basis)
        assertEquals(24000, assertNotNull(AddedDacs.templateFor(read, plan, name, pid, ktRateTester = true, u3Tester = false)).designRateHz)
    }
}
