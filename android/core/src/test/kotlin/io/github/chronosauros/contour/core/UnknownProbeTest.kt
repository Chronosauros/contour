package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.native.FiioCodec
import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.core.native.KtMicroCatalog
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.MoondropGen1Codec
import io.github.chronosauros.contour.core.native.ProbePlan
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownProbe.Family
import io.github.chronosauros.contour.core.native.UnknownProbe.Hid
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun bytes(s: String) = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

/**
 * The allow-list of the unknown-device check ([UnknownProbe]): every row builds exactly the frames its family reads with and nothing else, and what the gate refuses produces no frame. The
 * descriptors are real ones: the Protocol Micro's (research/protocol/report-descriptor.txt), the Allegro Mini's (the unit's, run 2026-10-22-kiwi-ears-allegro-mini-01-phone), the DUSK-SP's
 * (PROTOCOL.md, "Moondrop gen 1"); the row of seven (VID, PID) pairs, Synaptics CAPE, is in [SynapticsCapeTest]; the FiiO one is the shape of the KA15's report 7 (vendor page, 63 data bytes each way).
 */
class UnknownProbeTest {
    private val walkPlayDescriptor = bytes(
        "05 0c 09 01 a1 01 85 03 09 e9 09 ea 09 cd 09 cf 15 00 25 01 75 01 95 04 81 02 75 04 95 01 81 03 85 4b 06 01 ff 09 01 15 00 25 03 75 08 95 3f 81 03 " +
            "85 54 09 03 15 00 25 03 75 08 95 3f 81 03 85 4b 09 02 15 00 25 03 75 08 95 3f 91 02 85 54 09 04 15 00 25 03 75 08 95 3f 91 02 c0")
    private val ktDescriptor = bytes(
        "05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 06 01 ff 85 4b 75 08 95 0a 09 01 81 03 " +
            "95 0a 09 02 91 02 85 54 75 08 95 0a 09 03 81 03 95 0a 09 04 91 02 c0")
    private fun fiioDescriptor(dataBytes: Int) = bytes("06 00 ff 09 01 a1 01 85 07 15 00 26 ff 00 75 08 95 %02x 09 01 81 02 09 02 91 02 c0".format(dataBytes))
    private val gen1Descriptor = bytes(
        "05 0c 09 01 a1 01 85 01 15 00 26 ff 00 09 00 75 08 95 3d 91 02 09 00 81 02 c0 " +
            "05 0c 09 01 a1 01 85 02 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 c0")
    /** An adapter's volume keys: one input report on the Consumer page, no vendor report. */
    private val buttonsDescriptor = bytes("05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 06 81 03 c0")

    private fun plan(vid: Int, d: ByteArray, dfu: Boolean = false) = UnknownProbe.plan(vid, listOf(Hid(3, d)), dfu)

    /** CRC-8/MAXIM written out here again, so the FiiO frame is compared with bytes this test computes itself. */
    private fun crc8(b: IntArray): Int {
        var crc = 0
        for (x in b) { crc = crc xor x; repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 } }
        return crc
    }

    @Test fun onlyTwoAdditionalKtPairsCanBeEnabled() {
        val named = UnknownProbe.TABLE.filter { it.family == Family.KT_MICRO && it.products != null }
        val expected = buildSet<Pair<Int, Int>> {
            if (KtDesignRates.KT_RATE_TESTER) add(0x0BDA to 0x0023)
            if (KtMicroCatalog.CM991_READ_TESTER) add(0x2B89 to 0x7565)
        }
        assertEquals(expected, named.flatMap { it.products.orEmpty() }.toSet())
        assertEquals(setOf(UnknownProbe.VID_MOONDROP), UnknownProbe.TABLE.single { it.family == Family.MOONDROP_GEN2_READ }.vids)
        assertEquals(UnknownProbe.ECHO_BP_PRODUCTS, UnknownProbe.TABLE.single { it.family == Family.MOONDROP_GEN2_READ }.products)
        val table = (UnknownProbe.TABLE - named.toSet()).filter { it.family != Family.MOONDROP_GEN2_READ }
        assertEquals(listOf(Family.WALKPLAY, Family.KT_MICRO, Family.FIIO, Family.MOONDROP_GEN1, Family.SYNAPTICS_CAPE), table.map { it.family })
        assertEquals(setOf(0x3302, 0x35D8), table[0].vids)
        assertEquals(setOf(0x31B2, 0x3302), table[1].vids)
        assertEquals(setOf(0x2972), table[2].vids)
        assertEquals(setOf(0x35D8), table[3].vids)
        assertEquals(setOf(0x06CB, 0x3302), table[4].vids)
        assertEquals(listOf(null, null, null, null, UnknownProbe.CAPE_PRODUCTS), table.map { it.products })
        assertEquals(listOf(0x4B, 0x4B, 0x07, 0x01, 0x01), table.map { it.reportId })
        assertEquals(0x4B, UnknownProbe.TABLE.single { it.family == Family.MOONDROP_GEN2_READ }.reportId)
        assertTrue(UnknownProbe.TABLE.none { it.reportId == UnknownProbe.NEVER_REPORT })
        assertTrue(UnknownProbe.TABLE.none { 0x0A12 in it.vids })
        assertEquals(2, UnknownProbe.MAX_ATTEMPTS)
        assertEquals(500, UnknownProbe.REPLY_TIMEOUT_MS)
    }

    @Test fun `WalkPlay and Moondrop 0x4B build exactly the VERSION read 80 0C 00`() {
        for (vid in listOf(0x3302, 0x35D8)) {
            val p = assertNotNull(plan(vid, walkPlayDescriptor))
            assertEquals(Family.WALKPLAY, p.family)
            assertEquals(vid, p.vid)
            assertEquals(64, p.outputRawBytes)
            assertContentEquals(bytes("4b 80 0c 00") + ByteArray(60), p.wire(bytes("80 0c 00")))
            assertContentEquals(bytes("4b 80 0c 00") + ByteArray(60), p.wire(WalkPlay.versionRequest().copyOfRange(1, 4)))
        }
    }

    @Test fun `KT Micro builds exactly the read of register 0x24`() {
        for (vid in listOf(0x31B2, 0x3302)) {
            val p = assertNotNull(plan(vid, ktDescriptor))
            assertEquals(Family.KT_MICRO, p.family)
            assertContentEquals(bytes("4b 24 00 00 00 52 00 03 00 00 00"), p.wire(KtMicroCodec.readRegister(0x24).payload))
        }
    }

    @Test fun `FiiO builds exactly the slot GET 0x16 padded to the descriptor's size, for 63 and 65 data bytes`() {
        val head = intArrayOf(0xBB, 0x0B, 0x00, 0x00, 0x16, 0x00)
        val frame = head.map { it.toByte() } + crc8(head).toByte() + 0xEE.toByte()
        for (n in listOf(63, 65)) {
            val p = assertNotNull(plan(0x2972, fiioDescriptor(n)))
            assertEquals(Family.FIIO, p.family)
            assertEquals(1 + n, p.outputRawBytes)
            assertContentEquals(byteArrayOf(7) + frame.toByteArray() + ByteArray(n - frame.size), p.wire(frame.toByteArray()))
        }
    }

    @Test fun `Moondrop gen 1 builds exactly the preset read, CMD 5a FLAG 1, over the control pipe`() {
        val p = assertNotNull(plan(0x35D8, gen1Descriptor))
        assertEquals(Family.MOONDROP_GEN1, p.family)
        assertTrue(p.row.controlPipe)
        assertEquals(62, p.outputRawBytes)
        assertContentEquals(bytes("01 00 0d 00 5a 01 00 23 2d b3 5a 00 00 00") + ByteArray(48), p.wire(MoondropGen1Codec.presetQuery().payload))
    }

    @Test fun `a wrong VID or a wrong shape gives no frame`() {
        assertNull(plan(0x1234, walkPlayDescriptor))
        assertNull(plan(0x2972, walkPlayDescriptor))
        assertNull(plan(0x3302, fiioDescriptor(63)))
        assertNull(plan(0x2972, ktDescriptor))
        assertNull(plan(0x3302, buttonsDescriptor))
        assertNull(plan(0x35D8, buttonsDescriptor))
        assertNull(plan(0x3302, ByteArray(0)))
        assertNull(plan(0x3302, bytes("ff ff ff")))
        // 4B Output of another size (the Allegro Mini's 10 bytes is KT's row, not WalkPlay's; 20 bytes is neither)
        assertNull(plan(0x3302, ktDescriptor.copyOf().also { d -> for (i in 0 until d.size - 1) if (d[i] == 0x95.toByte() && d[i + 1] == 0x0a.toByte()) d[i + 1] = 0x14 }))
        // the page of the Output item is not 0xFF01
        val otherPage = walkPlayDescriptor.copyOf().also { d -> val i = (0 until d.size - 2).first { d[it] == 0x06.toByte() && d[it + 1] == 0x01.toByte() && d[it + 2] == 0xFF.toByte() }; d[i + 1] = 0x00 }
        assertNull(plan(0x3302, otherPage))
        // FiiO report of another size
        assertNull(plan(0x2972, fiioDescriptor(32)))
        // gen 1 report of another size
        assertNull(plan(0x35D8, gen1Descriptor.copyOf().also { d -> d[18] = 0x3e }))
    }

    @Test fun `the shared Bluetooth-chip vendor 0x0A12 gets no frame, whatever the descriptor`() {
        for (d in listOf(walkPlayDescriptor, ktDescriptor, fiioDescriptor(63), gen1Descriptor)) assertNull(plan(0x0A12, d))
    }

    @Test fun `a device with a DFU interface gets no frame, whatever the descriptor`() {
        assertNull(plan(0x3302, walkPlayDescriptor, dfu = true))
        assertNull(plan(0x31B2, ktDescriptor, dfu = true))
        assertNull(plan(0x2972, fiioDescriptor(63), dfu = true))
        assertNull(plan(0x35D8, gen1Descriptor, dfu = true))
        assertEquals(0xFE, UnknownProbe.CLASS_DFU)
    }

    @Test fun `a write opcode in a frame is refused`() {
        fun refuse(vid: Int, d: ByteArray, index: Int, value: Int) {
            val p = assertNotNull(plan(vid, d))
            val bad = firstFrame(p).copyOf().also { it[index] = value.toByte() }
            assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, bad, p.vid) }
        }
        refuse(0x3302, walkPlayDescriptor, 1, 0x01)   // WalkPlay / Moondrop write op
        refuse(0x3302, walkPlayDescriptor, 2, 0x0A)   // another command (0x0A is the RAM apply of a band write)
        refuse(0x31B2, ktDescriptor, 5, 0x57)         // KT write
        refuse(0x31B2, ktDescriptor, 5, 0x53)         // KT save
        refuse(0x31B2, ktDescriptor, 5, 0x43)         // KT clear
        refuse(0x2972, fiioDescriptor(63), 1, 0xAA)   // FiiO write header
        refuse(0x2972, fiioDescriptor(63), 5, 0x19)   // FiiO save
        refuse(0x35D8, gen1Descriptor, 5, 0x00)       // gen 1 FLAG 0 = write
        refuse(0x35D8, gen1Descriptor, 4, 0xDC)       // gen 1 write command
    }

    @Test fun `another report id in a frame is refused, report 0x54 above all`() {
        for ((vid, d) in listOf(0x3302 to walkPlayDescriptor, 0x31B2 to ktDescriptor, 0x2972 to fiioDescriptor(63), 0x35D8 to gen1Descriptor)) {
            val p = assertNotNull(plan(vid, d))
            val wire = firstFrame(p)
            for (id in listOf(0x54, 0x03, 0x02, 0x4C, 0x00)) {
                if (id == p.row.reportId) continue
                assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, wire.copyOf().also { it[0] = id.toByte() }, p.vid) }
            }
            // and an extra byte after the padding
            assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, wire.copyOf().also { it[it.size - 1] = 1 }, p.vid) }
        }
    }

    /** The first frame of each family's read, as the reader builds it: what a row is judged on in the tests above. */
    private fun firstFrame(p: UnknownProbe.Plan): ByteArray = p.wire(when (p.family) {
        Family.WALKPLAY -> WalkPlay.versionRequest().copyOfRange(1, 4)
        Family.KT_MICRO -> KtMicroCodec.readRegister(0x24).payload
        Family.FIIO -> ProbePlan.fiioFrame(FiioCodec(GeneratedDevices.FIIO_KA15), ProbePlan.FIIO_SLOT).payload()
        Family.MOONDROP_GEN1, Family.SYNAPTICS_CAPE -> MoondropGen1Codec.presetQuery().payload
        Family.MOONDROP_GEN2_READ -> io.github.chronosauros.contour.core.native.EchoBpCodec.versionQuery()
    })

    @Test fun `the outcome shows the version of WalkPlay only, and the report caps a frame at 64 bytes`() {
        val wp = assertNotNull(plan(0x3302, walkPlayDescriptor))
        val port = object : ProbePort {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? =
                (bytes("80 0c 00 30 2e 32") + ByteArray(57)).takeIf { wire[2] == 0x0C.toByte() && match(it) }
        }
        val out = UnknownProbe.Outcome(listOf(Hid(3, walkPlayDescriptor)), wp, UnknownRead.read(wp, port))
        assertEquals("0.2", out.version)
        assertTrue(out.answered)
        assertEquals("80 0C 00 30 2E 32", out.read!!.frames[0].rxHex)
        assertNull(UnknownProbe.Outcome(listOf(Hid(3, walkPlayDescriptor)), wp, null).version)
        assertFalse(UnknownProbe.Outcome(emptyList(), wp, null).answered)
        // another family's firmware goes into the report, not into the CHIP line
        val kt = assertNotNull(plan(0x31B2, ktDescriptor))
        val ktPort = object : ProbePort {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? =
                bytes("24 00 00 00 52 00 03 00 00 00").takeIf { wire[1] == 0x24.toByte() && match(it) }
        }
        assertNull(UnknownProbe.Outcome(emptyList(), kt, UnknownRead.read(kt, ktPort)).version)
        assertEquals(64, UnknownRead.hex(ByteArray(200) { 0x11 }).split(" ").size)
        assertEquals("11 11", UnknownRead.hex(bytes("11 11 00 00")))
    }

    /**
     * Every frame outside the allow-list is refused: brute force over the bytes that decide, against the exact set of frames the JavaScript drivers send. A frame is allowed when [UnknownProbe.validate] returns, and
     * the set of allowed ones must be exactly the listed one: no other opcode, register, command, band or report id, no write, no byte after the frame.
     */
    @Test fun `every frame outside the allow-list is refused`() {
        fun ok(p: UnknownProbe.Plan, data: ByteArray, id: Int = p.row.reportId): Boolean =
            runCatching { UnknownProbe.validate(p.row, byteArrayOf(id.toByte()) + data.copyOf(p.outputRawBytes - 1), p.vid) }.isSuccess
        fun frame(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

        for (vid in listOf(0x3302, 0x35D8)) {
            val p = assertNotNull(plan(vid, walkPlayDescriptor))
            val moondrop = vid == 0x35D8
            // op x command x length byte x band index: only 80 0C, 80 03, (Moondrop) 80 0F, 80 23 and the band reads 80 09 [00|18] 00 i 00, i < 10
            val accepted = ArrayList<String>()
            for (op in listOf(0x00, 0x01, 0x7F, 0x80, 0x81, 0xFF)) for (cmd in 0..255) for (len in listOf(0, 1, 0x18, 0x21)) for (i in listOf(0, 9, 10, 15, 16, 255)) {
                if (ok(p, frame(op, cmd, len, 0, i, 0))) accepted += "%02X %02X %02X %d".format(op, cmd, len, i)
            }
            val expected = ArrayList<String>()
            // the commands that carry no index take any index byte only as zero: 80 cmd 00 00 i 00 with i != 0 is not 80 cmd 00
            for (cmd in listOf(0x03, 0x0C) + if (moondrop) listOf(0x0F, 0x23) else emptyList()) expected += "80 %02X 00 0".format(cmd)
            for (i in listOf(0, 9)) expected += "80 09 %02X %d".format(if (moondrop) 0x18 else 0, i)
            assertEquals(expected.sorted(), accepted.sorted(), "WalkPlay/Moondrop VID %04X".format(vid))
            // no write opcode, no 0x54, nothing after the frame
            for (cmd in 0..255) assertFalse(ok(p, frame(0x01, cmd, 0, 0, 0, 0)), "write 01 %02X".format(cmd))
            assertFalse(ok(p, frame(0x80, 0x0C, 0, 0, 0, 0, 1)))
            assertFalse(ok(p, frame(0x80, 0x0C, 0), id = 0x54))
            assertEquals(moondrop, ok(p, frame(0x80, 0x0F, 0)))
            assertEquals(moondrop, ok(p, frame(0x80, 0x09, 0x18, 0, 3, 0)))
            assertEquals(!moondrop, ok(p, frame(0x80, 0x09, 0, 0, 3, 0)))
        }

        val kt = assertNotNull(plan(0x31B2, ktDescriptor))
        val regs = (0..255).filter { r -> ok(kt, frame(r, 0, 0, 0, 0x52, 0, if (r == 0x24) 3 else 0, 0, 0, 0)) }
        assertEquals(listOf(0x01, 0x04, 0x24, 0x26, 0x27, 0x28, 0x29, 0x2A, 0x2B, 0x2C, 0x2D, 0x2E, 0x2F, 0x66), regs)
        assertEquals(listOf(0x52), (0..255).filter { op -> ok(kt, frame(0x26, 0, 0, 0, op, 0, 0, 0, 0, 0)) })
        for (op in listOf(0x57, 0x53, 0x43)) assertFalse(ok(kt, frame(0x26, 0, 0, 0, op, 0, 0, 0, 0, 0)), "KT op %02X".format(op))
        assertFalse(ok(kt, frame(0x24, 0, 0, 0, 0x52, 0, 0, 0, 0, 0)), "register 0x24 reads with the value 03 only")
        assertFalse(ok(kt, frame(0x26, 0, 0, 0, 0x52, 0, 1, 0, 0, 0)), "a band register reads with a zero value")
        assertFalse(ok(kt, frame(0x26, 0, 0, 1, 0x52, 0, 0, 0, 0, 0)))

        val fiio = assertNotNull(plan(0x2972, fiioDescriptor(63)))
        fun fiioFrame(header: Int, cmd: Int, data: List<Int>, seq: Int = 0, crcBump: Int = 0): ByteArray {
            val body = intArrayOf(header, if (header == 0xBB) 0x0B else 0x0A, 0, seq, cmd, data.size) + data.toIntArray()
            return (body + ((crc8(body) + crcBump) and 255) + 0xEE).map { it.toByte() }.toByteArray()
        }
        assertEquals(listOf(0x15, 0x16, 0x17, 0x18), (0..255).filter { cmd -> ok(fiio, fiioFrame(0xBB, cmd, emptyList())) || ok(fiio, fiioFrame(0xBB, cmd, listOf(0))) })
        assertEquals((0 until 20).toList(), (0..255).filter { i -> ok(fiio, fiioFrame(0xBB, 0x15, listOf(i), seq = i)) })
        for (cmd in 0..255) assertFalse(ok(fiio, fiioFrame(0xAA, cmd, emptyList())) || ok(fiio, fiioFrame(0xAA, cmd, listOf(0))), "FiiO AA 0A %02X".format(cmd))
        assertFalse(ok(fiio, fiioFrame(0xBB, 0x21, emptyList())))
        assertFalse(ok(fiio, fiioFrame(0xBB, 0x19, listOf(7))))
        assertFalse(ok(fiio, fiioFrame(0xBB, 0x16, emptyList(), crcBump = 1)))
        assertFalse(ok(fiio, fiioFrame(0xBB, 0x16, listOf(1))))
        assertTrue((0..255).all { seq -> ok(fiio, fiioFrame(0xBB, 0x16, emptyList(), seq = seq)) })

        val g1 = assertNotNull(plan(0x35D8, gen1Descriptor))
        fun gen1(cmd: Int, flag: Int, arg: Int) = frame(0x00, 0x0D, 0x00, cmd, flag, 0x00, 0x23, 0x2D, 0xB3, arg, 0, 0, 0)
        val reads = ArrayList<String>()
        for (cmd in 0..255) for (flag in listOf(0, 1, 2, 0x80)) for (arg in listOf(0, 1, 5, 9, 10, 0x5A, 0xDD, 0xFF)) if (ok(g1, gen1(cmd, flag, arg))) reads += "%02X %d %02X".format(cmd, flag, arg)
        assertEquals((listOf("5A 1 5A") + (listOf(1, 5, 9).map { "DD 1 %02X".format(it) })).sorted(), reads.sorted())
        assertFalse(ok(g1, gen1(0xDC, 0, 0xFF)), "the commit of a gen-1 write")
        assertFalse(ok(g1, frame(0x00, 0x0D, 0x00, 0x5A, 1, 0, 0x23, 0x2D, 0xB3, 0x5A, 0, 0, 0, 1)), "a byte after the frame")

        // a report id other than the row's, whatever the data: 0 to 255
        for ((p, data) in listOf(assertNotNull(plan(0x3302, walkPlayDescriptor)) to frame(0x80, 0x0C, 0), kt to frame(0x24, 0, 0, 0, 0x52, 0, 3, 0, 0, 0), fiio to fiioFrame(0xBB, 0x16, emptyList()), g1 to gen1(0x5A, 1, 0x5A))) {
            assertEquals(listOf(p.row.reportId), (0..255).filter { id -> ok(p, data, id) })
        }
        // a frame longer than the Output report cannot even be built
        assertFailsWith<IllegalArgumentException> { assertNotNull(plan(0x3302, walkPlayDescriptor)).wire(ByteArray(64)) }
    }
}
