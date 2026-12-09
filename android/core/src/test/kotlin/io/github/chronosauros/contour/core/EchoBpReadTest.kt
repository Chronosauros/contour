package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.EchoBpCodec
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownProbe.Family
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.UnknownWriteTable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Moondrop Echo-BP (35D8:0F05, issue 63), READ ONLY: the row of the allow-list, the three frames of the MOONDROP Hub (OP 0x80, CMD 0x0C, 0x09 and 0x23), the decoding of a band reply at the offset 7 + 20 of the Hub's `peqPayloadOffset`, and the
 * proof that no other frame can leave (above all no OP 0x01). The descriptors are the ones of the report of the issue; the replies are built the way the Hub reads them (`readSinglePEQ`: `READ_PAYLOAD + peqPayloadOffset`, then u16, Q8.8, Q8.8 and the type byte).
 */
class EchoBpReadTest {
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    /** Interface 2 (HID, interrupt IN 0x81 and OUT 0x01) and interface 3 (Consumer page, volume keys) of the report of issue 63. */
    private val echoDescriptor = unhex("06 02 FF 09 02 A1 01 85 4B 09 03 15 00 26 FF 00 75 08 95 3F 81 00 09 04 15 00 26 FF 00 75 08 95 3F 91 00 C0")
    private val keysDescriptor = unhex("05 0C 09 01 A1 01 15 00 25 01 09 E9 09 EA 09 E2 09 CD 09 B5 09 B6 09 B3 09 B7 09 CA 09 CB 09 CC 09 E0 0A 50 01 0A 51 01 09 B0 09 B1 75 01 95 10 81 42 C0")
    private val hids = listOf(UnknownProbe.Hid(2, echoDescriptor), UnknownProbe.Hid(3, keysDescriptor))

    private fun plan(echoBp: Boolean = true) = UnknownProbe.plan(0x35D8, hids, false, 0x0F05, echoBpRead = echoBp)

    // ---- a unit that answers as the Hub reads it ----------------------------------------------------------------------------------------------------------------

    /** One band the unit holds: [f] Hz, [qQ8] and [gainQ8] as the registers, [type] the code. */
    private class B(val f: Int, val qQ8: Int, val gainQ8: Int, val type: Int)

    /** A band reply built as the Hub's `readSinglePEQ` reads it: the index at 4 (payload `00 i`), filler at 7-26 (what `peqPayloadOffset` skips), then frequency, Q, gain and type at 7 + 20 = 27. */
    private fun bandReply(index: Int, b: B, filler: Int = 0xAA): ByteArray {
        val d = ByteArray(63)
        d[0] = 0x80.toByte(); d[1] = 0x09; d[2] = (11 + 20).toByte(); d[4] = index.toByte()
        for (i in 7 until 7 + 20) d[i] = filler.toByte()
        val at = 7 + 20
        d[at] = (b.f and 255).toByte(); d[at + 1] = (b.f shr 8).toByte()
        d[at + 2] = (b.qQ8 and 255).toByte(); d[at + 3] = (b.qQ8 shr 8).toByte()
        d[at + 4] = (b.gainQ8 and 255).toByte(); d[at + 5] = (b.gainQ8 shr 8).toByte()
        d[at + 6] = b.type.toByte()
        return d
    }

    private val bands: List<B> = List(32) { i ->
        when (i) {
            0 -> B(100, 0x0100, 0x0380, 2)              // PEAK 100 Hz, Q 1.0, +3.5 dB
            1 -> B(8000, 179, 0xF9C0 - 65536, 1)        // LOW_SHELF 8000 Hz, Q 179/256, -6.25 dB
            2 -> B(20000, 0x0200, 0x0100, 3)            // HIGH_SHELF 20000 Hz, Q 2.0, +1 dB
            3 -> B(1000, 0x0100, 0, 0)                  // DISABLED
            5 -> B(500, 0x0100, 0x0100, 7)              // a code the Hub does not list
            else -> B(1000 + 10 * i, 0x0100, 0, 2)
        }
    }

    private class EchoUnit(private val bands: List<B>, private val version: String = "2.0.1", private val preGainQ8: Int = -3200, private val shiftIndexOfBand: Int? = null) : ProbePort {
        val sent = ArrayList<ByteArray>()
        val pauses = ArrayList<Long>()
        override fun pause(ms: Long) { pauses += ms }
        private fun reply(d: ByteArray): ByteArray? = when (d[1].toInt() and 255) {
            0x0C -> ByteArray(63).also { it[0] = 0x80.toByte(); it[1] = 0x0C; it[2] = version.length.toByte(); version.toByteArray().copyInto(it, 3); it[3 + version.length] = 'X'.code.toByte() }
            0x23 -> ByteArray(63).also { it[0] = 0x80.toByte(); it[1] = 0x23; it[2] = 2; it[3] = (preGainQ8 and 255).toByte(); it[4] = (preGainQ8 shr 8).toByte() }
            0x09 -> d[4].toInt().let { i -> bandReplyOf(i) }
            else -> null
        }
        var fillerOf: (Int) -> Int = { 0xAA }
        private fun bandReplyOf(i: Int): ByteArray? {
            val b = bands.getOrNull(i) ?: return null
            val d = ByteArray(63)
            d[0] = 0x80.toByte(); d[1] = 0x09; d[2] = 31; d[4] = (shiftIndexOfBand?.takeIf { i == it }?.let { i + 1 } ?: i).toByte()
            for (k in 7 until 27) d[k] = fillerOf(k).toByte()
            d[27] = (b.f and 255).toByte(); d[28] = (b.f shr 8).toByte(); d[29] = (b.qQ8 and 255).toByte(); d[30] = (b.qQ8 shr 8).toByte()
            d[31] = (b.gainQ8 and 255).toByte(); d[32] = (b.gainQ8 shr 8).toByte(); d[33] = b.type.toByte()
            return d
        }
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            sent += wire.copyOf()
            val rx = reply(wire.copyOfRange(1, wire.size)) ?: return null
            return rx.takeIf(match)
        }
    }

    // ---- the row ------------------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the Echo-BP of the report of issue 63 matches its row on interface 2, only for 35D8-0F05 and only while the switch is on`() {
        val p = assertNotNull(plan())
        assertEquals(Family.MOONDROP_GEN2_READ, p.family)
        assertEquals(2, p.interfaceId)
        assertEquals(64, p.outputRawBytes); assertEquals(64, p.inputRawBytes)
        assertEquals(0x4B, p.row.reportId)
        assertTrue(p.echoBpRead)
        // the switch off: no row, no frame, as in 1.9.4 (family none)
        assertNull(plan(echoBp = false))
        // another product id of the vendor, no product id, a DFU interface, another vendor: nothing
        assertNull(UnknownProbe.plan(0x35D8, hids, false, 0x0F06))
        assertNull(UnknownProbe.plan(0x35D8, hids, false, 0x98D4))
        assertNull(UnknownProbe.plan(0x35D8, hids, false))
        assertNull(UnknownProbe.plan(0x35D8, hids, true, 0x0F05))
        assertNull(UnknownProbe.plan(0x3302, hids, false, 0x0F05))
        // the label of the report is one the page of the report accepts
        assertEquals("WalkPlay", Family.MOONDROP_GEN2_READ.label)
        assertTrue(UnknownProbe.TABLE.none { it.family == Family.MOONDROP_GEN2_READ && it.products != UnknownProbe.ECHO_BP_PRODUCTS })
        assertEquals(setOf(0x35D8 to 0x0F05), UnknownProbe.ECHO_BP_PRODUCTS)
    }

    @Test fun `of every frame of the 256 x 256 opcode and command space only the three reads of the Hub pass the row, and OP 0x01 never`() {
        val p = assertNotNull(plan())
        val accepted = ArrayList<List<Int>>()
        // the check of the row (what every frame passes in Plan.wire and again at the port) over the whole opcode and command space, with the length, one payload byte and the byte after it varied
        for (op in 0..255) for (cmd in 0..255) for (len in intArrayOf(0, 2, 3, 0x18, 0x21, 0xFF)) for (b3 in intArrayOf(0, 1)) for (b4 in intArrayOf(0, 5, 31, 32, 255)) {
            val data = ByteArray(62).also { it[0] = op.toByte(); it[1] = cmd.toByte(); it[2] = len.toByte(); it[3] = b3.toByte(); it[4] = b4.toByte() }
            val ok = p.row.check(data, 0x35D8) == null
            if (ok) accepted += listOf(op, cmd, len, b3, b4)
            if (op == 0x01) assertFalse(ok, "a write opcode got through: $cmd")
        }
        // and the whole path (Plan.wire: the row's check inside validate) on every opcode and command, the frames that are no read with a plausible length
        for (op in 0..255) for (cmd in 0..255) {
            val ok = runCatching { p.wire(byteArrayOf(op.toByte(), cmd.toByte(), if (cmd == 9) 2 else 0, 0, 0)) }.isSuccess
            assertEquals(op == 0x80 && cmd in EchoBpCodec.READ_COMMANDS, ok, "op %02X cmd %02X".format(op, cmd))
        }
        val expected = listOf(listOf(0x80, 0x0C, 0, 0, 0), listOf(0x80, 0x23, 0, 0, 0)) + listOf(0, 5, 31).map { listOf(0x80, 0x09, 2, 0, it) }
        assertEquals(expected.toSet(), accepted.toSet())
        assertEquals(setOf(0x0C, 0x09, 0x23), accepted.map { it[1] }.toSet())
        assertTrue(accepted.all { it[0] == 0x80 })
        // a band past the 32 of the Hub, and a payload byte after the frame, are refused too
        assertFailsWith<IllegalArgumentException> { p.wire(byteArrayOf(0x80.toByte(), 0x09, 2, 0, 32)) }
        assertFailsWith<IllegalArgumentException> { p.wire(byteArrayOf(0x80.toByte(), 0x0C, 0, 0, 1)) }
        // the frames of the codec are exactly what the Hub sends
        assertEquals("80 0C 00", UnknownReport.hex(EchoBpCodec.versionQuery()))
        assertEquals("80 23 00", UnknownReport.hex(EchoBpCodec.preGainQuery()))
        assertEquals("80 09 02 00 00", UnknownReport.hex(EchoBpCodec.bandQuery(0)))
        assertEquals("80 09 02 00 1F", UnknownReport.hex(EchoBpCodec.bandQuery(31)))
        assertFailsWith<IllegalArgumentException> { EchoBpCodec.bandQuery(32) }
    }

    @Test fun `no write frame exists for the row - not for the test, not through the gate, not with the switch off`() {
        val p = assertNotNull(plan())
        val ctx = UnknownWriteTable.Context(0x35D8, 7)
        // the write table refuses every frame of the row, the ones of Moondrop's other families included (band write, apply, enable-all 0x60, flash saves, clear, firmware)
        val frames = listOf(
            byteArrayOf(0x01, 0x09, 31, 0, 0, 0, 0), byteArrayOf(0x01, 0x0A, 4, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0), byteArrayOf(0x01, 0x60), byteArrayOf(0x01, 0x01), byteArrayOf(0x01, 0x04),
            byteArrayOf(0x01, 0x05, 1, 4), byteArrayOf(0x01, 0xFF.toByte()), byteArrayOf(0x01, 0x23, 2, 0, 0),
        )
        for (f in frames) {
            val wire = ByteArray(64).also { it[0] = 0x4B; f.copyInto(it, 1) }
            assertFailsWith<IllegalArgumentException> { UnknownWriteTable.validate(p.row, wire, ctx) }
            assertFailsWith<IllegalArgumentException> { p.wireWrite(f, ctx) }
            p.writeContext = ctx
            try { assertFailsWith<IllegalArgumentException> { p.gate(wire) } } finally { p.writeContext = null }
        }
        // with the write context set the gate still passes the three reads and nothing else
        p.writeContext = ctx
        try { p.gate(ByteArray(64).also { EchoBpCodec.versionQuery().copyInto(it, 1); it[0] = 0x4B }) } finally { p.writeContext = null }
        // the switch off: not even a read passes validate
        assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, ByteArray(64).also { EchoBpCodec.versionQuery().copyInto(it, 1); it[0] = 0x4B }, 0x35D8, echoBpRead = false) }
        assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, ByteArray(64).also { EchoBpCodec.versionQuery().copyInto(it, 1); it[0] = 0x4B }, 0x3302) }
    }

    // ---- the read -----------------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the read sends exactly the firmware, the 32 bands and the pre-gain, with at least 50 ms between the frames, and decodes the band at the offset 7 + 20`() {
        val p = assertNotNull(plan())
        val unit = EchoUnit(bands)
        val read = UnknownRead.read(p, unit)
        // the frames that left: 80 0C 00, 80 09 02 00 i (i 0-31), 80 23 00, zero padded to the 64 bytes of the report, report ID 0x4B, each once
        assertEquals(34, unit.sent.size)
        val expected = listOf(EchoBpCodec.versionQuery()) + (0 until 32).map { EchoBpCodec.bandQuery(it) } + listOf(EchoBpCodec.preGainQuery())
        for ((i, wire) in unit.sent.withIndex()) {
            assertEquals(64, wire.size); assertEquals(0x4B, wire[0].toInt() and 255)
            assertEquals(expected[i].toList(), wire.copyOfRange(1, 1 + expected[i].size).toList(), "frame $i")
            assertTrue(wire.copyOfRange(1 + expected[i].size, wire.size).all { it == 0.toByte() }, "frame $i is zero padded")
            assertEquals(0x80, wire[1].toInt() and 255, "frame $i: OP"); assertTrue((wire[2].toInt() and 255) in EchoBpCodec.READ_COMMANDS, "frame $i: CMD")
        }
        assertTrue(unit.pauses.isNotEmpty() && unit.pauses.all { it >= 50L }, unit.pauses.toString())
        // what was read
        assertTrue(read.answered); assertEquals(Family.MOONDROP_GEN2_READ, read.family)
        assertEquals("2.0.1", read.firmware)
        assertEquals(32, read.bands.size); assertEquals(32, read.bandCount)
        assertEquals(-12.5, read.preampDb)
        assertNull(read.slot)
        with(read.bands[0]) { assertEquals("PEAK", type); assertEquals(100L, f); assertEquals(1.0, q); assertEquals(3.5, g); assertTrue(enabled) }
        with(read.bands[1]) { assertEquals("LOW_SHELF", type); assertEquals(8000L, f); assertEquals(0.699, q); assertEquals(-6.25, g); assertTrue(enabled) }
        with(read.bands[2]) { assertEquals("HIGH_SHELF", type); assertEquals(20000L, f); assertEquals(2.0, q); assertEquals(1.0, g) }
        with(read.bands[3]) { assertEquals("DISABLED", type); assertFalse(enabled) }
        assertEquals("TYPE_7", read.bands[5].type)
        assertEquals((0 until 32).toList(), read.bands.map { it.i })
        // every reply is in the frames of the report, raw: the fields at 27-33 are in it
        assertEquals(34, read.frames.size)
        assertEquals(listOf("VERSION") + (0 until 32).map { "BAND$it" } + listOf("PRE_GAIN"), read.frames.map { it.op })
        assertEquals("80 09 1F 00 00 00 00 " + "AA ".repeat(20) + "64 00 00 01 80 03 02", read.frames[1].rxHex)
        // nothing was written and no test is open for it
        assertNull(read.backup); assertFalse(read.complete)
        assertEquals(UnknownTest.NOT_RESTORABLE, UnknownTest.offer(read, p, "Echo-BP", 0x0F05))
        assertNull(AddedDacs.templateFor(read, p, "Echo-BP", 0x0F05))
        assertTrue(read.notes.first().startsWith("Moondrop Echo-BP, read only"))
    }

    @Test fun `the band decoding is the Hub's - u16 at 27, Q8_8 at 29, Q8_8 at 31, type at 33, and the 20 bytes before them mean nothing`() {
        for (filler in intArrayOf(0x00, 0xAA, 0xFF)) {
            val d = bandReply(4, B(0xBEEF, -2560, -32768, 5), filler)
            val b = EchoBpCodec.parseBand(d)
            assertEquals(4, b.echoedIndex); assertEquals(0xBEEF, b.frequencyHz); assertEquals(-2560, b.qQ8); assertEquals(-32768, b.gainQ8); assertEquals(5, b.type)
            assertEquals(-10.0, b.q); assertEquals(-128.0, b.gainDb)
        }
        // a reply that stops before the type byte is no band reply
        assertFalse(EchoBpCodec.isBandReply(ByteArray(33).also { it[0] = 0x80.toByte(); it[1] = 9 }))
        assertTrue(EchoBpCodec.isBandReply(ByteArray(34).also { it[0] = 0x80.toByte(); it[1] = 9 }))
        assertFalse(EchoBpCodec.isBandReply(ByteArray(63).also { it[0] = 0x81.toByte(); it[1] = 9 }))
        // the pre-gain is the signed Q8.8 at 3: -80 dB (the Hub's lower limit) and 0 dB
        assertEquals(-20480, EchoBpCodec.parsePreGainQ8(ByteArray(63).also { it[0] = 0x80.toByte(); it[1] = 0x23; it[3] = 0x00; it[4] = 0xB0.toByte() }))
        assertEquals(0, EchoBpCodec.parsePreGainQ8(ByteArray(63).also { it[0] = 0x80.toByte(); it[1] = 0x23 }))
    }

    @Test fun `a band that answers with another index is read as asked and a note says so once, silence ends the read, and an unknown unit never gets a frame outside the three`() {
        val p = assertNotNull(plan())
        val shifted = UnknownRead.read(p, EchoUnit(bands, shiftIndexOfBand = 7))
        assertEquals(32, shifted.bands.size)
        assertEquals(1, shifted.notes.count { "BAND7 answered with the index 8" in it }, shifted.notes.toString())
        // only eight bands exist: the ninth is silent, the read ends there, the pre-gain is still asked
        val few = EchoUnit(bands.take(8))
        val r = UnknownRead.read(p, few)
        assertEquals(8, r.bands.size); assertEquals(8, r.bandCount)
        assertTrue(r.notes.any { it.startsWith("no answer to BAND8") }, r.notes.toString())
        for (wire in few.sent) assertTrue(EchoBpCodec.isRead(wire.copyOfRange(1, wire.size)))
        // a unit that says nothing at all: no frame outside the three, nothing answered, an honest empty read
        val dead = EchoUnit(emptyList())
        val none = object : ProbePort by dead { override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? { dead.sent += wire.copyOf(); return null } }
        val silent = UnknownRead.read(p, none)
        assertFalse(silent.answered); assertTrue(silent.bands.isEmpty()); assertNull(silent.bandCount); assertNull(silent.firmware)
        assertTrue(dead.sent.all { EchoBpCodec.isRead(it.copyOfRange(1, it.size)) })
        // TEST EQ and ADD are not open for it, and the test sends nothing
        val store = object : UnknownTest.BackupStore { val files = HashMap<String, String>(); override fun save(key: String, json: String) { files[key] = json }; override fun load(key: String) = files[key]; override fun delete(key: String) { files.remove(key) } }
        val unit = EchoUnit(bands)
        val out = UnknownTest.run(UnknownTest.Consent.fromTap(), p, unit, store, "Echo-BP", 0x0F05)
        assertEquals(UnknownTest.Status.SKIPPED, out.status)
        assertEquals(UnknownTest.NOT_RESTORABLE, out.reason)
        assertTrue(store.files.isEmpty())
        assertTrue(unit.sent.all { EchoBpCodec.isRead(it.copyOfRange(1, it.size)) }, "the test sent only reads (its fresh read)")
    }

    // ---- the report ---------------------------------------------------------------------------------------------------------------------------------------------

    private fun inflate(fragment: String): String {
        val raw = Base64.getUrlDecoder().decode(fragment.substringAfter("&d="))
        val inflater = Inflater(true)
        inflater.setInput(raw)
        val out = ByteArray(1 shl 18)
        val n = inflater.inflate(out)
        inflater.end()
        return String(out, 0, n, Charsets.UTF_8)
    }

    @Test fun `the report of a full read of the Echo-BP is one link of at most 6000 characters, family WalkPlay, 32 bands, the frames with their bytes`() {
        val p = assertNotNull(plan())
        // replies as a real unit may make them: the 20 bytes before the band fields hold something (coefficients), not zeros
        val unit = EchoUnit(bands).also { u -> u.fillerOf = { k -> (k * 37 + 11) and 255 } }
        val read = UnknownRead.read(p, unit)
        val usb = UnknownReport.Usb(
            0x35D8, 0x0F05, "Echo-BP", "MoonDrop Technology", "1.00", "HID · 64-byte reports",
            listOf(
                UnknownReport.Interface(0, 0, 1, 1, 0, emptyList()), UnknownReport.Interface(1, 0, 1, 2, 0, emptyList()),
                UnknownReport.Interface(1, 1, 1, 2, 0, listOf(UnknownReport.Endpoint(0x03, 1, false, 384))), UnknownReport.Interface(1, 2, 1, 2, 0, listOf(UnknownReport.Endpoint(0x03, 1, false, 576))),
                UnknownReport.Interface(2, 0, 3, 0, 0, listOf(UnknownReport.Endpoint(0x81, 3, true, 64), UnknownReport.Endpoint(0x01, 3, false, 64))),
                UnknownReport.Interface(3, 0, 3, 0, 0, listOf(UnknownReport.Endpoint(0x82, 3, true, 16))),
            ),
        )
        val env = UnknownReport.Env("samsung SM-S9480", "17", 37, "1.9.5-test1", "beta")
        val base = "https://contoureq.app/add/"
        val chip = UnknownProbe.Outcome(hids, p, read)
        val link = UnknownReport.link(base, usb, env, chip)
        assertTrue(link.length <= UnknownReport.LINK_MAX, "link is ${link.length}")
        val json = Json.parseToJsonElement(inflate(link.substring(base.length))).jsonObject
        val probe = json.getValue("probe").jsonObject
        assertEquals("WalkPlay", probe.getValue("family").jsonPrimitive.content)
        assertEquals("2.0.1", probe.getValue("firmware").jsonPrimitive.content)
        assertEquals(32, probe.getValue("bands").jsonArray.size); assertEquals(32, probe.getValue("bandCount").jsonPrimitive.content.toInt())
        assertEquals(-12.5, probe.getValue("preampDb").jsonPrimitive.content.toDouble())
        val frames = probe.getValue("frames").jsonArray
        assertEquals(34, frames.size)
        // which rung of the shrink the link landed on: the longest rx of a band frame, in bytes (a band frame is whole at 34 bytes: the type is its 34th)
        val rxBytes = frames.map { it.jsonObject.getValue("rx").jsonPrimitive.content.split(" ").filter { s -> s.isNotEmpty() }.size }
        val txBytes = frames.map { it.jsonObject.getValue("tx").jsonPrimitive.content.split(" ").filter { s -> s.isNotEmpty() }.size }
        println("Echo-BP report link: ${link.length} characters (fragment ${link.length - base.length}), ${frames.size} frames, longest rx ${rxBytes.max()} bytes, longest tx ${txBytes.max()} bytes, descriptors kept: ${json.getValue("usb").jsonObject["hid"] != null}")
        assertTrue(probe.getValue("notes").jsonArray.any { it.jsonPrimitive.content.startsWith("Moondrop Echo-BP, read only") })
        System.getProperty("contour.probeLinkOut")?.let { path ->
            File(File(path).parentFile.also { it.mkdirs() }, "echo-bp-link.txt").writeText(link + "\n")
        }
    }
}
