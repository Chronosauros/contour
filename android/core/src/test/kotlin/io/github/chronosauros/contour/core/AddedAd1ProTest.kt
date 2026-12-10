package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.KtMicroCatalog
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Kiwi Ears AD1 Pro of issue 12 (31B2:0113, "Kiwi Ears AD1 Pro") simulated from the register values of its web report (https://github.com/Chronosauros/contour/issues/12: 0x24, 0x26-0x2F, 0x04, 0x66; the report
 * holds the bytes up to the last non-zero one, so the rest are zeros). It answers register 0x24 with 1 (the maker's tool writes 0 and 1 there, Contour's own units answer 2 and 3: bit 0 is the switch). The whole way: read,
 * TEST EQ, ADD TO CONTOUR, a three-band PEAK send with a VERIFIED read-back and the switch staying 1; and the same unit with the switch at 0 (and at 2): the send turns it on. The channel flags
 * (register 0x01) are not in the web report; the unit is given the JM12's (one DAC, digital gain 0), which the AD1 and JM12 answer.
 */
class AddedAd1ProTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private val name = "Kiwi Ears AD1 Pro"
    private val pid = 0x0113

    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private val ktDescriptor = unhex(
        "05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 06 01 ff 85 4b 75 08 95 0a 09 01 81 03 " +
            "95 0a 09 02 91 02 85 54 75 08 95 0a 09 03 81 03 95 0a 09 04 91 02 c0")

    /** The unit: a register store seeded from the web report of issue 12, as a ProbePort (the check) and as a NativePort (the app's session). */
    class Ad1Pro(switch: Int) : ProbePort, NativePort {
        override val deviceKey = "ad1pro"
        val regs = HashMap<Int, ByteArray>()
        var writes = ArrayList<Int>()
        init {
            fun r(reg: Int, vararg v: Int) { regs[reg] = ByteArray(4) { if (it < v.size) v[it].toByte() else 0 } }
            r(0x24, switch)
            r(0x26, 0x0F, 0x00, 0x41); r(0x27, 0x20, 0x03)
            r(0x28, 0xEC, 0xFF, 0xC8); r(0x29, 0x84, 0x03)
            r(0x2A, 0x0F, 0x00, 0x28, 0x0A); r(0x2B, 0xDC, 0x05)
            r(0x2C, 0x19, 0x00, 0xE8, 0x17); r(0x2D, 0xF0, 0x0A)
            r(0x2E, 0x23, 0x00, 0xE0, 0x2E); r(0x2F, 0xBC, 0x02)
            r(0x04, 0x31, 0x2E, 0x30, 0x2E); r(0x66, 0x00, 0x02)
            r(0x01, 0x00, 0x02)
        }
        private fun answer(d: ByteArray, matches: (ByteArray) -> Boolean): ByteArray? {
            val reg = d[0].toInt() and 255
            val out = d.copyOf()
            if ((d[4].toInt() and 255) == KtMicroCodec.WRITE) { writes += reg; regs[reg] = d.copyOfRange(6, 10); byteArrayOf(3, 0, 0, 0).copyInto(out, 6) }
            else (regs[reg] ?: return null).copyInto(out, 6)
            return out.takeIf(matches)
        }
        // ProbePort
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? = answer(wire.copyOfRange(1, wire.size), match)
        override fun pause(ms: Long) {}
        // NativePort
        override fun guard() {}
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {}
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray = answer(payload, matches) ?: throw java.io.IOException("no answer")
        val switchBit get() = regs.getValue(0x24)[0].toInt() and 255
        fun snapshot() = regs.mapValues { it.value.copyOf() }
    }

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    /**
     * The ADD path of an AD1 Pro, with the data of the ADDED DAC and never the record's. While [KtMicroCatalog.AD1PRO_TESTER] is true the record "Kiwi Ears AD1 Pro" is the DAC and nothing is added under that name, except under the review hook that
     * ignores the records (`--es simulate unknown-real`, perf builds): the same path, and the added model of the same USB name must keep its own data (no Global Gain, `hardwareVerified`). With the switch false there is no record and no hook is needed.
     */
    private fun <T> asAdded(block: () -> T): T = Proven.asChannel(BuildChannel.PERF) {
        AddedDacs.setReviewRealHardware(KtMicroCatalog.AD1PRO_TESTER)
        try { block() } finally { AddedDacs.setReviewRealHardware(false) }
    }

    private fun plan() = assertNotNull(UnknownProbe.plan(0x31B2, listOf(UnknownProbe.Hid(3, ktDescriptor)), false))
    private val tap = UnknownTest.Consent.fromTap()
    private val threeBands = Profile("id", "t", bands = listOf(
        Band("a", FilterType.PEAK, 100.0, 3.0, 1.0), Band("b", FilterType.PEAK, 1000.0, -2.5, 2.0), Band("c", FilterType.PEAK, 8000.0, 1.5, 0.7)), preampDb = 0.0, createdAt = 0, updatedAt = 0)

    /** The whole way on a unit whose switch reads [switch]: [afterSend] is what the switch reads after a verified send. */
    private fun wholeWay(switch: Int, afterSend: Int) = asAdded { wholeWayAdded(switch, afterSend) }

    private fun wholeWayAdded(switch: Int, afterSend: Int) {
        val unit = Ad1Pro(switch)
        val original = unit.snapshot()
        // not a record: it is found by nothing but the added list, and no record answers 31B2:0113 under this name
        assertNull(DeviceTarget.findDevice(0x31B2, pid, name))
        // read
        val read = UnknownRead.read(plan(), unit)
        assertTrue(read.answered && read.complete); assertEquals(5, read.bands.size)
        assertEquals(listOf(65L, 200L, 2600L, 6120L, 12000L), read.bands.map { it.f })
        assertNull(UnknownTest.offer(read, plan(), name, pid), "a KT chip with the layout of the test and plausible bands is offered the test")
        // TEST EQ: two band registers, never the switch, and the unit is as it was
        val store = MemoryStore()
        val outcome = UnknownTest.run(tap, plan(), unit, store, name, pid)
        assertTrue(outcome.passed, outcome.reason)
        assertTrue(unit.writes.all { it == 0x26 || it == 0x27 }, "the plain test writes ${unit.writes}")
        assertTrue(store.files.isEmpty())
        assertTrue(unit.snapshot().all { (r, v) -> v.contentEquals(original.getValue(r)) })
        // ADD TO CONTOUR: 31B2:0113 is in the design-rate table at 48000 Hz (the maker's KT-0113L AD1 Pro, measured on the CHU II DSP)
        assertEquals("design rate 48000 Hz: measured on this product id", UnknownReport.rateNote(0x31B2, pid, name))
        val added = assertNotNull(AddedDacs.templateFor(read, plan(), name, pid))
        assertEquals(AddedDac.Kind.KT_MICRO, added.kind); assertEquals(48000, added.designRateHz)
        // added: a TEST DAC
        AddedDacs.set(listOf(added))
        val target = assertNotNull(DeviceTarget.findDevice(0x31B2, pid, name))
        assertTrue(target.isTest); assertFalse(target.readOnly)
        val model = requireNotNull(target.ktMicro)
        assertTrue(model.sendTurnsEqOn && model.eqSwitchBit)
        // the added DAC has its own data, whatever the record of the same USB name says: no Global Gain and no settings row, hardwareVerified, nothing a tester switch opens
        assertNull(model.globalGainUserSteps); assertTrue(target.settings.isEmpty()); assertTrue(model.hardwareVerified); assertFalse(model.testerWrite); assertTrue(KtMicroCatalog.isAdded(model))
        assertTrue(target.issues(threeBands).isEmpty())
        // a three-band PEAK send: the switch is turned on when it reads off and left when it reads on; VERIFIED after the read-back
        unit.writes.clear()
        val session = KtMicroSession(model, unit)
        val before = session.read()
        val plan = KtMicroCodec.compile(threeBands, before, model.sendEqEnabled)
        val outcomeSend = session.write(threeBands, explicitHold = true, eqEnabled = model.sendEqEnabled)
        assertTrue(outcomeSend.pending)
        assertEquals(switch and 1 == 0, 0x24 in unit.writes, "the switch frame is written only when bit 0 is clear")
        assertEquals(afterSend, unit.switchBit)
        val back = KtMicroSession(model, unit).read()
        assertTrue(back.eqEnabled)
        assertTrue(KtMicroCodec.mismatches(plan, back).isEmpty(), KtMicroCodec.mismatches(plan, back).joinToString())
        assertEquals(afterSend, unit.switchBit and 255, "the switch stays as it is")
        // at 48000 Hz the register is the frequency in Hz; the other two bands are written as disabled bands
        assertEquals(listOf(100, 1000, 8000), back.bands.take(3).map { it.storedFrequencyHz })
    }

    @Test fun `the real AD1 Pro (switch 1) goes the whole way and the switch stays 1`() = wholeWay(switch = 1, afterSend = 1)

    @Test fun `the same unit with the switch at 0 is turned on as 1 by the send`() = wholeWay(switch = 0, afterSend = 1)

    @Test fun `a unit that reads 2 is turned on as 3, as the records' own units are`() = wholeWay(switch = 2, afterSend = 3)

    @Test fun `an added DAC accepts 0-3 and refuses anything else, and so do the supported records since the Kiwi Ears tool writes 1`() {
        val model = KtMicroCatalog_addedFor()
        assertFailsWith<IllegalArgumentException> { KtMicroSession(model, Ad1Pro(4)).read() }
        // the records read the switch by bit 0 too: a 1 is read as ON, a 4 is refused (KtSwitchByBitTest replays the real units)
        for (record in listOf(DeviceTarget.ALLEGRO_MINI, DeviceTarget.JCALLY_JM12, DeviceTarget.KIWI_EARS_AD1, DeviceTarget.MOONDROP_CHU_II_DSP)) {
            val m = requireNotNull(record.ktMicro)
            assertTrue(m.eqSwitchBit)
            assertFailsWith<IllegalArgumentException> { KtMicroSession(m, Ad1Pro(4)).read() }
        }
    }

    @Test fun `the read also asks the channel flags 0x01, the report carries them, and a unit that does not answer them while 0x66 is not zero is report only with the reason in the notes`() = asAdded {
        val answered = UnknownRead.read(plan(), Ad1Pro(1))
        assertTrue(answered.frames.any { it.op == "REG_01" && it.rx != null }, "0x01 is asked and kept")
        assertTrue((answered.backup as UnknownRead.KtBackup).registers.any { it.first == 0x01 })
        assertNotNull(AddedDacs.templateFor(answered, plan(), name, pid), "flags answered: ADD TO CONTOUR")
        // no answer to 0x01, 0x66 = 00 02: Contour could not write (the digital DAC gain is not known)
        val silent = Ad1Pro(1).also { it.regs.remove(0x01) }
        val r = UnknownRead.read(plan(), silent)
        assertTrue(silent.regs.getValue(0x66).take(2).any { it.toInt() != 0 })
        assertTrue(r.notes.any { it.contains("channel flags (0x01) not answered") }, r.notes.toString())
        assertNull(AddedDacs.templateFor(r, plan(), name, pid), "SEND REPORT instead of ADD TO CONTOUR")
        // and the unit is then refused by the codec as well: what the offer protects the person from
        val model = KtMicroCatalog_addedFor()
        assertFailsWith<IllegalArgumentException> { KtMicroCodec.compile(threeBands, KtMicroSession(model, silent).read(), model.sendEqEnabled) }
        // no answer to 0x01 but 0x66 zero: nothing in the way
        val zero = Ad1Pro(1).also { it.regs.remove(0x01); it.regs[0x66] = ByteArray(4) }
        assertNotNull(AddedDacs.templateFor(UnknownRead.read(plan(), zero), plan(), name, pid))
        Unit
    }

    private fun KtMicroCatalog_addedFor() = requireNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, pid, name, 5, 48000))?.ktMicro)
}
