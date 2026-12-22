package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The DAC probe (round 2): the allow-list, the report lines, and the FiiO layer on a fake port. Nothing here can write. */
class DacProbeTest {
    private fun u(b: Byte) = b.toInt() and 255

    @Test fun `the FiiO command list is the amended one and holds none of the forbidden commands`() {
        assertEquals(
            listOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x12, 0x1D, 0x1E, 0x20, 0x22, 0x32, 0x33, 0x34),
            ProbePlan.FIIO_COMMANDS,
        )
        assertEquals(listOf(0x00, 0x19, 0x1A, 0x1B, 0x1C, 0x21, 0x30, 0x4F), ProbePlan.FIIO_FORBIDDEN.sorted())
        assertTrue(ProbePlan.FIIO_COMMANDS.none { it in ProbePlan.FIIO_FORBIDDEN })
        assertEquals(ProbePlan.FIIO_COMMANDS.size + 2, ProbePlan.FIIO_SEQUENCE.size)
        assertEquals(0x16, ProbePlan.FIIO_SEQUENCE.first()); assertEquals(0x16, ProbePlan.FIIO_SEQUENCE.last())
        val codec = FiioCodec(requireNotNull(TestDac.TINY_A.fiio))
        for (bad in ProbePlan.FIIO_FORBIDDEN + 0x15 + 0x17 + 0x18 + 0x40) assertFailsWith<IllegalArgumentException>("0x%02x".format(bad)) { ProbePlan.fiioFrame(codec, bad) }
        for (cmd in ProbePlan.FIIO_SEQUENCE) {
            val f = ProbePlan.fiioFrame(codec, cmd)
            assertEquals(FiioEffect.READ_ONLY, f.effect)
            assertEquals(listOf(0xBB, 0x0B), f.bytes.take(2))
            assertEquals(cmd, f.bytes[4]); assertEquals(0, f.bytes[5]); assertEquals(0xEE, f.bytes.last())
        }
    }

    @Test fun `the WalkPlay reads are 4B 80 cmd 00 and only the listed commands`() {
        assertEquals(listOf(0x11, 0x16, 0x19, 0x1B, 0x1D, 0x02), ProbePlan.WALKPLAY_COMMANDS)
        for (cmd in ProbePlan.WALKPLAY_COMMANDS) {
            val r = ProbePlan.walkPlayRead(cmd)
            assertEquals(64, r.size)
            assertEquals(listOf(0x4B, 0x80, cmd, 0x00), r.take(4).map(::u))
            assertTrue(r.drop(4).all { it == 0.toByte() })
        }
        assertFailsWith<IllegalArgumentException> { ProbePlan.walkPlayRead(0x03) }
        assertFailsWith<IllegalArgumentException> { ProbePlan.walkPlayRead(0x01) } // a write opcode is never built
    }

    @Test fun `the pause between GETs is FiiO's own per model and the K13 R2R has no FiiO frame layer`() {
        assertEquals(50, ProbePlan.fiioGapMs(requireNotNull(TestDac.TINY_A.fiio)))
        assertEquals(100, ProbePlan.fiioGapMs(requireNotNull(TestDac.MELODY.fiio)))
        assertEquals(200, ProbePlan.fiioGapMs(requireNotNull(TestDac.KA15.fiio)))
        assertEquals(null, ProbePlan.fiioGapMs(requireNotNull(TestDac.K13.fiio)))
    }

    @Test fun `the report writes TX then RX, no reply or err lines and ends with done answered over sent`() {
        val lines = ArrayList<String>()
        var now = 1000L
        val r = ProbeReport("tinya r2/x", "SNOWSKY TINY A", lines::add) { now }
        assertEquals("tinya_r2_x", r.label)
        r.tx("fiio", "0x02", "bb 0b"); r.rx("fiio", "0x02", "bb 0b 00")
        r.tx("fiio", "0x03", "bb 0c"); r.noReply("fiio", "0x03")
        r.tx("uac", "FU10-ch1-vol-cur", "a1 81"); r.error("uac", "FU10-ch1-vol-cur", "controlTransfer returned -1")
        now = 1450
        r.done()
        assertEquals(
            listOf(
                "PROBE tinya_r2_x SNOWSKY-TINY-A fiio 0x02 TX bb 0b",
                "PROBE tinya_r2_x SNOWSKY-TINY-A fiio 0x02 RX bb 0b 00",
                "PROBE tinya_r2_x SNOWSKY-TINY-A fiio 0x03 TX bb 0c",
                "PROBE tinya_r2_x SNOWSKY-TINY-A fiio 0x03 no reply",
                "PROBE tinya_r2_x SNOWSKY-TINY-A uac FU10-ch1-vol-cur TX a1 81",
                "PROBE tinya_r2_x SNOWSKY-TINY-A uac FU10-ch1-vol-cur err controlTransfer returned -1",
                "PROBE tinya_r2_x summary fiio 1/2",
                "PROBE tinya_r2_x summary uac 0/1",
                "PROBE tinya_r2_x done 1/3 450",
            ),
            lines,
        )
    }

    /** A Tiny A that answers a few commands, stays silent on the rest, and shows byte 6 of the last reply in its (stale) slot register. Any write fails the test. */
    private class FakePort(val answers: Map<Int, List<Int>>) : NativePort {
        override val deviceKey = "fake"
        val sent = ArrayList<ByteArray>()
        val pauses = ArrayList<Long>()
        private var stale = 7
        override fun guard() {}
        override fun pause(ms: Long) { pauses += ms }
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) = error("a probe must not write")
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            sent += payload
            val cmd = payload[4].toInt() and 255
            val data = if (cmd == 0x16) listOf(stale) else answers[cmd] ?: throw java.io.IOException("Native request timed out or returned invalid state; Tiny A active slot unknown")
            val r = (listOf(0xBB, 0x0B, 0, 0, cmd, data.size) + data + listOf(0, 0xEE)).map { it.toByte() }.toByteArray().copyOf(63)
            require(matches(r))
            stale = data.first()
            return r
        }
    }

    @Test fun `probeFiio sends the slot, the 24 GETs and the slot again, paced, reads only, and logs a silent command as no reply`() {
        val port = FakePort(mapOf(0x02 to listOf(60), 0x07 to listOf(0, 0), 0x0C to listOf(0), 0x12 to listOf(0), 0x06 to listOf(1), 0x20 to listOf(1)))
        val lines = ArrayList<String>()
        val report = ProbeReport("t", "SNOWSKY TINY A", lines::add)
        NativeSession(TestDac.TINY_A, port).probeFiio(report, 50)
        assertEquals(ProbePlan.FIIO_SEQUENCE, port.sent.map { it[4].toInt() and 255 })
        assertEquals(26, port.sent.size)
        assertTrue(port.sent.all { (it[0].toInt() and 255) == 0xBB && (it[1].toInt() and 255) == 0x0B && it[5] == 0.toByte() })
        assertEquals(List(25) { 50L }, port.pauses)
        assertEquals(26, report.sent); assertEquals(8, report.answered) // slot x2 + six answers
        assertTrue(lines.any { it.startsWith("PROBE t SNOWSKY-TINY-A fiio 0x0c RX bb 0b 00 00 0c 01 00 00 ee") })
        assertEquals(18, lines.count { it.endsWith("no reply") })
        assertTrue(lines.any { it == "PROBE t SNOWSKY-TINY-A fiio slot before 7" })
        assertTrue(lines.any { it.startsWith("PROBE t SNOWSKY-TINY-A fiio slot after 1") }) // the stale register shows the last reply: noted, not an error
    }
}
