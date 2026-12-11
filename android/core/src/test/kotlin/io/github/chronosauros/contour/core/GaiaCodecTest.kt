package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The GAIA v1 framer and the RETRO NANO command codec, against the frames of the two recorded Bluetooth sessions (firmware 6.3 and 6.7, `src/test/resources/gaia/`: only the TX, RX and NOTE lines of the
 * BTProbe logs). No device, no Android API.
 */
class GaiaCodecTest {
    private val fw63 = GaiaFixtures.load("retro-nano-fw63-session.txt")
    private val fw67 = GaiaFixtures.load("retro-nano-fw67-session.txt")
    private val allTx = (fw63 + fw67).filter { it.kind == "TX" }.map { it.frame() }
    private val allRx = (fw63 + fw67).filter { it.kind == "RX" }

    private fun hex(f: GaiaFrame) = f.hex().replace(" ", "")

    // ---- framer ---------------------------------------------------------------------------------------------------------------------------

    @Test fun `every recorded frame survives a round trip through the framer`() {
        assertTrue(allRx.size > 100)
        for (e in allRx + (fw63 + fw67).filter { it.kind == "TX" }) assertEquals(e.text, hex(e.frame()))
    }

    @Test fun `the stream is cut anywhere and read in the same frames`() {
        val frames = allRx.map { it.frame() }
        val stream = frames.fold(ByteArray(0)) { a, f -> a + f.encode() }
        // one byte at a time
        val byByte = GaiaFramer().let { fr -> stream.flatMap { b -> fr.feed(byteArrayOf(b)) } }
        assertEquals(frames, byByte)
        // everything in one read
        assertEquals(frames, GaiaFramer().feed(stream))
        // random cuts, several seeds
        for (seed in 1..20) {
            val rnd = Random(seed)
            val fr = GaiaFramer()
            val out = ArrayList<GaiaFrame>()
            var at = 0
            while (at < stream.size) {
                val n = minOf(stream.size - at, 1 + rnd.nextInt(40))
                out += fr.feed(stream.copyOfRange(at, at + n))
                at += n
            }
            assertEquals(frames, out, "seed $seed")
            assertEquals(0, fr.pending)
            assertEquals(0, fr.discarded)
        }
    }

    @Test fun `an incomplete frame waits for the rest`() {
        val f = GaiaFixtures.bytes("ff01000b000a840300020100001e016a004700")
        val fr = GaiaFramer()
        assertEquals(emptyList(), fr.feed(f.copyOfRange(0, 5)))
        assertEquals(5, fr.pending)
        assertEquals(emptyList(), fr.feed(f.copyOfRange(5, f.size - 1)))
        val frames = fr.feed(f.copyOfRange(f.size - 1, f.size))
        assertEquals(1, frames.size)
        assertEquals(0, fr.pending)
        assertEquals(GaiaCodec.READ or GaiaFrame.REPLY_BIT, frames.single().command)
    }

    @Test fun `garbage before and between frames is skipped`() {
        val a = GaiaFixtures.bytes("ff010003000a8403000101")
        val b = GaiaFixtures.bytes("ff010003000a84030004a1")
        val fr = GaiaFramer()
        val stream = GaiaFixtures.bytes("00 13 ff 02 01") + a +
            GaiaFixtures.bytes("ff") + // a lone start byte straight in front of the next frame
            b +
            GaiaFixtures.bytes("ff 01 00 02 00 0b 84 03") + // a start with another vendor id: not this device's frame
            a
        val frames = fr.feed(stream)
        assertEquals(listOf(hex(GaiaFramer().feed(a).single()), hex(GaiaFramer().feed(b).single()), hex(GaiaFramer().feed(a).single())), frames.map { hex(it) })
        assertTrue(fr.discarded >= 5 + 1 + 8)
        assertEquals(0, fr.pending)
    }

    @Test fun `flags with a checksum byte are skipped over`() {
        val withChecksum = GaiaFixtures.bytes("ff010102000a84130002" + "5a")
        val plain = GaiaFixtures.bytes("ff010003000a8403000101")
        val frames = GaiaFramer().feed(withChecksum + plain)
        assertEquals(2, frames.size)
        assertEquals(GaiaCodec.WRITE or GaiaFrame.REPLY_BIT, frames[0].command)
        assertEquals(listOf(0, 2), frames[0].data.map { it.toInt() })
        assertEquals(GaiaCodec.READ or GaiaFrame.REPLY_BIT, frames[1].command)
    }

    @Test fun `frame limits`() {
        assertEquals(GaiaFrame.HEADER, GaiaFrame(0x0300).encode().size)
        assertFailsWith<IllegalArgumentException> { GaiaFrame(0x0300, ByteArray(256)) }
        assertFailsWith<IllegalArgumentException> { GaiaFrame(0x10000) }
        assertEquals(GaiaFrame(0x0403, byteArrayOf(1)), GaiaFrame(0x0403, byteArrayOf(1)))
    }

    // ---- builders -------------------------------------------------------------------------------------------------------------------------

    @Test fun `builders give the bytes of the recorded frames`() {
        assertEquals("ff010000000a0300", hex(GaiaCodec.apiVersionRequest()))
        assertEquals("ff010001000a040002", hex(GaiaCodec.versionRequest()))
        assertEquals("ff010001000a040301", hex(GaiaCodec.readEqSwitch()))
        assertEquals("ff010001000a040304", hex(GaiaCodec.readPreset()))
        assertEquals("ff010003000a0403020100", hex(GaiaCodec.readBand(1, 0)))
        assertEquals("ff010003000a0403020109", hex(GaiaCodec.readBand(1, 9)))
        assertEquals("ff010003000a0403020200", hex(GaiaCodec.readBand(2, 0)))
        assertEquals("ff010002000a04030801", hex(GaiaCodec.readPreamp(1)))
        assertEquals("ff010002000a04130100", hex(GaiaCodec.writeEqSwitch(false)))
        assertEquals("ff010002000a04130101", hex(GaiaCodec.writeEqSwitch(true)))
        assertEquals("ff010002000a041304a0", hex(GaiaCodec.writePreset(0xA0)))
        assertEquals("ff010002000a041304a2", hex(GaiaCodec.writePreset(0xA2)))
        // band 5 PEAK 1000 Hz +6.0 dB Q 2.00 on USER2 (fw 6.7 measured write), and its restore
        assertEquals("ff01000a000a0413020105003c03e800c800", hex(GaiaCodec.writeBand(GaiaBand(1, 5, 60, 1000, 200, 0))))
        assertEquals("ff01000a000a0413020105000003e8004700", hex(GaiaCodec.writeBand(GaiaBand(1, 5, 0, 1000, 71, 0))))
        // USER1 band 0 PEAK 150 Hz +4 dB Q 1.00; a negative gain and a shelf (USER2 band 1: -4.5 dB 64 Hz Q 2.58 HIGH_SHELF, fw 6.3 capture)
        assertEquals("ff01000a000a041302000000280096006400", hex(GaiaCodec.writeBand(GaiaBand(0, 0, 40, 150, 100, 0))))
        assertEquals("ff01000a000a0413020101ffd30040010202", hex(GaiaCodec.writeBand(GaiaBand(1, 1, -45, 64, 258, 2))))
        assertEquals("ff010004000a04130802ffe2", hex(GaiaCodec.writePreamp(2, -30)))
        assertEquals("ff010004000a04130801ffed", hex(GaiaCodec.writePreamp(1, -19)))
    }

    private fun i16(f: GaiaFrame, i: Int) = (f.u(i) shl 8 or f.u(i + 1)).toShort().toInt()
    private fun u16(f: GaiaFrame, i: Int) = f.u(i) shl 8 or f.u(i + 1)

    /** The frame a request of the log is, rebuilt from its fields by the builders. */
    private fun rebuild(f: GaiaFrame): GaiaFrame = when (f.command) {
        GaiaCodec.GET_API_VERSION -> GaiaCodec.apiVersionRequest()
        GaiaCodec.VERSION -> GaiaCodec.versionRequest()
        GaiaCodec.READ -> when (f.u(0)) {
            GaiaCodec.SUB_EQ_SWITCH -> GaiaCodec.readEqSwitch()
            GaiaCodec.SUB_PRESET -> GaiaCodec.readPreset()
            GaiaCodec.SUB_BAND -> GaiaCodec.readBand(f.u(1), f.u(2))
            GaiaCodec.SUB_PREAMP -> GaiaCodec.readPreamp(f.u(1))
            else -> error("unexpected read ${f.hex()}")
        }
        GaiaCodec.WRITE -> when (f.u(0)) {
            GaiaCodec.SUB_EQ_SWITCH -> GaiaCodec.writeEqSwitch(f.u(1) == 1)
            GaiaCodec.SUB_PRESET -> GaiaCodec.writePreset(f.u(1))
            GaiaCodec.SUB_BAND -> GaiaCodec.writeBand(GaiaBand(f.u(1), f.u(2), i16(f, 3), u16(f, 5), u16(f, 7), f.u(9)))
            GaiaCodec.SUB_PREAMP -> GaiaCodec.writePreamp(f.u(1), i16(f, 2))
            else -> error("unexpected write ${f.hex()}")
        }
        else -> error("unexpected request ${f.hex()}")
    }

    @Test fun `every request of both recordings is rebuilt byte for byte and passes the whitelist`() {
        assertTrue(allTx.size > 80)
        for (f in allTx) {
            GaiaCodec.check(f)
            assertEquals(f, rebuild(f), f.hex())
        }
    }

    // ---- whitelist ------------------------------------------------------------------------------------------------------------------------

    @Test fun `the whitelist refuses everything that is not listed`() {
        fun refused(f: GaiaFrame) = assertFailsWith<GaiaRefusedException>(f.hex()) { GaiaCodec.check(f) }
        fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        // stock GAIA 0x02xx (0x0202 is a reset), whatever follows
        refused(GaiaFrame(0x0202)); refused(GaiaFrame(0x0200)); refused(GaiaFrame(0x0201, b(1))); refused(GaiaFrame(0x0210, b(0)))
        // other groups and the name commands
        refused(GaiaFrame(0x0411, b(3))); refused(GaiaFrame(0x0411, b(4))); refused(GaiaFrame(0x0418, b(1, 0x41)))
        refused(GaiaFrame(0x0408, b(1))); refused(GaiaFrame(0x0306)); refused(GaiaFrame(0x0000)); refused(GaiaFrame(0x8403, b(0, 1, 1)))
        // write subcommands that are not 01, 02, 04 and 08, read subcommands likewise
        refused(GaiaFrame(GaiaCodec.WRITE, b(0x09, 1))); refused(GaiaFrame(GaiaCodec.WRITE, b(0x0B, 0))); refused(GaiaFrame(GaiaCodec.WRITE, b(0x03, 0)))
        refused(GaiaFrame(GaiaCodec.READ, b(0x0B, 0))); refused(GaiaFrame(GaiaCodec.READ, b(0x09))); refused(GaiaFrame(GaiaCodec.READ, b(0x03)))
        refused(GaiaFrame(GaiaCodec.READ)); refused(GaiaFrame(GaiaCodec.WRITE))
        // preset ids: only USER1-3 can be selected, factory voicings and everything else not
        refused(GaiaCodec.writePreset(0x00)); refused(GaiaCodec.writePreset(0x0A)); refused(GaiaCodec.writePreset(0xA3)); refused(GaiaCodec.writePreset(0x9F)); refused(GaiaCodec.writePreset(0xFF))
        // slot bytes 0..2 only, bands 0..9 only
        refused(GaiaCodec.readBand(3, 0)); refused(GaiaCodec.readBand(0, 10)); refused(GaiaCodec.readPreamp(3)); refused(GaiaCodec.readBand(255, 0))
        refused(GaiaCodec.writeBand(GaiaBand(3, 0, 0, 100, 71, 0))); refused(GaiaCodec.writeBand(GaiaBand(0, 10, 0, 100, 71, 0))); refused(GaiaCodec.writePreamp(3, 0))
        // EQ switch values, lengths, wrong data on the stock commands, another vendor
        refused(GaiaFrame(GaiaCodec.WRITE, b(1, 2))); refused(GaiaFrame(GaiaCodec.WRITE, b(1))); refused(GaiaFrame(GaiaCodec.READ, b(1, 0)))
        refused(GaiaFrame(GaiaCodec.WRITE, b(2, 0, 0, 0, 0))); refused(GaiaFrame(GaiaCodec.WRITE, b(8, 0, 0))); refused(GaiaFrame(GaiaCodec.READ, b(2, 0)))
        refused(GaiaFrame(GaiaCodec.GET_API_VERSION, b(0))); refused(GaiaFrame(GaiaCodec.VERSION, b(3))); refused(GaiaFrame(GaiaCodec.VERSION))
        refused(GaiaFrame(GaiaCodec.READ, b(1), vendor = 0x000B))
        // and what is listed passes
        for (ok in listOf(GaiaCodec.apiVersionRequest(), GaiaCodec.versionRequest(), GaiaCodec.readEqSwitch(), GaiaCodec.writeEqSwitch(true), GaiaCodec.readPreset(), GaiaCodec.writePreset(0xA1),
            GaiaCodec.readBand(2, 9), GaiaCodec.writeBand(GaiaBand(2, 9, -120, 20000, 800, 5)), GaiaCodec.readPreamp(0), GaiaCodec.writePreamp(0, 120))) GaiaCodec.check(ok)
    }

    // ---- replies --------------------------------------------------------------------------------------------------------------------------

    private fun reply(hex: String) = GaiaCodec.parse(GaiaFixtures.bytes(hex).let { GaiaFramer().feed(it).single() })

    @Test fun `recorded replies are read`() {
        assertEquals(GaiaReply.ApiVersion(listOf(1, 2, 5)), reply("ff010004000a830000010205"))
        assertEquals(GaiaReply.Version(6, 7), reply("ff010004000a840000020607"))
        assertEquals(GaiaReply.Version(6, 3), reply("ff010004000a840000020603"))
        assertEquals(GaiaReply.EqSwitch(true), reply("ff010003000a8403000101"))
        assertEquals(GaiaReply.EqSwitch(false), reply("ff010003000a8403000100"))
        assertEquals(GaiaReply.Preset(0xA1), reply("ff010003000a84030004a1"))
        assertEquals(GaiaReply.Preset(0x00), reply("ff010003000a8403000400"))
        // band 1 of USER2 on fw 6.3: -4.5 dB, 64 Hz, Q 2.58, HIGH_SHELF
        assertEquals(GaiaReply.Band(GaiaBand(1, 1, -45, 64, 258, 2)), reply("ff01000b000a840300020101ffd30040010202"))
        assertEquals(GaiaReply.Band(GaiaBand(1, 0, 30, 362, 71, 0)), reply("ff01000b000a840300020100001e016a004700"))
        assertEquals(GaiaReply.Preamp(1, -19), reply("ff010005000a8403000801ffed"))
        assertEquals(GaiaReply.Preamp(2, -3), reply("ff010005000a8403000802fffd"))
        assertEquals(GaiaReply.WriteAck(2), reply("ff010002000a84130002"))
        assertEquals(GaiaReply.WriteAck(1), reply("ff010002000a84130001"))
        assertEquals(GaiaReply.WriteAck(4), reply("ff010002000a84130004"))
    }

    @Test fun `the frames the unit sends on its own are no replies`() {
        // band frames without the type byte and preamp frames without the slot byte (fw 6.3 and 6.7, after a USB change)
        assertNull(reply("ff01000a000a840300020100000000200047"))
        assertNull(reply("ff010004000a840300080000"))
        assertNull(reply("ff010004000a84030008fff6"))
        // a request is no reply, another command is none
        assertNull(reply("ff010001000a040301"))
        assertNull(reply("ff010003000a8503000101"))
        assertNull(reply("ff010003000a8403000901"))
    }

    @Test fun `a status other than 0 is a rejection with the subcommand`() {
        assertEquals(GaiaReply.Rejected(GaiaCodec.READ, 1, 2), reply("ff010002000a84030102"))
        assertEquals(GaiaReply.Rejected(GaiaCodec.WRITE, 3, 8), reply("ff010002000a84130308"))
        assertEquals(GaiaReply.Rejected(GaiaCodec.GET_API_VERSION, 1, null), reply("ff010001000a830001"))
    }

    @Test fun `every reply of both recordings is a reply or a frame the unit sent on its own`() {
        var replies = 0
        var unsolicited = 0
        for (e in allRx) {
            val f = e.frame()
            if (GaiaCodec.parse(f) != null) replies++ else {
                unsolicited++
                // the only frames that give no reply are the band frames of 10 data bytes and the preamp frames of 4
                assertTrue(f.command == 0x8403 && ((f.u(1) == GaiaCodec.SUB_BAND && f.data.size == 10) || (f.u(1) == GaiaCodec.SUB_PREAMP && f.data.size == 4)), f.hex())
            }
        }
        assertTrue(replies > 100 && unsolicited > 30, "replies $replies, unsolicited $unsolicited")
    }
}
