package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownProbe.Family
import io.github.chronosauros.contour.core.native.UnknownProbe.Hid
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.UnknownWriteTable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The CX31993 dongles with the descriptor of the Moondrop MAY, seven (VID, PID) pairs (the JCally JM6 Pro 06CB:1595, issues 27 and 10, among them): Contour may only ASK them, on the command channel of its chip, whether its firmware has the EQ commands of Moondrop's gen-1 cables, and the report must say what it
 * answered - bands, an error, or something that is no answer. Nobody has asked a JM6 Pro yet, so the band replies here are the Moondrop MAY's (issue 26, the same descriptor) and the errors are built by the rule of fwupd's
 * `FuSynapticsCapeMsg` (the length below zero is the error code).
 */
class SynapticsCapeTest {
    private fun bytes(s: String) = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private fun whole(s: String) = bytes(s).copyOf(61)

    /** As the JM6 Pro's report has it. */
    private val descriptor = bytes(
        "05 0C 09 01 A1 01 85 01 15 00 26 FF 00 09 00 75 08 95 3D 91 02 09 00 81 02 C0 " +
            "05 0C 09 01 A1 01 85 02 15 00 25 01 75 01 95 02 09 E9 09 EA 81 02 95 02 09 CD 09 CF 81 02 95 04 09 00 81 01 C0")
    /** [capeRead]: the state of the switch, given through the seam, so these tests mean the same whatever [UnknownProbe.CAPE_READ_TESTER] is. */
    private fun planOf(vid: Int, pid: Int?, d: ByteArray = descriptor, dfu: Boolean = false, capeRead: Boolean = true, interfaceId: Int = 3) = UnknownProbe.plan(vid, listOf(Hid(interfaceId, d)), dfu, pid, capeRead = capeRead)
    private val plan: UnknownProbe.Plan get() = assertNotNull(planOf(0x06CB, 0x1595))

    private val pairs = listOf(0x06CB to 0x1594, 0x06CB to 0x1595, 0x3302 to 0x33B4, 0x3302 to 0x3395, 0x3302 to 0x3366, 0x3302 to 0x3365, 0x3302 to 0x33A7)
    private val walkPlayDescriptor = bytes(
        "05 0c 09 01 a1 01 85 03 09 e9 09 ea 09 cd 09 cf 15 00 25 01 75 01 95 04 81 02 75 04 95 01 81 03 85 4b 06 01 ff 09 01 15 00 25 03 75 08 95 3f 81 03 " +
            "85 54 09 03 15 00 25 03 75 08 95 3f 81 03 85 4b 09 02 15 00 25 03 75 08 95 3f 91 02 85 54 09 04 15 00 25 03 75 08 95 3f 91 02 c0")
    private val ktDescriptor = bytes(
        "05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 06 01 ff 85 4b 75 08 95 0a 09 01 81 03 " +
            "95 0a 09 02 91 02 85 54 75 08 95 0a 09 03 81 03 95 0a 09 04 91 02 c0")

    @Test fun `exactly the seven pairs are asked anything, never another product of either vendor`() {
        assertEquals(Family.SYNAPTICS_CAPE, plan.family)
        assertEquals("Synaptics CAPE", plan.family.label)
        assertTrue(plan.row.controlPipe)
        assertEquals(62, plan.outputRawBytes)
        assertEquals(pairs.toSet(), UnknownProbe.CAPE_PRODUCTS)
        assertEquals(setOf(0x06CB, 0x3302), UnknownProbe.TABLE.last().vids)
        for (vid in listOf(0x06CB, 0x3302)) assertEquals(pairs.filter { it.first == vid }.map { it.second }.sorted(), (0..0xFFFF).filter { planOf(vid, it) != null })
        for ((vid, pid) in pairs) assertEquals(Family.SYNAPTICS_CAPE, planOf(vid, pid)?.family, "%04X:%04X".format(vid, pid))
        assertNull(planOf(0x3302, 0x1595), "the pid of a Synaptics pair on the other vendor")
        assertNull(planOf(0x06CB, 0x3395), "the pid of a TTGK pair on the other vendor")
        assertNull(planOf(0x06CB, null), "a caller that does not know the product id asks nothing")
        assertNull(planOf(0x3302, null))
        assertNull(planOf(0x3302, 0x3395, dfu = true))
        // 3302 stays what it was: a WalkPlay and a KT Micro descriptor (vendor page FF01) on a pair of the list is still their row, never CAPE
        assertEquals(Family.WALKPLAY, planOf(0x3302, 0x3395, walkPlayDescriptor)?.family)
        assertEquals(Family.KT_MICRO, planOf(0x3302, 0x3395, ktDescriptor)?.family)
        // the KM-HIFI (issue 40) has the descriptor on interface 2
        assertEquals(2, planOf(0x3302, 0x3366, interfaceId = 2)?.interfaceId)
        assertNull(planOf(0x06CB, 0x1595, dfu = true))
        assertNull(planOf(0x06CB, 0x1595, descriptor.copyOf().also { it[18] = 0x3E }), "another report size")
        // the Moondrop row keeps its own frames: no version
        val moondrop = assertNotNull(planOf(0x35D8, 0x1595))
        assertEquals(Family.MOONDROP_GEN1, moondrop.family)
        assertFailsWith<IllegalArgumentException> { moondrop.wire(bytes("00 0D 00 03 01 00 23 2D B3")) }
    }

    @Test fun `with the switch off none of the seven pairs gets a frame, and the public plan follows the constant`() {
        for ((vid, pid) in pairs) assertNull(planOf(vid, pid, capeRead = false), "%04X:%04X".format(vid, pid))
        // the second lock: a plan that was built with the switch on does not wire a frame for a build with it off
        val off = UnknownProbe.Plan(plan.row, 3, 0x06CB, 62, 62, capeRead = false)
        assertFailsWith<IllegalArgumentException> { off.wire(bytes("00 0D 00 03 01 00 23 2D B3")) }
        assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(plan.row, plan.wire(bytes("00 0D 00 03 01 00 23 2D B3")), 0x06CB, capeRead = false) }
        // the other families do not care about the switch
        assertEquals(Family.WALKPLAY, planOf(0x3302, 0x3395, walkPlayDescriptor, capeRead = false)?.family)
        assertEquals(UnknownProbe.CAPE_READ_TESTER, UnknownProbe.plan(0x06CB, listOf(Hid(3, descriptor)), false, 0x1595) != null)
    }

    @Test fun `the version, the preset and the bands 1 to 9 are the only frames, and no write or update command passes`() {
        val p = plan
        fun ok(cmd: Int, flag: Int, arg: Int) = runCatching { p.gate(byteArrayOf(1) + bytes("00 0D 00 %02X %02X 00 23 2D B3 %02X".format(cmd, flag, arg)).copyOf(61)) }.isSuccess
        val passed = ArrayList<String>()
        for (cmd in 0..255) for (flag in listOf(0, 1, 2, 0x80, 0x81, 0xFF)) for (arg in (0..10) + listOf(0x5A, 0xDD, 0xFF)) if (ok(cmd, flag, arg)) passed += "%02X %d %02X".format(cmd, flag, arg)
        assertEquals((listOf("03 1 00", "5A 1 5A") + (1..9).map { "DD 1 %02X".format(it) }).sorted(), passed.sorted())
        assertContentEquals(bytes("01 00 0D 00 03 01 00 23 2D B3") + ByteArray(52), p.wire(bytes("00 0D 00 03 01 00 23 2D B3")))
        assertFailsWith<IllegalArgumentException> { p.wire(whole("00 0D 00 03 01 00 23 2D B3 00 00 00 00 01")) }
        assertFailsWith<IllegalArgumentException> { p.wire(whole("00 04 00 03 01 00 23 2D B3")) }
        assertFailsWith<IllegalArgumentException> { p.wire(whole("00 0D 00 03 01 00 24 2D B3")) }

        // firmware update C8 C9 CA, reset AF, write DC: refused as a read and, with the write test running, as a write too - and so is every frame of the write side
        p.writeContext = UnknownWriteTable.Context(0x06CB, 0)
        for (cmd in listOf(0xC8, 0xC9, 0xCA, 0xAF, 0xDC)) for (flag in 0..255) for (arg in listOf(0, 1, 0x5A, 0xFF)) assertFalse(ok(cmd, flag, arg), "%02X %02X".format(cmd, flag))
        for (cmd in 0..255) assertFalse(ok(cmd, 0, if (cmd == 0x5A) 0x5A else 1), "write %02X".format(cmd))
    }

    /** A DAC that answers the command byte of each request with [answer] (null = silence), through the same rule as the app's port: what [ProbePort.exchange]'s match refuses is not returned. */
    private fun read(of: UnknownProbe.Plan = plan, answer: (cmd: Int, arg: Int) -> ByteArray?): Pair<UnknownRead.Result, List<String>> {
        val sent = ArrayList<String>()
        val port = object : ProbePort {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                assertContentEquals(wire, of.gate(wire))
                sent += UnknownRead.hex(wire.copyOfRange(1, wire.size))
                return answer(wire[4].toInt() and 255, wire[10].toInt() and 255)?.takeIf(match)
            }
        }
        return UnknownRead.read(of, port) to sent
    }

    private val usb = UnknownReport.Usb(0x06CB, 0x1595, "CX31993+MAX97220 HiFiAudio", "Synaptics", "0.00", "HID · 64-byte reports", emptyList())
    private val env = UnknownReport.Env("Xiaomi 2311DRK48G", "16", 36, "1.9.1", "release")
    private fun report(r: UnknownRead.Result, of: UnknownProbe.Plan = plan, u: UnknownReport.Usb = usb): JsonObject = UnknownReport.payload(u, env, UnknownProbe.Outcome(listOf(Hid(3, descriptor)), of, r)).getValue("probe").jsonObject
    private fun JsonObject.rx() = getValue("frames").jsonArray.map { it.jsonObject.getValue("op").jsonPrimitive.content to it.jsonObject.getValue("rx").jsonPrimitive.content }
    private fun JsonObject.notes() = this["notes"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }

    private val version = whole("00 04 00 03 81 00 23 2D B3 01 00 00 00 02 00 00 00 03 00 00 00 04")
    private fun error(cmd: Int) = whole("00 E0 FB %02X 81 00 23 2D B3".format(cmd)) // -1056, command mode unsupported

    @Test fun `bands in the answer go into the report, and the DAC is still read only`() {
        val (r, sent) = read { cmd, arg ->
            when (cmd) {
                0x03 -> version
                0x5A -> whole("00 0D 00 5A 81 00 23 2D B3 5A 00 00 00 01")
                // the MAY's bands: 500 Hz and up in steps of 500 Hz, LOW SHELF, 0 dB, Q 1
                else -> whole("00 06 00 DD 81 00 23 2D B3 08 00 00 00 %02X 00 00 00 %02X %02X 00 00 00 01 00 00 01".format(arg, (arg * 500) and 255, (arg * 500) shr 8))
            }
        }
        assertEquals(listOf("00 0D 00 03 01 00 23 2D B3", "00 0D 00 5A 01 00 23 2D B3 5A") + (1..9).map { "00 0D 00 DD 01 00 23 2D B3 %02X".format(it) }, sent)
        assertTrue(r.answered && r.complete)
        assertEquals("1.2.3.4", r.firmware)
        assertEquals((1..9).map { it * 500L }, r.bands.map { it.f })
        val p = report(r)
        assertEquals("Synaptics CAPE", p.getValue("family").jsonPrimitive.content)
        assertEquals("9", p.getValue("bandCount").jsonPrimitive.content)
        assertEquals(11, p.rx().size)
        assertEquals(UnknownTest.NOT_RESTORABLE, UnknownTest.offer(r, plan, usb.name, usb.pid), "no TEST EQ")
        assertNull(AddedDacs.templateFor(r, plan, usb.name, usb.pid), "no ADD TO CONTOUR")
    }

    /**
     * The Audiocular D07 (3302:3395, issue 45, the reads of iwtga through hidraw): the PRESET reply is his, word for word (preset 0, a dword of 1 at offsets 37 and 41 without the report ID), and every band is acknowledged with all
     * band fields zero. His comment does not quote a band frame, so the band replies here are built from his description (offsets 13-36 zero), once with band number 0 and once with the number asked for. What the D07 answers to the version
     * is not known (he did not ask); here it answers as the other tests' device does.
     */
    @Test fun `the D07 of issue 45 answers every band empty - that is an answer, the report says there is no table`() {
        val d07 = assertNotNull(planOf(0x3302, 0x3395))
        val usbD07 = UnknownReport.Usb(0x3302, 0x3395, "Audiocular D07", "TTGK Technology Co.,Ltd", "0.01", "HID · 61-byte reports", emptyList())
        val preset = whole("00 0D 00 5A 81 00 23 2D B3 5A").also { it[37] = 1; it[41] = 1 }
        for (numbered in listOf(false, true)) {
            val (r, sent) = read(d07) { cmd, arg ->
                when (cmd) {
                    0x03 -> version
                    0x5A -> preset
                    else -> whole("00 0D 00 DD 81 00 23 2D B3 %02X".format(arg)).also { if (numbered) it[13] = arg.toByte() }
                }
            }
            val label = if (numbered) "band number n" else "band number 0"
            assertEquals(listOf("00 0D 00 03 01 00 23 2D B3", "00 0D 00 5A 01 00 23 2D B3 5A", "00 0D 00 DD 01 00 23 2D B3 01"), sent, "$label: the bands end at the first empty one")
            assertTrue(r.answered, label)
            assertFalse(r.complete, label)
            assertEquals(0, r.slot, label)
            assertEquals(0, r.bandCount, label)
            assertTrue(r.bands.isEmpty(), label)
            assertEquals(listOf("BAND1 answered with an empty band"), r.notes, label)
            val p = report(r, d07, usbD07)
            assertEquals("Synaptics CAPE", p.getValue("family").jsonPrimitive.content, label)
            assertEquals("0", p.getValue("bandCount").jsonPrimitive.content, label)
            assertEquals(
                listOf(
                    "VERSION" to "00 04 00 03 81 00 23 2D B3 01 00 00 00 02 00 00 00 03 00 00 00 04",
                    "PRESET" to "00 0D 00 5A 81 00 23 2D B3 5A" + " 00".repeat(27) + " 01 00 00 00 01",
                    "BAND1" to "00 0D 00 DD 81 00 23 2D B3 01" + if (numbered) " 00 00 00 01" else "",
                ),
                p.rx(), label,
            )
            assertEquals(listOf("BAND1 answered with an empty band"), p.notes(), label)
            assertTrue(p.notes().none { it.startsWith("no answer") }, label)
            assertEquals(UnknownTest.NOT_RESTORABLE, UnknownTest.offer(r, d07, usbD07.name, usbD07.pid), "$label: no TEST EQ")
            assertNull(AddedDacs.templateFor(r, d07, usbD07.name, usbD07.pid), "$label: no ADD TO CONTOUR")
        }
    }

    @Test fun `an error is an answer - the report carries the version, the first EQ replies and their code`() {
        val (r, sent) = read { cmd, _ -> if (cmd == 0x03) version else error(cmd) }
        assertEquals(3, sent.size, "the error is not asked again, and the bands end at band 1")
        assertTrue(r.answered)
        assertFalse(r.complete)
        assertNull(r.slot, "the reply to the preset read is an error, not a preset")
        val p = report(r)
        assertEquals("1.2.3.4", p.getValue("firmware").jsonPrimitive.content)
        assertEquals("0", p.getValue("bandCount").jsonPrimitive.content)
        assertEquals(
            listOf("VERSION" to "00 04 00 03 81 00 23 2D B3 01 00 00 00 02 00 00 00 03 00 00 00 04", "PRESET" to "00 E0 FB 5A 81 00 23 2D B3", "BAND1" to "00 E0 FB DD 81 00 23 2D B3"), p.rx())
        assertEquals(listOf("PRESET answered with error -1056", "BAND1 answered with error -1056"), p.notes())
        assertEquals(UnknownTest.NOT_RESTORABLE, UnknownTest.offer(r, plan, usb.name, usb.pid))
        // for the page's own code, in Node: node android/tools/catalog/gen_probe_golden.mjs --check-link <file>
        System.getProperty("contour.probeLinkOut")?.let { path ->
            File(path).resolveSibling("cape-link.txt").also { it.parentFile.mkdirs() }.writeText(UnknownReport.link("https://contoureq.app/add/", usb, env, UnknownProbe.Outcome(listOf(Hid(3, descriptor)), plan, r)) + "\n")
        }
    }

    @Test fun `a reply that is no answer stays in its frame, and silence stays empty`() {
        // the request comes back without the reply bit (fwupd: the firmware does not respond to the command)
        val (echo, sent) = read { cmd, arg -> whole("00 0D 00 %02X 01 00 23 2D B3 %02X".format(cmd, arg)) }
        assertFalse(echo.answered)
        assertEquals(6, sent.size, "version, preset and band 1, two attempts each")
        assertEquals(listOf("VERSION" to "00 0D 00 03 01 00 23 2D B3", "PRESET" to "00 0D 00 5A 01 00 23 2D B3 5A", "BAND1" to "00 0D 00 DD 01 00 23 2D B3 01"), report(echo).rx())
        assertEquals(listOf("no answer to VERSION"), report(echo).notes())
        assertNull(echo.bandCount)
        assertNull(echo.backup)

        val (silent, _) = read { _, _ -> null }
        assertFalse(silent.answered)
        assertEquals(listOf("VERSION" to "", "PRESET" to "", "BAND1" to ""), report(silent).rx())
        // an error that does not repeat the command is kept as well
        val (other, _) = read { _, _ -> whole("00 E0 FB 00 80 00 23 2D B3") }
        assertFalse(other.answered)
        assertEquals("00 E0 FB 00 80 00 23 2D B3", report(other).rx()[2].second)
    }
}
