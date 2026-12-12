package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownProbe.Family
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.UnknownWriteTable
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The MOONDROP Position (35D8:0123, issue 66), READ ONLY: its report 0x4B sits on the Consumer page 0x0C, so the WalkPlay row's vendor-page gate never matched it. While [UnknownProbe.POSITION_READ_TESTER] the pair gets a plan of the WalkPlay row with
 * [UnknownProbe.Plan.positionRead]: the Dawn Pro 2's read frames and no others, and no write of any kind, no TEST EQ, no ADD. The descriptors are the two HID interfaces of the report of the issue.
 */
class PositionReadTest {
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    /** Interface 3 (HID, interrupt IN 0x86 and OUT 0x05; reports 0x4B and 0x54 of 63 bytes, all on the Consumer page) and interface 4 (IN 0x84; the buttons) of the report of issue 66. */
    private val positionDescriptor = unhex("05 0C 09 01 A1 01 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 85 54 75 08 95 3F 09 03 81 03 95 3F 09 04 91 02 C0")
    private val buttonsDescriptor = unhex("05 0C 09 01 A1 01 85 03 15 00 25 01 09 E9 09 EA 09 CD 09 CF 95 04 75 01 81 02 95 04 81 05 C0")
    private val hids = listOf(UnknownProbe.Hid(3, positionDescriptor), UnknownProbe.Hid(4, buttonsDescriptor))

    /** The same report 0x4B on the vendor page 0xFF01, as the Dawn Pro 2 has it: the WalkPlay row matches this one with no switch at all. */
    private val vendorDescriptor = unhex("06 01 FF 09 01 A1 01 85 4B 75 08 95 3F 09 01 81 02 95 3F 09 02 91 02 C0")

    private fun plan(position: Boolean = true, pid: Int? = 0x0123, vid: Int = 0x35D8, list: List<UnknownProbe.Hid> = hids, dfu: Boolean = false) =
        UnknownProbe.plan(vid, list, dfu, pid, positionReadTester = position)

    // ---- a unit that answers the Moondrop reads of the WalkPlay row ----------------------------------------------------------------------------------------------

    private class B(val f: Int, val qQ8: Int, val gainQ8: Int, val type: Int)

    private val bands = listOf(
        B(100, 0x0100, 0x0380, 2), B(8000, 179, 0xF9C0 - 65536, 1), B(20000, 0x0200, 0x0100, 3), B(1000, 0x0100, 0, 2),
        B(2000, 0x0100, 0, 2), B(3000, 0x0100, 0, 2), B(4000, 0x0100, 0, 2), B(5000, 0x0100, 0, 2),
    )

    private class PositionUnit(private val bands: List<B>, private val slot: Int = 7) : ProbePort {
        val sent = ArrayList<ByteArray>()
        override fun pause(ms: Long) {}
        private fun reply(d: ByteArray): ByteArray? = when (d[1].toInt() and 255) {
            0x0C -> ByteArray(63).also { it[0] = 0x80.toByte(); it[1] = 0x0C; "1.0.3".toByteArray().copyInto(it, 3) }
            0x0F -> ByteArray(63).also { it[0] = 0x80.toByte(); it[1] = 0x0F; it[3] = slot.toByte() }
            0x23 -> ByteArray(63).also { it[0] = 0x80.toByte(); it[1] = 0x23; it[2] = 2; it[3] = 0x00; it[4] = 0xFB.toByte() } // -5.0 dB
            0x03 -> ByteArray(63).also { it[0] = 0x80.toByte(); it[1] = 0x03; it[2] = 2; it[3] = 0x00; it[4] = 0xFA.toByte() } // -6.0 dB
            0x09 -> bands.getOrNull(d[4].toInt() and 255)?.let { b ->
                ByteArray(63).also {
                    it[0] = 0x80.toByte(); it[1] = 0x09; it[2] = 0x18; it[4] = d[4]
                    it[27] = (b.f and 255).toByte(); it[28] = (b.f shr 8).toByte(); it[29] = (b.qQ8 and 255).toByte(); it[30] = (b.qQ8 shr 8).toByte()
                    it[31] = (b.gainQ8 and 255).toByte(); it[32] = (b.gainQ8 shr 8).toByte(); it[33] = b.type.toByte(); it[35] = slot.toByte()
                }
            }
            else -> null
        }
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            sent += wire.copyOf()
            return reply(wire.copyOfRange(1, wire.size))?.takeIf(match)
        }
    }

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    // ---- the gate -----------------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the Position of the report of issue 66 matches the WalkPlay row on interface 3, only for 35D8-0123 and only while the switch is on`() {
        val p = assertNotNull(plan())
        assertEquals(Family.WALKPLAY, p.family)
        assertEquals(3, p.interfaceId)
        assertEquals(64, p.outputRawBytes); assertEquals(64, p.inputRawBytes)
        assertEquals(0x4B, p.row.reportId)
        assertTrue(p.positionRead)
        assertEquals(0x0123, p.pid); assertEquals(0x35D8, p.vid)
        assertFalse(p.row.controlPipe) // interrupt OUT 0x05 and IN 0x86, as the Dawn Pro 2's route
        // the order of the interfaces does not matter
        assertEquals(3, assertNotNull(plan(list = hids.reversed())).interfaceId)
        // the switch off: no row, no frame, as in 1.9.4 (family none)
        assertNull(plan(position = false))
        // the constant of this build decides the default: on in the Beta, off in a release (1.9.6), where the Position is family none as in 1.9.4
        assertEquals(setOf(0x35D8 to 0x0123), UnknownProbe.POSITION_PRODUCTS)
        if (UnknownProbe.POSITION_READ_TESTER) assertNotNull(UnknownProbe.plan(0x35D8, hids, false, 0x0123)) else assertNull(UnknownProbe.plan(0x35D8, hids, false, 0x0123))
        // the same descriptor under another product id of the vendor, no product id, a DFU interface, another vendor: nothing
        for (pid in listOf(0x0122, 0x0124, 0x0F05, 0x011D, 0x98D4, 0x0000, 0xFFFF)) assertNull(plan(pid = pid), "PID %04X".format(pid))
        assertNull(plan(pid = null))
        assertNull(plan(dfu = true))
        assertNull(plan(vid = 0x3302))
        assertNull(plan(vid = 0x0A12))
        assertNull(plan(vid = 0x31B2))
        // the interface of the buttons alone is no match, and neither is a report 0x4B whose Output is not on the Consumer page nor a Consumer page report of another size
        assertNull(plan(list = listOf(UnknownProbe.Hid(4, buttonsDescriptor))))
        val other = unhex("05 0C 09 01 A1 01 85 4B 75 08 95 3F 09 01 81 03 95 20 09 02 91 02 C0")
        assertNull(plan(list = listOf(UnknownProbe.Hid(3, other))))
        val onGenericDesktop = unhex("05 01 09 01 A1 01 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 C0")
        assertNull(plan(list = listOf(UnknownProbe.Hid(3, onGenericDesktop))))
        // the vendor-page descriptor of the same pair is the WalkPlay row's own business: matched with no switch, and it is no Position plan
        val vendor = assertNotNull(plan(position = false, list = listOf(UnknownProbe.Hid(0, vendorDescriptor))))
        assertFalse(vendor.positionRead)
    }

    @Test fun `no other device gets a plan from the Consumer page, whatever its descriptor and its switches`() {
        // every product id of the Moondrop VID except 0x0123, and the pairs of the other tester rows, with the descriptor of the Position and every switch on
        for (pid in 0..0x1FF + 1) {
            if (pid == 0x0123) continue
            val p = UnknownProbe.plan(0x35D8, hids, false, pid, capeRead = true, echoBpRead = true, positionReadTester = true)
            assertNull(p, "PID %04X".format(pid))
        }
        // and with the switch off, not even the Position itself
        assertNull(UnknownProbe.plan(0x35D8, hids, false, 0x0123, capeRead = true, echoBpRead = true, positionReadTester = false))
        // the table is what it was: no row was added for the Position
        assertEquals(listOf(Family.WALKPLAY, Family.KT_MICRO, Family.FIIO, Family.MOONDROP_GEN1, Family.MOONDROP_GEN2_READ, Family.SYNAPTICS_CAPE), UnknownProbe.TABLE.map { it.family })
    }

    // ---- the frames ---------------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the Position read sends only OP 0x80 frames of the Dawn Pro 2's list, and what it reads is in the report fields`() {
        val p = assertNotNull(plan())
        val unit = PositionUnit(bands)
        val read = UnknownRead.read(p, unit)
        // the report's hex leaves the zero padding out: the five frames as it prints them
        val allowed = (listOf("80 0C 00", "80 03 00", "80 0F 00", "80 23 00") + (0 until 10).map { "80 09 18 00 %02X 00".format(it) }).map { UnknownRead.hex(unhex(it)) }.toSet()
        assertTrue(unit.sent.isNotEmpty())
        for (wire in unit.sent) {
            assertEquals(64, wire.size); assertEquals(0x4B, wire[0].toInt() and 255)
            assertEquals(0x80, wire[1].toInt() and 255, "OP of ${UnknownRead.hex(wire)}")
            val data = wire.copyOfRange(1, wire.size)
            assertTrue(UnknownRead.hex(data) in allowed, "frame ${UnknownRead.hex(data)}")
        }
        val sentHex = unit.sent.map { UnknownRead.hex(it.copyOfRange(1, it.size)) }
        for (must in listOf("80 0C 00", "80 0F 00", "80 23 00", "80 03 00", "80 09 18 00 00 00", "80 09 18 00 07 00")) assertTrue(UnknownRead.hex(unhex(must)) in sentHex, "$must is asked: $sentHex")
        // what was read: firmware, slot, pre-gain, global gain (in the frames) and the eight bands
        assertTrue(read.answered); assertEquals(Family.WALKPLAY, read.family)
        assertEquals("1.0.3", read.firmware)
        assertEquals(7, read.slot); assertEquals("PEQ", read.slotLabel)
        assertEquals(-5.0, read.preampDb)
        assertEquals(8, read.bands.size)
        with(read.bands[0]) { assertEquals("PEAK", type); assertEquals(100L, f); assertEquals(1.0, q); assertEquals(3.5, g) }
        with(read.bands[1]) { assertEquals("LOW_SHELF", type); assertEquals(8000L, f); assertEquals(-6.25, g) }
        val globalGain = read.frames.single { it.op == "GLOBAL_GAIN" }
        assertEquals(UnknownRead.hex(unhex("80 03 00")), globalGain.txHex)
        assertTrue(globalGain.rxHex.startsWith("80 03 02 00 FA"), globalGain.rxHex)
        // the report tells the Position's read from any other WalkPlay read: the first note
        assertTrue(read.notes.first().startsWith("MOONDROP Position 35D8:0123, read only test"), read.notes.toString())
        assertTrue(read.notes.first().length <= 120)
    }

    @Test fun `of every frame of the opcode and command space only the five Moondrop reads pass a Position plan, and OP 0x01 never`() {
        val p = assertNotNull(plan())
        val accepted = LinkedHashSet<List<Int>>()
        for (op in 0..255) for (cmd in 0..255) for (len in intArrayOf(0, 2, 3, 0x18, 0x21, 0xFF)) for (b3 in intArrayOf(0, 1)) for (b4 in intArrayOf(0, 5, 9, 10, 31, 255)) for (b5 in intArrayOf(0, 1)) {
            val data = ByteArray(62).also { it[0] = op.toByte(); it[1] = cmd.toByte(); it[2] = len.toByte(); it[3] = b3.toByte(); it[4] = b4.toByte(); it[5] = b5.toByte() }
            val ok = runCatching { p.wire(data) }.isSuccess
            if (ok) {
                assertEquals(0x80, op, "only OP 0x80: op %02X cmd %02X".format(op, cmd))
                accepted += listOf(op, cmd, len, b3, b4, b5)
            }
        }
        assertEquals(setOf(0x0C, 0x03, 0x0F, 0x23, 0x09), accepted.map { it[1] }.toSet())
        // the band query: LEN 0x18, payload 00 i 00, i 0-9; the others: LEN 0 and nothing after
        for (a in accepted) when (a[1]) {
            0x09 -> { assertEquals(0x18, a[2]); assertEquals(0, a[3]); assertTrue(a[4] in 0..9); assertEquals(0, a[5]) }
            else -> { assertEquals(0, a[2]); assertEquals(0, a[3]); assertEquals(0, a[4]); assertEquals(0, a[5]) }
        }
        assertEquals(4 + 3, accepted.size) // the four plain reads and the band query at i 0, 5 and 9 (10 and above are no band)
        // the write opcode, by name: the band write, the commit, the pre-gain, the slot, the global gain, the flash saves, the flash clear, the firmware
        for (f in listOf(
            byteArrayOf(0x01, 0x09, 0x21, 0, 0, 0, 0), byteArrayOf(0x01, 0x09, 0x18, 0, 0, 0, 0), byteArrayOf(0x01, 0x0A, 4, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0),
            byteArrayOf(0x01, 0x23, 2, 0, 0), byteArrayOf(0x01, 0x0F, 1, 7), byteArrayOf(0x01, 0x03, 2, 0, 0), byteArrayOf(0x01, 0x01, 1, 1), byteArrayOf(0x01, 0x01, 1, 4),
            byteArrayOf(0x01, 0x05, 1, 4), byteArrayOf(0x01, 0xFF.toByte()), byteArrayOf(0x01, 0x60),
        )) assertFailsWith<IllegalArgumentException>(UnknownRead.hex(f)) { p.wire(f) }
        // the report ID of the bootloader unlock, and a read on another report ID
        assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, ByteArray(64).also { it[0] = 0x54; it[1] = 0x80.toByte(); it[2] = 0x0C }, 0x35D8, positionRead = true) }
        assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, ByteArray(64).also { it[0] = 0x4B; it[1] = 0x01; it[2] = 0x09 }, 0x35D8, positionRead = true) }
        // a Position plan on another VID is no plan
        assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, ByteArray(64).also { it[0] = 0x4B; it[1] = 0x80.toByte(); it[2] = 0x0C }, 0x3302, positionRead = true) }
    }

    @Test fun `no write frame can be built, validated or sent for a Position plan, with or without a write context`() {
        val p = assertNotNull(plan())
        val ctx = UnknownWriteTable.Context(0x35D8, 7)
        val frames = listOf(
            // the exact frames the test of the Dawn Pro 2 writes: band 0 (LEN 0x21, slot 7) and the RAM apply; and the others a write table could ever hold
            byteArrayOf(0x01, 0x09, 0x21, 0, 0, 0, 0), byteArrayOf(0x01, 0x0A, 4, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0), byteArrayOf(0x01, 0x23, 2, 0, 0), byteArrayOf(0x01, 0x0F, 1, 7),
            byteArrayOf(0x01, 0x03, 2, 0, 0), byteArrayOf(0x01, 0x01, 1, 1), byteArrayOf(0x01, 0x04), byteArrayOf(0x01, 0x05, 1, 4), byteArrayOf(0x01, 0xFF.toByte()),
            byteArrayOf(0x80.toByte(), 0x0C, 0), // even a read does not pass the write door
        )
        for (f in frames) {
            val wire = ByteArray(64).also { it[0] = 0x4B; f.copyInto(it, 1) }
            assertFailsWith<IllegalArgumentException>("wireWrite ${UnknownRead.hex(f)}") { p.wireWrite(f, ctx) }
            p.writeContext = ctx
            try {
                if (f[0] != 0x80.toByte()) assertFailsWith<IllegalArgumentException>("gate ${UnknownRead.hex(f)}") { p.gate(wire) }
            } finally { p.writeContext = null }
            if (f[0] != 0x80.toByte()) assertFailsWith<IllegalArgumentException>("gate (no context) ${UnknownRead.hex(f)}") { p.gate(wire) }
        }
        // with a write context set the gate still passes the five reads and nothing else
        p.writeContext = ctx
        try { p.gate(ByteArray(64).also { it[0] = 0x4B; it[1] = 0x80.toByte(); it[2] = 0x0C }) } finally { p.writeContext = null }
        // the plan of the same pair that is not a Position plan is the WalkPlay row's, which can write: this is what the flag keeps off
        val vendor = assertNotNull(plan(position = false, list = listOf(UnknownProbe.Hid(0, vendorDescriptor))))
        assertFalse(vendor.positionRead)
        val band0 = ByteArray(37).also { it[0] = 1; it[1] = 9; it[2] = 0x21; it[33] = 2; it[35] = 7 }
        assertTrue(runCatching { vendor.wireWrite(band0, ctx) }.isSuccess)
        assertFailsWith<IllegalArgumentException> { p.wireWrite(band0, ctx) }
    }

    // ---- TEST EQ and ADD ----------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `TEST EQ is not offered and does not write, and ADD TO CONTOUR has no template, with every other tester switch on`() {
        val p = assertNotNull(plan())
        val read = UnknownRead.read(p, PositionUnit(bands))
        // a read that would be a complete backup on a Dawn Pro 2: a slot of 7 or more, the bands, the pre-gain
        assertTrue(read.answered); assertTrue(read.complete); assertNotNull(read.backup)
        assertEquals(UnknownTest.NOT_RESTORABLE, UnknownTest.offer(read, p, "MOONDROP Position", 0x0123))
        // the same read on the plan of the vendor page (the Dawn Pro 2's route) IS offered: the block is the flag's
        val dawn = assertNotNull(plan(position = false, list = listOf(UnknownProbe.Hid(0, vendorDescriptor))))
        assertNull(UnknownTest.offer(UnknownRead.read(dawn, PositionUnit(bands)), dawn, "MOONDROP Position", 0x0123))
        // the test, if run all the same: nothing is written, nothing is stored, the frames that leave are reads
        val store = MemoryStore()
        val unit = PositionUnit(bands)
        val out = UnknownTest.run(UnknownTest.Consent.fromTap(), p, unit, store, "MOONDROP Position", 0x0123)
        assertEquals(UnknownTest.Status.SKIPPED, out.status)
        assertEquals(UnknownTest.NOT_RESTORABLE, out.reason)
        assertTrue(store.files.isEmpty())
        assertTrue(unit.sent.isNotEmpty() && unit.sent.all { (it[1].toInt() and 255) == 0x80 }, "only reads left: " + unit.sent.map { UnknownRead.hex(it) })
        // ADD: no template under any switch, for the Position's own pid and for the pids of SchemeNo13 (devicePEQ lists 0x0123 there for the VID 0x3302)
        for (pid in listOf(0x0123, 0x011D, 0x3365)) {
            assertNull(AddedDacs.templateFor(read, p, "MOONDROP Position", pid, ktRateTester = true, u3Tester = true, scheme15 = true, inferred = true), "pid %04X".format(pid))
        }
        assertNull(AddedDacs.templateFor(read, p, "MOONDROP Position", 0x0123))
        // MOONDROP Position now has a device record of its own, while ADD/TEST EQ remain blocked on a positionRead plan
        assertNull(AddedDacs.find(0x35D8, 0x0123, "MOONDROP Position"))
        assertTrue(AddedDacs.supportedByRecord(0x35D8, 0x0123, "MOONDROP Position"))
    }

    // ---- the report ---------------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the report of a Position read is family WalkPlay with the Position note first, the raw replies in the frames and the decoded bands`() {
        val p = assertNotNull(plan())
        val read = UnknownRead.read(p, PositionUnit(bands))
        val usb = UnknownReport.Usb(
            0x35D8, 0x0123, "MOONDROP Position", "MOONDROP", "0.01", "HID · 64-byte reports",
            listOf(
                UnknownReport.Interface(3, 0, 3, 0, 0, listOf(UnknownReport.Endpoint(0x86, 3, true, 64), UnknownReport.Endpoint(0x05, 3, false, 64))),
                UnknownReport.Interface(4, 0, 3, 0, 0, listOf(UnknownReport.Endpoint(0x84, 3, true, 8))),
            ),
        )
        val env = UnknownReport.Env("Google Pixel 9 Pro XL", "17", 37, "1.9.5-test1", "beta")
        val json = UnknownReport.payload(usb, env, UnknownProbe.Outcome(hids, p, read))
        val probe = json.getValue("probe").jsonObject
        assertEquals("WalkPlay", probe.getValue("family").jsonPrimitive.content)
        assertEquals("1.0.3", probe.getValue("firmware").jsonPrimitive.content)
        assertEquals(8, probe.getValue("bands").jsonArray.size)
        assertEquals(-5.0, probe.getValue("preampDb").jsonPrimitive.content.toDouble())
        val frames = probe.getValue("frames").jsonArray.map { it.jsonObject }
        assertTrue(frames.any { it.getValue("tx").jsonPrimitive.content == "80 03" && it.getValue("rx").jsonPrimitive.content.startsWith("80 03 02 00 FA") }, frames.toString())
        assertTrue(frames.any { it.getValue("op").jsonPrimitive.content == "BAND0" && it.getValue("tx").jsonPrimitive.content == "80 09 18" && it.getValue("rx").jsonPrimitive.content.contains("64 00 00 01 80 03 02") }, frames.toString())
        assertTrue(probe.getValue("notes").jsonArray.first().jsonPrimitive.content.startsWith("MOONDROP Position 35D8:0123, read only test"))
    }
}
