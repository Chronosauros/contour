package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.GaiaFixtures.Ev
import io.github.chronosauros.contour.core.native.*
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [FiioGaiaSession] on the SnowSky RETRO NANO record: replays of the two recorded Bluetooth sessions (firmware 6.3 and 6.7, `src/test/resources/gaia/`, RX frames fed in the recorded order, late replies and
 * the frames the unit sent on its own included) and a stateful fake unit that answers in the recorded formats. No device, no Android API.
 */
class FiioGaiaSessionTest {
    private val fw63 = GaiaFixtures.load("retro-nano-fw63-session.txt")
    private val fw67 = GaiaFixtures.load("retro-nano-fw67-session.txt")
    private val target = DeviceTarget.RETRO_NANO_BT
    private val config = requireNotNull(target.fiio)
    private val codec = FiioCodec(config)

    private fun session(port: GaiaPort) = FiioGaiaSession(target, port)
    private fun flatRegs() = GaiaFakeUnit.FLAT_FREQ.mapIndexed { n, f -> FiioRegisters(n, f, 0, 71, 0) }
    private fun flatProfile() = Profile("flat", "Flat", bands = GaiaFakeUnit.FLAT_FREQ.mapIndexed { n, f -> Band("b$n", FilterType.PEAK, f.toDouble(), 0.0, 0.71) }, preampDb = 0.0, createdAt = 0, updatedAt = 0)
    private fun richProfile() = Profile("rich", "Rich", createdAt = 0, updatedAt = 0, preampDb = -3.5, bands = listOf(
        Band("1", FilterType.PEAK, 100.0, 3.0, 1.0),
        Band("2", FilterType.HIGH_SHELF, 8000.0, -4.5, 2.0),
        Band("3", FilterType.LOW_SHELF, 80.0, 2.0, 0.7),
        Band("4", FilterType.LOW_PASS, 12000.0, 0.0, 0.71),
        Band("5", FilterType.HIGH_PASS, 30.0, 0.0, 0.71),
        Band("6", FilterType.PEAK, 1000.0, 6.0, 2.0, enabled = false),
    ))
    /** What the USB path plans for [profile] in [slot]: the registers the unit must end up with. */
    private fun planned(profile: Profile, slot: Int): FiioSnapshot =
        codec.planOnExplicitSend(profile.copy(bands = codec.padToDeviceCount(profile.bands), preampDb = profile.effectivePreampDb(config.shelfForm)), slot, true).expected

    private val NativeWriteResult.raw: FiioSnapshot? get() = (readback as? NativeState.Fiio)?.raw
    private fun unitRegs(u: GaiaFakeUnit, ss: Int) = u.bands[ss].mapIndexed { n, r -> FiioRegisters(n, r.freq, r.gain, r.q, r.type) }
    private fun assertReads(u: GaiaFakeUnit) = u.sent.forEach { assertEquals(GaiaCodec.READ, it.command, it.hex()) }

    // ---- reads replayed from the recordings -----------------------------------------------------------------------------------------------

    @Test fun `the first read of firmware 6_3 is replayed`() {
        val port = GaiaReplayPort(GaiaFixtures.between(fw63, "read state", "after USB restore"))
        val state = session(port).read()
        assertEquals(0, port.unconsumedTx)
        assertEquals(11, port.unreleasedRx, "the frames the unit sent on its own after the read are still waiting")
        val raw = state.raw
        assertEquals(config.productName, raw.productName)
        assertEquals(161, raw.activeSlot)
        assertEquals(10, raw.count)
        assertEquals(-19, raw.preampTenths)
        assertEquals(FiioRegisters(0, 362, 30, 71, 0), raw.bands[0])
        assertEquals(FiioRegisters(1, 64, -45, 258, 2), raw.bands[1])
        assertEquals(FiioRegisters(2, 125, 0, 71, 0), raw.bands[2])
        assertEquals(FiioRegisters(9, 16000, 0, 71, 0), raw.bands[9])
        assertEquals(-1.9, state.preamp)
    }

    @Test fun `the late replies of the pipelined read of firmware 6_7 are replayed`() {
        // in this log every reply comes after the next request was sent
        val events = GaiaFixtures.between(fw67, "final state B=1")
        val firstRx = events.indexOfFirst { it.kind == "RX" }
        val secondTx = events.indexOfFirst { it.kind == "TX" }.let { first -> events.drop(first + 1).indexOfFirst { it.kind == "TX" } + first + 1 }
        assertTrue(secondTx < firstRx, "the fixture must really have a reply after the next request")
        val port = GaiaReplayPort(events)
        val state = session(port).read()
        assertEquals(0, port.unconsumedTx)
        assertEquals(0, port.unreleasedRx)
        assertEquals(FiioSnapshot(config.productName, 161, 10, 0, flatRegs()), state.raw)
    }

    @Test fun `the frames the unit sent on its own between the replies are ignored and logged`() {
        val burst = GaiaFixtures.rx(GaiaFixtures.between(fw67, "RESTORE: USER2", "EQ switch off")).filter { GaiaCodec.parse(it.frame()) == null }
        assertTrue(burst.size >= 20, "band frames without a type byte and preamp frames without a slot byte")
        val port = GaiaReplayPort(burst + GaiaFixtures.between(fw67, "final state B=1"))
        val state = session(port).read()
        assertEquals(FiioSnapshot(config.productName, 161, 10, 0, flatRegs()), state.raw)
        assertEquals(0, port.unconsumedTx)
        assertEquals(0, port.unreleasedRx)
        assertTrue(port.logs.count { "ignored" in it } >= burst.size, "every frame that was not the reply is logged")
    }

    @Test fun `a recorded read with the EQ off is Close EQ`() {
        val port = GaiaReplayPort(GaiaFixtures.between(fw67, "eq read after USB", "EQ switch on"))
        val state = session(port).read()
        assertEquals(0, port.unconsumedTx)
        assertEquals(2, port.sent.size, "the EQ switch and the preset, no bands")
        // what the USB read of Close EQ gives: the bypass slot of the record, preamp register 0, ten inactive zero records
        assertEquals(FiioSnapshot(config.productName, 11, 10, 0, List(10) { FiioRegisters(it, 0, 0, 0, 0) }), state.raw)
        assertEquals(requireNotNull(config.bypassSlot), state.slot)
    }

    // ---- reads from the fake unit ---------------------------------------------------------------------------------------------------------

    @Test fun `a USER preset reads its slot in USB numbering`() {
        for ((preset, slot, ss) in listOf(Triple(0xA0, 160, 0), Triple(0xA1, 161, 1), Triple(0xA2, 162, 2))) {
            val u = GaiaFakeUnit().also { it.preset = preset }
            u.bands[ss][4] = GaiaReg(-35, 777, 150, 1)
            u.preamp[ss] = -20
            val state = session(u).read()
            assertEquals(slot, state.slot)
            assertEquals(unitRegs(u, ss), state.raw.bands)
            assertEquals(-20, state.raw.preampTenths)
            assertEquals(-2.0, state.preamp)
            assertEquals(listOf("04 03 01", "04 03 04") + (0 until 10).map { "04 03 02 %02x %02x".format(ss, it) } + "04 03 08 %02x".format(ss), u.sent.map { f -> hexOf(f.data).let { "%02x %02x".format(f.command shr 8, f.command and 255) + " " + it } })
            assertReads(u)
        }
    }

    @Test fun `a factory voicing reads as its stock slot without bands`() {
        for (id in listOf(0x00, 0x01, 0x06, 0x08, 0x09, 0x0A, 0x07)) {
            val u = GaiaFakeUnit().also { it.preset = id }
            val state = session(u).read()
            assertEquals(id, state.slot, "the preset id is the stock slot number")
            assertEquals(FiioSnapshot(config.productName, id, 10, 0, List(10) { FiioRegisters(it, 0, 0, 0, 0) }), state.raw)
            assertEquals(2, u.sent.size, "no band is read for a factory voicing")
            assertFailsWith<IllegalArgumentException> { state.importExact() }
        }
        assertFailsWith<GaiaProtocolException> { session(GaiaFakeUnit().also { it.preset = 0xA5 }).read() }
        assertFailsWith<GaiaProtocolException> { session(GaiaFakeUnit().also { it.preset = 0x0B }).read() }
    }

    @Test fun `with the EQ off the state is Close EQ whatever preset the unit still names`() {
        for (preset in listOf(0xA1, 0x00)) {
            val u = GaiaFakeUnit().also { it.eqOn = false; it.preset = preset }
            u.bands[1][0] = GaiaReg(50, 500, 100, 0)
            val state = session(u).read()
            assertEquals(11, state.slot)
            assertEquals(List(10) { FiioRegisters(it, 0, 0, 0, 0) }, state.raw.bands)
            assertEquals(2, u.sent.size)
        }
        assertEquals(GaiaActive(false, 0xA1), session(GaiaFakeUnit().also { it.eqOn = false }).readActive())
    }

    @Test fun `readSlot reads a USER slot without selecting it`() {
        val u = GaiaFakeUnit()
        u.preset = 0xA1
        u.bands[0][0] = GaiaReg(40, 150, 100, 0); u.bands[0][9] = GaiaReg(-100, 20000, 800, 0); u.preamp[0] = -10
        u.bands[2][3] = GaiaReg(-30, 200, 141, 0); u.preamp[2] = -30
        val s = session(u)
        val a = s.readSlot(160)
        assertEquals(160, a.slot)
        assertEquals(unitRegs(u, 0), a.raw.bands)
        assertEquals(-10, a.raw.preampTenths)
        assertEquals(162, s.readSlot(162).slot)
        assertEquals(unitRegs(u, 2), s.readSlot(162).raw.bands)
        assertEquals(-30, s.readSlot(162).raw.preampTenths)
        assertEquals(0xA1, u.preset, "the active preset is untouched")
        assertTrue(u.sent.all { it.command == GaiaCodec.READ && it.u(0) in listOf(GaiaCodec.SUB_BAND, GaiaCodec.SUB_PREAMP) }, "no preset or EQ switch frame, no write")
        assertTrue(u.sent.all { it.u(1) in listOf(0, 2) }, "only the slot bytes of USER1 and USER3")
        // a state with every band on the slot imports back to the profile that wrote it
        val imported = s.readSlot(160).importExact()
        assertEquals(10, imported.bands.size)
    }

    @Test fun `selectSlot selects the preset and turns the EQ on when it was off`() {
        val u = GaiaFakeUnit()
        assertEquals(162, session(u).selectSlot(162))
        assertEquals(0xA2, u.preset)
        assertEquals(listOf("r1", "w4", "r1", "r4"), u.sent.map { f -> if (f.command == GaiaCodec.WRITE) "w${f.u(0)}" else "r${f.u(0)}" })
        val off = GaiaFakeUnit().also { it.eqOn = false; it.preset = 0xA2 }
        assertEquals(160, session(off).selectSlot(160))
        assertTrue(off.eqOn)
        assertEquals(listOf("r1", "w4", "w1", "r1", "r4"), off.sent.map { f -> if (f.command == GaiaCodec.WRITE) "w${f.u(0)}" else "r${f.u(0)}" })
        // a select that does not turn the EQ on is reported as the bypass slot
        val stuck = GaiaFakeUnit().also { it.eqOn = false }
        stuck.afterWrite = { f -> if (f.command == GaiaCodec.WRITE && f.u(0) == GaiaCodec.SUB_EQ_SWITCH) stuck.eqOn = false }
        assertEquals(11, session(stuck).selectSlot(161))
        for (slot in listOf(11, 0, 163)) {
            val none = GaiaFakeUnit()
            assertFailsWith<IllegalArgumentException> { session(none).selectSlot(slot) }
            assertEquals(0, none.sent.size)
        }
    }

    @Test fun `readSlot refuses a slot that is not a USER slot before anything is sent`() {
        for (slot in listOf(11, 0, 8, 159, 163, 240, -1)) {
            val u = GaiaFakeUnit()
            assertFailsWith<IllegalArgumentException>("slot $slot") { session(u).readSlot(slot) }
            assertEquals(0, u.sent.size)
        }
    }

    @Test fun `replies are matched on command, subcommand, slot byte and band index`() {
        val u = GaiaFakeUnit()
        u.bands[1][3] = GaiaReg(10, 333, 100, 0)
        u.bands[0][3] = GaiaReg(99, 444, 200, 2)
        u.bands[1][4] = GaiaReg(77, 555, 300, 0)
        u.preamp[1] = -5; u.preamp[0] = 12
        // ahead of every reply the unit sends frames of the same shape that belong to other requests, and frames that are no reply at all
        u.beforeReply = { req ->
            fun frame(vararg v: Int) = GaiaFrame(0x8403, ByteArray(v.size) { v[it].toByte() })
            listOf(
                frame(0, 4, 0xA2), frame(0, 1, 0),                                  // preset and EQ switch that are not asked for
                frame(0, 2, 0, 3, 0, 99, 1, 188, 0, 200, 2),                         // another slot, same band
                frame(0, 2, 1, 4, 0, 77, 2, 43, 1, 44, 0),                           // same slot, another band
                frame(0, 2, 1, 3, 0, 99, 1, 188, 0, 200),                            // no type byte
                frame(0, 8, 0, 0, 12), frame(0, 8, 2, 0, 1), frame(0, 8, 0xFF, 0),   // preamp of another slot, and without a slot byte
                GaiaFrame(0x8413, byteArrayOf(0, 2)),                                // a write ack nobody is waiting for
            ).takeIf { req.command == GaiaCodec.READ && req.u(0) in listOf(GaiaCodec.SUB_BAND, GaiaCodec.SUB_PREAMP) }.orEmpty()
        }
        val state = session(u).read()
        assertEquals(unitRegs(u, 1), state.raw.bands)
        assertEquals(-5, state.raw.preampTenths)
        assertTrue(u.logs.count { "ignored" in it } >= 10 * 7)
    }

    @Test fun `split and coalesced reads give the same state`() {
        val whole = GaiaFakeUnit()
        whole.bands[1][2] = GaiaReg(-45, 64, 258, 2)
        val expected = session(whole).read().raw
        for (chunker in listOf<(ByteArray) -> List<ByteArray>>(
            { b -> b.map { byteArrayOf(it) } },                                      // one byte per read
            { b -> b.toList().chunked(3).map { it.toByteArray() } },                 // cuts inside the frames
            { b -> listOf(b + b.copyOf(0)) },
        )) {
            val u = GaiaFakeUnit()
            u.bands[1][2] = GaiaReg(-45, 64, 258, 2)
            u.chunker = chunker
            u.beforeReply = { listOf(GaiaFrame(0x8403, byteArrayOf(0, 4, 0xA1.toByte())), GaiaFrame(0x8403, byteArrayOf(0, 1, 1)), GaiaFrame(0x8403, byteArrayOf(0, 8, 0, 0))) }
            assertEquals(expected, session(u).read().raw)
        }
    }

    @Test fun `a read that gets no reply is asked again and then times out`() {
        // first answer missing: the same request is repeated and answered
        var skipped = false
        val u = GaiaFakeUnit()
        u.silent = { f -> (f.command == GaiaCodec.READ && f.u(0) == GaiaCodec.SUB_BAND && f.u(2) == 3 && !skipped).also { if (it) skipped = true } }
        assertEquals(161, session(u).read().slot)
        assertEquals(2, u.sent.count { it.command == GaiaCodec.READ && it.u(0) == GaiaCodec.SUB_BAND && it.u(2) == 3 })
        assertTrue(u.pauses.isNotEmpty())
        // never answered: three attempts, then the timeout the USB session's code already knows
        val dead = GaiaFakeUnit()
        dead.silent = { f -> f.command == GaiaCodec.READ && f.u(0) == GaiaCodec.SUB_PREAMP }
        val e = assertFailsWith<GaiaTimeoutException> { session(dead).read() }
        assertTrue(e.message.orEmpty().startsWith("Native request timed out"), e.message)
        assertTrue(e is java.io.IOException)
        assertEquals(3, dead.sent.count { it.command == GaiaCodec.READ && it.u(0) == GaiaCodec.SUB_PREAMP })
    }

    @Test fun `a rejected read is an error`() {
        val u = GaiaFakeUnit()
        u.status = { f -> if (f.command == GaiaCodec.READ && f.u(0) == GaiaCodec.SUB_PREAMP) 1 else 0 }
        val e = assertFailsWith<GaiaStatusException> { session(u).read() }
        assertEquals(1, e.status)
    }

    // ---- writes replayed from the recording ------------------------------------------------------------------------------------------------

    @Test fun `a write of the flat profile to USER2 replays the recorded frames`() {
        val recorded = GaiaFixtures.rx(GaiaFixtures.between(fw67, "final state B=1")) // eq, preset, ten bands, preamp
        assertEquals(13, recorded.size)
        val ack = "ff010002000a84130002"
        val events = ArrayList<Ev>()
        fun tx(h: String) = events.add(Ev("TX", h))
        fun rx(h: String) = events.add(Ev("RX", h))
        tx("ff010001000a040301"); rx(recorded[0].text)
        GaiaFakeUnit.FLAT_FREQ.forEachIndexed { n, f -> tx("ff01000a000a04130201%02x0000%04x004700".format(n, f)); rx(ack) }
        tx("ff010004000a041308010000"); rx("ff010002000a84130008")
        tx("ff010002000a041304a1"); rx("ff010002000a84130004")
        // the read-back: EQ switch, preset, ten bands and the preamp, replies as recorded
        tx("ff010001000a040301"); rx(recorded[0].text)
        tx("ff010001000a040304"); rx(recorded[1].text)
        GaiaFakeUnit.FLAT_FREQ.indices.forEach { n -> tx("ff010003000a04030201%02x".format(n)); rx(recorded[2 + n].text) }
        tx("ff010002000a04030801"); rx(recorded[12].text)
        val port = GaiaReplayPort(events)
        val result = session(port).write(flatProfile(), explicitHold = true, targetSlot = 161)
        assertEquals(0, port.unconsumedTx)
        assertEquals(0, port.unreleasedRx)
        assertTrue(result.verified, result.reason)
        assertEquals(null, result.reason)
        assertEquals(FiioSnapshot(config.productName, 161, 10, 0, flatRegs()), result.raw)
        assertTrue(300L in port.pauses, "the unit settles after the select before it is read back")
    }

    // ---- writes against the fake unit ---------------------------------------------------------------------------------------------------------

    @Test fun `the write sends the registers the USB path plans for the same profile`() {
        val u = GaiaFakeUnit()
        val result = session(u).write(richProfile(), explicitHold = true, targetSlot = 161)
        assertTrue(result.verified, result.reason)
        val plan = planned(richProfile(), 161)
        assertEquals(plan.bands, unitRegs(u, 1))
        assertEquals(plan.preampTenths, u.preamp[1])
        // the numbers themselves: gains rounded down to 0.1 dB, the type bytes of the record, the GAIA preamp in tenths (-3.5 -> -35), the tail padded with neutral peaks
        assertEquals(listOf(GaiaReg(30, 100, 100, 0), GaiaReg(-45, 8000, 200, 2), GaiaReg(20, 80, 70, 1), GaiaReg(0, 12000, 71, 4), GaiaReg(0, 30, 71, 5), GaiaReg(0, 1000, 200, 0)) + List(4) { GaiaReg(0, 100, 100, 0) }, u.bands[1].toList())
        assertEquals(-35, u.preamp[1])
        // the other slots are untouched, the unit plays USER2 with the EQ on
        assertEquals(List(10) { n -> GaiaReg(0, GaiaFakeUnit.FLAT_FREQ[n], 71, 0) }, u.bands[0].toList())
        assertEquals(List(10) { n -> GaiaReg(0, GaiaFakeUnit.FLAT_FREQ[n], 71, 0) }, u.bands[2].toList())
        assertEquals(0, u.preamp[0]); assertEquals(0, u.preamp[2])
        assertEquals(0xA1, u.preset); assertTrue(u.eqOn)
        assertEquals(161, result.readback?.slot)
        assertEquals(plan, result.raw)
    }

    @Test fun `the frames go out in order, one at a time, and the select comes after the registers`() {
        val u = GaiaFakeUnit()
        session(u).write(flatProfile(), true, 161)
        val sent = u.sent.map { f -> "%04x".format(f.command) + " " + hexOf(f.data).take(8) }
        val kinds = u.sent.map { f -> if (f.command == GaiaCodec.WRITE) "w${f.u(0)}" else "r${f.u(0)}" }
        assertEquals(listOf("r1") + List(10) { "w2" } + listOf("w8", "w4") + listOf("r1", "r4") + List(10) { "r2" } + "r8", kinds, sent.toString())
        assertTrue(u.sent.filter { it.command == GaiaCodec.WRITE && it.u(0) == GaiaCodec.SUB_BAND }.mapIndexed { i, f -> f.u(2) == i && f.u(1) == 1 }.all { it })
        // exactly one request in flight: every reply was read before the next request went out
        assertEquals(0, u.unreadAtWrite)
    }

    @Test fun `with the EQ off the write turns it on after the select`() {
        val u = GaiaFakeUnit().also { it.eqOn = false; it.preset = 0xA2 }
        val result = session(u).write(richProfile(), true, 160)
        assertTrue(result.verified, result.reason)
        assertTrue(u.eqOn)
        assertEquals(0xA0, u.preset)
        assertEquals(planned(richProfile(), 160).bands, unitRegs(u, 0))
        val kinds = u.sent.map { f -> if (f.command == GaiaCodec.WRITE) "w${f.u(0)}" else "r${f.u(0)}" }
        assertEquals(listOf("r1") + List(10) { "w2" } + listOf("w8", "w4", "w1", "r1", "r4") + List(10) { "r2" } + "r8", kinds)
        assertContentEquals(byteArrayOf(1, 1), u.sent.single { it.command == GaiaCodec.WRITE && it.u(0) == GaiaCodec.SUB_EQ_SWITCH }.data)
        assertEquals(160, result.readback?.slot)
    }

    @Test fun `with the EQ on there is no switch write`() {
        val u = GaiaFakeUnit()
        session(u).write(flatProfile(), true, 162)
        assertTrue(u.sent.none { it.command == GaiaCodec.WRITE && it.u(0) == GaiaCodec.SUB_EQ_SWITCH })
        assertEquals(0xA2, u.preset)
    }

    @Test fun `the default destination is the first USER slot`() {
        val u = GaiaFakeUnit()
        val result = session(u).write(flatProfile(), true)
        assertTrue(result.verified, result.reason)
        assertEquals(160, result.readback?.slot)
        assertEquals(0xA0, u.preset)
    }

    @Test fun `a write to a slot that is not a USER slot is refused before anything is sent`() {
        for (slot in listOf(11, 0, 1, 8, 10, 159, 163, 240, -1)) {
            val u = GaiaFakeUnit()
            assertFailsWith<IllegalArgumentException>("slot $slot") { session(u).write(flatProfile(), true, slot) }
            assertEquals(0, u.sent.size)
        }
        val u = GaiaFakeUnit()
        assertFailsWith<IllegalArgumentException> { session(u).write(flatProfile(), explicitHold = false, targetSlot = 161) }
        val tooLoud = flatProfile().copy(bands = flatProfile().bands.mapIndexed { i, b -> if (i == 0) b.copy(gainDb = 20.0) else b })
        assertFailsWith<IllegalArgumentException> { session(u).write(tooLoud, true, 161) }
        assertEquals(0, u.sent.size)
    }

    @Test fun `a band that does not read back as written is not verified`() {
        val u = GaiaFakeUnit()
        u.afterWrite = { f -> if (f.command == GaiaCodec.WRITE && f.u(0) == GaiaCodec.SUB_BAND && f.u(2) == 3) u.bands[1][3].freq += 50 }
        val result = session(u).write(flatProfile(), true, 161)
        assertFalse(result.verified)
        assertEquals("FiiO native register mismatch", result.reason)
        assertNotNull(result.readback)
        assertEquals(300, result.raw?.bands?.get(3)?.frequencyHz)
    }

    @Test fun `a unit that stays off is not verified and says which slot it reports`() {
        val u = GaiaFakeUnit().also { it.eqOn = false }
        u.afterWrite = { f -> if (f.command == GaiaCodec.WRITE && f.u(0) == GaiaCodec.SUB_EQ_SWITCH) u.eqOn = false }
        val result = session(u).write(flatProfile(), true, 161)
        assertFalse(result.verified)
        assertTrue("reports slot 11" in result.reason.orEmpty(), result.reason)
        assertEquals(11, result.readback?.slot)
    }

    @Test fun `a write that gets no ack is not repeated and nothing follows it`() {
        val u = GaiaFakeUnit()
        u.silent = { f -> f.command == GaiaCodec.WRITE && f.u(0) == GaiaCodec.SUB_BAND && f.u(2) == 4 }
        val e = assertFailsWith<GaiaTimeoutException> { session(u).write(flatProfile(), true, 161) }
        assertTrue(e.message.orEmpty().startsWith("Native request timed out"))
        assertEquals(1, u.sent.count { it.command == GaiaCodec.WRITE && it.u(0) == GaiaCodec.SUB_BAND && it.u(2) == 4 })
        assertEquals(GaiaCodec.WRITE, u.sent.last().command)
        assertEquals(0xA1, u.preset)
        assertTrue(u.sent.none { it.command == GaiaCodec.WRITE && it.u(0) == GaiaCodec.SUB_PRESET }, "the select is not sent after a failed write")
    }

    @Test fun `a stale ack from before the write does not stand in for an ack`() {
        val u = GaiaFakeUnit()
        u.inject(GaiaFrame(0x8413, byteArrayOf(0, 2)).encode()) // a late ack of an earlier write, still in the pipe
        u.silent = { f -> f.command == GaiaCodec.WRITE && f.u(0) == GaiaCodec.SUB_BAND && f.u(2) == 0 }
        assertFailsWith<GaiaTimeoutException> { session(u).write(flatProfile(), true, 161) }
    }

    @Test fun `a rejected write is an error`() {
        val u = GaiaFakeUnit()
        u.status = { f -> if (f.command == GaiaCodec.WRITE && f.u(0) == GaiaCodec.SUB_PRESET) 2 else 0 }
        val e = assertFailsWith<GaiaStatusException> { session(u).write(flatProfile(), true, 161) }
        assertEquals(2, e.status)
        assertEquals(0xA1, u.preset)
    }

    @Test fun `a write through split reads and frames nobody asked for is verified`() {
        val u = GaiaFakeUnit().also { it.eqOn = false }
        u.chunker = { b -> b.map { byteArrayOf(it) } }
        // what the unit announces on its own is its state of the moment, so it agrees with the replies; the preamp frame has no slot byte
        u.beforeReply = { listOf(GaiaFrame(0x8403, byteArrayOf(0, 4, u.preset.toByte())), GaiaFrame(0x8403, byteArrayOf(0, 1, if (u.eqOn) 1 else 0)), GaiaFrame(0x8403, byteArrayOf(0, 8, 0, 0))) }
        val result = session(u).write(richProfile(), true, 162)
        assertTrue(result.verified, result.reason)
        assertEquals(planned(richProfile(), 162).bands, unitRegs(u, 2))
    }

    @Test fun `progress counts every frame and never passes its total`() {
        val u = GaiaFakeUnit()
        val calls = ArrayList<Pair<Int, Int>>()
        session(u).write(flatProfile(), true, 161) { done, total -> calls += done to total }
        assertEquals(0 to 27, calls.first(), "planned: the EQ switch read, ten bands, preamp, select, the switch write, the read-back of 13")
        assertEquals(calls.indices.toList(), calls.map { it.first })
        assertTrue(calls.all { it.first <= it.second })
        assertEquals(u.sent.size, calls.last().first, "one step per frame answered")
    }

    // ---- whitelist at the port ----------------------------------------------------------------------------------------------------------------------

    @Test fun `no frame outside the list reaches the port`() {
        val u = GaiaFakeUnit()
        val s = session(u)
        for (f in listOf(GaiaFrame(0x0202), GaiaFrame(0x0411, byteArrayOf(3)), GaiaFrame(0x0418, byteArrayOf(1, 65)), GaiaFrame(GaiaCodec.WRITE, byteArrayOf(9, 1)),
            GaiaFrame(GaiaCodec.WRITE, byteArrayOf(0x0B, 0)), GaiaCodec.writePreset(0x00), GaiaCodec.writePreset(0xA3), GaiaCodec.readBand(3, 0)))
            assertFailsWith<GaiaRefusedException>(f.hex()) { s.send(f) }
        assertEquals(0, u.sent.size)
        // and everything the session itself sends in a full read and write passes the same check
        s.read(); s.write(richProfile(), true, 161)
        u.sent.forEach { GaiaCodec.check(it) }
        assertTrue(u.sent.all { it.command == GaiaCodec.READ || it.command == GaiaCodec.WRITE })
        assertTrue(u.sent.none { it.command == GaiaCodec.WRITE && it.u(0) !in listOf(1, 2, 4, 8) })
    }

    @Test fun `the guard is called before the port is used`() {
        var guards = 0
        val u = object : RecordingPort() {
            val inner = GaiaFakeUnit()
            override fun write(bytes: ByteArray) { inner.write(bytes); inner.read(0)?.let { chunks += it } }
            override fun guard() { guards++ }
        }
        session(u).read()
        assertTrue(guards > 10)
        val stop = object : RecordingPort() {
            override fun write(bytes: ByteArray) = error("must not be reached")
            override fun guard() = throw java.io.IOException("stop")
        }
        assertFailsWith<java.io.IOException> { session(stop).read() }
    }

    // ---- the record ---------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the record carries the Bluetooth block and the target shows it only with the switch on`() {
        // follows its switch, as the other tester switches' tests do: true on the Beta branch, false in a release
        if (RetroNanoBluetooth.RETRO_NANO_BT_TESTER) assertEquals(config.bluetooth, DeviceTarget.RETRO_NANO.bluetooth, "with the switch true the target exposes the record's Bluetooth block")
        else assertEquals(null, DeviceTarget.RETRO_NANO.bluetooth, "with the switch false the target exposes no Bluetooth transport")
        val bt = requireNotNull(config.bluetooth)
        assertEquals("rfcomm", bt.transport)
        assertEquals("00001101-0000-1000-8000-00805f9b34fb", bt.sdpUuid)
        assertEquals("RETRO NANO", bt.name)
        assertEquals("fiio-gaia-v1", bt.protocol)
        assertEquals(0x000A, bt.vendor)
        assertEquals(mapOf(160 to 0, 161 to 1, 162 to 2), bt.userSlotIndex)
        assertEquals(mapOf(160 to 0xA0, 161 to 0xA1, 162 to 0xA2), bt.presetIds)
        assertEquals(mapOf(FilterType.PEAK to 0, FilterType.LOW_SHELF to 1, FilterType.HIGH_SHELF to 2, FilterType.LOW_PASS to 4, FilterType.HIGH_PASS to 5), bt.types)
        assertEquals(1500, bt.ackTimeoutMs)
        assertTrue(bt.types.keys.all { it in config.typeCodes })
        // the rest of the FiiO family has no Bluetooth block, and a session needs one
        assertTrue(FiioCatalog.rules.filter { it.productName != config.productName }.all { it.bluetooth == null })
        assertFailsWith<IllegalArgumentException> { FiioGaiaSession(DeviceTarget.KA15, GaiaFakeUnit()) }
        assertFailsWith<IllegalArgumentException> { FiioGaiaSession(DeviceTarget.MICRO, GaiaFakeUnit()) }
    }
}
