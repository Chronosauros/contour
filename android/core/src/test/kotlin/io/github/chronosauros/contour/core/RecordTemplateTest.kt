package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.session.DeviceEditorSpec
import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.WalkPlaySession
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
 * The NiceHCK Octave (3302:39C3) and the Hi-MAX (3302:12CA) are device records since 1.9.4 whose write target is an ADD template ([TestDac.recordTemplate]): the record gives the identity, the catalog entry and the
 * page, [TestDac.forAdded] gives the target. The frames a record sends are the frames the same DAC sent as an added one in 1.9.3 (one code path), and a person who added either keeps one entry for it.
 */
class RecordTemplateTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private class Case(val id: String, val recordTarget: TestDac, val data: DeviceEditorSpec, val added: AddedDac, val slot: Int, val usb: UsbCase) {
        /** The record's target with the Octave switch given (the Beta sets it true, a release false): [recordTarget] is the one for the switch as shipped. */
        fun record(octaveShelf: Boolean) = TestDac.forRecordTemplate(added.kind, usb, added.bands, octaveShelf)
        fun add(octaveShelf: Boolean) = assertNotNull(TestDac.forAdded(added, octaveShelf = octaveShelf))
    }
    private val switches = listOf(false, true)
    private val usbOctave = usbCases.first { it.recordId == "nicehck-octave" }
    private val usbHiMax = usbCases.first { it.recordId == "hi-max" }
    private val cases = listOf(
        Case("nicehck-octave", TestDac.NICEHCK_OCTAVE, editorsFor(ReleaseChannel.RELEASE)["nicehck-octave"], AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x39C3, "Octave", 10), 32, usbCases.first { it.recordId == "nicehck-octave" }),
        Case("hi-max", TestDac.HI_MAX, editorsFor(ReleaseChannel.RELEASE)["hi-max"], AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x12CA, "Hi-MAX", 8), 101, usbCases.first { it.recordId == "hi-max" }),
        Case("truthear-keyx", TestDac.TRUTHEAR_KEYX, editorsFor(ReleaseChannel.RELEASE)["truthear-keyx"], AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, 0x3302, 0x4362, "Truthear KEYX", 8), 23, usbCases.first { it.recordId == "truthear-keyx" }),
        Case("letshuoer-lc01", TestDac.LETSHUOER_LC01, editorsFor(ReleaseChannel.RELEASE)["letshuoer-lc01"], AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x43EF, "LC01", 10), 101, usbCases.first { it.recordId == "letshuoer-lc01" }),
    )
    /** The records that still run on an ADD template. The KEYX has a driver of its own now; it stays in [cases] for the upgrade from an added entry. */
    private val templates = cases.filter { it.id != "truthear-keyx" }

    private fun profile(name: String, vararg bands: Band, preamp: Double? = null) = Profile(name, name, bands = bands.toList(), preampDb = preamp, createdAt = 0, updatedAt = 0)
    private fun peaks(n: Int, preamp: Double? = -3.0) = profile("peaks", *Array(n) { Band("p$it", FilterType.PEAK, 60.0 * (it + 1) * (it + 1), if (it % 2 == 0) 3.5 - it * 0.25 else -2.0 + it * 0.1, 0.8 + it * 0.2) }, preamp = preamp)
    /** What the app sends: seed profiles, a full peak EQ, a manual preamp, a pass filter and the edges of the range. */
    private fun profiles(bands: Int) = listOf(
        peaks(3), peaks(bands), peaks(bands, null), peaks(1, -30.0), peaks(2, 0.0),
        profile("bass", Band("a", FilterType.LOW_SHELF, 105.0, 5.0, 0.7)),
        profile("treble", Band("a", FilterType.HIGH_SHELF, 7000.0, 4.0, 0.7)),
        profile("shelves cut", Band("a", FilterType.LOW_SHELF, 300.0, -4.0, 0.9), Band("b", FilterType.HIGH_SHELF, 5000.0, -3.0, 0.7), preamp = -1.0),
        profile("low pass", Band("a", FilterType.LOW_PASS, 5000.0, 0.0, 0.7), preamp = 0.0),
        profile("edges", Band("a", FilterType.PEAK, 20.0, 0.0, 10.0), Band("b", FilterType.PEAK, 20000.0, -10.0, 0.1), preamp = -12.0),
        profile("over range", Band("a", FilterType.PEAK, 1000.0, 10.1, 1.0), preamp = 0.0),
    )

    @Test fun `each record is found by its VID, PID and exact USB name - supported, not TEST, written in a release, no DAC page rows`() {
        for (c in templates) {
            val t = c.recordTarget
            assertSame(t, TestDac.findDevice(c.added.vid, c.added.pid, c.added.name), c.id)
            assertNull(TestDac.findDevice(c.added.vid, c.added.pid, null), c.id)
            assertNull(TestDac.findDevice(c.added.vid, c.added.pid, c.added.name.lowercase()), c.id)
            assertNull(TestDac.findDevice(c.added.vid, c.added.pid + 1, c.added.name), c.id)
            assertNull(TestDac.find(c.added.vid, c.added.pid), "not in the 1.5 list: ${c.id}")
            assertEquals(c.id, TestDac.recordIdOf(t)); assertSame(t, TestDac.ofRecord(c.id))
            assertEquals(c.id == "nicehck-octave", t.isUnderTest(octaveShelf = true))
            assertTrue(t.recordTemplate); assertFalse(t.isTest, c.id); assertNotNull(t.added)
            for (ch in BuildChannel.entries) assertFalse(Proven.asChannel(ch) { t.readOnly }, "${c.id} writes in $ch")
            assertTrue(t.settings.isEmpty(), "no DAC settings rows: ${c.id}")
            assertTrue(t.walkplayProfile!!.added, "the write of an added DAC (no 01 05, no 01 17): ${c.id}")
            // the target an ADD builds for the same identity is the test one
            assertTrue(assertNotNull(TestDac.forAdded(c.added)).isTest, c.id)
        }
    }

    @Test fun `the record says what the template offers - bands, ranges, types, preamp, conventions, for both values of the Octave switch`() {
        for (c in templates) {
            // the target as shipped follows the switch as shipped
            assertEquals(c.record(AddedDacs.octaveShelfEnabled), c.recordTarget, c.id)
            for (sw in switches) {
                val t = c.record(sw); val ref = c.add(sw)
                // the target of the record has the caps of the target ADD builds, the name of the USB product (the key of the per-DAC links of the app) included
                assertEquals(ref.caps, t.caps, "${c.id} switch $sw"); assertEquals(c.added.name, t.caps.name)
                assertEquals(ref.preampMin, t.preampMin, c.id); assertEquals(ref.preampMax, t.preampMax, c.id); assertEquals(ref.preampStep, t.preampStep, c.id)
            }
            // the numbers of the record (devices/<id>.json) describe the release (switch false): the page, the golden and the probe say what a release does
            val release = c.record(false)
            assertEquals(release.caps, c.data.caps.copy(name = release.caps.name), c.id)
            assertEquals(release.preampMin, c.data.preampMin.toDouble(), c.id); assertEquals(release.preampMax, c.data.preampMax.toDouble(), c.id)
            assertEquals(c.added.bands, c.data.caps.bands, c.id)
            assertEquals(c.added.pid, c.usb.productId); assertEquals(c.added.vid, c.usb.vendorId); assertEquals(c.added.name, c.usb.productName)
        }
        // the Octave: PEAK only with the switch false (the shelf correction of the SchemeNo18 family was never confirmed on one); with it true (the Beta) PEAK and both shelves, the shelf gain register at half, as the added template
        val octave = cases[0]
        assertEquals(setOf(FilterType.PEAK), octave.record(false).caps.types); assertEquals(1.0, octave.record(false).caps.shelfGainScale)
        assertEquals(AddedDac.OFFERED_TYPES, octave.record(true).caps.types); assertEquals(0.5, octave.record(true).caps.shelfGainScale)
        assertEquals(octave.record(AddedDacs.octaveShelfEnabled).caps.types, TestDac.NICEHCK_OCTAVE.caps.types)
        // the Hi-MAX offers what its template offers, either way
        for (sw in switches) assertEquals(AddedDac.OFFERED_TYPES, cases[1].record(sw).caps.types)
        // under test while the Octave's switch is on, never otherwise; the Hi-MAX never
        assertTrue(octave.record(true).isUnderTest(true)); assertFalse(octave.record(false).isUnderTest(false)); assertFalse(cases[1].record(true).isUnderTest(true))
    }

    @Test fun `the frames of a record are the frames of the added DAC, byte for byte, for every profile - issues, plan, sends, read-back and the read`() {
        for (c in templates) for (sw in switches) {
            val rec = c.record(sw); val add = c.add(sw)
            val pr = requireNotNull(rec.walkplayProfile); val pa = requireNotNull(add.walkplayProfile)
            assertEquals(pa, pr, "the same profile of the session: ${c.id} switch $sw")
            var sent = 0
            for (p in profiles(c.added.bands)) {
                assertEquals(add.issues(p), rec.issues(p), "${c.id} / ${p.name}: the same refusals")
                if (add.issues(p).isNotEmpty()) continue
                val fa = WalkPlaySessionTest.FakeDac(pa, c.slot); val fr = WalkPlaySessionTest.FakeDac(pr, c.slot)
                val ra = runCatching { WalkPlaySession(pa, fa).write(p, explicitHold = true) }; val rr = runCatching { WalkPlaySession(pr, fr).write(p, explicitHold = true) }
                assertEquals(ra.exceptionOrNull()?.message, rr.exceptionOrNull()?.message, "${c.id} / ${p.name}: the same refusal of the plan")
                assertEquals(fa.events, fr.events, "${c.id} / ${p.name}: the frames of the added DAC")
                if (ra.isFailure) continue
                assertTrue(rr.getOrThrow().verified, "${c.id} / ${p.name}: ${rr.getOrThrow().reason}"); assertEquals(ra.getOrThrow().verified, rr.getOrThrow().verified)
                assertTrue(fr.events.any { it.startsWith("tx:4b 01 0a 04 00 00 ff ff") }, "${c.id} / ${p.name}: the commit")
                assertTrue(fr.events.none { Regex("tx:4b 01 (05|17) 00.*").matches(it) }, "${c.id} / ${p.name}: no 01 05 and no 01 17")
                assertEquals(fa.preamp, fr.preamp); assertEquals(fa.replies.keys, fr.replies.keys)
                for (k in fa.replies.keys) assertTrue(fa.replies.getValue(k).contentEquals(fr.replies.getValue(k)), "${c.id} / ${p.name}: band $k as the unit holds it")
                sent++
            }
            assertTrue(sent >= 5, "${c.id}: $sent profiles were sent")
            // the read is the same too
            val a = WalkPlaySession(pa, WalkPlaySessionTest.FakeDac(pa, c.slot)).read(); val r = WalkPlaySession(pr, WalkPlaySessionTest.FakeDac(pr, c.slot)).read()
            assertEquals(a.toString(), r.toString(), c.id) // (a band holds its biquad as an array: compared by its text)
        }
        // what differs between the two DACs is the offer: a shelf goes to the Hi-MAX and is refused for the Octave in the DAC's name, in both paths
        val shelf = profile("bass", Band("a", FilterType.LOW_SHELF, 105.0, 5.0, 0.7))
        assertTrue(TestDac.HI_MAX.issues(shelf).isEmpty())
        assertEquals(listOf("Band 1: outside Octave supported types/ranges"), cases[0].record(false).issues(shelf)); assertEquals(listOf("Band 1: outside Octave supported types/ranges"), cases[0].add(false).issues(shelf))
        assertTrue(cases[0].record(true).issues(shelf).isEmpty()); assertTrue(cases[0].add(true).issues(shelf).isEmpty())
        // and the target as shipped is the one of the switch as shipped
        assertEquals(TestDac.NICEHCK_OCTAVE.issues(shelf), cases[0].add(AddedDacs.octaveShelfEnabled).issues(shelf))
    }

    @Test fun hiMaxKeepsItsOwnPreampCeiling() {
        // hi-max.json and the added SchemeNo11 template allow -30..0, including the emulated HS offset.
        val t = TestDac.HI_MAX
        val wp = requireNotNull(t.echo)
        val dac = WalkPlaySessionTest.FakeDac(wp, 101)
        val session = WalkPlaySession(wp, dac)
        assertEquals(0, wp.preampMaxDb)
        val pk = Band("p", FilterType.PEAK, 1000.0, -2.0, 1.0)
        val hs = Band("h", FilterType.HIGH_SHELF, 8000.0, 4.0, 0.7)
        for (p in listOf(profile("direct", pk, preamp = 1.0), profile("folded", hs, pk, preamp = -2.5))) {
            val rejected = session.plan(p) as DevicePlan.Rejected
            assertEquals(t.issues(p), rejected.issues)
            assertTrue(rejected.issues.single().contains("outside -30..0"))
        }
        assertTrue(dac.events.isEmpty())
        val flat = session.read()
        val p = FamilyState.EchoA(wp, flat).importExact()
        val positive = FamilyState.EchoA(wp, flat.copy(preampDb = 1))
        assertFalse(positive.importable)
        assertFailsWith<IllegalArgumentException> { positive.importExact() }
        assertFalse(positive.matches(profile("flat", *p.bands.toTypedArray(), preamp = 1.0)))
    }

    // ---- the upgrade from 1.9.3: one entry for the DAC, the record wins ------------------------------------------------

    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private val walkPlayDescriptor = unhex(
        "05 0c 09 01 a1 01 85 03 09 e9 09 ea 09 cd 09 cf 15 00 25 01 75 01 95 04 81 02 75 04 95 01 81 03 85 4b 06 01 ff 09 01 15 00 25 03 75 08 95 3f 81 03 " +
            "85 54 09 03 15 00 25 03 75 08 95 3f 81 03 85 4b 09 02 15 00 25 03 75 08 95 3f 91 02 85 54 09 04 15 00 25 03 75 08 95 3f 91 02 c0")
    private fun read(bands: Int) = UnknownRead.Result(UnknownProbe.Family.WALKPLAY, 0x3302, true, null, 0, "Custom", 0.0, bands,
        List(bands) { UnknownRead.Band(it, "PEAK", 100L * (it + 1), 0.0, 1.0, true) }, true, null, emptyList(), emptyList())

    @Test fun `a DAC added with version 1 9 3 keeps one entry - the record wins, the added entry goes at start, the name of the per-DAC keys stays, ADD no longer offers it`() {
        val plan = requireNotNull(UnknownProbe.plan(0x3302, listOf(UnknownProbe.Hid(3, walkPlayDescriptor)), false, audioProtocols = listOf(0x20)))
        val other = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Test Max Path", 10) // an added DAC with no record keeps its entry
        val stored = cases.map { it.added } + other
        // what AddedStore.init does at start: keep what no record supports (and TestWatch.prune drops the watch record and the card of every entry that is gone)
        val kept = stored.filterNot { AddedDacs.supportedByRecord(it.vid, it.pid, it.name) }
        assertEquals(listOf(other), kept)
        AddedDacs.set(kept)
        for (c in cases) {
            val t = assertNotNull(TestDac.findDevice(c.added.vid, c.added.pid, c.added.name))
            assertSame(c.recordTarget, t, "one DAC: the record's target"); assertFalse(t.isTest)
            // the per-DAC records of the app (the profile linked to the DAC's slot, DeviceController.recordKey and linkKey) are keyed by the caps name: the added entry's USB name
            assertEquals(c.added.name, t.caps.name)
            assertNull(AddedDacs.find(c.added.vid, c.added.pid, c.added.name), "the added entry is gone: ${c.id}")
        }
        assertTrue(TestDac.findDevice(other.vid, other.pid, other.name)!!.isTest)
        // even a stale entry that is still stored (a failed write of the file) never beats the record
        AddedDacs.set(stored)
        for (c in cases) assertSame(c.recordTarget, TestDac.findDevice(c.added.vid, c.added.pid, c.added.name), c.id)
        // ADD TO CONTOUR does not offer a DAC a record supports
        for (c in cases) assertNull(AddedDacs.templateFor(read(c.added.bands), plan, c.added.name, c.added.pid, inferred = true, scheme15 = true), "no template for ${c.id}")
        // the same product id under another name is not the record's DAC: it is what it was
        assertNull(TestDac.findDevice(0x3302, cases[0].added.pid, "Octave 2"))
        assertNotNull(AddedDacs.templateFor(read(10), plan, "Octave 2", 0x39C3))
    }

    @Test fun `the USB filter and the records have the two identities - 3302 39C3 and 3302 12CA`() {
        assertEquals("Octave", usbOctave.productName); assertEquals("Hi-MAX", usbHiMax.productName)
        assertTrue(usbOctave.matchByName && usbHiMax.matchByName)
        val ids = TestDac.usbRows().map { it.vendorId to it.productId }
        assertTrue(0x3302 to 0x39C3 in ids); assertTrue(0x3302 to 0x12CA in ids)
    }
}
