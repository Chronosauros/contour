package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.ktmicro.KtModelSpec
import io.github.chronosauros.contour.core.native.KtFixtures
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.device.ReleaseChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Audiocular EDX Pro (3302:2055, KT Micro, issue 65): every band's type byte is 8, which is "8 + type" as the WalkPlay page writes a KT02H20 band ([UnknownProbe.ktType8ReadEnabled]). The registers are the ones of the report
 * of the issue (the frames of `probe.frames`, trailing zero bytes put back). The whole way of a unit of unknown KT: read, TEST EQ (copy, test band, put-back), ADD, the read of the added unit, the send; and with the switch off nothing is as it is with it on.
 */
class EdxProType8Test {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    /** The HID descriptor of interface 3 of the report of issue 65 (report 0x4B on page 0xFF01, 10 bytes). */
    private val ktDescriptor = unhex(
        "05 0C 09 01 A1 01 85 01 15 00 25 01 75 01 95 02 09 E9 09 EA 81 02 95 02 09 CD 09 CF 81 02 95 04 81 01 06 01 FF 85 4B 75 08 95 0A 09 01 81 03 " +
            "95 0A 09 02 91 02 85 54 75 08 95 0A 09 03 81 03 95 0A 09 04 91 02 C0")

    /** The registers of the report: the switch 01, the five bands (gain and frequency, Q and type 08), the firmware "1.0.", the channel flags and the digital gain 00 02. */
    private fun edxRegisters(): HashMap<Int, ByteArray> = hashMapOf(
        0x24 to b(1, 0, 0, 0),
        0x26 to b(0x78, 0, 0x19, 0), 0x27 to b(0xE8, 0x03, 8, 0),
        0x28 to b(0x78, 0, 0x4D, 0), 0x29 to b(0x58, 0x02, 8, 0),
        0x2A to b(0x0F, 0, 0x08, 0x07), 0x2B to b(0xB0, 0x04, 8, 0),
        0x2C to b(0xE7, 0xFF, 0xAC, 0x0D), 0x2D to b(0x78, 0x05, 8, 0),
        0x2E to b(0x1E, 0, 0x40, 0x1F), 0x2F to b(0xE8, 0x03, 8, 0),
        0x04 to b(0x31, 0x2E, 0x30, 0x2E), 0x66 to b(0, 2, 0, 0), 0x01 to b(0, 2, 0, 0),
    )

    /** The unit as a probe port; [writes] are the registers written, in order. */
    private class Edx(val regs: HashMap<Int, ByteArray>) : ProbePort {
        val writes = ArrayList<Pair<Int, List<Int>>>()
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            val d = wire.copyOfRange(1, wire.size)
            val reg = d[0].toInt() and 255
            val out = d.copyOf()
            if ((d[4].toInt() and 255) == KtMicroCodec.WRITE) {
                writes += reg to (6..9).map { d[it].toInt() and 255 }
                regs[reg] = d.copyOfRange(6, 10); byteArrayOf(3, 0, 0, 0).copyInto(out, 6)
            } else (regs[reg] ?: ByteArray(4)).copyInto(out, 6)
            return out.takeIf(match)
        }
        override fun pause(ms: Long) {}
    }

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    private fun plan(type8: Boolean = true) = assertNotNull(UnknownProbe.plan(0x3302, listOf(UnknownProbe.Hid(3, ktDescriptor)), false, 0x2055, ktType8Tester = type8))
    private val tap = UnknownTest.Consent.fromTap()

    @Test fun `with the switch the type byte 8 is PEAK, the five bands are plausible, the registers stay as the DAC gave them and a note says that the byte had the bit`() {
        val p = plan()
        assertTrue(p.ktType8)
        val read = UnknownRead.read(p, Edx(edxRegisters()))
        assertTrue(read.answered); assertTrue(read.complete)
        assertEquals(List(5) { "PEAK" }, read.bands.map { it.type })
        assertEquals(listOf(25L, 77L, 1800L, 3500L, 8000L), read.bands.map { it.f })
        assertEquals(listOf(12.0, 12.0, 1.5, -2.5, 3.0), read.bands.map { it.g })
        assertEquals(listOf(1.0, 0.6, 1.2, 1.4, 1.0), read.bands.map { it.q })
        assertTrue(UnknownTest.ktBandsPlausible(read))
        assertEquals(1, read.notes.count { "bit 8" in it }, read.notes.toString())
        assertTrue(read.notes.single { "bit 8" in it }.endsWith("band 0,1,2,3,4: read as the type"))
        // the backup and the frames carry the bytes as the DAC gave them: 8 stays 8
        val backup = read.backup as UnknownRead.KtBackup
        for (reg in listOf(0x27, 0x29, 0x2B, 0x2D, 0x2F)) assertEquals(8, backup.registers.toMap().getValue(reg)[2], "register %02X".format(reg))
        assertEquals("27 00 00 00 52 00 E8 03 08", read.frames.single { it.op == "REG_27" }.rxHex)
        // nothing to offer against: the test and the ADD are open for it
        assertNull(UnknownTest.offer(read, p, "EDX Pro", 0x2055))
    }

    @Test fun `with the switch off the read is the one of 1_9_4 - TYPE_8, bands not plausible, no note, the test refused and nothing written`() {
        val p = plan(type8 = false)
        assertFalse(p.ktType8)
        val unit = Edx(edxRegisters())
        val read = UnknownRead.read(p, unit)
        assertEquals(List(5) { "TYPE_8" }, read.bands.map { it.type })
        assertFalse(UnknownTest.ktBandsPlausible(read))
        assertTrue(read.notes.none { "bit 8" in it })
        assertEquals(UnknownTest.KT_BANDS_IMPLAUSIBLE, UnknownTest.offer(read, p, "EDX Pro", 0x2055))
        val store = MemoryStore()
        val out = UnknownTest.run(tap, p, unit, store, "EDX Pro", 0x2055)
        assertEquals(UnknownTest.Status.SKIPPED, out.status); assertEquals(UnknownTest.KT_BANDS_IMPLAUSIBLE, out.reason)
        assertTrue(unit.writes.isEmpty()); assertTrue(store.files.isEmpty())
    }

    @Test fun `a unit without a type byte of 8 reads exactly the same with the switch on and off, and a byte that is not 8 plus a known type stays the unknown code it is`() {
        // five bands the way the records have them: PEAK, LOW SHELF, HIGH SHELF, PEAK, PEAK
        val regs = edxRegisters().also { r -> for ((reg, t) in listOf(0x27 to 0, 0x29 to 3, 0x2B to 4, 0x2D to 0, 0x2F to 0)) r[reg] = b(r.getValue(reg)[0].toInt() and 255, r.getValue(reg)[1].toInt() and 255, t, 0) }
        fun shape(r: UnknownRead.Result) = listOf(r.bands.map { listOf(it.i, it.type, it.f, it.g, it.q, it.enabled) }, r.frames.map { listOf(it.op, it.txHex, it.rxHex) }, r.notes, r.firmware, r.complete, r.answered, r.bandCount)
        val on = UnknownRead.read(plan(true), Edx(HashMap(regs.mapValues { it.value.copyOf() })))
        val off = UnknownRead.read(plan(false), Edx(HashMap(regs.mapValues { it.value.copyOf() })))
        assertEquals(shape(off), shape(on))
        assertEquals(listOf("PEAK", "LOW_SHELF", "HIGH_SHELF", "PEAK", "PEAK"), on.bands.map { it.type })
        // 8 + 3 and 8 + 4 are the shelves, 9, 10, 13, 14 and 15 (8 + a type the KT map does not have) and 16 are not types of it: TYPE_n, the code the unit gave
        for ((code, expected) in listOf(8 to "PEAK", 11 to "LOW_SHELF", 12 to "HIGH_SHELF", 9 to "TYPE_9", 10 to "TYPE_10", 13 to "TYPE_13", 15 to "TYPE_15", 16 to "TYPE_16", 5 to "TYPE_5")) {
            val r = HashMap(regs.mapValues { it.value.copyOf() }); r[0x27] = b(0xE8, 3, code, 0)
            assertEquals(expected, UnknownRead.read(plan(true), Edx(r)).bands[0].type, "code $code")
            assertEquals(if (code == 0) "PEAK" else if (code == 3) "LOW_SHELF" else if (code == 4) "HIGH_SHELF" else "TYPE_$code", UnknownRead.read(plan(false), Edx(HashMap(r.mapValues { it.value.copyOf() }))).bands[0].type, "code $code with the switch off")
        }
    }

    @Test fun `TEST EQ on the EDX Pro passes, writes the test band as a pure PEAK, and puts back exactly the bytes it read - the type byte 8 stays 8`() {
        val unit = Edx(edxRegisters())
        val before = edxRegisters()
        val store = MemoryStore()
        val out = UnknownTest.run(tap, plan(), unit, store, "EDX Pro", 0x2055)
        assertEquals(UnknownTest.Status.PASSED, out.status, out.reason)
        assertTrue(out.restoredMatch == true); assertTrue(store.files.isEmpty(), "the backup is deleted only after the confirmed restore")
        // every register is as it was, band 0 included: 0x27 holds E8 03 08 00 again
        for ((reg, v) in before) assertEquals(v.toList(), unit.regs.getValue(reg).toList(), "register %02X".format(reg))
        // the writes: the test band (a PEAK of -1.0 dB at 1000, type byte 0), then the two registers of the backup, byte for byte
        assertEquals(listOf(0x26 to listOf(0xF6, 0xFF, 0xE8, 0x03), 0x27 to listOf(0xE8, 0x03, 0x00, 0x00)), unit.writes.take(2))
        assertEquals(listOf(0x26 to listOf(0x78, 0, 0x19, 0), 0x27 to listOf(0xE8, 0x03, 0x08, 0)), unit.writes.takeLast(2))
        assertEquals(4, unit.writes.size)
    }

    @Test fun `a restore after a lost link puts back the type byte 8 as well`() {
        val unit = Edx(edxRegisters())
        val store = MemoryStore()
        var writes = 0
        // the link dies right after the two registers of the test band: the backup stays saved, band 0 holds the test band
        val dying = object : ProbePort by unit {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                if (writes >= 2) throw java.io.IOException("USB device gone")
                if ((wire[5].toInt() and 255) == KtMicroCodec.WRITE) writes++
                return unit.exchange(wire, timeoutMs, match)
            }
        }
        val out = UnknownTest.run(tap, plan(), dying, store, "EDX Pro", 0x2055)
        assertTrue(out.backupKept); assertEquals(1, store.files.size)
        assertEquals(listOf(0xE8, 0x03, 0x00, 0x00), unit.regs.getValue(0x27).map { it.toInt() and 255 })
        assertTrue(UnknownTest.restorePending(plan(), unit, store, "EDX Pro", 0x2055))
        assertEquals(listOf(0xE8, 0x03, 0x08, 0x00), unit.regs.getValue(0x27).map { it.toInt() and 255 }, "the type byte 8 is back")
        assertEquals(edxRegisters().mapValues { it.value.toList() }, unit.regs.mapValues { it.value.toList() })
        assertTrue(store.files.isEmpty())
    }

    /** The replies of the unit to the register queries of [model] ([KtMicroCodec.readQueries]) and the channel flags, as a snapshot is made of them. */
    private fun replies(model: KtModelSpec, regs: Map<Int, ByteArray>): List<KtMicroCodec.Reply> {
        val queries = KtMicroCodec.readQueries(model) + KtMicroCodec.readRegister(KtMicroCodec.CHANNEL_FLAGS_REGISTER)
        return queries.map { q ->
            val out = q.payload.copyOf(); val reg = out[0].toInt() and 255
            regs.getValue(reg).copyInto(out, 6)
            KtMicroCodec.Reply("k", q.reportId, out)
        }
    }

    private class EdxNative(val regs: HashMap<Int, ByteArray>) : NativePort {
        override val deviceKey = "k"
        override fun guard() {}
        override fun pause(ms: Long) {}
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {}
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            val reg = payload[0].toInt() and 255
            val out = payload.copyOf()
            if ((payload[4].toInt() and 255) == KtMicroCodec.WRITE) { regs[reg] = payload.copyOfRange(6, 10); byteArrayOf(3, 0, 0, 0).copyInto(out, 6) }
            else (regs[reg] ?: ByteArray(4)).copyInto(out, 6)
            check(matches(out))
            return out
        }
    }

    private fun defaultTemplate(): AddedDac? {
        val plan = assertNotNull(UnknownProbe.plan(0x3302, listOf(UnknownProbe.Hid(3, ktDescriptor)), false, 0x2055))
        val read = UnknownRead.read(plan, Edx(edxRegisters()))
        return AddedDacs.templateFor(read, plan, "EDX Pro", 0x2055)
    }

    @Test fun `release cannot add an unknown KT using type 8 and an assumed rate`() = Proven.asReleaseChannel(ReleaseChannel.RELEASE) {
        assertNull(defaultTemplate())
    }

    @Test fun `beta offers the EDX Pro as a five band test DAC at 24000 Hz`() = Proven.asReleaseChannel(ReleaseChannel.BETA) {
        val added = assertNotNull(defaultTemplate())
        assertEquals(AddedDac.Kind.KT_MICRO, added.kind)
        assertEquals(24000, added.designRateHz)
        assertEquals(5, added.bands)
        val target = assertNotNull(TestDac.forAdded(added))
        assertTrue(target.isTest)
        assertTrue(target.underTest)
    }

    @Test fun `ADD makes it a KT Micro at the assumed 24000 Hz, the added unit reads its type byte 8 as PEAK, and a send writes pure types and verifies`() = Proven.asReleaseChannel(ReleaseChannel.REVIEW) {
        val added = assertNotNull(defaultTemplate())
        assertEquals(AddedDac.Kind.KT_MICRO, added.kind); assertEquals(24000, added.designRateHz); assertEquals(5, added.bands)
        val target = assertNotNull(TestDac.forAdded(added))
        val model = assertNotNull(target.ktMicro)
        assertTrue(KtFixtures.isAdded(model))
        // the read after the unit is plugged in again: the type byte 8 is a PEAK, the registers are the DAC's own
        val unit = EdxNative(edxRegisters())
        val snap = io.github.chronosauros.contour.core.native.KtMicroSession(model, unit).read()
        assertEquals(List(5) { 0 }, snap.bands.map { it.nativeType })
        assertEquals(8, snap.registers.single { it.register == 0x27 }.value[2], "the register is kept as the DAC gave it")
        assertEquals(listOf(25, 77, 1800, 3500, 8000), snap.bands.map { it.storedFrequencyHz })
        // a profile: only pure types go out (the type byte of every band is 0 or the shelf code, never 8), and the read after the send is VERIFIED
        val profile = Profile("id", "t", bands = listOf(Band("a", FilterType.PEAK, 1000.0, 3.0, 1.0), Band("b", FilterType.LOW_SHELF, 105.0, 4.0, 0.7)), preampDb = 0.0, createdAt = 0, updatedAt = 0)
        val plan = KtMicroCodec.compile(profile, snap, model.sendEqEnabled)
        val bandWrites = plan.frames.filter { (it.payload[4].toInt() and 255) == KtMicroCodec.WRITE && (it.payload[0].toInt() and 255) in 0x26..0x2F }
        assertEquals(10, bandWrites.size)
        for (f in bandWrites) if ((f.payload[0].toInt() and 255) % 2 == 1) assertTrue((f.payload[8].toInt() and 255) in setOf(0, 3, 4), "register %02X type byte %d".format(f.payload[0].toInt() and 255, f.payload[8].toInt() and 255))
        bandWrites.forEach { unit.regs[it.payload[0].toInt() and 255] = it.payload.copyOfRange(6, 10) }
        val back = io.github.chronosauros.contour.core.native.KtMicroSession(model, unit).read()
        assertTrue(KtMicroCodec.mismatches(plan, back, null).isEmpty(), KtMicroCodec.mismatches(plan, back, null).joinToString())
    }

    @Test fun `the read of an added unit follows the switch, and a unit of the records reads as it always did`() {
        val added = AddedDac(AddedDac.Kind.KT_MICRO, 0x3302, 0x2055, "EDX Pro", 5, 24000)
        val model = assertNotNull(TestDac.forAdded(added)?.ktMicro)
        val regs = edxRegisters()
        // switch on: PEAK; switch off: the read of 1.9.4, which refuses a type byte of 8 (and the registers hold it)
        assertEquals(List(5) { 0 }, KtMicroCodec.snapshot(model, "k", replies(model, regs), type8 = true).bands.map { it.nativeType })
        assertFailsWith<IllegalArgumentException> { KtMicroCodec.snapshot(model, "k", replies(model, regs), type8 = false) }
        // a record (the Allegro Mini) is never read by the switch: a type byte of 8 is refused as before
        val allegro = requireNotNull(TestDac.ALLEGRO_MINI.ktMicro)
        val allegroRegs = edxRegisters().also { it[0x24] = b(3, 0, 0, 0) }
        assertFailsWith<IllegalArgumentException> { KtMicroCodec.snapshot(allegro, "k", replies(allegro, allegroRegs), type8 = true) }
        // a byte that is not 8 + a known type is refused on an added unit too, as the same message of today
        val odd = edxRegisters().also { it[0x27] = b(0xE8, 3, 9, 0) }
        assertFailsWith<IllegalArgumentException> { KtMicroCodec.snapshot(model, "k", replies(model, odd), type8 = true) }
    }
}
