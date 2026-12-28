package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun hex(b: ByteArray) = b.joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
private fun report(hex: String): ByteArray = hex.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray().copyOf(WalkPlay.REPORT_SIZE)
private fun payload(vararg b: Int): ByteArray = ByteArray(63).also { p -> b.forEachIndexed { i, v -> p[i] = v.toByte() } }

/**
 * Round 2 of the WalkPlay work (walkplay-plan.md): the Micro's flags (LP and HP, a preamp above 0 dB), a writable Echo-A in the target rules, the never-send guard, the settings rows
 * and the factory reset. The DAC here is a SYNTHETIC register store: it checks frames and order against the plan's literals, not firmware. Nothing in it has been seen on a unit.
 */
class WalkPlayExtrasTest {
    private val micro = WalkPlayProfiles.micro
    private val trn = WalkPlayProfiles.trn
    private val echo = WalkPlayProfiles.echoA

    /** A WalkPlay DAC as a register store: bands, preamp and the settings rows; [silent] commands time out like the Micro's unanswered ones. */
    private class Dac(val profile: WalkPlayProfile, var slot: Int = 101) : NativePort {
        override val deviceKey = "fake"
        val events = ArrayList<String>()
        val bandFrames = HashMap<Int, ByteArray>()
        var preamp = 0
        var mic = 0
        var filter = 0
        var work = 0
        var gain = 0
        var balanceR0 = 0
        var balanceR1 = 0
        /** The Space II's DRE register (inverted: 0 = ON, 1 = OFF) and its volume register 0..60. */
        var dreReg = 1
        var volume = 0
        val silent = HashSet<Int>()
        val ignored = HashSet<Int>()
        /** Commands whose next write frame the DAC drops once (the Space II lost an output frame now and then on a phone, 16.11.2026). */
        val dropOnce = HashSet<Int>()
        /** Which band write from now on gets lost, once (1 = the next). */
        var dropBand = 0
        var resetClearsSettings = true
        /** The DAC takes no notice of band writes (a reset that changes nothing). */
        var ignoreBands = false
        /** A band write sets the slot byte the DAC reads back (the tag byte of the frame), as the real unit echoes what it was written. */
        var slotFollowsWrites = false
        private var resetSteps = 0
        private val lenByte = if (profile.protocol == WalkCase.TRN) WalkPlay.TRN_BAND_LEN else WalkPlay.BAND_LEN

        init {
            val flat = profile.protocol.flatPlan()
            flat.bands.forEach { w -> bandFrames[w.index] = WalkPlay.bandWriteReport(w, slot, lenByte).also { it[1] = WalkPlay.READ.toByte(); it[3] = 0 } }
            preamp = flat.preampDb
        }

        fun sent(): List<String> = events.filter { it.startsWith("tx:") }.map { it.removePrefix("tx:") }
        /** Only the write reports (`4b 01 ...`). */
        fun writes(): List<String> = sent().filter { it.startsWith("4b 01") }
        override fun guard() {}
        override fun pause(ms: Long) { events += "pause:$ms" }

        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
            val b = byteArrayOf(id.toByte()) + payload
            events += "tx:${hex(b)}"
            if (dropOnce.remove(b[2].toInt() and 0xFF)) return
            if ((b[2].toInt() and 0xFF) == WalkPlay.CMD_PEQ && dropBand > 0 && --dropBand == 0) return
            val v = b[5].toInt()          // preamp and mic: `01 03 02 00 g`, `01 02 02 80 e`
            val one = b[4].toInt() and 255 // the one-byte rows: `01 11 01 t`, `01 1D 01 t`, `01 19 01 m` (the balance: the channel)
            when (b[2].toInt() and 0xFF) {
                WalkPlay.CMD_PEQ -> if (!ignoreBands) {
                    bandFrames[b[5].toInt() and 0xFF] = b.copyOf().also { it[1] = WalkPlay.READ.toByte(); it[3] = 0 }
                    if (slotFollowsWrites) slot = b[36].toInt() and 0xFF
                }
                WalkPlay.CMD_GLOBAL_GAIN -> preamp = v
                WalkPlaySettings.CMD_MIC -> if (WalkPlaySettings.CMD_MIC !in ignored) mic = v
                WalkPlaySettings.CMD_DAC_FILTER -> if (WalkPlaySettings.CMD_DAC_FILTER !in ignored) filter = one - 1
                WalkPlaySettings.CMD_WORK_MODE -> if (WalkPlaySettings.CMD_WORK_MODE !in ignored) work = one
                WalkPlaySettings.CMD_GAIN_MODE -> if (WalkPlaySettings.CMD_GAIN_MODE !in ignored) gain = one
                WalkPlaySettings.CMD_DRE -> if (WalkPlaySettings.CMD_DRE !in ignored) dreReg = one
                WalkPlaySettings.CMD_VOLUME -> if (WalkPlaySettings.CMD_VOLUME !in ignored) volume = one
                WalkPlaySettings.CMD_BALANCE -> if (WalkPlaySettings.CMD_BALANCE !in ignored) { if (one == 0) balanceR0 = b[6].toInt() and 255 else balanceR1 = b[6].toInt() and 255 }   // `01 16 04 c 00 a 00`
                0x05 -> if ((b[3].toInt() and 255) in 1..4) resetSteps++
                0x17 -> if (resetSteps == 4 && resetClearsSettings) { filter = 0; work = 0; gain = 0; mic = 0; balanceR0 = 0; balanceR1 = 0 }
            }
        }

        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            val b = byteArrayOf(id.toByte()) + payload
            events += "tx:${hex(b)}"
            val cmd = b[2].toInt() and 0xFF
            if (cmd in silent) throw IOException("Native request timed out or returned invalid state")
            val reply = when (cmd) {
                WalkPlay.CMD_VERSION -> report("4b 80 0c 00").also { "0.6".toByteArray().copyInto(it, 4) }
                WalkPlay.CMD_GLOBAL_GAIN -> report("4b 80 03 02 00").also { it[5] = preamp.toByte() }
                WalkPlay.CMD_PEQ -> bandFrames.getValue(b[5].toInt() and 0xFF).copyOf().also { it[36] = slot.toByte() }
                WalkPlaySettings.CMD_MIC -> report("4b 80 02 02 00").also { it[5] = mic.toByte() }
                WalkPlaySettings.CMD_DAC_FILTER -> report("4b 80 11 01 00").also { it[4] = (filter + 1).toByte() }
                WalkPlaySettings.CMD_WORK_MODE -> report("4b 80 1d 01 00").also { it[4] = work.toByte() }
                WalkPlaySettings.CMD_GAIN_MODE -> report("4b 80 19 01 00").also { it[4] = gain.toByte() }
                WalkPlaySettings.CMD_DRE -> report("4b 80 32 00 00").also { it[4] = dreReg.toByte() }
                WalkPlaySettings.CMD_VOLUME -> report("4b 80 85 00 00").also { it[4] = volume.toByte() }
                WalkPlaySettings.CMD_BALANCE -> report("4b 80 16 02 00 00 00").also { it[4] = b[4]; it[6] = (if (b[4].toInt() == 0) balanceR0 else balanceR1).toByte() }
                else -> error("unexpected request ${hex(b)}")
            }
            val back = reply.copyOfRange(1, reply.size)
            assertTrue(matches(back), "the session's own predicate refused ${hex(reply)}")
            return back
        }
    }

    private fun eq(preamp: Double? = -4.0) = Profile("id", "t", bands = listOf(
        Band("a", FilterType.LOW_SHELF, 105.0, 6.0, 0.707),
        Band("b", FilterType.PEAK, 250.0, 10.0, 1.0),
        Band("c", FilterType.PEAK, 1000.0, -3.0, 2.0)), preampDb = preamp, createdAt = 0, updatedAt = 0)

    private fun profile(bands: List<Band>, preamp: Double?) = Profile("id", "t", bands = bands, preampDb = preamp, createdAt = 0, updatedAt = 0)
    private val pk = Band("p", FilterType.PEAK, 1000.0, 2.0, 1.0)
    private val hs = Band("h", FilterType.HIGH_SHELF, 8000.0, -4.0, 0.707)

    // ---- the Micro's flags -------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the Micro's pass filters are on, its positive register is independent of Echo-A`() {
        assertTrue(ProtocolMicro.passFiltersStored)
        assertTrue(ProtocolMicro.microPositivePreampStored); assertFalse(ProtocolMicro.echoAPositivePreampStored)
        assertEquals(6, ProtocolMicro.VENDOR_PREAMP_MAX_DB)
        assertEquals(6, ProtocolMicro.PREAMP_MAX_EFFECTIVE_DB)
        assertEquals(6, WalkCase.MICRO.preampMax)
        assertEquals(6, micro.preampMaxDb); assertEquals(0, echo.preampMaxDb)
        assertTrue(FilterType.LOW_PASS in ProtocolMicro.CAPABILITIES.types && FilterType.HIGH_PASS in ProtocolMicro.CAPABILITIES.types)
        assertTrue(FilterType.LOW_PASS in WalkCase.MICRO.caps.types)
        assertEquals(ProtocolMicro.CAPABILITIES, ProtocolMicro.capabilities(true))
        assertTrue(setOf(FilterType.LOW_PASS, FilterType.HIGH_PASS).all { it in ProtocolMicro.capabilities(true).types })
        // the lower bound stays what was released
        assertEquals(-30, ProtocolMicro.PREAMP_MIN_DB)
    }

    @Test fun `with the preamp flag on the Micro plans up to +6 dB, HS fold included, with it off +1 dB is refused`() {
        assertTrue(ProtocolMicro.plan(profile(listOf(pk), 1.0), ProtocolMicro.CAPABILITIES, 0) is DevicePlan.Rejected)
        val on = ProtocolMicro.plan(profile(listOf(pk), 6.0), ProtocolMicro.CAPABILITIES, 6) as DevicePlan.Ready
        assertEquals(6, on.preampDb)
        assertTrue(ProtocolMicro.plan(profile(listOf(pk), 7.0), ProtocolMicro.CAPABILITIES, 6) is DevicePlan.Rejected)
        assertTrue(ProtocolMicro.plan(profile(listOf(pk), -30.0), ProtocolMicro.CAPABILITIES, 6) is DevicePlan.Ready)
        // the HS gain goes into the device preamp: 6 dB asked, -4 dB of HS, register 2
        val folded = ProtocolMicro.plan(profile(listOf(hs, pk), 6.0), ProtocolMicro.CAPABILITIES, 6) as DevicePlan.Ready
        assertEquals(2, folded.preampDb)
        assertTrue(ProtocolMicro.preampFits(listOf(pk), 6.0, 6)); assertFalse(ProtocolMicro.preampFits(listOf(pk), 6.0, 0))
        assertTrue(ProtocolMicro.preampRefusal(listOf(pk), 7.0, 6)!!.contains("-30..6 dB"), ProtocolMicro.preampRefusal(listOf(pk), 7.0, 6))
        assertTrue(ProtocolMicro.preampRefusal(listOf(pk), 1.0, 0)!!.contains("-30..0 dB"))
        // through the session, the profile's own top is what counts
        val on6 = WalkPlaySession(micro.copy(preampMaxOverride = 6), Dac(micro))
        assertEquals(5, (on6.plan(profile(listOf(pk), 5.0)) as DevicePlan.Ready).preampDb)
        assertTrue(WalkPlaySession(micro.copy(preampMaxOverride = 0), Dac(micro)).plan(profile(listOf(pk), 5.0)) is DevicePlan.Rejected)
    }

    @Test fun `a device preamp of +5 dB is imported only when the profile's top allows it`() {
        val dac = Dac(micro).also { it.preamp = 5 }
        val snap = WalkPlaySession(micro, dac).read()
        assertTrue(WalkPlaySession(micro.copy(preampMaxOverride = 0), dac).importExact(snap) is DacImport.Rejected)
        val ready = WalkPlaySession(micro.copy(preampMaxOverride = 6), dac).importExact(snap) as DacImport.Ready
        assertEquals(5.0, ready.eq.preampDb)
    }

    @Test fun `with the pass flag on the Micro plans LP and HP like the Echo-A, off it refuses them`() {
        val lp = Band("l", FilterType.LOW_PASS, 9000.0, 0.0, 0.707)
        val hp = Band("h", FilterType.HIGH_PASS, 30.0, 0.0, 0.707)
        assertTrue(ProtocolMicro.plan(profile(listOf(lp), 0.0), ProtocolMicro.capabilities(false)) is DevicePlan.Rejected)
        assertTrue(ProtocolMicro.plan(profile(listOf(hp), 0.0), ProtocolMicro.capabilities(false)) is DevicePlan.Rejected)
        val on = ProtocolMicro.plan(profile(listOf(lp, hp, pk), -3.0), ProtocolMicro.capabilities(true)) as DevicePlan.Ready
        assertEquals(8, on.bands.size)                                                                  // the rest of the bank is the factory flat
        assertEquals(setOf(WalkPlay.TYPE_LP, WalkPlay.TYPE_HP, WalkPlay.TYPE_PK), on.bands.take(3).map { it.typeCode }.toSet())
        val echoPlan = WalkPlaySession(echo, Dac(echo)).plan(profile(listOf(lp, hp, pk), -3.0)) as DevicePlan.Ready
        assertEquals(echoPlan.bands, on.bands)
        // nothing outside the vendor's list gets in
        assertTrue(ProtocolMicro.plan(profile(listOf(Band("b", FilterType.BAND_PASS, 1000.0, 0.0, 1.0)), 0.0), ProtocolMicro.capabilities(true)) is DevicePlan.Rejected)
        assertTrue(ProtocolMicro.plan(profile(listOf(Band("a", FilterType.ALL_PASS, 1000.0, 0.0, 1.0)), 0.0), ProtocolMicro.capabilities(true)) is DevicePlan.Rejected)
    }

    // ---- the target rules of a writable Echo-A (flag on) -----------------------------------------------------------------------------------------------------

    @Test fun `a writable Echo-A follows the Micro's preamp rules, a read-only one keeps the plain range`() {
        val ro = TestDac.forEcho(echo.copy(hardwareVerified = false))
        val rw = TestDac.forEcho(echo.copy(hardwareVerified = true))
        assertFalse(ro.usesWalkPlayRules); assertTrue(rw.usesWalkPlayRules)
        // -27 dB with a -4 dB high shelf is a device preamp of -31: outside the register, though -27 is inside the plain range
        assertTrue(ro.preampFits(listOf(hs), -27.0)); assertFalse(rw.preampFits(listOf(hs), -27.0))
        assertNotNull(rw.preampRefusal(listOf(hs), -27.0)); assertNull(ro.preampRefusal(listOf(hs), -27.0))
        assertTrue(rw.preampFits(listOf(hs), -20.0))
        // AUTO and the manual preamp that equals it: the WalkPlay planner's own, only where its rules apply
        assertNull(ro.manualForAuto(listOf(pk))); assertNotNull(rw.manualForAuto(listOf(pk)))
        assertNull(ro.autoRefusal(listOf(pk))); assertNull(rw.autoRefusal(listOf(pk)))
        // the send checks: the same planner as the session
        assertTrue(ro.issues(eq()).single().contains("read only"))
        assertTrue(rw.issues(eq()).isEmpty(), rw.issues(eq()).toString())
        assertTrue(rw.issues(profile(listOf(pk), 1.0)).isNotEmpty())
    }

    @Test fun `a writable Echo-A with the preamp flag on takes up to +6 dB in the control, the import and the send checks`() {
        val up = TestDac.forEcho(echo.copy(hardwareVerified = true, preampMaxOverride = 6))
        val off = TestDac.forEcho(echo.copy(hardwareVerified = true))
        assertEquals(6.0, up.preampMax); assertEquals(0.0, off.preampMax)
        assertTrue(up.preampFits(listOf(pk), 6.0)); assertFalse(up.preampFits(listOf(pk), 7.0)); assertFalse(off.preampFits(listOf(pk), 1.0))
        assertTrue(up.preampFits(listOf(hs), 6.0))     // 6 - 4 = 2
        assertTrue(up.preampRefusal(listOf(pk), 7.0)!!.contains("-30..6 dB"))
        assertEquals(5.0, up.fitImportedPreamp(listOf(pk), 5.96))       // whole dB since 1.6.2: the number the planner sends
        assertEquals(3.0, off.fitImportedPreamp(listOf(pk), 3.0))      // nothing is capped: the send check says no
        assertTrue(up.issues(profile(listOf(pk), 6.0)).isEmpty())
        assertTrue(off.issues(profile(listOf(pk), 6.0)).isNotEmpty())
        assertEquals(6.0, up.shownPreamp(profile(listOf(pk), 6.0)))
    }

    // ---- the never-send guard ---------------------------------------------------------------------------------------------------------------------------

    private fun refusal(p: ByteArray, profile: WalkPlayProfile = micro, context: WalkPlayGuard.Context = WalkPlayGuard.Context.NORMAL) = WalkPlayGuard.refusal(p, profile, context)

    @Test fun `the reset candidates of other classes are refused in every context for every profile`() {
        val candidates = listOf(payload(0x05, 0x01, 0x02, 0x00, 0xFF), payload(0x05, 0x01, 0x01, 0x00, 0xFF), payload(0x02, 0x00, 0x00, 0x01, 0xFF), payload(0x80, 0x00, 0x00, 0x00, 0xFF))
        for (profile in listOf(micro, trn, echo, WalkPlayProfiles.max)) for (ctx in WalkPlayGuard.Context.values()) for (c in candidates) {
            assertNotNull(refusal(c, profile, ctx), "${profile.id} $ctx ${hex(c.copyOf(5))}")
        }
    }

    @Test fun `the CB1300D frames, the firmware update and the noise reduction are refused, the plain reads and writes pass`() {
        for (cmd in listOf(0x60, 0x22, 0xD3, 0x24, 0xFF, 0x1B)) for (profile in listOf(micro, trn, echo)) for (ctx in WalkPlayGuard.Context.values())
            assertNotNull(refusal(payload(0x01, cmd, 0x01, 0x01), profile, ctx), "01 ${"%02x".format(cmd)} ${profile.id} $ctx")
        for (cmd in listOf(0xDA, 0x22, 0xD3, 0x24, 0x26, 0x25)) assertNotNull(refusal(payload(0x80, cmd, 0x00)), "80 ${"%02x".format(cmd)}")
        for (ok in listOf(payload(0x80, 0x0C, 0x00), payload(0x80, 0x09, 0x00, 0x00, 0x03), payload(0x80, 0x03, 0x00), payload(0x80, 0x11, 0x00), payload(0x80, 0x02, 0x00)))
            assertNull(refusal(ok), hex(ok.copyOf(5)))
        assertNull(refusal(payload(0x01, 0x0A, 0x04, 0x00, 0x00, 0xFF, 0xFF)))
        assertNull(refusal(payload(0x01, 0x01, 0x00)))
        assertNull(refusal(payload(0x01, 0x01, 0x01)))
    }

    @Test fun `01 05 01 to 04 go out only inside a reset, 01 05 00 and 01 17 00 stay the Micro's commit`() {
        for (profile in listOf(micro, trn, echo)) {
            for (n in 1..4) {
                assertNotNull(refusal(payload(0x01, 0x05, n), profile), "${profile.id} 01 05 0$n outside a reset")
                assertNull(refusal(payload(0x01, 0x05, n), profile, WalkPlayGuard.Context.RESET), "${profile.id} 01 05 0$n inside a reset")
            }
            assertNotNull(refusal(payload(0x01, 0x05, 0x05), profile, WalkPlayGuard.Context.RESET), "01 05 05 is nobody's step")
            assertNotNull(refusal(payload(0x01, 0x17, 0x01), profile, WalkPlayGuard.Context.RESET), "01 17 01 is nobody's step")
        }
        // the released Micro commit (devicePEQ: 01 05 00, 01 17 00, TEMP_WRITE, 01 01 01) is not touched
        for (profile in listOf(micro, echo)) {
            assertNull(refusal(payload(0x01, 0x05, 0x00), profile)); assertNull(refusal(payload(0x01, 0x17, 0x00), profile))
        }
        // the Max and the Space II never get them: after a send with them the one read its factory settings and the other a preamp of 0
        for (p in listOf(WalkPlayProfiles.max, WalkPlayProfiles.space2)) for (ctx in WalkPlayGuard.Context.values()) for (cmd in listOf(0x05, 0x17)) assertNotNull(refusal(payload(0x01, cmd, 0x00), p, ctx))
        // the TRN's own write never sends them: outside a reset they are refused, inside one 01 17 00 is the reset's last step
        assertNotNull(refusal(payload(0x01, 0x05, 0x00), trn)); assertNotNull(refusal(payload(0x01, 0x17, 0x00), trn))
        assertNull(refusal(payload(0x01, 0x17, 0x00), trn, WalkPlayGuard.Context.RESET))
    }

    @Test fun `a preamp above 0 dB is refused unless the profile's top allows it`() {
        val plus5 = payload(0x01, 0x03, 0x02, 0x00, 5)
        for (profile in listOf(micro.copy(preampMaxOverride = 0), echo, trn)) assertNotNull(refusal(plus5, profile), profile.id)
        for (profile in listOf(trn, WalkPlayProfiles.ember01, WalkPlayProfiles.space2))
            assertNotNull(refusal(payload(0x01, 0x03, 0x02, 0x00, 1), profile), profile.id)
        // the Max's register gives back its own cut: up to +5 and no further
        assertNull(refusal(plus5, WalkPlayProfiles.max))
        assertNotNull(refusal(payload(0x01, 0x03, 0x02, 0x00, 6), WalkPlayProfiles.max))
        assertNull(refusal(plus5, micro))
        assertNull(refusal(plus5, echo.copy(preampMaxOverride = 6)))
        assertNull(refusal(payload(0x01, 0x03, 0x02, 0x00, 0), micro))
        assertNull(refusal(payload(0x01, 0x03, 0x02, 0x00, 0xE2), micro))   // -30 dB
        // a session never builds one for a profile that stays at 0 dB: the guard is in front of the port as well
        val dac = Dac(micro)
        assertFailsWith<IllegalArgumentException> { WalkPlaySession(micro, dac).probeRequest(WalkPlay.report(WalkPlay.WRITE, 0x03, 0x02, 0x00, 5), 0x03) }
        assertTrue(dac.events.isEmpty())
    }

    @Test fun `the settings writes follow the tabs of the scheme - the DAC filter, work mode and balance on the TRN and the Max (SchemeNo16), the gain mode on the TRN only, the mic on every WalkPlay DAC (the Max's is vendor parity, it has no audio input)`() {
        val filter = payload(0x01, 0x11, 0x01, 0x03); val work = payload(0x01, 0x1D, 0x01, 0x01); val gain = payload(0x01, 0x19, 0x01, 0x01)
        val balance = payload(0x01, 0x16, 0x04, 0x01, 0x00, 0xF1, 0x00)
        for (f in listOf(filter, work, gain, balance)) {
            assertNull(refusal(f, trn), hex(f.copyOf(5)))
            assertNotNull(refusal(f, micro)); assertNotNull(refusal(f, echo))
        }
        // the Max: filter, work mode and balance pass; its gain mode is the unit's physical Eco / Boost switch (it wins after every replug), so 01 19 is never sent
        for (f in listOf(filter, work, balance)) assertNull(refusal(f, WalkPlayProfiles.max), hex(f.copyOf(5)))
        assertNotNull(refusal(gain, WalkPlayProfiles.max))
        val mic = payload(0x01, 0x02, 0x02, 0x80, 0xF1)
        for (profile in listOf(micro, echo, trn)) assertNull(refusal(mic, profile), profile.id)
        assertNull(refusal(mic, WalkPlayProfiles.max))
        // the vendor's flash save after a mic write goes to the Max only as that save (there 01 01 x is also the EQ enable / flash frame): refused in a normal send, through in the mic-save context; its own 01 01 01 commit step passes
        assertNotNull(refusal(payload(0x01, 0x01, 0x00), WalkPlayProfiles.max)); assertNull(refusal(payload(0x01, 0x01, 0x00), WalkPlayProfiles.max, WalkPlayGuard.Context.MIC_SAVE))
        assertNull(refusal(payload(0x01, 0x01, 0x01), WalkPlayProfiles.max))
        // the balance read passes on the TRN, and the vendor's centre pair (the one that left channel 1 at 15 on the unit) is just another 01 16 write the guard lets through there
        assertNull(refusal(payload(0x80, 0x16, 0x02, 0x00, 0x00), trn)); assertNull(refusal(payload(0x01, 0x16, 0x04, 0x00, 0x00, 0x00, 0x00), trn))
        // the SchemeNo11 WalkPlay DACs refuse 0x11, 0x16, 0x19 and 0x1D writes
        for (cmd in listOf(0x11, 0x16, 0x19, 0x1D)) for (p in listOf(micro, echo)) assertNotNull(refusal(payload(0x01, cmd, 0x01, 0x00), p), "${p.id} ${hex(byteArrayOf(cmd.toByte()))}")
    }

    @Test fun `the shelf Q ceiling is where the shelf formula's square root turns negative, so the table's Q 10 box overstates a shelf at +-10 dB`() {
        assertEquals(6.87, WalkPlay.shelfQCeiling(10.0))
        assertEquals(6.87, WalkPlay.shelfQCeiling(-10.0))
        assertNull(WalkPlay.shelfQCeiling(0.0))
        assertTrue(WalkPlay.shelfQCeiling(5.0)!! > WalkPlay.shelfQCeiling(10.0)!!)
        val a = Math.sqrt(Math.pow(10.0, 10.0 / 20)); val spread = a + 1 / a
        fun root(q: Double) = spread * (1 / q - 1) + 2
        assertTrue(root(6.87) >= 0 && root(6.88) < 0)                               // the next Q up has no real answer
    }

    // ---- the settings rows ------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the rows of each DAC - five on the TRN, the mic on the Micro and the Echo-A, FILTER, WORK MODE, BALANCE (verified) and MIC GAIN (unverified) on the Max and no gain row - the TRN's four are verified and the mics are not`() {
        assertEquals(listOf("dac-filter", "work-mode", "gain-mode", "balance", "mic"), WalkPlaySettings.of(trn).map { it.id })
        assertEquals(listOf("mic"), WalkPlaySettings.of(micro).map { it.id })
        assertEquals(listOf("mic"), WalkPlaySettings.of(echo).map { it.id })
        // the Max: the TRN's frames for FILTER, WORK MODE and BALANCE; FILTER, WORK MODE and BALANCE verified on a phone (dac-lab run 2026-11-10-crinear-protocol-max-22-phone; WORK MODE kept after an unplug,
        // WalkPlaySettings.MAX_WORK_MODE_VERIFIED); no GAIN row (the unit's physical Eco / Boost switch wins after every replug); a MIC GAIN row for vendor parity
        // (writable and verified, WalkPlaySettings.MAX_MIC_VERIFIED: written with the flash save 01 01 00 it was kept over a replug, run 2026-11-11-crinear-protocol-max-23; the unit has no audio input)
        val max = WalkPlayProfiles.max
        assertEquals(listOf("dac-filter", "work-mode", "balance", "mic"), WalkPlaySettings.of(max).map { it.id })
        assertEquals(listOf(true, true, true, true), WalkPlaySettings.of(max).map { it.writeVerified })
        assertTrue(WalkPlaySettings.MAX_WORK_MODE_VERIFIED); assertTrue(WalkPlaySettings.MAX_MIC_VERIFIED)
        // the TRN's rows as they are; the mic row is the TRN's with its write command and devicePEQ master's 16-bit decoder (range -15..15), the balance row reaches 20 steps and reads its signed register
        for (s in WalkPlaySettings.of(max)) {
            val t = WalkPlaySettings.row(trn, s.id)
            val want = when (s.id) {
                WalkPlaySettings.MIC -> t.copy(writeCommand = WalkPlaySettings.CMD_MIC, writeVerified = WalkPlaySettings.MAX_MIC_VERIFIED)
                WalkPlaySettings.BALANCE -> t.copy(max = 20)
                else -> t
            }
            assertEquals(want, if (s.id == WalkPlaySettings.MIC || s.id == WalkPlaySettings.BALANCE) s.copy(read = t.read) else s)
        }
        assertEquals(listOf("dac-filter", "work-mode", "balance", "mic"), WalkPlaySettings.of(max).filter { it.writeCommand != null }.map { it.id })
        // `01 02 02 80 e`, e = the value as int8, and nothing after it
        // devicePEQ master's encoding: `01 02 02 lsb msb`, t = round(dB x 32767 / 15) clamped to +-0x7F00 (devicePEQ's 32767 / 32769 wrap on the unit), a negative value as two's complement
        for ((v, t) in listOf(-15 to 0x8100, -14 to 0x8889, -11 to 0xA223, -3 to 0xE667, -1 to 0xF778, 0 to 0, 2 to 0x1111, 7 to 0x3BBB, 10 to 0x5555, 14 to 0x7777, 15 to 0x7F00))
            assertEquals(listOf(0x4B, 0x01, 0x02, 0x02, t and 255, t shr 8), WalkPlaySettings.writeReports(WalkPlaySettings.row(max, WalkPlaySettings.MIC), v).single().take(6).map { it.toInt() and 255 }, "$v dB")
        // and the TRN's / Micro's rows keep the capture's frame `01 02 02 80 e` (no row writes it, but the frame is what it was)
        assertEquals(listOf(0x4B, 0x01, 0x02, 0x02, 0x80, 0xFD), WalkPlaySettings.writeReports(WalkPlaySettings.row(trn, WalkPlaySettings.MIC).copy(writeCommand = WalkPlaySettings.CMD_MIC), -3).single().take(6).map { it.toInt() and 255 })
        // the reply `4b 80 02 02 lsb msb`: the value is buf[4], buf[5], a signed 16-bit, dB = x 15 / 32767 rounded to the nearest whole dB; the unit's own replies on the phone (perf f18f8fee):
        // a stored 0x0A80 answered `80 02 02 80 0a` (1.2 dB, 1), 0xF580 answered `80 02 02 80 f5 ff ff` (-1.2 dB, -1), `02 00 00` is 0
        fun reply(vararg b: Int) = ByteArray(64).also { r -> intArrayOf(0x4B, 0x80, 0x02, *b).forEachIndexed { i, x -> r[i] = x.toByte() } }
        val micRow = WalkPlaySettings.row(max, WalkPlaySettings.MIC)
        for ((bytes, db) in listOf(intArrayOf(0x02, 0x80, 0x0A) to 1, intArrayOf(0x02, 0x80, 0xF5, 0xFF, 0xFF) to -1, intArrayOf(0x02, 0x00, 0x00) to 0, intArrayOf(0x02, 0x01, 0x80) to -15, intArrayOf(0x02, 0xFF, 0x7F) to 15, intArrayOf(0x02, 0x00, 0x81) to -15, intArrayOf(0x02, 0x00, 0x7F) to 15,
            intArrayOf(0x02, 0x67, 0xE6) to -3, intArrayOf(0x02, 0x55, 0x55) to 10)) assertEquals(db, WalkPlaySettings.decode(micRow, reply(*bytes)), bytes.joinToString(" ") { "%02x".format(it) })
        assertNull(WalkPlaySettings.decode(micRow, ByteArray(5)))
        assertFailsWith<IllegalArgumentException> { WalkPlaySettings.writeReports(WalkPlaySettings.row(max, WalkPlaySettings.MIC), 16) }
        for (v in 0..1) assertEquals(listOf(0x4B, 0x01, 0x1D, 0x01, v), WalkPlaySettings.writeReports(WalkPlaySettings.row(max, WalkPlaySettings.WORK_MODE), v).single().take(5).map { it.toInt() and 255 })   // the TRN's frame `01 1D 01 t`
        assertFailsWith<IllegalArgumentException> { WalkPlaySettings.row(max, WalkPlaySettings.GAIN_MODE) }
        // released by the WalkPlay capture of 27.10.2026: the TRN's four DAC Filter tab rows; every mic stays read only
        assertEquals(listOf(true, true, true, true, false), WalkPlaySettings.of(trn).map { it.writeVerified })
        for (p in listOf(micro, echo)) for (s in WalkPlaySettings.of(p)) assertFalse(s.writeVerified, "${p.id} ${s.id}")
        for (id in listOf("dac-filter", "work-mode", "gain-mode", "balance")) assertNotNull(WalkPlaySettings.row(trn, id).writeCommand, id)
        assertEquals(listOf("LOW", "HIGH"), WalkPlaySettings.row(trn, WalkPlaySettings.GAIN_MODE).options)
        WalkPlaySettings.row(trn, WalkPlaySettings.BALANCE).let { assertEquals(SettingKind.BALANCE, it.kind); assertEquals(15, it.max); assertEquals(WalkPlaySettings.BALANCE_STEPS, it.max) }
        // the TRN ignores the mic write (runs/2026-10-21-trn-black-pearl-01 and -02 T14); the Micro and the Echo-A take it for some values only (Echo-A phone: 0 and +1 accepted, -1 ignored; Micro phone:
        // -3 accepted, -1 ignored): read only on all three, in every build
        for (p in listOf(trn, micro, echo)) assertNull(WalkPlaySettings.row(p, WalkPlaySettings.MIC).writeCommand, p.id)
        assertFailsWith<IllegalArgumentException> { WalkPlaySettings.row(micro, WalkPlaySettings.DAC_FILTER) }
        // the DAC Settings page of the app shows the proven rows only: the TRN's four in a release, no page for the Micro, the Echo-A and the Max
        assertEquals(listOf("dac-filter", "work-mode", "gain-mode", "balance"), TestDac.TRN.settings.map { it.id })
        assertTrue(TestDac.MICRO.settings.isEmpty() && TestDac.ECHO_A.settings.isEmpty()); assertEquals(listOf("dac-filter", "work-mode", "balance", "mic"), TestDac.MAX.settings.map { it.id })
    }

    @Test fun `every settings write is the plan's frame, byte for byte, and out-of-range values leave no frame`() {
        fun frame(id: String, v: Int) = hex(WalkPlaySettings.writeReports(WalkPlaySettings.row(trn, id), v).single())
        // walkplay-plan.md: 01 11 01 t (t 1..5), 01 1D 01 t (0 Class-H, 1 Class-AB), 01 19 01 m (m 0 Low, 1 High), 01 16 04 c 00 a 00 (balance), 01 02 02 80 e (e int8)
        for (i in 0..4) assertEquals(hex(report("4b 01 11 01 0${i + 1}")), frame("dac-filter", i))
        assertEquals(hex(report("4b 01 1d 01 00")), frame("work-mode", 0)); assertEquals(hex(report("4b 01 1d 01 01")), frame("work-mode", 1))
        for (m in 0..1) assertEquals(hex(report("4b 01 19 01 0$m")), frame("gain-mode", m))
        // the balance is two reports, channel 1 first: left 15 (-15), right 15 (+15), the centre (not the vendor's `01 16 04 00 01 00 00` pair, which left channel 1 at 15 on the unit)
        fun balance(v: Int) = WalkPlaySettings.writeReports(WalkPlaySettings.row(trn, "balance"), v).map(::hex)
        assertEquals(listOf(hex(report("4b 01 16 04 01 00 f1 00")), hex(report("4b 01 16 04 00 00 00 00"))), balance(-15))
        assertEquals(listOf(hex(report("4b 01 16 04 01 00 00 00")), hex(report("4b 01 16 04 00 00 f1 00"))), balance(15))
        assertEquals(listOf(hex(report("4b 01 16 04 01 00 00 00")), hex(report("4b 01 16 04 00 00 00 00"))), balance(0))
        assertEquals(listOf(hex(report("4b 01 16 04 01 00 fa 00")), hex(report("4b 01 16 04 00 00 00 00"))), balance(-6))
        assertEquals(listOf(hex(report("4b 01 16 04 01 00 00 00")), hex(report("4b 01 16 04 00 00 ff 00"))), balance(1))
        // the mic is a write nowhere: no row has a write command, so no frame comes out of it for any DAC
        for (p in listOf(micro, echo)) for (v in listOf(-15, 0, 15)) assertFailsWith<IllegalArgumentException>("${p.id} mic $v") { WalkPlaySettings.writeReports(WalkPlaySettings.row(p, "mic"), v) }
        assertEquals(hex(report("4b 01 01 00")), hex(WalkPlaySettings.saveReport()))
        for ((id, v) in listOf("dac-filter" to 5, "dac-filter" to -1, "work-mode" to 2, "gain-mode" to 2, "balance" to 16, "balance" to -16))
            assertFailsWith<IllegalArgumentException>("$id $v") { WalkPlaySettings.writeReports(WalkPlaySettings.row(trn, id), v) }
        for (v in listOf(16, -16)) assertFailsWith<IllegalArgumentException>("mic $v") { WalkPlaySettings.writeReports(WalkPlaySettings.row(micro, "mic"), v) }
        assertFailsWith<IllegalArgumentException> { WalkPlaySettings.writeReports(WalkPlaySettings.row(trn, "mic"), 0) }          // the TRN ignores it: no frame
        // every frame the table builds passes the guard on the TRN
        for (s in WalkPlaySettings.of(trn).filter { it.writeCommand != null }) {
            val range = if (s.options.isNotEmpty()) s.options.indices else if (s.kind == SettingKind.BALANCE) -s.max..s.max else s.min..s.max
            for (v in range) for (f in WalkPlaySettings.writeReports(s, v)) assertNull(refusal(f.copyOfRange(1, f.size), trn), "${s.id} $v")
        }
    }

    @Test fun `the read requests and decoders are the plan's - filter minus 1, work mode, gain mode as is, mic as int8, balance per channel`() {
        val rows = WalkPlaySettings.of(trn).associateBy { it.id }
        assertEquals(hex(report("4b 80 11 00")), hex(WalkPlaySettings.readRequests(rows.getValue("dac-filter")).single()))
        assertEquals(hex(report("4b 80 02 00")), hex(WalkPlaySettings.readRequests(rows.getValue("mic")).single()))
        assertEquals(listOf(hex(report("4b 80 16 02 00 00")), hex(report("4b 80 16 02 01 00"))), WalkPlaySettings.readRequests(rows.getValue("balance")).map(::hex))
        fun decode(id: String, reply: String) = WalkPlaySettings.decode(rows.getValue(id), report(reply))
        assertEquals(0, decode("dac-filter", "4b 80 11 01 01")); assertEquals(4, decode("dac-filter", "4b 80 11 01 05"))
        assertNull(decode("dac-filter", "4b 80 11 01 00")); assertNull(decode("dac-filter", "4b 80 11 01 06"))
        assertEquals(1, decode("work-mode", "4b 80 1d 01 01")); assertNull(decode("work-mode", "4b 80 1d 01 02"))
        assertEquals(0, decode("gain-mode", "4b 80 19 01 00")); assertEquals(1, decode("gain-mode", "4b 80 19 01 01")); assertNull(decode("gain-mode", "4b 80 19 01 02"))   // 0 Low, 1 High
        assertEquals(0, decode("mic", "4b 80 02 02 00"))                  // the Micro's CAP reply: most likely mic 0
        assertEquals(-15, decode("mic", "4b 80 02 02 00 f1")); assertEquals(15, decode("mic", "4b 80 02 02 00 0f"))
        // the balance: r != 0 is attenuation 256 - r, outside 0..15 is null; channel 0 (left) minus channel 1 (right), so the right channel attenuated reads negative (sound to the left)
        val c0 = report("4b 80 16 02 00 00 00"); val c1 = report("4b 80 16 02 01 00 fa")
        assertEquals(-6, WalkPlaySettings.balanceValue(c0, c1)); assertEquals(0, WalkPlaySettings.balanceChannel(c0)); assertEquals(1, WalkPlaySettings.balanceChannel(c1))
        assertEquals(6, WalkPlaySettings.balanceValue(report("4b 80 16 02 00 00 fa"), report("4b 80 16 02 01 00 00")))
        assertEquals(0, WalkPlaySettings.balanceValue(c0, report("4b 80 16 02 01 00 00"))); assertEquals(-15, WalkPlaySettings.balanceValue(c0, report("4b 80 16 02 01 00 f1")))
        assertEquals(3, WalkPlaySettings.balanceValue(report("4b 80 16 02 00 00 f9"), report("4b 80 16 02 01 00 fc")))               // both attenuated: their difference
        assertEquals(6, decode("balance", "4b 80 16 02 01 00 fa")); assertNull(decode("balance", "4b 80 16 02 01 00 ef")); assertNull(decode("balance", "4b 80 16 02 01 00 01"))   // 17 and 255 steps
        assertNull(WalkPlaySettings.balanceValue(c0, report("4b 80 16 02 01 00 ef")))
        // a reply is only a full read report of the row's command (a write echo or a short report is not)
        val filter = rows.getValue("dac-filter")
        assertTrue(WalkPlaySettings.isReply(filter, report("4b 80 11 01 02")))
        assertFalse(WalkPlaySettings.isReply(filter, report("4b 01 11 01 02"))); assertFalse(WalkPlaySettings.isReply(filter, report("4b 80 19 01 02")))
        assertFalse(WalkPlaySettings.isReply(filter, report("4b 80 11 01 02").copyOf(10)))
        val balance = rows.getValue("balance")
        assertTrue(WalkPlaySettings.isReply(balance, c1, 1)); assertFalse(WalkPlaySettings.isReply(balance, c1, 0))
    }

    // ---- the session: settings read and write ---------------------------------------------------------------------------------------------------------------

    @Test fun `readSettings asks each row the plan's way, and a silent DAC is a null value, never an error`() {
        val dac = Dac(trn).also { it.filter = 3; it.work = 1; it.gain = 1; it.mic = -4; it.balanceR1 = 250 }   // channel 1 attenuated by 6: balance -6
        val got = WalkPlaySession(trn, dac).readSettings().associate { it.id to it.value }
        assertEquals(mapOf("dac-filter" to 3, "work-mode" to 1, "gain-mode" to 1, "balance" to -6, "mic" to -4), got)
        assertTrue(dac.writes().isEmpty())
        // the Micro answers none of the TRN's rows: three tries each, then null, and its mic is still read
        val quiet = Dac(micro).also { it.silent += listOf(0x11, 0x1D, 0x19, 0x16); it.mic = 2 }
        val asked = WalkPlaySession(micro, quiet).readSettings(WalkPlaySettings.of(trn)).associate { it.id to it.value }
        assertEquals(mapOf("dac-filter" to null, "work-mode" to null, "gain-mode" to null, "balance" to null, "mic" to 2), asked)
        assertEquals(3, quiet.sent().count { it == hex(report("4b 80 11 00")) })
        assertTrue(quiet.writes().isEmpty())
    }

    @Test fun `writeSetting reads before, writes the one frame, reads after and keeps the value the DAC held`() {
        val dac = Dac(trn).also { it.filter = 1 }
        val s = WalkPlaySession(trn, dac)
        val r = s.writeSetting("dac-filter", 3, explicitHold = true)
        assertTrue(r.verified, r.reason); assertEquals(3, r.readback); assertEquals(1, s.lastSettingBefore)
        assertEquals(listOf(hex(report("4b 01 11 01 04"))), dac.writes())
        assertEquals(listOf(hex(report("4b 80 11 00")), hex(report("4b 01 11 01 04")), hex(report("4b 80 11 00"))), dac.sent())
        // the vendor's flash save only when asked for, right after the write
        val saved = Dac(trn)
        WalkPlaySession(trn, saved).writeSetting("dac-filter", 2, explicitHold = true, save = true)
        assertEquals(listOf(hex(report("4b 01 11 01 03")), hex(report("4b 01 01 00"))), saved.writes())
        assertEquals(2, saved.filter)
        // the balance is two reports, channel 1 first, and reads back as their difference
        val bal = Dac(trn).also { it.balanceR1 = 250 }
        val br = WalkPlaySession(trn, bal).writeSetting("balance", 5, explicitHold = true)
        assertTrue(br.verified, br.reason); assertEquals(5, br.readback)
        assertEquals(listOf(hex(report("4b 01 16 04 01 00 00 00")), hex(report("4b 01 16 04 00 00 fb 00"))), bal.writes())
        assertEquals(listOf(0, 251), listOf(bal.balanceR1, bal.balanceR0))
        // the gain mode: Low and High, one frame
        val gdac = Dac(trn)
        val gr = WalkPlaySession(trn, gdac).writeSetting("gain-mode", 1, explicitHold = true)
        assertTrue(gr.verified, gr.reason); assertEquals(listOf(hex(report("4b 01 19 01 01"))), gdac.writes()); assertEquals(1, gdac.gain)
        // the TRN ignores the mic write: the row is read only there and no frame goes out
        val noMic = Dac(trn)
        assertFailsWith<IllegalArgumentException> { WalkPlaySession(trn, noMic).writeSetting("mic", 3, explicitHold = true) }
        assertTrue(noMic.writes().isEmpty())
        // the Micro and the Echo-A: the mic row is read only too (the DACs take it for some values only), so no frame goes out
        for (p in listOf(micro, echo)) {
            val d = Dac(p)
            assertFailsWith<IllegalArgumentException> { WalkPlaySession(p, d).writeSetting("mic", 7, explicitHold = true) }
            assertTrue(d.writes().isEmpty(), p.id)
        }
    }

    /** The AFUL EMBER-01 as measured on 04.12.2026: half the shelf gain in the register, AUTO preamp 0, channel 1 of the balance the left one, no `01 05` / `01 17`, a lost frame sent again. */
    @Test fun `the EMBER-01 writes what it was measured to play`() = Proven.asChannel(BuildChannel.PERF) {
        val ember = WalkPlayProfiles.ember01
        // its record wins over the PEAK-only rule of an ADDED SchemeNo18 DAC (AddedDac.offeredTypes goes by the product id): all five types, no added entry
        val found = TestDac.findDevice(0x3302, 0x44D9, "AFUL EMBER-01")!!
        assertNull(found.added)
        assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF, FilterType.LOW_PASS, FilterType.HIGH_PASS), found.caps.types.toSet())
        fun eq(vararg b: Band, preamp: Double? = null) = Profile(id = "e", name = "e", bands = b.toList(), preampDb = preamp, createdAt = 0, updatedAt = 0)
        fun ready(p: Profile) = ember.protocol.plan(p).let { it as? DevicePlan.Ready ?: error(it.toString()) }
        fun regs(p: DevicePlan.Ready, n: Int) = p.bands.take(n).map { it.registers().let { r -> listOf(r.typeCode, r.freq, r.gain256) } }
        val ls = { g: Double -> Band("l", FilterType.LOW_SHELF, 105.0, g, 0.7) }
        val pk = { g: Double -> Band("p", FilterType.PEAK, 1000.0, g, 1.0) }
        // up to +5 dB the DAC's own 5 dB are enough: the bands as they are, a shelf with half its gain (it plays twice its register), the preamp register 0
        val small = eq(ls(4.0), pk(4.0)); val plan = ready(small)
        assertEquals(0, plan.preampDb); assertEquals(listOf(listOf(1, 105, 512), listOf(2, 1000, 1024)), regs(plan, 2)); assertEquals(0.0, ember.protocol.shownPreamp(small))
        assertEquals(4.0, WalkPlay.intendedGain(512, FilterType.LOW_SHELF, ember.caps))
        // AUTO, a boosted shelf above that: the opposite shelf, the same shape 8 dB lower, no band spent; AUTO reads what it takes off beyond the DAC's own 5 dB, and MANUAL starts as loud
        val bass = eq(ls(8.0)); assertEquals(listOf(listOf(3, 105, -1024), listOf(2, 64, 0)), regs(ready(bass), 2)); assertEquals(0, ready(bass).preampDb)
        assertEquals(-3.0, ember.protocol.shownPreamp(bass), 1e-9); assertEquals(-3.0, ember.protocol.manualForAuto(bass.bands)!!, 1e-9)
        // AUTO, a peak: a cut band in front, only as deep as needed; a +1 dB peak too, because the DAC takes nothing off by itself there
        assertEquals(listOf(listOf(1, 20000, -512), listOf(2, 1000, 2304)), regs(ready(eq(pk(9.0))), 2)); assertEquals(-4.0, ember.protocol.shownPreamp(eq(pk(9.0))), 1e-9)
        assertEquals(listOf(listOf(1, 20000, -128), listOf(2, 1000, 256)), regs(ready(eq(pk(1.0))), 2))
        // two +1 dB peaks on one frequency: +2 dB that the DAC makes no room for, no register being above 1 (run 2026-12-05-aful-ember-01-32); the same for the resonance of a pass filter
        assertEquals(listOf(listOf(1, 20000, -256), listOf(2, 1000, 256), listOf(2, 1000, 256)), regs(ready(eq(pk(1.0), pk(1.0))), 3))
        assertEquals(listOf(1, 20000, -1280), regs(ready(eq(Band("lp", FilterType.LOW_PASS, 5000.0, 0.0, 3.0))), 1)[0])
        // several boosts (run 2026-12-05-aful-ember-01-23): one left boosted keeps the DAC's 5 dB on, so the cut band is the louder answer than the bass shelf turned round
        assertEquals(listOf(1, 20000), regs(ready(eq(ls(7.0), Band("c", FilterType.PEAK, 200.0, -2.0, 1.0), Band("m", FilterType.PEAK, 3000.0, 4.0, 1.4), Band("t", FilterType.HIGH_SHELF, 8000.0, 6.0, 0.7))), 1)[0].take(2))
        // a preamp set by hand: as deep as AUTO's cut or deeper, AUTO's bands go out and the register holds the rest, as loud as the plain bands with the whole of it; shallower, the bands as they are and the value in the register
        val manual = ready(eq(ls(8.0), preamp = -8.0)); assertEquals(-5, manual.preampDb); assertEquals(listOf(listOf(3, 105, -1024)), regs(manual, 1)); assertEquals(-8.0, ember.protocol.shownPreamp(eq(ls(8.0), preamp = -8.0)))
        val shallow = ready(eq(ls(8.0), preamp = -2.0)); assertEquals(-2, shallow.preampDb); assertEquals(listOf(listOf(1, 105, 1024)), regs(shallow, 1))
        val fine = ready(eq(ls(4.0), preamp = -6.0)); assertEquals(-6, fine.preampDb); assertEquals(listOf(listOf(1, 105, 512)), regs(fine, 1))
        // half a dB of a shelf turned round: AUTO reads -1.5, MANUAL starts on the next whole dB, never louder
        assertEquals(-1.5, ember.protocol.shownPreamp(eq(ls(6.5))), 1e-9); assertEquals(-2.0, ember.protocol.manualForAuto(listOf(ls(6.5)))!!, 1e-9)
        // all ten bands in use: refused with the reason, a rest of up to 1 dB goes out
        val ten = { g: Double -> eq(pk(g), *Array(9) { Band("x$it", FilterType.PEAK, 100.0 + it, -0.5, 8.0) }) }
        assertEquals(listOf(SendBlocked.autoNoBand(10)), (ember.protocol.plan(ten(9.0)) as DevicePlan.Rejected).issues); assertEquals(SendBlocked.autoNoBand(10), ember.protocol.autoRefusal(ten(9.0).bands))
        assertEquals(10, ready(ten(5.5)).bands.size); assertNull(ember.protocol.autoRefusal(ten(5.5).bands))
        // a stack no cut band takes down, with bands free: refused with the number
        assertEquals(listOf(SendBlocked.auto(-24, -17)), (ember.protocol.plan(eq(pk(12.0), pk(12.0))) as DevicePlan.Rejected).issues)
        // one band frame is lost: the whole send goes out once more and reads back
        val dac = Dac(ember, 0).also { it.dropOnce += WalkPlay.CMD_PEQ }
        val r = WalkPlaySession(ember, dac).writePlan(plan, explicitHold = true)
        assertTrue(r.verified, r.reason)
        val once = WalkPlay.addedWriteSequence(plan.bands, 0.0, 0).map { hex(it.report) }
        assertEquals(once + once, dac.writes())
        assertTrue(dac.writes().none { it.startsWith("4b 01 05") || it.startsWith("4b 01 17") })
        // balance: to the left = the right channel (0) quieter, to the right = the left one (1)
        assertEquals(listOf("dac-filter", "balance", "volume", "mic"), WalkPlaySettings.of(ember).map { it.id })
        // FILTER plays a moment at full volume when the music goes on after it: written over an inaudible noise only, and not even a review build has the row until that is proven
        assertTrue(WalkPlaySettings.row(ember, "dac-filter").quietWrite); assertEquals(WalkPlaySettings.EMBER_FILTER_VERIFIED, WalkPlaySettings.offered(ember).any { it.id == "dac-filter" })
        for (t in 1..6) assertNull(WalkPlayGuard.refusal(report("4b 01 11 01 0$t").copyOfRange(1, WalkPlay.REPORT_SIZE), ember, WalkPlayGuard.Context.NORMAL))
        val row = WalkPlaySettings.row(ember, WalkPlaySettings.BALANCE)
        assertEquals(listOf("4b 01 16 04 01 00 00", "4b 01 16 04 00 00 fa"), WalkPlaySettings.writeReports(row, -6).map { hex(it).take(20) })
        val b = Dac(ember, 0)
        assertTrue(WalkPlaySession(ember, b).writeSetting("balance", 6, explicitHold = true).verified); assertEquals(0 to 250, b.balanceR0 to b.balanceR1)
        for (bad in listOf("4b 01 05 00", "4b 01 17 00", "4b 01 04 00", "4b 01 19 01 00", "4b 01 11 01 00", "4b 01 11 01 07", "4b 01 1d 01 01", "4b 01 01 00"))
            assertNotNull(WalkPlayGuard.refusal(report(bad).copyOfRange(1, WalkPlay.REPORT_SIZE), ember, WalkPlayGuard.Context.NORMAL), bad)
    }

    /** The EMBER-01's FILTER carries the six official AKM AK4493SEQ names (register 0x11 = 1..6, Short Delay on 1-2, Low Dispersion Short Delay on 6) with short labels; the TRN, the Max and the Space II keep the WalkPlay tool's five. */
    @Test fun `the EMBER-01 filter has the AKM names and reads 0 to 5, the TRN keeps its five names and 0 to 4`() = Proven.asChannel(BuildChannel.PERF) {
        val ember = WalkPlaySettings.row(WalkPlayProfiles.ember01, "dac-filter")
        assertEquals(listOf("SHORT DELAY SHARP ROLL-OFF", "SHORT DELAY SLOW ROLL-OFF", "SHARP ROLL-OFF", "SLOW ROLL-OFF", "SUPER SLOW ROLL-OFF", "LOW DISPERSION SHORT DELAY"), ember.options)
        assertEquals(listOf("SD SHARP", "SD SLOW", "SHARP", "SLOW", "SUPER SLOW", "LOW DISP"), ember.shortOptions)
        assertEquals("SD SHARP", ember.shortOption(0)); assertEquals("LOW DISP", ember.shortOption(5))
        assertTrue(ember.quietWrite); assertEquals(WalkPlaySettings.EMBER_FILTER_VERIFIED, ember.writeVerified)
        for (reg in 1..6) assertEquals(reg - 1, WalkPlaySettings.decode(ember, report("4b 80 11 01 0$reg")), "register $reg")
        assertNull(WalkPlaySettings.decode(ember, report("4b 80 11 01 00"))); assertNull(WalkPlaySettings.decode(ember, report("4b 80 11 01 07")))
        assertEquals(hex(report("4b 01 11 01 05")), hex(WalkPlaySettings.writeReports(ember, 4).single()))
        assertEquals(hex(report("4b 01 11 01 06")), hex(WalkPlaySettings.writeReports(ember, 5).single()))
        val dac = Dac(WalkPlayProfiles.ember01, 0)
        assertTrue(WalkPlaySession(WalkPlayProfiles.ember01, dac).writeSetting("dac-filter", 5, explicitHold = true).verified); assertEquals(5, dac.filter)
        for (p in listOf(WalkPlayProfiles.trn, WalkPlayProfiles.max, WalkPlayProfiles.space2)) {
            val row = WalkPlaySettings.row(p, "dac-filter")
            assertEquals(listOf("FAST-LL", "FAST-PC", "SLOW-LL", "SLOW-PC", "NON-OS"), row.options, p.name)
            assertTrue(row.shortOptions.isEmpty(), p.name)
            assertEquals(4, WalkPlaySettings.decode(row, report("4b 80 11 01 05")), p.name); assertNull(WalkPlaySettings.decode(row, report("4b 80 11 01 06")), p.name)
        }
    }

    /** The EMBER-01's VOLUME is the USB Audio volume of its Feature Unit (dac-lab run 2026-12-05-aful-ember-01-30-mac-controls): class requests on the control pipe, both channels alike, no HID frame and no flash save. */
    @Test fun `the EMBER-01 volume goes out as two class requests and is read back`() = Proven.asChannel(BuildChannel.PERF) {
        val ember = WalkPlayProfiles.ember01
        val unit = sortedMapOf(0x0201 to 0, 0x0202 to 0); val calls = ArrayList<String>(); var deaf = false
        val dac = object : NativePort by Dac(ember, 0) {
            override fun classRequest(toDevice: Boolean, request: Int, value: Int, entity: Int, data: ByteArray): Int {
                if (deaf || request != 1 || entity != 0x0A || value !in unit) return -1
                if (toDevice) unit[value] = (data[0].toInt() and 255) or (data[1].toInt() shl 8) else { data[0] = unit.getValue(value).toByte(); data[1] = (unit.getValue(value) shr 8).toByte() }
                calls += "%s %04x %s".format(if (toDevice) "set" else "get", value, hex(data)); return 2
            }
            override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) = error("no HID frame")
        }
        val s = WalkPlaySession(ember, dac)
        val row = WalkPlaySettings.row(ember, WalkPlaySettings.VOLUME)
        assertEquals(listOf(-160, 0, 2), listOf(row.min, row.max, row.scale))
        assertTrue(s.writeSetting("volume", -40, explicitHold = true).verified) // -20 dB
        assertEquals(listOf("get 0201 00 00", "get 0202 00 00", "set 0201 00 ec", "set 0202 00 ec", "get 0201 00 ec", "get 0202 00 ec"), calls)
        assertTrue(s.writeSetting("volume", -1, explicitHold = true).verified); assertEquals(listOf(-128, -128), unit.values.toList())
        unit[0x0201] = -10 * 256; assertEquals(-1, s.readSettings(listOf(row)).single().value) // set apart by another program: the louder one
        assertFailsWith<IllegalArgumentException> { s.writeSetting("volume", 1, explicitHold = true) }
        deaf = true; assertNull(s.readSettings(listOf(row)).single().value); assertFailsWith<java.io.IOException> { s.writeSetting("volume", -2, explicitHold = true) }
        // nothing else leaves on the control pipe, and nothing at all for another DAC
        fun refused(p: WalkPlayProfile = ember, set: Boolean = true, request: Int = 1, value: Int = 0x0201, entity: Int = 0x0A, raw: Int = -256) =
            WalkPlayGuard.classRefusal(p, set, request, value, entity, byteArrayOf(raw.toByte(), (raw shr 8).toByte())) != null
        assertFalse(refused()); assertFalse(refused(set = false)); assertFalse(refused(value = 0x0202, raw = -80 * 256)); assertFalse(refused(raw = 0))
        for (bad in listOf(refused(raw = 128), refused(raw = -80 * 256 - 128), refused(raw = -100), refused(value = 0x0200), refused(value = 0x0203), refused(value = 0x0101), refused(request = 2), refused(entity = 1),
            refused(WalkPlayProfiles.space2), refused(WalkPlayProfiles.max, set = false))) assertTrue(bad)
        // what a release has: the DAC is written, and its page shows the rows the flags open
        Proven.asChannel(BuildChannel.RELEASE) {
            assertFalse(TestDac.AFUL_EMBER_01.readOnly)
            assertEquals(listOfNotNull("dac-filter", "balance", "volume".takeIf { WalkPlaySettings.EMBER_VOLUME_VERIFIED }, "mic"), TestDac.AFUL_EMBER_01.settings.map { it.id })
        }
    }

    /** The cut band and the turned shelf are Contour's, so a read gives back the EQ the person set ([EmberHeadroom.originals]); what another tool left in the registers comes in as it stands. */
    @Test fun `the EMBER-01 reads back the EQ that was set, not the bands its headroom is made of`() = Proven.asChannel(BuildChannel.PERF) {
        val ember = WalkPlayProfiles.ember01.protocol
        val caps = ember.caps
        fun b(t: FilterType, hz: Double, db: Double, q: Double = 0.7) = Band("x", t, hz, db, q)
        fun replies(writes: List<WalkPlay.BandWrite>) = writes.map { w -> ember.parseBand(WalkPlay.bandWriteReport(w, 0).also { it[1] = WalkPlay.READ.toByte(); it[3] = 0 }, w.index) }
        fun shape(l: List<Band>) = l.map { Triple(it.type, it.freqHz, kotlin.math.round(it.gainDb * 10) / 10) }
        fun profile(bands: List<Band>, preamp: Double?) = Profile(id = "e", name = "e", bands = bands, preampDb = preamp, createdAt = 0, updatedAt = 0)
        val ls = FilterType.LOW_SHELF; val hs = FilterType.HIGH_SHELF; val pk = FilterType.PEAK
        val autoEq = listOf(b(ls, 105.0, 6.3), b(pk, 200.0, -2.1, 1.0), b(pk, 450.0, 1.2, 1.4), b(pk, 900.0, -1.5, 2.0), b(pk, 1800.0, 2.0, 1.8), b(pk, 3000.0, 4.1, 1.4), b(pk, 4500.0, -2.5, 3.0), b(pk, 6000.0, -4.0, 4.0), b(pk, 8500.0, 2.0, 2.0), b(hs, 10000.0, -3.2))
        val eqs = listOf(
            "bass shelf" to listOf(b(ls, 105.0, 8.0)), "treble shelf" to listOf(b(hs, 3000.0, 12.0, 0.71)), "both shelves" to listOf(b(ls, 105.0, 6.5), b(hs, 6000.0, 6.0)),
            "peak" to listOf(b(pk, 1000.0, 9.0, 1.0)), "small peak" to listOf(b(pk, 1000.0, 1.0, 1.0)), "a treble cut stays a cut" to listOf(b(pk, 100.0, 7.3, 0.8), b(hs, 10000.0, -8.0)),
            "a bass cut stays a cut" to listOf(b(ls, 80.0, -9.0), b(pk, 3000.0, 6.7, 1.4)), "shelf and peaks" to listOf(b(ls, 105.0, 7.0), b(pk, 200.0, -2.0, 1.0), b(pk, 3000.0, 4.0, 1.4), b(hs, 8000.0, 6.0)),
            "ten bands" to autoEq, "pass filters" to listOf(b(FilterType.HIGH_PASS, 30.0, 0.0), b(pk, 60.0, 8.0, 1.0)), "nothing to protect" to listOf(b(ls, 105.0, 4.0), b(pk, 3000.0, 3.0, 1.4)),
        )
        for ((name, bands) in eqs) for (preamp in listOf(null, -14.0, -2.0)) {
            val sent = ember.plan(bands, preamp) as? DevicePlan.Ready ?: error("$name $preamp: ${ember.plan(bands, preamp)}")
            assertTrue(ember.matches(profile(bands, preamp), sent.bands.map { it.registers() }, sent.preampDb), "$name $preamp: ON DAC")
            val back = (ember.importExact(replies(sent.bands), sent.preampDb) as DacImport.Ready).eq
            assertEquals(shape(bands), shape(back.bands), "$name $preamp")
            assertEquals(preamp.takeIf { sent.preampDb != 0 }, back.preampDb, "$name $preamp") // a preamp by hand that is exactly AUTO's cut is AUTO
            // and it is the EQ on the DAC: shown as ON DAC, sent again as the same registers
            assertTrue(ember.matches(profile(back.bands, back.preampDb), sent.bands.map { it.registers() }, sent.preampDb), "$name $preamp: read back")
            // the rig gets the registers as they stand, with a number for the preamp, and writes the same ones again
            val raw = (ember.importExact(replies(sent.bands), sent.preampDb, asHeld = true) as DacImport.Ready).eq
            assertEquals(sent.preampDb.toDouble(), raw.preampDb, name)
        }
        // an EQ of the maker's tool, or of Contour 1.9.2 (an added DAC: PEAK bands and AUTO in the register): boosts nothing protects, a deep preamp behind them
        val old = List(10) { i -> if (i == 0) WalkPlay.bandWrite(0, b(pk, 1000.0, 9.0, 1.0), caps) else ember.flatPlan().bands[i] }
        val read = (ember.importExact(replies(old), -9) as DacImport.Ready).eq
        assertEquals(-9.0, read.preampDb); assertEquals(shape(listOf(b(pk, 1000.0, 9.0))), shape(read.bands))
        assertTrue(ember.matches(profile(read.bands, read.preampDb), old.map { it.registers() }, -9), "ON DAC, no second profile at the next plug")
        val again = ember.plan(read.bands, read.preampDb) as DevicePlan.Ready
        assertEquals(-5, again.preampDb); assertEquals(20000, again.bands[0].registers().freq) // sent from Contour it is protected, as loud as before
        // the factory state: one flat band, AUTO
        (ember.importExact(replies(ember.flatPlan().bands), 0) as DacImport.Ready).eq.let { assertEquals(1, it.bands.size); assertNull(it.preampDb) }
    }

    @Test fun `the Space II plays an EQ with a boost at -5 or below, AUTO makes the rest of the room with a cut band, and the PREAMP row says what it plays`() {
        val space2 = WalkPlayProfiles.space2
        fun pk(gain: Double) = Band("a", FilterType.PEAK, 1000.0, gain, 1.0)
        fun low(gain: Double) = Band("b", FilterType.LOW_SHELF, 100.0, gain, 0.7)
        /** band, preamp by hand or AUTO, what it plays, the cut band, the register */
        for ((band, asked, played, cut, register) in listOf(
            listOf(pk(3.0), null, -5, 0, 0), listOf(pk(6.0), null, -6, 1, 0), listOf(pk(12.0), null, -12, 7, 0), listOf(low(6.0), null, -6, 1, 0),
            listOf(pk(1.0), null, -1, 1, 0), listOf(pk(4.0), 0.0, -5, 0, 0), listOf(pk(4.0), -2.0, -5, 0, 0), listOf(pk(4.0), -8.0, -8, 0, -3), listOf(pk(9.0), -7.0, -7, 2, 0),
            listOf(pk(-6.0), null, 0, 0, 0), listOf(pk(-6.0), -3.0, -3, 0, -3))) {
            val name = "${(band as Band).type} ${band.gainDb}, preamp $asked"
            val eq = profile(listOf(band), asked as Double?)
            val dac = Dac(space2, 0); val session = WalkPlaySession(space2, dac)
            val plan = session.plan(eq) as DevicePlan.Ready
            assertEquals(played, plan.preampDb, name)
            assertEquals((played as Int).toDouble(), TestDac.SPACE_2.shownPreamp(eq), "$name: the row")
            val first = plan.bands[0].registers()
            assertEquals(if (cut == 0) 1000 to null else 23500 to -(cut as Int) * 256, first.freq to first.gain256.takeIf { first.freq == 23500 }, "$name: slot 1")
            assertTrue(session.writePlan(plan, explicitHold = true).verified, name)
            assertEquals("4b 01 03 02 00 %02x".format((register as Int) and 0xFF), dac.writes().last { it.startsWith("4b 01 03") }.take(17), "$name: the register")
        }
    }

    @Test fun `a Space II send that lost band 1 or 10 goes out whole once more, also when that band had not changed`() {
        val space2 = WalkPlayProfiles.space2
        fun plan(gain: Double) = space2.protocol.plan(profile(listOf(Band("a", FilterType.PEAK, 1000.0, gain, 1.0)), -6.0)) as DevicePlan.Ready
        val once = space2.writeSequence(plan(-3.0), 0).map { hex(it.report) }
        assertTrue(once.none { it.startsWith("4b 01 05") || it.startsWith("4b 01 17") })
        // frames 1 and 2 are the stand-ins, 3 is band 1 and 12 band 10, a flat spare in both EQs
        for (lost in listOf(3, 12)) {
            val dac = Dac(space2, 0); val session = WalkPlaySession(space2, dac)
            assertTrue(session.writePlan(plan(3.0), explicitHold = true).verified)
            val before = dac.writes().size
            dac.dropBand = lost
            val r = session.writePlan(plan(-3.0), explicitHold = true)
            assertTrue(r.verified, r.reason)
            assertEquals(once + once, dac.writes().drop(before), "band frame $lost lost")
        }
    }

    @Test fun `a Space II setting SET that did not land goes out once more with its save and is read again, the other DACs send it once`() {
        val space2 = WalkPlayProfiles.space2
        val dropped = Dac(space2).also { it.gain = 1; it.dropOnce += WalkPlaySettings.CMD_GAIN_MODE }
        val r = WalkPlaySession(space2, dropped).writeSetting("gain-mode", 0, explicitHold = true)
        assertTrue(r.verified, r.reason); assertEquals(0, dropped.gain)
        assertEquals(listOf(hex(report("4b 80 19 00")), hex(report("4b 01 19 01 00")), hex(report("4b 80 19 00")), hex(report("4b 01 19 01 00")), hex(report("4b 80 19 00"))), dropped.sent())
        // the mic write's flash save goes out again with it
        val mic = Dac(space2).also { it.dropOnce += WalkPlaySettings.CMD_MIC }
        WalkPlaySession(space2, mic).writeSetting("mic", 3, explicitHold = true, save = true)
        val once = WalkPlaySettings.writeReports(WalkPlaySettings.row(space2, "mic"), 3).map(::hex) + hex(WalkPlaySettings.saveReport())
        assertEquals(once + once, mic.writes())
        // a SET the DAC never takes: sent twice, then reported with both numbers
        val deaf = Dac(space2).also { it.ignored += WalkPlaySettings.CMD_WORK_MODE }
        val d = WalkPlaySession(space2, deaf).writeSetting("work-mode", 1, explicitHold = true)
        assertFalse(d.verified); assertEquals("the DAC reads 0, wrote 1", d.reason); assertEquals(2, deaf.writes().size)
        // the TRN (and every other WalkPlay DAC) sends it once, as its proven logs do
        val trnDrop = Dac(trn).also { it.gain = 1; it.dropOnce += WalkPlaySettings.CMD_GAIN_MODE }
        val t = WalkPlaySession(trn, trnDrop).writeSetting("gain-mode", 0, explicitHold = true)
        assertFalse(t.verified); assertEquals("the DAC reads 1, wrote 0", t.reason); assertEquals(1, trnDrop.writes().size)
    }

    @Test fun `a setting write that does not stick is reported with both numbers, a refused one leaves no frame`() {
        val dac = Dac(trn).also { it.ignored += WalkPlaySettings.CMD_WORK_MODE }
        val r = WalkPlaySession(trn, dac).writeSetting("work-mode", 1, explicitHold = true)
        assertFalse(r.verified); assertEquals("the DAC reads 0, wrote 1", r.reason)
        // refused before the first frame: no HOLD TO SEND, a row the DAC lacks, a balance or a gain mode outside the row
        val none = Dac(micro)
        val s = WalkPlaySession(micro, none)
        assertFailsWith<IllegalArgumentException> { s.writeSetting("mic", 1, explicitHold = false) }
        assertFailsWith<IllegalArgumentException> { s.writeSetting("dac-filter", 1, explicitHold = true) }
        assertFailsWith<IllegalArgumentException> { s.writeSetting("mic", 16, explicitHold = true) }
        val tdac = Dac(trn)
        for (v in listOf(16, -16)) assertFailsWith<IllegalArgumentException>("balance $v") { WalkPlaySession(trn, tdac).writeSetting("balance", v, explicitHold = true) }
        assertFailsWith<IllegalArgumentException> { WalkPlaySession(trn, tdac).writeSetting("gain-mode", 2, explicitHold = true) }
        assertTrue(none.events.isEmpty()); assertTrue(tdac.events.isEmpty())
    }

    // ---- the factory reset --------------------------------------------------------------------------------------------------------------------------------------

    /** The vendor's eight band frames of `resetDevice` as the decoded web tool holds them (WPW 1217101-1218102), after the 4b report id. */
    private val vendorBands = listOf(
        "01 09 18 00 00 00 00 00 00 00 40 0d 82 47 80 c5 aa b8 3f f3 7d b8 7f 3b 55 47 c0 32 00 c0 00 00 00 02 00 01",
        "01 09 18 00 01 00 00 00 00 00 40 83 41 1e 81 f1 86 e4 3e 7d be e1 7e 0f 79 1b c1 c8 00 c0 00 00 00 02 00 01",
        "01 09 18 00 02 00 00 00 00 00 40 cf ab cc 82 ae 7f 44 3d 31 54 33 7d 52 80 bb c2 f4 01 c0 00 00 00 02 00 01",
        "01 09 18 00 03 00 00 00 00 00 40 70 49 9c 85 d1 f0 a6 3a 90 b6 63 7a 2f 0f 59 c5 e8 03 c0 00 00 00 02 00 01",
        "01 09 18 00 04 00 00 00 00 00 40 48 b7 14 8e e0 14 76 33 b8 48 eb 71 20 eb 89 cc c4 09 c0 00 00 00 02 00 01",
        "01 09 18 00 05 00 00 00 00 00 40 77 da 2e 9c 18 40 69 29 89 25 d1 63 e8 bf 96 d6 88 13 c0 00 00 00 02 00 01",
        "01 09 18 00 06 00 00 00 00 00 40 fe 25 c4 b7 04 78 0c 1b 02 da 3b 48 fc 87 f3 e4 10 27 c0 00 00 00 02 00 01",
        "01 09 18 00 07 00 00 00 00 00 40 7b 7a 3f d2 59 fb 59 12 85 85 c0 2d a7 04 a6 ed 98 3a c0 00 00 00 02 00 01")

    /** The whole sequence in the plan's order: preamp 0, eight bands, TEMP_WRITE, flash, 01 05 01..04, 01 17 00. */
    private val planSequence: List<String> =
        listOf("4b 01 03 02 00 00") + vendorBands.map { "4b $it" } + listOf("4b 01 0a 04 00 00 ff ff", "4b 01 01 00", "4b 01 05 01", "4b 01 05 02", "4b 01 05 03", "4b 01 05 04", "4b 01 17 00")

    private fun ticketFor(profile: WalkPlayProfile, session: WalkPlaySession): Pair<WalkPlayResetBackup, WalkPlayResetTicket> {
        val flow = WalkPlayResetFlow(profile)
        val backup = session.captureForReset(true, 1_000L)
        flow.begin(backup)
        return backup to flow.confirm(ownerConsent = true)
    }

    @Test fun `the reset sequence is the plan's six steps in its order, the vendor's eight band frames byte for byte, on all three DACs`() {
        for (p in listOf(micro, echo, trn)) {
            val dac = Dac(p)
            val session = WalkPlaySession(p, dac)
            val (_, ticket) = ticketFor(p, session)
            dac.events.clear()
            val sent = session.factoryReset(ticket)
            assertEquals(planSequence.map { hex(report(it)) }, dac.sent(), p.id)
            assertEquals(WalkPlayResetSent(planSequence.size, null), sent)
            // nothing is asked of the DAC for the settle time after the last frame
            assertEquals("pause:${WalkPlayReset.SETTLE_MS}", dac.events.last(), p.id)
            // the TRN's own write sends 0x21 for 10 bands, the vendor's reset sends 0x18 for 8: the reset keeps the vendor's
            assertTrue(dac.sent().drop(1).take(8).all { it.startsWith("4b 01 09 18") }, p.id)
        }
        // the sequence builder is what the narrator and the bench call: the same reports
        val flowSession = WalkPlaySession(micro, Dac(micro))
        val (_, ticket) = ticketFor(micro, flowSession)
        assertEquals(planSequence.map { hex(report(it)) }, WalkPlayReset.sequence(micro, ticket).map { hex(it.report) })
    }

    @Test fun `a ticket is good for one reset of its own DAC, and the guard is closed again after the reset`() {
        val dac = Dac(micro)
        val s = WalkPlaySession(micro, dac)
        val (_, ticket) = ticketFor(micro, s)
        s.factoryReset(ticket)
        val after = dac.events.size
        assertFailsWith<IllegalArgumentException> { s.factoryReset(ticket) }
        assertEquals(after, dac.events.size)
        // 01 05 01 is refused again once the reset is over
        assertFailsWith<IllegalArgumentException> { s.probeRequest(WalkPlay.report(WalkPlay.WRITE, 0x05, 0x01), 0x05) }
        assertEquals(after, dac.events.size)
        // a ticket of another DAC builds nothing
        val (_, microTicket) = ticketFor(micro, WalkPlaySession(micro, Dac(micro)))
        assertFailsWith<IllegalArgumentException> { WalkPlayReset.sequence(trn, microTicket) }
        // the Max has no reset in Contour
        assertFailsWith<IllegalArgumentException> { WalkPlaySession(WalkPlayProfiles.max, Dac(WalkPlayProfiles.max)).captureForReset(true, 1L) }
    }

    @Test fun `a reset needs a complete backup, the owner's yes and the right order, and the app has none verified`() {
        assertTrue(WalkPlayReset.VERIFIED.isEmpty())
        assertTrue(WalkPlayReset.offered(micro) && WalkPlayReset.offered(echo) && WalkPlayReset.offered(trn) && !WalkPlayReset.offered(WalkPlayProfiles.max))
        for (p in listOf(micro, echo, trn)) assertFalse(WalkPlayReset.enabled(p), p.id)
        val dac = Dac(micro)
        val s = WalkPlaySession(micro, dac)
        assertFailsWith<IllegalArgumentException> { s.captureForReset(false, 1L) }       // an explicit user action
        val backup = s.captureForReset(true, 1L)
        val flow = WalkPlayResetFlow(micro)
        assertFailsWith<IllegalArgumentException> { flow.confirm(true) }                 // not backed up
        assertFailsWith<IllegalArgumentException> { flow.begin(backup.copy(bands = backup.bands.drop(1))) }
        assertFailsWith<IllegalArgumentException> { flow.begin(backup.copy(profileId = "trn")) }
        assertFailsWith<IllegalArgumentException> { flow.begin(backup.copy(preampDb = 3)) }          // EQ permission does not cover reset restore
        for (p in listOf(micro, echo, trn)) {
            val copy = WalkPlaySession(p, Dac(p)).captureForReset(true, 1L)
            assertTrue(copy.copy(preampDb = -30).problems(p).isEmpty())
            for (unsafe in listOf(-31, 1)) {
                val bad = copy.copy(preampDb = unsafe)
                assertFailsWith<IllegalArgumentException> { WalkPlayResetFlow(p).begin(bad) }
                val unit = Dac(p)
                assertFailsWith<IllegalArgumentException> { WalkPlaySession(p, unit).restoreAfterReset(bad) }
                assertTrue(unit.writes().isEmpty())
            }
        }
        assertFailsWith<IllegalArgumentException> { flow.begin(backup.copy(bands = backup.bands.map { it.copy(typeCode = 7) })) }
        flow.begin(backup)
        assertFailsWith<IllegalArgumentException> { flow.begin(backup) }
        assertFailsWith<IllegalArgumentException> { flow.confirm(false) }
        assertFailsWith<IllegalArgumentException> { flow.sent() }
        flow.confirm(true); flow.sent()
        assertFailsWith<IllegalArgumentException> { flow.restored() }
        flow.compared(backup); flow.restored()
        assertEquals(WalkPlayResetFlow.Step.RESTORED, flow.step)
        assertTrue(dac.writes().isEmpty(), "nothing was written: the backup is a read")
    }

    @Test fun `the backup is plain text that reads back exactly, and anything else is refused with the line`() {
        val dac = Dac(trn).also { it.filter = 3; it.work = 1; it.gain = 1; it.mic = -4; it.balanceR1 = 250; it.silent += 0x19 }
        val backup = WalkPlaySession(trn, dac).captureForReset(true, 1_234L)
        assertEquals(10, backup.bands.size)
        assertEquals(mapOf("dac-filter" to 3, "work-mode" to 1, "balance" to -6, "mic" to -4), backup.settings)
        assertEquals(listOf("gain-mode"), backup.unreadSettings)
        assertEquals(backup, WalkPlayResetBackup.parse(backup.toText()))
        assertTrue(backup.problems(trn).isEmpty())
        assertTrue(backup.problems(micro).single().startsWith("The backup is of trn"))
        assertFailsWith<IllegalArgumentException> { WalkPlayResetBackup.parse("something else\n") }
        assertFailsWith<IllegalArgumentException> { WalkPlayResetBackup.parse(backup.toText() + "bogus 1\n") }
        assertFailsWith<IllegalArgumentException> { WalkPlayResetBackup.parse(backup.toText().replace("preamp 0", "preamp x")) }
        assertFailsWith<IllegalArgumentException> { WalkPlayResetBackup.parse(backup.toText() + "setting mic 3\n") }   // a setting twice
        assertTrue(backup.copy(bands = backup.bands.dropLast(2)).problems(trn).single().startsWith("Expected all 10 bands"))
    }

    @Test fun `reset, read after, compare and restore bring the TRN back to what it held, bands 9 and 10 included`() {
        val dac = Dac(trn, slot = 0).also { it.filter = 3; it.work = 1; it.gain = 1; it.mic = -4; it.balanceR1 = 250 }
        val s = WalkPlaySession(trn, dac)
        // a real EQ on the DAC first: three bands and the preamp, and bands 9 and 10 with a peak the reset's eight frames do not cover
        s.write(profile(eq().bands + listOf(
            Band("x", FilterType.PEAK, 3000.0, 2.0, 1.0), Band("y", FilterType.PEAK, 4000.0, 1.0, 1.0), Band("z", FilterType.PEAK, 5000.0, 1.0, 1.0),
            Band("u", FilterType.PEAK, 6000.0, 1.0, 1.0), Band("v", FilterType.PEAK, 7000.0, 1.0, 1.0), Band("w", FilterType.PEAK, 8000.0, 1.0, 1.0),
            Band("q", FilterType.PEAK, 9000.0, 1.0, 1.0)), -6.0), explicitHold = true)
        val before = s.read()
        val flow = WalkPlayResetFlow(trn)
        val taken = s.captureForReset(true, 5L)
        flow.begin(taken)
        val sent = s.factoryReset(flow.confirm(true))
        flow.sent()
        assertNull(sent.note)
        val afterReset = s.captureForReset(true, 5L)
        val changes = flow.compared(afterReset)
        assertTrue(changes.any { it.startsWith("band 1:") } && changes.any { it.startsWith("preamp:") }, changes.toString())
        assertEquals(0, afterReset.preampDb)
        assertEquals(0, dac.filter); assertEquals(0, dac.mic); assertEquals(0, dac.balanceR1)   // the fake's reset cleared the settings
        // the vendor wrote bands 0-7 only: 9 and 10 are what they were (the bench must read them after a reset)
        assertEquals(taken.bands.drop(8), afterReset.bands.drop(8))
        val restore = s.restoreAfterReset(taken)
        flow.restored()
        assertTrue(restore.ok, restore.lines.toString())
        assertTrue(restore.lines.any { it.contains("restored") })
        assertTrue(restore.lines.contains("BALANCE: restored") && restore.lines.contains("GAIN: restored"), restore.lines.toString())   // written back like the filter and the work mode
        assertTrue(restore.lines.any { it.contains("read only") })                     // the mic is a line, never written
        val now = s.read()
        assertEquals(before.bands.map { it.registers }, now.bands.map { it.registers })
        assertEquals(before.preampDb, now.preampDb)
        assertEquals(listOf(3, 1, 1, 0), listOf(dac.filter, dac.work, dac.gain, dac.mic))    // the TRN mic is read only: the reset left 0 and the restore does not write it
        assertEquals(listOf(0, 250), listOf(dac.balanceR0, dac.balanceR1))                   // balance -6: channel 1 attenuated by 6 again
        assertEquals(10, now.bands.size)
    }

    @Test fun `the restore writes the slot byte of its backup into every band row, not the one the DAC reads after the reset`() {
        for (p in listOf(micro, trn)) {
            val backupSlot = if (p == trn) 0 else 101
            val dac = Dac(p, slot = backupSlot).also { it.slotFollowsWrites = true }
            val s = WalkPlaySession(p, dac)
            val flow = WalkPlayResetFlow(p)
            val taken = s.captureForReset(true, 5L)
            assertEquals(backupSlot, taken.slot)
            flow.begin(taken)
            s.factoryReset(flow.confirm(true)); flow.sent()
            dac.slot = 77                                         // the slot byte the DAC reads after the reset is another one
            val after = s.captureForReset(true, 5L)
            assertEquals(77, after.slot)
            flow.compared(after)
            val mark = dac.sent().size
            val restore = s.restoreAfterReset(taken)
            assertTrue(restore.ok, "${p.id} ${restore.lines}")
            val len = if (p == trn) WalkPlay.TRN_BAND_LEN else WalkPlay.BAND_LEN
            val rows = dac.sent().drop(mark).filter { it.startsWith("4b 01 09") }
            val want = taken.writes(p.caps.coefficientRateHz).map { hex(WalkPlay.bandWriteReport(it, taken.slot, len)) }
            val other = taken.writes(p.caps.coefficientRateHz).map { hex(WalkPlay.bandWriteReport(it, 77, len)) }
            assertEquals(want, rows, p.id)
            assertTrue(want.zip(other).all { (a, b) -> a != b }, "the two slot bytes make different rows, so this test can tell them apart")
            assertTrue(rows.all { it.split(" ")[36].toInt(16) == backupSlot }, p.id)
            assertEquals(backupSlot, dac.slot, p.id)
        }
    }

    @Test fun `a reset that changed nothing is reported as no change, and a setting that the restore cannot write is a line not a skip`() {
        val dac = Dac(micro).also { it.resetClearsSettings = false; it.ignoreBands = true; it.mic = 3 }
        val s = WalkPlaySession(micro, dac)
        val flow = WalkPlayResetFlow(micro)
        val taken = s.captureForReset(true, 9L)
        flow.begin(taken)
        s.factoryReset(flow.confirm(true)); flow.sent()
        // the DAC took no notice of the frames: the read after it shows nothing different, so the bench restores nothing
        val changes = flow.compared(s.captureForReset(true, 9L))
        assertTrue(changes.isEmpty(), changes.toString())
        // the mic row is read only on the Micro: the restore names it and writes nothing
        dac.ignoreBands = false
        val bumped = taken.copy(settings = mapOf("mic" to 5))
        val r = s.restoreAfterReset(bumped)
        assertTrue(r.lines.any { it.startsWith("MIC GAIN: read only, not written back") }, r.lines.toString())
        assertEquals(3, dac.mic)
        // a restore with a setting whose write the DAC ignores: NOT restored, named (the TRN's DAC filter is a row that writes)
        val tdac = Dac(trn).also { it.resetClearsSettings = false }
        val ts = WalkPlaySession(trn, tdac)
        val ttaken = ts.captureForReset(true, 9L)
        tdac.ignored += WalkPlaySettings.CMD_DAC_FILTER
        val tr = ts.restoreAfterReset(ttaken.copy(settings = mapOf("dac-filter" to 4)))
        assertFalse(tr.ok)
        assertTrue(tr.lines.any { it.startsWith("FILTER: NOT restored") }, tr.lines.toString())
    }

    @Test fun `the app's restore passes the rows it offers, so the gain mode and the balance are written back like the other settings and the mic is a line`() {
        Proven.asChannel(BuildChannel.PERF) {
            val dac = Dac(trn, slot = 0).also { it.filter = 3; it.work = 1; it.gain = 1; it.mic = -4; it.balanceR1 = 250 }
            val s = WalkPlaySession(trn, dac)
            val flow = WalkPlayResetFlow(trn)
            val taken = s.captureForReset(true, 5L)
            flow.begin(taken)
            s.factoryReset(flow.confirm(true)); flow.sent()
            flow.compared(s.captureForReset(true, 5L))
            val r = s.restoreAfterReset(taken, WalkPlaySettings.offered(trn))
            assertTrue(r.ok, r.lines.toString())
            assertTrue(r.lines.contains("GAIN: restored") && r.lines.contains("BALANCE: restored"), r.lines.toString())
            assertTrue(r.lines.any { it.startsWith("MIC GAIN: read only") }, r.lines.toString())
            assertEquals(listOf(3, 1, 1, 0), listOf(dac.filter, dac.work, dac.gain, dac.mic))   // the TRN mic is read only: not written back
            assertEquals(listOf(0, 250), listOf(dac.balanceR0, dac.balanceR1))
        }
    }

    // ---- the Space II's DRE and VOLUME rows (Tanchjim app 2.5.8.1, Space2Command) ------------------------------------------------------------------------

    @Test fun `the Space II has a DRE toggle and a VOLUME level, both verified, and no other WalkPlay DAC has them`() {
        val space2 = WalkPlayProfiles.space2
        assertEquals(listOf("dac-filter", "work-mode", "gain-mode", "balance", "dre", "volume", "mic"), WalkPlaySettings.of(space2).map { it.id })
        assertTrue(WalkPlaySettings.SPACE2_DRE_VERIFIED && WalkPlaySettings.SPACE2_VOLUME_VERIFIED)
        val dre = WalkPlaySettings.row(space2, WalkPlaySettings.DRE); val vol = WalkPlaySettings.row(space2, WalkPlaySettings.VOLUME)
        assertEquals(listOf("DRE", SettingKind.TOGGLE, listOf("OFF", "ON")), listOf(dre.label, dre.kind, dre.options))
        assertEquals(listOf("VOLUME", SettingKind.LEVEL, 0, 60), listOf(vol.label, vol.kind, vol.min, vol.max))
        assertTrue(dre.writeVerified && vol.writeVerified)
        assertEquals(listOf(0x32, 0x85), listOf(dre.writeCommand, vol.writeCommand))
        assertEquals(WalkPlaySettings.of(space2).map { it.id }, TestDac.SPACE_2.settings.map { it.id })
        for (p in listOf(trn, micro, echo, WalkPlayProfiles.max)) for (id in listOf("dre", "volume")) assertFailsWith<IllegalArgumentException>("${p.id} $id") { WalkPlaySettings.row(p, id) }
    }

    @Test fun `the Space II's DRE and VOLUME reads and writes are the vendor's frames, byte for byte, with DRE inverted`() {
        val space2 = WalkPlayProfiles.space2
        val dre = WalkPlaySettings.row(space2, WalkPlaySettings.DRE); val vol = WalkPlaySettings.row(space2, WalkPlaySettings.VOLUME)
        assertEquals(listOf(hex(report("4b 80 32 00"))), WalkPlaySettings.readRequests(dre).map(::hex))
        assertEquals(listOf(hex(report("4b 80 85 00"))), WalkPlaySettings.readRequests(vol).map(::hex))
        // ON = `01 32 01 00`, OFF = `01 32 01 01`
        assertEquals(listOf(hex(report("4b 01 32 01 00"))), WalkPlaySettings.writeReports(dre, 1).map(::hex))
        assertEquals(listOf(hex(report("4b 01 32 01 01"))), WalkPlaySettings.writeReports(dre, 0).map(::hex))
        for ((v, frame) in listOf(0 to "4b 01 85 01 00", 32 to "4b 01 85 01 20", 60 to "4b 01 85 01 3c")) assertEquals(listOf(hex(report(frame))), WalkPlaySettings.writeReports(vol, v).map(::hex), "volume $v")
        assertEquals(hex(report("4b 01 04 00")), hex(WalkPlaySettings.saveVolumeReport()))
        for (v in listOf(-1, 61, 128, 133)) assertFailsWith<IllegalArgumentException>("volume $v") { WalkPlaySettings.writeReports(vol, v) }
        for (v in listOf(-1, 2)) assertFailsWith<IllegalArgumentException>("dre $v") { WalkPlaySettings.writeReports(dre, v) }
        // the replies: `4b 80 32 00 00` = ON (index 1), `00 01` = OFF (index 0), anything else no value; the volume is the raw byte 0..60, unsigned
        assertEquals(1, WalkPlaySettings.decode(dre, report("4b 80 32 00 00"))); assertEquals(0, WalkPlaySettings.decode(dre, report("4b 80 32 00 01")))
        for (x in listOf("02", "7f", "80", "ff")) assertNull(WalkPlaySettings.decode(dre, report("4b 80 32 00 $x")), x)
        assertEquals(32, WalkPlaySettings.decode(vol, report("4b 80 85 00 20")))
        assertEquals(0, WalkPlaySettings.decode(vol, report("4b 80 85 00 00"))); assertEquals(60, WalkPlaySettings.decode(vol, report("4b 80 85 00 3c")))
        for (x in listOf("3d", "7f", "80", "ff")) assertNull(WalkPlaySettings.decode(vol, report("4b 80 85 00 $x")), x)
        // the reply match is by the command byte read unsigned: 0x85 is above 0x7F
        assertTrue(WalkPlaySettings.isReply(vol, report("4b 80 85 00 20"))); assertFalse(WalkPlaySettings.isReply(vol, report("4b 80 32 00 20")))
        assertTrue(WalkPlaySettings.isReply(dre, report("4b 80 32 00 01")))
    }

    @Test fun `the Max and the Space II are left alone for 800 ms after the rows that set their codec up again, BALANCE and the TRN keep 100 ms`() {
        fun gapBeforeRead(profile: WalkPlayProfile, id: String, value: Int): String {
            val dac = Dac(profile)
            assertTrue(WalkPlaySession(profile, dac).writeSetting(id, value, explicitHold = true).verified, "${profile.id} $id")
            val events = dac.events.filter { it.startsWith("tx:") || it.startsWith("pause:") }
            return events[events.indexOf("tx:" + dac.writes().last()) + 1]
        }
        val max = WalkPlayProfiles.max
        assertEquals("pause:800", gapBeforeRead(max, "dac-filter", 1))
        assertEquals("pause:800", gapBeforeRead(max, "work-mode", 0))
        assertEquals("pause:100", gapBeforeRead(max, "balance", 5))
        for ((id, value) in listOf("dac-filter" to 1, "work-mode" to 0, "gain-mode" to 0, "dre" to 1)) assertEquals("pause:800", gapBeforeRead(WalkPlayProfiles.space2, id, value), id)
        assertEquals("pause:100", gapBeforeRead(WalkPlayProfiles.space2, "balance", 5))
        assertEquals("pause:100", gapBeforeRead(WalkPlayProfiles.trn, "dac-filter", 1))
    }

    @Test fun `a Space II volume write is followed by the 01 04 save and then read back, a DRE write has no save`() {
        val space2 = WalkPlayProfiles.space2
        val dac = Dac(space2).also { it.volume = 10 }
        val s = WalkPlaySession(space2, dac)
        val r = s.writeSetting("volume", 32, explicitHold = true)
        assertTrue(r.verified, r.reason); assertEquals(32, r.readback); assertEquals(10, s.lastSettingBefore)
        assertEquals(listOf(hex(report("4b 01 85 01 20")), hex(report("4b 01 04 00"))), dac.writes())
        assertEquals(listOf(hex(report("4b 80 85 00")), hex(report("4b 01 85 01 20")), hex(report("4b 01 04 00")), hex(report("4b 80 85 00"))), dac.sent())
        // the save follows the write by the mic save's gap (200 ms), before the read-back
        val events = dac.events.filter { it.startsWith("tx:") || it.startsWith("pause:") }
        assertEquals("pause:200", events[events.indexOf("tx:" + hex(report("4b 01 04 00"))) + 1])
        // volume 0 and 60 reach the top and the bottom of the register
        for (v in listOf(0, 60)) { val d = Dac(space2); assertTrue(WalkPlaySession(space2, d).writeSetting("volume", v, explicitHold = true).verified); assertEquals(v, d.volume) }
        // DRE: ON then OFF, one frame each, no save, read back through the inversion
        val ddre = Dac(space2)                                   // register 1 = OFF
        val on = WalkPlaySession(space2, ddre).writeSetting("dre", 1, explicitHold = true)
        assertTrue(on.verified, on.reason); assertEquals(1, on.readback); assertEquals(0, ddre.dreReg)
        assertEquals(listOf(hex(report("4b 01 32 01 00"))), ddre.writes())
        val off = WalkPlaySession(space2, ddre).writeSetting("dre", 0, explicitHold = true)
        assertTrue(off.verified, off.reason); assertEquals(1, ddre.dreReg)
        assertEquals(listOf(hex(report("4b 01 32 01 00")), hex(report("4b 01 32 01 01"))), ddre.writes())
        // the other Space II rows keep their own saves: the gain mode none, the mic its `01 01 00` (and never `01 04`)
        val m = Dac(space2)
        WalkPlaySession(space2, m).writeSetting("mic", 3, explicitHold = true, save = true)
        assertEquals(hex(report("4b 01 01 00")), m.writes().last()); assertFalse(m.writes().any { it == hex(report("4b 01 04 00")) })
        // a silent DAC (firmware that does not answer 0x32 / 0x85): the read is a null value, the other rows still answer
        val deaf = Dac(space2).also { it.silent += listOf(0x32, 0x85); it.gain = 1 }
        val read = WalkPlaySession(space2, deaf).readSettings().associate { it.id to it.value }
        assertNull(read["dre"]); assertNull(read["volume"]); assertEquals(1, read["gain-mode"])
    }

    @Test fun `the guard lets 01 32, 01 85 and 01 04 through for the Space II only, 01 04 only as the save right after its volume write (the TRN keeps its own 01 04 00 write step)`() {
        val space2 = WalkPlayProfiles.space2
        val dre = payload(0x01, 0x32, 0x01, 0x00); val vol = payload(0x01, 0x85, 0x01, 0x20); val save = payload(0x01, 0x04, 0x00)
        assertNull(refusal(dre, space2)); assertNull(refusal(vol, space2))
        assertNotNull(refusal(save, space2)); assertNotNull(refusal(save, space2, WalkPlayGuard.Context.MIC_SAVE))
        assertNull(refusal(save, space2, WalkPlayGuard.Context.VOLUME_SAVE))
        for (p in listOf(WalkPlayProfiles.max, trn, micro, echo)) for (ctx in WalkPlayGuard.Context.values()) for (f in listOf(dre, vol))
            assertNotNull(refusal(f, p, ctx), "${p.id} $ctx ${hex(f.copyOf(3))}")
        for (p in listOf(WalkPlayProfiles.max, micro, echo)) for (ctx in WalkPlayGuard.Context.values()) assertNotNull(refusal(save, p, ctx), "${p.id} $ctx 01 04")
        // the Space II refuses it outside the volume save; the TRN's write sequence ends with `01 04 00` (WalkPlay.trnWriteSequence), so the TRN is let through
        for (ctx in listOf(WalkPlayGuard.Context.NORMAL, WalkPlayGuard.Context.RESET, WalkPlayGuard.Context.MIC_SAVE)) assertNotNull(refusal(save, space2, ctx), "space-2 $ctx 01 04")
        assertNull(refusal(save, trn))
        // reads of the two registers are not writes: the guard has nothing against them
        assertNull(refusal(payload(0x80, 0x32, 0x00), space2)); assertNull(refusal(payload(0x80, 0x85, 0x00), space2))
        // the session sends the save in that context, and a Max asked to write a volume refuses before the first frame
        val max = Dac(WalkPlayProfiles.max)
        assertFailsWith<IllegalArgumentException> { WalkPlaySession(WalkPlayProfiles.max, max).writeSetting("volume", 5, explicitHold = true) }
        assertTrue(max.events.isEmpty())
    }
}
