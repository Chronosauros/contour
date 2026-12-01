package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.UnknownProbe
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
 * The allow-list of the unknown-device check ([UnknownProbe]): every row builds exactly the listed bytes and nothing else, and what the gate refuses produces no frame. The
 * descriptors are real ones: the Protocol Micro's (research/protocol/report-descriptor.txt), the Allegro Mini's (the unit's, run 2026-10-22-kiwi-ears-allegro-mini-01-phone), the DUSK-SP's
 * (PROTOCOL.md, "Moondrop gen 1"); the FiiO one is the shape of the KA15's report 7 (vendor page, 63 data bytes each way).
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

    @Test fun `the table is the four rows and nothing else`() {
        assertEquals(listOf(Family.WALKPLAY, Family.KT_MICRO, Family.FIIO, Family.MOONDROP_GEN1), UnknownProbe.TABLE.map { it.family })
        assertEquals(setOf(0x3302, 0x35D8), UnknownProbe.TABLE[0].vids)
        assertEquals(setOf(0x31B2, 0x3302), UnknownProbe.TABLE[1].vids)
        assertEquals(setOf(0x2972), UnknownProbe.TABLE[2].vids)
        assertEquals(setOf(0x35D8), UnknownProbe.TABLE[3].vids)
        assertEquals(listOf(0x4B, 0x4B, 0x07, 0x01), UnknownProbe.TABLE.map { it.reportId })
        assertTrue(UnknownProbe.TABLE.none { it.reportId == UnknownProbe.NEVER_REPORT })
        assertTrue(UnknownProbe.TABLE.none { 0x0A12 in it.vids })
        assertEquals(2, UnknownProbe.MAX_ATTEMPTS)
        assertEquals(500, UnknownProbe.REPLY_TIMEOUT_MS)
    }

    @Test fun `WalkPlay and Moondrop 0x4B send exactly the VERSION read 80 0C 00`() {
        for (vid in listOf(0x3302, 0x35D8)) {
            val p = assertNotNull(plan(vid, walkPlayDescriptor))
            assertEquals(Family.WALKPLAY, p.family)
            assertEquals(64, p.wire.size)
            assertContentEquals(bytes("4b 80 0c 00") + ByteArray(60), p.wire)
            assertContentEquals(bytes("80 0c 00"), p.tx)
        }
    }

    @Test fun `KT Micro sends exactly the read of register 0x24`() {
        for (vid in listOf(0x31B2, 0x3302)) {
            val p = assertNotNull(plan(vid, ktDescriptor))
            assertEquals(Family.KT_MICRO, p.family)
            assertContentEquals(bytes("4b 24 00 00 00 52 00 03 00 00 00"), p.wire)
            assertContentEquals(bytes("24 00 00 00 52 00 03 00 00 00"), p.tx)
        }
    }

    @Test fun `FiiO sends exactly the slot GET 0x16 padded to the descriptor's size, for 63 and 65 data bytes`() {
        val head = intArrayOf(0xBB, 0x0B, 0x00, 0x00, 0x16, 0x00)
        val frame = head.map { it.toByte() } + crc8(head).toByte() + 0xEE.toByte()
        for (n in listOf(63, 65)) {
            val p = assertNotNull(plan(0x2972, fiioDescriptor(n)))
            assertEquals(Family.FIIO, p.family)
            assertEquals(1 + n, p.wire.size)
            assertContentEquals(byteArrayOf(7) + frame.toByteArray() + ByteArray(n - frame.size), p.wire)
            assertContentEquals(frame.toByteArray(), p.tx)
        }
    }

    @Test fun `Moondrop gen 1 sends exactly the preset read, CMD 5a FLAG 1, over the control pipe`() {
        val p = assertNotNull(plan(0x35D8, gen1Descriptor))
        assertEquals(Family.MOONDROP_GEN1, p.family)
        assertTrue(p.row.controlPipe)
        assertEquals(62, p.wire.size)
        assertContentEquals(bytes("01 00 0d 00 5a 01 00 23 2d b3 5a 00 00 00") + ByteArray(48), p.wire)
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
            val bad = p.wire.copyOf().also { it[index] = value.toByte() }
            assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, bad) }
        }
        refuse(0x3302, walkPlayDescriptor, 1, 0x01)   // WalkPlay / Moondrop write op
        refuse(0x3302, walkPlayDescriptor, 2, 0x09)   // another command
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
            for (id in listOf(0x54, 0x03, 0x02, 0x4C, 0x00)) {
                if (id == p.row.reportId) continue
                assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, p.wire.copyOf().also { it[0] = id.toByte() }) }
            }
            // and an extra byte after the padding
            assertFailsWith<IllegalArgumentException> { UnknownProbe.validate(p.row, p.wire.copyOf().also { it[it.size - 1] = 1 }) }
        }
    }

    @Test fun `the reply of each family is recognised and the report shows the bytes after the report id`() {
        val wp = assertNotNull(plan(0x3302, walkPlayDescriptor))
        val rx = bytes("4b 80 0c 00 30 2e 32") + ByteArray(57)
        assertTrue(wp.isReply(rx))
        assertFalse(wp.isReply(bytes("4b 80 0d 00") + ByteArray(60)))
        assertFalse(wp.isReply(bytes("03 80 0c 00") + ByteArray(60)))
        val out = UnknownProbe.Outcome(listOf(Hid(3, walkPlayDescriptor)), wp, rx)
        assertEquals("0.2", out.version)
        assertContentEquals(bytes("80 0c 00 30 2e 32"), out.rxData)
        assertTrue(out.answered)
        assertNull(UnknownProbe.Outcome(listOf(Hid(3, walkPlayDescriptor)), wp, null).version)
        assertEquals(0, UnknownProbe.Outcome(emptyList(), wp, null).rxData.size)
        val kt = assertNotNull(plan(0x31B2, ktDescriptor))
        assertTrue(kt.isReply(bytes("4b 24 00 00 00 52 00 03 00 00 00")))
        assertFalse(kt.isReply(bytes("4b 25 00 00 00 52 00 03 00 00 00")))
        val fiio = assertNotNull(plan(0x2972, fiioDescriptor(63)))
        assertTrue(fiio.isReply(bytes("07 bb 0b 00 00 16 02 00 00 ee") + ByteArray(54)))
        val g1 = assertNotNull(plan(0x35D8, gen1Descriptor))
        assertTrue(g1.isReply(bytes("01 00 0d 00 5a 81 00 23 2d b3") + ByteArray(52)))
        assertFalse(g1.isReply(bytes("01 00 0d 00 5a 01 00 23 2d b3") + ByteArray(52)))
    }

    @Test fun `a reply is capped at 64 bytes in the report`() {
        val wp = assertNotNull(plan(0x3302, walkPlayDescriptor))
        val out = UnknownProbe.Outcome(emptyList(), wp, ByteArray(64) { 0x4B.toByte().takeIf { _ -> it == 0 } ?: 0x11 })
        assertEquals(63, out.rxData.size)
        val longer = UnknownProbe.Outcome(emptyList(), wp, ByteArray(200) { if (it == 0) 0x4B else 0x11 })
        assertEquals(64, longer.rxData.size)
    }
}
