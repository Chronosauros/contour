package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FiioCodec
import io.github.chronosauros.contour.core.native.FiioWritePlan
import io.github.chronosauros.contour.core.native.NativeSession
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
 * A DAC added after a passed TEST EQ works through the template of a supported relative ([AddedDac], [DeviceTarget.forAdded]): no new protocol, the same sessions. One simulated unit per template family: the target, the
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
    private fun plan(vid: Int) = requireNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, if (vid == 0x3302) walkPlayDescriptor else fiioDescriptor)), false))

    private fun peaks(preamp: Double? = -3.0) = Profile("id", "t", bands = listOf(
        Band("a", FilterType.PEAK, 105.0, 4.0, 0.9), Band("b", FilterType.PEAK, 1000.0, -3.0, 2.0), Band("c", FilterType.PEAK, 8000.0, 2.5, 1.2)), preampDb = preamp, createdAt = 0, updatedAt = 0)
    private fun withLowPass() = peaks().copy(bands = peaks().bands + Band("s", FilterType.LOW_PASS, 5000.0, 0.0, 0.7))

    @Test fun `a FiiO model of the table works through the Tiny A's config - same frames, VERIFIED, PEAK and both shelves, no pass filter`() {
        val added = AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0999, "SNOWSKY TINY B", 10)
        val t = assertNotNull(DeviceTarget.forAdded(added))
        assertTrue(t.isTest); assertFalse(t.readOnly)
        assertEquals("SNOWSKY TINY B", t.caps.name); assertEquals(AddedDac.OFFERED_TYPES, t.caps.types); assertEquals(10, t.caps.bands)
        assertTrue(t.settings.isEmpty(), "no settings rows")
        assertEquals(DeviceTarget.TINY_A.destinationSlot, t.destinationSlot)
        // the frames of a PEAK send: the select, the writes and the save are the Tiny A's, byte for byte, for the same profile (the identity is the only difference)
        val slot = requireNotNull(t.destinationSlot)
        val pa = FiioCodec(requireNotNull(t.fiio)).planOnExplicitSend(peaks(), slot, true)
        val pb = FiioCodec(requireNotNull(DeviceTarget.TINY_A.fiio)).planOnExplicitSend(peaks(), slot, true)
        fun frames(p: FiioWritePlan) = (listOf(p.selection) + p.backupQueries + p.writes + p.save + p.verificationQueries).map { it.payload().toList() }
        assertEquals(frames(pb), frames(pa), "the frames of the supported relative, for the same profile")
        // and a send on the added DAC is written and read back as VERIFIED by the same session
        val a = NativeIntegrationTest.FiioPort(t)
        val ra = NativeSession(t, a).write(peaks(), true)
        assertTrue(ra.verified, ra.reason)
        assertTrue(t.issues(peaks()).isEmpty())
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"))
    }

    @Test fun `a SchemeNo11 WalkPlay works through the Echo-A's path - same frames, VERIFIED, PEAK and both shelves, no pass filter`() {
        val added = AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x1230, "Test Echo Path", 8)
        val t = assertNotNull(DeviceTarget.forAdded(added))
        assertTrue(t.isTest); assertFalse(t.readOnly)
        assertEquals("Test Echo Path", t.caps.name); assertEquals(AddedDac.OFFERED_TYPES, t.caps.types); assertEquals(8, t.caps.bands)
        val p = requireNotNull(t.walkplayProfile)
        val a = WalkPlaySessionTest.FakeDac(p, 101); val b = WalkPlaySessionTest.FakeDac(WalkPlayProfiles.echoA, 101)
        val ra = WalkPlaySession(p, a).write(peaks(), explicitHold = true); val rb = WalkPlaySession(WalkPlayProfiles.echoA, b).write(peaks(), explicitHold = true)
        assertTrue(ra.verified, ra.reason); assertTrue(rb.verified, rb.reason)
        assertEquals(b.events, a.events, "the frames of the supported relative, for the same profile")
        assertTrue(t.issues(peaks()).isEmpty())
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"))
    }

    @Test fun `a SchemeNo16 or 18 WalkPlay works through the Protocol Max's path - same frames, VERIFIED, PEAK and both shelves, no pass filter`() {
        val added = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Test Max Path", 10)
        val t = assertNotNull(DeviceTarget.forAdded(added))
        assertTrue(t.isTest); assertFalse(t.readOnly)
        assertEquals("Test Max Path", t.caps.name); assertEquals(AddedDac.OFFERED_TYPES, t.caps.types); assertEquals(10, t.caps.bands)
        assertTrue(t.settings.isEmpty(), "no settings rows")
        val p = requireNotNull(t.walkplayProfile)
        assertEquals(DeviceProtocol.MAX, p.protocol)
        val a = WalkPlaySessionTest.FakeDac(p, 0); val b = WalkPlaySessionTest.FakeDac(WalkPlayProfiles.max, 0)
        val ra = WalkPlaySession(p, a).write(peaks(), explicitHold = true); val rb = WalkPlaySession(WalkPlayProfiles.max, b).write(peaks(), explicitHold = true)
        assertTrue(ra.verified, ra.reason); assertTrue(rb.verified, rb.reason)
        assertEquals(b.events, a.events, "the frames of the supported relative, for the same profile")
        assertTrue(t.issues(peaks()).isEmpty())
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"))
    }

    /** The two shelves of the app's seed profiles, as the app sends them (no manual preamp: the auto preamp is the profile's). */
    private fun bassBoost() = Profile("bass", "BASS BOOST", bands = listOf(Band("a", FilterType.LOW_SHELF, 105.0, 5.0, 0.7)), preampDb = null, createdAt = 0, updatedAt = 0)
    private fun trebleBoost() = Profile("treble", "TREBLE BOOST", bands = listOf(Band("a", FilterType.HIGH_SHELF, 7000.0, 4.0, 0.7)), preampDb = null, createdAt = 0, updatedAt = 0)

    @Test fun `BASS BOOST and TREBLE BOOST go to an added FiiO model with the Tiny A's frames, VERIFIED`() {
        val t = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0999, "SNOWSKY TINY B", 10)))
        val slot = requireNotNull(t.destinationSlot)
        fun frames(p: FiioWritePlan) = (listOf(p.selection) + p.backupQueries + p.writes + p.save + p.verificationQueries).map { it.payload().toList() }
        for (p in listOf(bassBoost(), trebleBoost())) {
            assertTrue(t.issues(p).isEmpty(), "${p.name}: ${t.issues(p)}")
            val pre = p.effectivePreampDb(t.shelfForm)
            val pa = FiioCodec(requireNotNull(t.fiio)).planOnExplicitSend(p.copy(preampDb = pre), slot, true)
            val pb = FiioCodec(requireNotNull(DeviceTarget.TINY_A.fiio)).planOnExplicitSend(p.copy(preampDb = pre), slot, true)
            assertEquals(frames(pb), frames(pa), "${p.name}: the frames of the Tiny A, for the same profile")
            val r = NativeSession(t, NativeIntegrationTest.FiioPort(t)).write(p, true)
            assertTrue(r.verified, "${p.name}: ${r.reason}")
        }
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"), "LOW PASS stays refused")
    }

    @Test fun `BASS BOOST and TREBLE BOOST go to an added Echo-path WalkPlay with the Echo-A's frames, VERIFIED`() {
        val t = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x1230, "Test Echo Path", 8)))
        val p0 = requireNotNull(t.walkplayProfile)
        for (p in listOf(bassBoost(), trebleBoost())) {
            assertTrue(t.issues(p).isEmpty(), "${p.name}: ${t.issues(p)}")
            val a = WalkPlaySessionTest.FakeDac(p0, 101); val b = WalkPlaySessionTest.FakeDac(WalkPlayProfiles.echoA, 101)
            val ra = WalkPlaySession(p0, a).write(p, explicitHold = true); val rb = WalkPlaySession(WalkPlayProfiles.echoA, b).write(p, explicitHold = true)
            assertTrue(ra.verified, "${p.name}: ${ra.reason}"); assertTrue(rb.verified, "${p.name} on the Echo-A: ${rb.reason}")
            assertEquals(b.events, a.events, "${p.name}: the frames of the Echo-A, for the same profile")
        }
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"), "LOW PASS stays refused")
    }

    @Test fun `BASS BOOST and TREBLE BOOST go to an added Max-path WalkPlay with the Protocol Max's frames, VERIFIED`() {
        val t = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Test Max Path", 10)))
        val p0 = requireNotNull(t.walkplayProfile)
        for (p in listOf(bassBoost(), trebleBoost())) {
            assertTrue(t.issues(p).isEmpty(), "${p.name}: ${t.issues(p)}")
            val a = WalkPlaySessionTest.FakeDac(p0, 0); val b = WalkPlaySessionTest.FakeDac(WalkPlayProfiles.max, 0)
            val ra = WalkPlaySession(p0, a).write(p, explicitHold = true); val rb = WalkPlaySession(WalkPlayProfiles.max, b).write(p, explicitHold = true)
            assertTrue(ra.verified, "${p.name}: ${ra.reason}"); assertTrue(rb.verified, "${p.name} on the Max: ${rb.reason}")
            assertEquals(b.events, a.events, "${p.name}: the frames of the Protocol Max, for the same profile")
        }
        assertTrue(t.issues(withLowPass()).single().contains("type unsupported"), "LOW PASS stays refused")
    }

    @Test fun `the real-hardware review hook ignores the records, lets the stand-ins through, and turning it off brings the records back`() {
        val tinyA = DeviceTarget.TINY_A.fiio!!.productName
        val echo = DeviceTarget.ECHO_A.caps
        val max = DeviceTarget.MAX.caps
        // off: the Tiny A, the Echo-A and the Max are records, nothing of them can be added
        assertFalse(FiioUserSlotsLookup.has(tinyA))
        assertNotNull(DeviceTarget.findDevice(echo.vendorId, echo.productId, DeviceTarget.ECHO_A.echo!!.usbName))
        // on (review channel only; a release channel refuses)
        assertFailsWith<IllegalStateException> { Proven.asChannel(BuildChannel.RELEASE) { AddedDacs.setReviewRealHardware(true) } }
        assertFalse(AddedDacs.recordsIgnored)
        Proven.asChannel(BuildChannel.PERF) { AddedDacs.setReviewRealHardware(true) }
        assertTrue(AddedDacs.recordsIgnored)
        assertNull(DeviceTarget.findDevice(echo.vendorId, echo.productId, DeviceTarget.ECHO_A.echo!!.usbName), "the record is ignored in recognition")
        assertFalse(AddedDacs.supportedByRecord(echo.vendorId, echo.productId, DeviceTarget.ECHO_A.echo!!.usbName))
        assertTrue(FiioUserSlotsLookup.has(tinyA), "the Tiny A counts as a row of the table")
        val echoAdd = assertNotNull(AddedDacs.templateFor(read(UnknownProbe.Family.WALKPLAY, 0x3302, echo.bands), plan(0x3302), DeviceTarget.ECHO_A.echo!!.usbName, echo.productId))
        assertEquals(AddedDac.Kind.WALKPLAY_ECHO, echoAdd.kind)
        val maxAdd = assertNotNull(AddedDacs.templateFor(read(UnknownProbe.Family.WALKPLAY, 0x3302, max.bands), plan(0x3302), "Protocol Max", max.productId))
        assertEquals(AddedDac.Kind.WALKPLAY_MAX, maxAdd.kind)
        val tinyAdd = assertNotNull(AddedDacs.templateFor(read(UnknownProbe.Family.FIIO, 0x2972, DeviceTarget.TINY_A.caps.bands), plan(0x2972), tinyA, DeviceTarget.TINY_A.caps.productId))
        assertEquals(AddedDac.Kind.FIIO_TINY, tinyAdd.kind)
        // added, it works as a TEST DAC
        AddedDacs.set(listOf(echoAdd))
        assertTrue(assertNotNull(DeviceTarget.findDevice(echo.vendorId, echo.productId, DeviceTarget.ECHO_A.echo!!.usbName)).isTest)
        // off: the record is back and wins, and the stored entry is dropped
        AddedDacs.setReviewRealHardware(false)
        assertSame(DeviceTarget.ECHO_A, DeviceTarget.findDevice(echo.vendorId, echo.productId, DeviceTarget.ECHO_A.echo!!.usbName))
        assertTrue(AddedDacs.supportedByRecord(echo.vendorId, echo.productId, DeviceTarget.ECHO_A.echo!!.usbName))
        assertNull(AddedDacs.templateFor(read(UnknownProbe.Family.WALKPLAY, 0x3302, echo.bands), plan(0x3302), DeviceTarget.ECHO_A.echo!!.usbName, echo.productId), "a record: nothing to add")
        assertNotNull(DeviceTarget.findRecordUnfiltered(echo.vendorId, echo.productId, DeviceTarget.ECHO_A.echo!!.usbName))
    }

    @Test fun `a record beats an added DAC of the same identity, and the added ones are found by their exact identity`() {
        // the Protocol Max (3302:43CC) is a record; an added entry of the same identity never wins
        AddedDacs.set(listOf(AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x43CC, "Protocol Max", 8), AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Test Max Path", 10)))
        assertSame(DeviceTarget.MAX, DeviceTarget.findDevice(0x3302, 0x43CC, "Protocol Max"))
        assertTrue(AddedDacs.supportedByRecord(0x3302, 0x43CC, "Protocol Max"))
        val t = assertNotNull(DeviceTarget.findDevice(0x3302, 0x4321, "Test Max Path"))
        assertTrue(t.isTest)
        assertNull(DeviceTarget.findDevice(0x3302, 0x4321, "Test Max Path "), "the exact USB name")
        assertNull(DeviceTarget.findDevice(0x3302, 0x4322, "Test Max Path"))
    }
}
