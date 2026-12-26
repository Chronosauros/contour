package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.FiioCodec
import io.github.chronosauros.contour.core.native.FiioWritePlan
import io.github.chronosauros.contour.core.native.NativeSession
import io.github.chronosauros.contour.core.native.WalkPlayGuard
import io.github.chronosauros.contour.core.native.WalkPlayProfile
import io.github.chronosauros.contour.core.native.WalkPlayProfiles
import io.github.chronosauros.contour.core.native.WalkPlaySession
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.FiioUserSlotsLookup
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A DAC added after a passed TEST EQ works through the template of a supported relative ([AddedDac], [TestDac.forAdded]): no new protocol, the same sessions. One simulated unit per template family: the target, the
 * frames of a PEAK profile equal to the relative's for the same profile (identity aside), the VERIFIED read-back, and a shelf refused (PEAK only). A record beats an added DAC of the same identity.
 */
class AddedDacTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()); AddedDacs.setReviewRealHardware(false) }

    private fun read(family: UnknownProbe.Family, vid: Int, bands: Int) = UnknownRead.Result(family, vid, true, null, 0, "Custom", 0.0, bands,
        List(bands) { UnknownRead.Band(it, "PEAK", 100L * (it + 1), 0.0, 1.0, true) }, true, null, emptyList(), emptyList())
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private val walkPlayDescriptor = unhex(
        "05 0c 09 01 a1 01 85 03 09 e9 09 ea 09 cd 09 cf 15 00 25 01 75 01 95 04 81 02 75 04 95 01 81 03 85 4b 06 01 ff 09 01 15 00 25 03 75 08 95 3f 81 03 " +
            "85 54 09 03 15 00 25 03 75 08 95 3f 81 03 85 4b 09 02 15 00 25 03 75 08 95 3f 91 02 85 54 09 04 15 00 25 03 75 08 95 3f 91 02 c0")
    private val fiioDescriptor = unhex("06 00 ff 09 01 a1 01 85 07 15 00 26 ff 00 75 08 95 3f 09 01 81 02 09 02 91 02 c0")
    private fun plan(vid: Int) = requireNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, if (vid == 0x3302) walkPlayDescriptor else fiioDescriptor)), false, audioProtocols = listOf(0x20)))

    @Test fun onlyAddedWalkPlayNeedsUac2() {
        for (a in listOf(
            AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0xC233, "Echo path", 8),
            AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4317, "Max path", 10),
            AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, 0x3302, 0x4357, "Scheme 15", 8),
        )) {
            val target = assertNotNull(TestDac.forAdded(a))
            for (protocols in listOf(listOf(0), emptyList(), listOf(0x20, 0))) {
                val blocked = target.withUsbAudio(protocols)
                assertTrue(blocked.usbWritesOff && blocked.readOnly)
                assertEquals(listOf(a.name + " takes an EQ from Contour only in UAC 2.0"), blocked.issues(peaks()))
            }
            assertFalse(target.withUsbAudio(listOf(0x20, 0x20)).readOnly)
        }
        val kt = AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0117, "KT", 5, 24000)
        assertFalse(assertNotNull(TestDac.forAdded(kt)).withUsbAudio(listOf(0)).readOnly)
        assertFalse(TestDac.HI_MAX.withUsbAudio(listOf(0)).readOnly)
    }

    private fun peaks(preamp: Double? = -3.0) = Profile("id", "t", bands = listOf(
        Band("a", FilterType.PEAK, 105.0, 4.0, 0.9), Band("b", FilterType.PEAK, 1000.0, -3.0, 2.0), Band("c", FilterType.PEAK, 8000.0, 2.5, 1.2)), preampDb = preamp, createdAt = 0, updatedAt = 0)
    /** What goes to an added WalkPlay DAC, with the pauses, for a profile its relative is sent as [relative]: the relative's frames without `01 05` and `01 17` (and the 20 ms after each). */
    /** What a SchemeNo16 or 18 DAC that nobody measured gets for [eq], write frames and pauses: devicePEQ's push since v0.22. The measured relatives, the Max and the Space II, send more in front of it. */
    private fun assertShortSend(p: WalkPlayProfile, dac: WalkPlaySessionTest.FakeDac, eq: Profile) {
        val plan = WalkPlaySession(p, dac).plan(eq) as DevicePlan.Ready
        val want = WalkPlay.addedWriteSequence(plan.bands, plan.preampDb.toDouble(), 0).flatMap { s -> listOf("tx:" + s.report.joinToString(" ") { "%02x".format(it) }, "pause:${s.delayAfterMs}") }
        val from = dac.events.indexOf(want.first())
        assertTrue(from >= 0, "${eq.name}: the first band frame"); assertEquals(want, dac.events.drop(from).take(want.size), eq.name)
    }

    private fun withoutDroppedFrames(relative: List<String>): List<String> {
        val out = ArrayList<String>(); var i = 0; var dropped = 0
        while (i < relative.size) {
            if (Regex("tx:4b 01 (05|17) 00.*").matches(relative[i])) { assertEquals("pause:20", relative[i + 1]); i += 2; dropped++ } else out += relative[i++]
        }
        assertEquals(2, dropped)
        return out
    }
    /** What 1.9.1 sent an added SchemeNo16: the Max's limits of that time, no headroom of its own. */
    private fun sentBy191(eq: Profile) = WalkCase.SCHEME_16.plan(eq.bands, eq.preampDb,
        ProtocolMax.CAPABILITIES.copy(qShelfFallback = false, qHighShelfFallback = false, shelfQMaxOverride = null))
    private fun withLowPass() = peaks().copy(bands = peaks().bands + Band("s", FilterType.LOW_PASS, 5000.0, 0.0, 0.7))

    @Test fun `a FiiO model of the table works through the Tiny A's config - same frames, VERIFIED, PEAK and both shelves, no pass filter`() {
        val added = AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0999, "SNOWSKY TINY B", 10)
        val t = assertNotNull(TestDac.forAdded(added))
        assertTrue(t.isTest); assertFalse(t.readOnly)
        assertEquals("SNOWSKY TINY B", t.caps.name); assertEquals(AddedDac.OFFERED_TYPES, t.caps.types); assertEquals(10, t.caps.bands)
        assertTrue(t.settings.isEmpty(), "no settings rows")
        assertEquals(TestDac.TINY_A.destinationSlot, t.destinationSlot)
        // the frames of a PEAK send: the select, the writes and the save are the Tiny A's, byte for byte, for the same profile (the identity is the only difference)
        val slot = requireNotNull(t.destinationSlot)
        val pa = FiioCodec(requireNotNull(t.fiio)).planOnExplicitSend(peaks(), slot, true)
        val pb = FiioCodec(requireNotNull(TestDac.TINY_A.fiio)).planOnExplicitSend(peaks(), slot, true)
        fun frames(p: FiioWritePlan) = (listOf(p.selection) + p.backupQueries + p.writes + p.save + p.verificationQueries).map { it.payload().toList() }
        assertEquals(frames(pb), frames(pa), "the frames of the supported relative, for the same profile")
        // and a send on the added DAC is written and read back as VERIFIED by the same session
        val a = NativeIntegrationTest.FiioPort(t)
        val ra = NativeSession(t, a).write(peaks(), true)
        assertTrue(ra.verified, ra.reason)
        assertTrue(t.issues(peaks()).isEmpty())
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"))
    }

    @Test fun `a SchemeNo11 WalkPlay works through the Echo-A's path - its frames without 01 05 and 01 17, VERIFIED, PEAK and both shelves, no pass filter`() {
        val added = AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x1230, "Test Echo Path", 8)
        val t = assertNotNull(TestDac.forAdded(added))
        assertTrue(t.isTest); assertFalse(t.readOnly)
        assertEquals("Test Echo Path", t.caps.name); assertEquals(AddedDac.OFFERED_TYPES, t.caps.types); assertEquals(8, t.caps.bands)
        val p = requireNotNull(t.walkplayProfile)
        val a = WalkPlaySessionTest.FakeDac(p, 101); val b = WalkPlaySessionTest.FakeDac(WalkPlayProfiles.echoA, 101)
        val ra = WalkPlaySession(p, a).write(peaks(), explicitHold = true); val rb = WalkPlaySession(WalkPlayProfiles.echoA, b).write(peaks(), explicitHold = true)
        assertTrue(ra.verified, ra.reason); assertTrue(rb.verified, rb.reason)
        assertEquals(withoutDroppedFrames(b.events), a.events, "the frames of the supported relative, for the same profile")
        assertTrue(t.issues(peaks()).isEmpty())
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"))
    }

    @Test fun `a SchemeNo16 or 18 WalkPlay works through the Protocol Max's path - its frames without 01 05 and 01 17, VERIFIED, PEAK and both shelves, no pass filter`() {
        val added = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Test Max Path", 10)
        val t = assertNotNull(TestDac.forAdded(added))
        assertTrue(t.isTest); assertFalse(t.readOnly)
        assertEquals("Test Max Path", t.caps.name); assertEquals(AddedDac.OFFERED_TYPES, t.caps.types); assertEquals(10, t.caps.bands)
        assertTrue(t.settings.isEmpty(), "no settings rows")
        val p = requireNotNull(t.walkplayProfile)
        assertEquals(WalkCase.SCHEME_16, p.protocol)
        val a = WalkPlaySessionTest.FakeDac(p, 0)
        val ra = WalkPlaySession(p, a).write(peaks(), explicitHold = true)
        assertTrue(ra.verified, ra.reason)
        assertShortSend(p, a, peaks())
        assertTrue(t.issues(peaks()).isEmpty())
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"))
    }

    /** The two shelves of the app's seed profiles, as the app sends them (no manual preamp: the auto preamp is the profile's). */
    private fun bassBoost() = Profile("bass", "BASS BOOST", bands = listOf(Band("a", FilterType.LOW_SHELF, 105.0, 5.0, 0.7)), preampDb = null, createdAt = 0, updatedAt = 0)
    private fun trebleBoost() = Profile("treble", "TREBLE BOOST", bands = listOf(Band("a", FilterType.HIGH_SHELF, 7000.0, 4.0, 0.7)), preampDb = null, createdAt = 0, updatedAt = 0)

    @Test fun `BASS BOOST and TREBLE BOOST go to an added FiiO model with the Tiny A's frames, VERIFIED`() {
        val t = assertNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0999, "SNOWSKY TINY B", 10)))
        val slot = requireNotNull(t.destinationSlot)
        fun frames(p: FiioWritePlan) = (listOf(p.selection) + p.backupQueries + p.writes + p.save + p.verificationQueries).map { it.payload().toList() }
        for (p in listOf(bassBoost(), trebleBoost())) {
            assertTrue(t.issues(p).isEmpty(), "${p.name}: ${t.issues(p)}")
            val pre = p.effectivePreampDb(t.shelfForm)
            val pa = FiioCodec(requireNotNull(t.fiio)).planOnExplicitSend(p.copy(preampDb = pre), slot, true)
            val pb = FiioCodec(requireNotNull(TestDac.TINY_A.fiio)).planOnExplicitSend(p.copy(preampDb = pre), slot, true)
            assertEquals(frames(pb), frames(pa), "${p.name}: the frames of the Tiny A, for the same profile")
            val r = NativeSession(t, NativeIntegrationTest.FiioPort(t)).write(p, true)
            assertTrue(r.verified, "${p.name}: ${r.reason}")
        }
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"), "LOW PASS stays refused")
    }

    @Test fun `BASS BOOST and TREBLE BOOST go to an added Echo-path WalkPlay with the Echo-A's frames, VERIFIED`() {
        val t = assertNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x1230, "Test Echo Path", 8)))
        val p0 = requireNotNull(t.walkplayProfile)
        for (p in listOf(bassBoost(), trebleBoost())) {
            assertTrue(t.issues(p).isEmpty(), "${p.name}: ${t.issues(p)}")
            val a = WalkPlaySessionTest.FakeDac(p0, 101); val b = WalkPlaySessionTest.FakeDac(WalkPlayProfiles.echoA, 101)
            val ra = WalkPlaySession(p0, a).write(p, explicitHold = true); val rb = WalkPlaySession(WalkPlayProfiles.echoA, b).write(p, explicitHold = true)
            assertTrue(ra.verified, "${p.name}: ${ra.reason}"); assertTrue(rb.verified, "${p.name} on the Echo-A: ${rb.reason}")
            assertEquals(withoutDroppedFrames(b.events), a.events, "${p.name}: the frames of the Echo-A, for the same profile")
        }
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"), "LOW PASS stays refused")
    }

    @Test fun `BASS BOOST and a TREBLE BOOST that fits go to an added Max-path WalkPlay with the Protocol Max's frames, VERIFIED`() {
        val t = assertNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Test Max Path", 10)))
        val p0 = requireNotNull(t.walkplayProfile)
        // +4 dB at 7000 Hz overflows signed Q30: the Max, measured to play the registers, is sent it wrapped, an added DAC gets the same curve as a low shelf cut and no preamp
        assertTrue(TestDac.MAX.issues(trebleBoost()).isEmpty())
        assertTrue(t.issues(trebleBoost()).isEmpty(), "${t.issues(trebleBoost())}")
        val turned = assertNotNull(t.walkplay!!.plan(trebleBoost()) as? DevicePlan.Ready)
        assertEquals(WalkPlay.Registers(0, 7000, turned.bands[0].registers().q256, -4 * 256, WalkPlay.TYPE_LSQ), turned.bands[0].registers())
        assertEquals(0, turned.preampDb); assertEquals(-4.0, t.shownPreamp(trebleBoost()))
        assertTrue(WalkPlaySession(p0, WalkPlaySessionTest.FakeDac(p0, 0)).write(trebleBoost(), explicitHold = true).verified)
        for (p in listOf(bassBoost(), trebleBoost().copy(bands = trebleBoost().bands.map { it.copy(gainDb = 3.9) }))) {
            assertTrue(t.issues(p).isEmpty(), "${p.name}: ${t.issues(p)}")
            val a = WalkPlaySessionTest.FakeDac(p0, 0)
            val ra = WalkPlaySession(p0, a).write(p, explicitHold = true)
            assertTrue(ra.verified, "${p.name}: ${ra.reason}")
            assertShortSend(p0, a, p)
        }
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"), "LOW PASS stays refused")
    }

    /** The three kinds of an added WalkPlay, built from the entries a version 1.9.0 or 1.9.1 stored (the first two) and from this one's. */
    private fun addedWalkPlay(): List<WalkPlayProfile> = listOf(AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x12CA, "Hi-MAX", 8), AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x39C3, "Octave", 10),
        AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, 0x3302, 0x4362, "Truthear KEYX", 8)).map { requireNotNull(assertNotNull(TestDac.forAdded(it)).walkplayProfile) }

    @Test fun `no frame of a send to an added DAC of SchemeNo11, 15, 16 or 18 is 01 05 or 01 17 - every product id, from ADD to the read-back`() {
        var sent = 0
        for ((ids, bands) in listOf(AddableDacs.SCHEME_11 to 8, AddableDacs.SCHEME_15 to 8, AddableDacs.SCHEME_16 to 10, AddableDacs.SCHEME_18 to 10)) for (pid in ids) {
            // a product id a record supports is not added (Micro, Echo-A, Max, TRN): its record drives it
            val a = AddedDacs.templateFor(read(UnknownProbe.Family.WALKPLAY, 0x3302, bands), plan(0x3302), "Test DAC", pid, scheme15 = true) ?: run { assertNotNull(TestDac.findRecord(0x3302, pid, "Test DAC")); null } ?: continue
            val t = assertNotNull(TestDac.forAdded(a, octaveShelf = true)); val p = requireNotNull(t.walkplayProfile)
            // (a SchemeNo18 takes PEAK only, the Octave aside: its shelves are on while AddedDacs.octaveShelfEnabled; the test asks for the Beta's state, the switches are given, not read)
            assertEquals(pid !in AddableDacs.SCHEME_18 || pid == AddedDacs.OCTAVE_PID, t.issues(bassBoost()).isEmpty(), "%04X".format(pid))
            for (eq in listOf(peaks(), bassBoost()).filter { t.issues(it).isEmpty() }) {
                val dac = WalkPlaySessionTest.FakeDac(p, 23)
                val r = WalkPlaySession(p, dac).write(eq, explicitHold = true)
                assertTrue(r.verified, r.reason)
                val writes = dac.sentReports().filter { it.startsWith("4b 01 ") }
                assertEquals(bands + 3, writes.size, "%04X".format(pid))
                assertTrue(writes.none { it.startsWith("4b 01 05") || it.startsWith("4b 01 17") }, "%04X: $writes".format(pid))
            }
            sent++
        }
        assertEquals(AddableDacs.SCHEME_11.size + AddableDacs.SCHEME_15.size + AddableDacs.SCHEME_16.size + AddableDacs.SCHEME_18.size - 4, sent)
    }

    @Test fun `only the frames of its own write leave for an added WalkPlay, and the records keep theirs`() {
        fun frame(s: String) = ByteArray(63).also { unhex(s).copyInto(it) }
        for (p in addedWalkPlay()) {
            assertTrue(p.added, p.name)
            val steps = p.writeSequence(p.protocol.flatPlan(), 23)
            assertEquals(p.bands + 3, steps.size); assertEquals(listOf("4b 01 0a 04 00 00 ff ff", "4b 01 01 01"), steps.takeLast(2).map { s -> s.report.copyOf(s.report.indexOfLast { it.toInt() != 0 } + 1).joinToString(" ") { "%02x".format(it) } })
            for (c in WalkPlayGuard.Context.entries) {
                for (s in steps) assertNull(WalkPlayGuard.refusal(s.report.copyOfRange(1, 64), p, c), p.name)
                for (f in listOf("01 05", "01 05 01", "01 17", "01 01", "01 04", "01 02 02 00 10", "01 11 01", "01 16 01", "01 19 01", "01 1D 01", "01 FF", "01 03 02 00 01", "01 09 18 00 %02X".format(p.bands)))
                    assertNotNull(WalkPlayGuard.refusal(frame(f), p, c), "${p.name}: $f")
            }
        }
        assertTrue(WalkPlayProfiles.all.none { it.added }, "no record is an added DAC")
        // the proven DACs: the four-frame commit, as before; the Max and the Space II the short one, and never 01 05 or 01 17
        for (p in listOf(WalkPlayProfiles.micro, WalkPlayProfiles.echoA, WalkPlayProfiles.max, WalkPlayProfiles.space2)) {
            assertFalse(p.added, p.name)
            val plan = p.protocol.flatPlan()
            // the Max and the Space II take their register to -80 and write stand-ins for bands 1 and 10 first
            val short = p == WalkPlayProfiles.max || p == WalkPlayProfiles.space2
            val mute = if (!short) emptyList() else listOf(WalkPlay.preampWriteReport(-80.0).toList() to 50L) +
                listOf(0, 9).map { WalkPlay.bandWriteReport(WalkPlay.BandWrite(it, 1000.0, 0.0, 1.0, WalkPlay.TYPE_PK), 0).toList() to 20L }
            val commit = if (short) WalkPlay.addedWriteSequence(plan.bands, plan.preampDb.toDouble(), 0) else WalkPlay.writeSequence(plan.bands, plan.preampDb.toDouble(), 0, commit = true)
            assertEquals(mute + commit.map { it.report.toList() to it.delayAfterMs }, p.writeSequence(plan, 0).map { it.report.toList() to it.delayAfterMs }, p.name)
            for (f in listOf("01 05", "01 17")) assertEquals(short, WalkPlayGuard.refusal(frame(f), p, WalkPlayGuard.Context.NORMAL) != null, "${p.name}: $f")
        }
        // no added DAC takes a positive preamp, not even in a review build, where the Micro's and the Echo-A's planner would
        Proven.asChannel(BuildChannel.PERF) { for (p in addedWalkPlay()) assertEquals(0, p.preampMaxDb, p.name) }
    }

    @Test fun `an EQ that 1_9_1 sent an added SchemeNo16 with the Max's wider limits is read as what it is, and a send of it is refused by its range`() {
        val t = assertNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x39C4, "Octave", 10)))
        val template = requireNotNull(t.walkplay)
        for (bands in listOf(listOf(Band("a", FilterType.PEAK, 1000.0, 11.0, 1.0)), trebleBoost().bands, withLowPass().bands)) {
            val eq = peaks(-12.0).copy(bands = bands)
            // the registers as 1.9.1 left them: the Max's plan of that time
            val held = assertNotNull(sentBy191(eq) as? DevicePlan.Ready)
            val regs = held.bands.map { it.registers() }
            assertTrue(template.matches(eq, regs, held.preampDb), "still the EQ the DAC holds (the card after an unplug asks this)")
            val replies = held.bands.map { template.parseBand(WalkPlay.bandWriteReport(it, 0).also { r -> r[1] = WalkPlay.READ.toByte(); r[3] = 0 }, it.index) }
            val read = assertNotNull(template.importExact(replies, held.preampDb) as? DacImport.Ready, "FROM DAC loads it")
            assertEquals(bands.map { it.type }, read.eq.bands.map { it.type })
            // the template could send the treble boost back, as the low shelf of the same curve
            if (bands == trebleBoost().bands) assertNull(read.warning) else assertTrue(assertNotNull(read.warning).contains("Sending it back stays blocked"))
            assertEquals(1, t.issues(eq).size)
        }
        assertEquals(listOf("Band 1: outside Octave supported types/ranges"), t.issues(peaks().copy(bands = listOf(Band("a", FilterType.PEAK, 1000.0, 11.0, 1.0)))))
        assertEquals("INVALID EQ - adjust gain", t.invalidEqHeadline(peaks().copy(bands = listOf(Band("a", FilterType.PEAK, 1000.0, 11.0, 1.0)))))
    }

    /** AFUL EMBER-01 (3302:44D9, SchemeNo18) plays a shelf at twice the gain of its register (dac-lab run 2026-12-04-aful-ember-01-06-mac-eqtest): the scheme offers PEAK alone, whatever version stored the entry. */
    @Test fun `a SchemeNo18 takes PEAK only, refuses a shelf in its own name and still reads the shelf it holds`() {
        // (the Octave, 3302:39C3, is the one exception while AddedDacs.octaveShelfEnabled is true: OctaveShelfTest)
        for (pid in AddableDacs.SCHEME_18 - AddedDacs.OCTAVE_PID) {
            val t = assertNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, pid, "Octave", 10)))
            assertEquals(setOf(FilterType.PEAK), t.caps.types, "%04X".format(pid)); assertEquals(10, t.caps.bands)
            assertTrue(t.issues(peaks()).isEmpty())
            for (shelf in listOf(bassBoost(), trebleBoost(), peaks().copy(bands = listOf(Band("a", FilterType.LOW_SHELF, 105.0, -1.0, 0.7)))))
                assertEquals(listOf("Band 1: outside Octave supported types/ranges"), t.issues(shelf), shelf.name)
            assertEquals(listOf("Band 4: outside Octave supported types/ranges"), t.issues(withLowPass()))
        }
        // what 1.9.1 sent it: a shelf on the DAC is read as a shelf and is still the EQ it holds
        val template = requireNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x39C4, "Octave", 10))!!.walkplay)
        val held = assertNotNull(sentBy191(bassBoost()) as? DevicePlan.Ready)
        assertTrue(template.matches(bassBoost(), held.bands.map { it.registers() }, held.preampDb))
        val replies = held.bands.map { template.parseBand(WalkPlay.bandWriteReport(it, 0).also { r -> r[1] = WalkPlay.READ.toByte(); r[3] = 0 }, it.index) }
        assertEquals(listOf(FilterType.LOW_SHELF), assertNotNull(template.importExact(replies, held.preampDb) as? DacImport.Ready).eq.bands.map { it.type })
        // the other WalkPlay schemes keep the two shelves
        for ((kind, pid) in listOf(AddedDac.Kind.WALKPLAY_ECHO to AddableDacs.SCHEME_11.first(), AddedDac.Kind.WALKPLAY_MAX to AddableDacs.SCHEME_16.first()))
            assertEquals(AddedDac.OFFERED_TYPES, TestDac.forAdded(AddedDac(kind, 0x3302, pid, "Test", if (kind == AddedDac.Kind.WALKPLAY_ECHO) 8 else 10))!!.caps.types)
    }

    @Test fun `the real-hardware review hook ignores the records, lets the stand-ins through, and turning it off brings the records back`() {
        val tinyA = TestDac.TINY_A.fiio!!.productName
        val echo = TestDac.ECHO_A.caps
        val max = TestDac.MAX.caps
        // off: the Tiny A, the Echo-A and the Max are records, nothing of them can be added
        assertFalse(FiioUserSlotsLookup.has(tinyA))
        assertNotNull(TestDac.findDevice(echo.vendorId, echo.productId, TestDac.ECHO_A.echo!!.usbName))
        // on (review channel only; a release channel refuses)
        assertFailsWith<IllegalStateException> { Proven.asChannel(BuildChannel.RELEASE) { AddedDacs.setReviewRealHardware(true) } }
        assertFalse(AddedDacs.recordsIgnored)
        Proven.asChannel(BuildChannel.PERF) { AddedDacs.setReviewRealHardware(true) }
        assertTrue(AddedDacs.recordsIgnored)
        assertNull(TestDac.findDevice(echo.vendorId, echo.productId, TestDac.ECHO_A.echo!!.usbName), "the record is ignored in recognition")
        assertFalse(AddedDacs.supportedByRecord(echo.vendorId, echo.productId, TestDac.ECHO_A.echo!!.usbName))
        assertTrue(FiioUserSlotsLookup.has(tinyA), "the Tiny A counts as a row of the table")
        val echoAdd = assertNotNull(AddedDacs.templateFor(read(UnknownProbe.Family.WALKPLAY, 0x3302, echo.bands), plan(0x3302), TestDac.ECHO_A.echo!!.usbName, echo.productId))
        assertEquals(AddedDac.Kind.WALKPLAY_ECHO, echoAdd.kind)
        val maxAdd = assertNotNull(AddedDacs.templateFor(read(UnknownProbe.Family.WALKPLAY, 0x3302, max.bands), plan(0x3302), "Protocol Max", max.productId))
        assertEquals(AddedDac.Kind.WALKPLAY_MAX, maxAdd.kind)
        val tinyAdd = assertNotNull(AddedDacs.templateFor(read(UnknownProbe.Family.FIIO, 0x2972, TestDac.TINY_A.caps.bands), plan(0x2972), tinyA, TestDac.TINY_A.caps.productId))
        assertEquals(AddedDac.Kind.FIIO_TINY, tinyAdd.kind)
        // added, it works as a TEST DAC
        AddedDacs.set(listOf(echoAdd))
        assertTrue(assertNotNull(TestDac.findDevice(echo.vendorId, echo.productId, TestDac.ECHO_A.echo!!.usbName)).isTest)
        // off: the record is back and wins, and the stored entry is dropped
        AddedDacs.setReviewRealHardware(false)
        assertSame(TestDac.ECHO_A, TestDac.findDevice(echo.vendorId, echo.productId, TestDac.ECHO_A.echo!!.usbName))
        assertTrue(AddedDacs.supportedByRecord(echo.vendorId, echo.productId, TestDac.ECHO_A.echo!!.usbName))
        assertNull(AddedDacs.templateFor(read(UnknownProbe.Family.WALKPLAY, 0x3302, echo.bands), plan(0x3302), TestDac.ECHO_A.echo!!.usbName, echo.productId), "a record: nothing to add")
        assertNotNull(TestDac.findRecordUnfiltered(echo.vendorId, echo.productId, TestDac.ECHO_A.echo!!.usbName))
    }

    @Test fun `a record beats an added DAC of the same identity, and the added ones are found by their exact identity`() {
        // the Protocol Max (3302:43CC) is a record; an added entry of the same identity never wins
        AddedDacs.set(listOf(AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x43CC, "Protocol Max", 8), AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Test Max Path", 10)))
        assertSame(TestDac.MAX, TestDac.findDevice(0x3302, 0x43CC, "Protocol Max"))
        assertTrue(AddedDacs.supportedByRecord(0x3302, 0x43CC, "Protocol Max"))
        val t = assertNotNull(TestDac.findDevice(0x3302, 0x4321, "Test Max Path"))
        assertTrue(t.isTest)
        assertNull(TestDac.findDevice(0x3302, 0x4321, "Test Max Path "), "the exact USB name")
        assertNull(TestDac.findDevice(0x3302, 0x4322, "Test Max Path"))
    }
}
