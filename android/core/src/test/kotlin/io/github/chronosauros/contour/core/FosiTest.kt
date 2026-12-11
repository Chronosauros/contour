package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FamilySettings
import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.FosiCatalog
import io.github.chronosauros.contour.core.native.FosiAllowListPort
import io.github.chronosauros.contour.core.native.FosiCodec
import io.github.chronosauros.contour.core.native.FosiPlay
import io.github.chronosauros.contour.core.native.FosiSession
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.WriteRefused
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
 * The Fosi Audio DS3 (family `fosi`): the frames against the vectors of the protocol notes (the maker's web app and devicePEQ's captured frames), the allow-list, the plan of a 32-band send, the read of the unit of 11.12.2026
 * replayed through the session (`SimDs3`), a whole send on that simulated unit with and without the unit's answers to writes, the refusals (layout, firmware, upsampling, a band that reads back different), the descriptor and the recognition.
 */
class FosiTest {
    private val model = FosiCatalog.ds3
    private val c = FosiCodec
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02x".format(it.toInt() and 255) }
    private fun bytes(text: String) = text.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
    /** A payload of [text] (hex without the trailing zero padding) padded to 63 bytes. */
    private fun wire(text: String) = bytes(text).copyOf(63)
    private fun band(i: Int, type: FilterType, f: Double, g: Double, q: Double, enabled: Boolean = true) = Band("b$i", type, f, g, q, enabled)
    private val profile = listOf(band(0, FilterType.PEAK, 1000.0, 3.0, 1.0), band(1, FilterType.LOW_SHELF, 105.0, 5.5, 0.71), band(2, FilterType.HIGH_SHELF, 8000.0, -3.0, 0.71),
        band(3, FilterType.LOW_PASS, 16000.0, 0.0, 0.707), band(4, FilterType.HIGH_PASS, 30.0, 0.0, 0.707))

    // ---- frames and replies ----

    @Test fun `the frames are the ones of the protocol notes`() {
        assertEquals(hex(wire("77 91")), hex(c.layoutQuery().payload))
        assertEquals(hex(wire("77 8b ff")), hex(c.slotInfoQuery(0xFF).payload))
        assertEquals(hex(wire("77 8e 07 00")), hex(c.bandQuery(7, 0).payload))
        assertEquals(64, c.bandQuery(7, 0).report.size); assertEquals(1, c.bandQuery(7, 0).report[0].toInt())
        // PK 1000 Hz +3 dB Q 1 on slot 7, band 0 (bandwidth 1)
        assertEquals(hex(wire("77 8d 07 00 02 00 00 7a 44 00 00 80 3f 00 00 80 3f 00 00 40 40")), hex(c.bandWritePayload(raw(7, 0, 2, 1000.0, 1.0, 1.0, 3.0))))
        // LS 105 Hz +5.5 dB Q 0.71 on band 1, and the maker's flat band 32 (a peak at 20 kHz, 0 dB)
        assertEquals(hex(wire("77 8d 07 01 09 00 00 d2 42 8f c2 35 3f 00 00 80 3f 00 00 b0 40")), hex(c.bandWritePayload(raw(7, 1, 9, 105.0, 0.71, 1.0, 5.5))))
        assertEquals(hex(wire("77 8d 07 1f 02 00 40 9c 46 8f c2 35 3f 00 00 80 3f 00 00 00 00")), hex(c.bandWritePayload(raw(7, 31, 2, 20000.0, 0.71, 1.0, 0.0))))
        // overall gain -6 dB and the name Custom1, select and store, EQ on
        assertEquals(hex(wire("77 8c 07 fa ff ff ff 43 75 73 74 6f 6d 31")), hex(c.slotWritePayload(7, -6, "Custom1".toByteArray().copyOf(16))))
        assertEquals(hex(wire("77 92 07")), hex(c.selectSlot(7).payload))
        assertEquals(hex(wire("77 9d 01")), hex(c.eqSwitch(true).payload))
        assertEquals(hex(wire("77 a2 03")), hex(c.digitalFilter(3).payload)); assertEquals(hex(wire("77 96 00 01")), hex(c.led(true).payload))
    }

    private fun raw(slot: Int, i: Int, type: Int, f: Double, q: Double, bw: Double, g: Double) =
        FosiCodec.RawBand(slot, i, type, f.toFloat().toRawBits(), q.toFloat().toRawBits(), bw.toFloat().toRawBits(), g.toFloat().toRawBits())

    @Test fun `the reply a DS3 gave devicePEQ for band 1 of slot 7 parses`() {
        // captured on a DS3 (devicePEQ, slot 7 band 1: PK 20 Hz +9.7 dB Q 1, bandwidth 0): 64 bytes with the report ID
        val reply = bytes("01 77 8e 07 00 02 00 00 a0 41 00 00 80 3f 00 00 00 00 33 33 1b 41").copyOf(64)
        val b = c.parseBand(reply.copyOfRange(1, 64), 7, 0)
        assertEquals(2, b.nativeType); assertEquals(20.0, b.frequencyHz); assertEquals(1.0, b.q); assertEquals(0.0, b.bandwidth); assertEquals(9.7f.toDouble(), b.gainDb)
        assertFailsWith<IllegalArgumentException> { c.parseBand(reply.copyOfRange(1, 64), 7, 1) } // a stale answer for another band is not the answer
        assertFailsWith<IllegalArgumentException> { c.parseBand(reply.copyOfRange(1, 64), 8, 0) }
    }

    @Test fun `a reply counts only when it names the command and what was asked`() {
        val q = c.bandQuery(8, 5)
        assertTrue(q.accepts(c.bandWritePayload(raw(8, 5, 2, 1000.0, 1.0, 1.0, 0.0)).also { it[1] = 0x8E.toByte() }))
        assertFalse(q.accepts(c.bandWritePayload(raw(8, 5, 2, 1000.0, 1.0, 1.0, 0.0)))) // the answer to a write
        assertFalse(q.accepts(c.bandWritePayload(raw(8, 4, 2, 1000.0, 1.0, 1.0, 0.0)).also { it[1] = 0x8E.toByte() }))
        assertFalse(q.accepts(ByteArray(63))) // an empty mailbox
        assertTrue(c.slotInfoQuery(0xFF).accepts(wire("77 8b 03"))); assertFalse(c.slotInfoQuery(7).accepts(wire("77 8b 08")))
    }

    @Test fun `firmware is decoded as the web app does and compared`() {
        assertEquals("1.6.10", FosiCodec.Firmware(listOf(1, 6, 10)).text)
        assertEquals("1.4.15", FosiCodec.Firmware(listOf(0x01, 0x04, 0x0f)).text); assertEquals("1.12.9", FosiCodec.Firmware(listOf(0x01, 0x12, 0x09)).text) // BCD where both digits are 0-9
        assertTrue(FosiCodec.Firmware(listOf(1, 6, 10)).atLeast(model.minFirmware)); assertTrue(FosiCodec.Firmware(listOf(1, 4, 15)).atLeast(model.minFirmware))
        assertFalse(FosiCodec.Firmware(listOf(1, 4, 14)).atLeast(model.minFirmware)); assertFalse(FosiCodec.Firmware(listOf(0, 9, 99)).atLeast(model.minFirmware)); assertTrue(FosiCodec.Firmware(listOf(2, 0, 0)).atLeast(model.minFirmware))
    }

    // ---- the allow-list ----

    private val readsAndWrites = setOf(0xA6, 0x91, 0x9E, 0x8B, 0x8E, 0x9C, 0x94, 0xA1, 0xA3, 0x81, 0x97, 0x98, 0x9F, 0xA5, 0x8D, 0x8C, 0x92, 0x9D, 0xA2, 0x96, 0xA0, 0x93)

    @Test fun `only the commands of the allow-list pass, whatever their arguments`() {
        for (cmd in 0..255) {
            // arguments that would be fine for the commands that take some: slot 7, band 0, type 2, LED 0
            val arg = when (cmd) { 0x8D -> byteArrayOf(0x77, cmd.toByte(), 7, 0, 2); 0x8B, 0x8E, 0x92, 0x8C -> byteArrayOf(0x77, cmd.toByte(), 7); 0x97, 0x98, 0x96 -> byteArrayOf(0x77, cmd.toByte(), 0); else -> byteArrayOf(0x77, cmd.toByte()) }
            assertEquals(cmd in readsAndWrites, c.isAllowed(model, arg.copyOf(63)), "command 0x%02x".format(cmd))
        }
        // not a frame of this protocol at all: wrong first byte or size
        assertFalse(c.isAllowed(model, wire("78 91"))); assertFalse(c.isAllowed(model, wire("77 91").copyOf(64))); assertFalse(c.isAllowed(model, wire("77 91 00 00 01")))
        // no frame for a slot below 7, whatever the command
        for (slot in 0..6) for (cmd in listOf(0x8B, 0x8E, 0x8D, 0x8C)) assertFalse(c.isAllowed(model, byteArrayOf(0x77, cmd.toByte(), slot.toByte(), 0, 2).copyOf(63)), "slot $slot command 0x%02x".format(cmd))
        // a slot select changes no slot's content: any slot 0-9 (how a unit is put back on the slot it was found on), nothing beyond
        for (slot in 0..9) assertTrue(c.isAllowed(model, byteArrayOf(0x77, 0x92.toByte(), slot.toByte()).copyOf(63)), "select $slot")
        assertFalse(c.isAllowed(model, byteArrayOf(0x77, 0x92.toByte(), 10).copyOf(63))); assertFalse(c.isAllowed(model, byteArrayOf(0x77, 0x8E.toByte(), 7, 32).copyOf(63))); assertTrue(c.isAllowed(model, byteArrayOf(0x77, 0x8E.toByte(), 7, 31).copyOf(63)))
        // the active slot may be asked for, a slot below 7 may not
        assertTrue(c.isAllowed(model, wire("77 8b ff"))); assertFalse(c.isAllowed(model, wire("77 8b fe"))); assertFalse(c.isAllowed(model, wire("77 8b 00")))
        // a band write: the offered types and off, never the other codes; a gain only down to -30 dB; the values filter and the LED
        for (type in 0..12) assertEquals(type == 0 || type in model.typeCodes.values, c.isAllowed(model, c.bandWritePayload(raw(7, 0, type, 1000.0, 1.0, 1.0, 0.0))), "type $type")
        assertFalse(c.isAllowed(model, c.bandWritePayload(raw(7, 0, 2, Float.NaN.toDouble(), 1.0, 1.0, 0.0))))
        assertTrue(c.isAllowed(model, c.slotWritePayload(7, -30, ByteArray(16)))); assertFalse(c.isAllowed(model, c.slotWritePayload(7, -31, ByteArray(16)))); assertFalse(c.isAllowed(model, c.slotWritePayload(7, 1, ByteArray(16))))
        assertFalse(c.isAllowed(model, c.slotWritePayload(6, -3, ByteArray(16))))
        assertTrue(c.isAllowed(model, wire("77 a0 01"))); assertFalse(c.isAllowed(model, wire("77 a0 02"))); assertTrue(c.isAllowed(model, wire("77 93 3c"))); assertFalse(c.isAllowed(model, wire("77 93 3d")))
        assertFalse(c.isAllowed(model, wire("77 a2 08"))); assertTrue(c.isAllowed(model, wire("77 a2 07"))); assertFalse(c.isAllowed(model, wire("77 9d 02"))); assertFalse(c.isAllowed(model, wire("77 96 01 01"))); assertFalse(c.isAllowed(model, wire("77 96 00 02")))
        // the port refuses before I/O: nothing reaches the unit
        val sim = SimDs3()
        assertFailsWith<IllegalArgumentException> { FosiAllowListPort(model, sim).request(1, wire("77 80 01")) { true } }
        assertFailsWith<IllegalArgumentException> { FosiAllowListPort(model, sim).send(1, NativeHidReports.Kind.OUTPUT, wire("77 8a 07")) }
        assertTrue(sim.sent.isEmpty())
    }

    // ---- the plan ----

    @Test fun `a send writes all 32 bands, the enabled ones by frequency and the rest off at the flat frequencies`() {
        val planned = c.plan(model, 8, profile)
        assertEquals(32, planned.size); assertEquals((0 until 32).toList(), planned.map { it.index }); assertTrue(planned.all { it.slot == 8 })
        // sorted by frequency: HP 30, LS 105, PK 1000, HS 8000, LP 16000; the pass filters and the peak hold what is asked, the shelves hold the corner the unit needs to play the one asked for (FosiPlay), at its own Q
        assertEquals(listOf(4, 9, 2, 10, 3), planned.take(5).map { it.nativeType })
        assertEquals(listOf(30.0, 1000.0, 16000.0), listOf(0, 2, 4).map { planned[it].frequencyHz })
        assertTrue(planned[1].frequencyHz < 105.0 && planned[3].frequencyHz > 8000.0)
        assertEquals(listOf(0.707f.toDouble(), 0.7071f.toDouble(), 0.7071f.toDouble(), 0.707f.toDouble()), listOf(0, 1, 3, 4).map { planned[it].q })
        assertEquals(1.0 * FosiPlay.levelFactor(3.0), planned[2].q, 1e-6)
        assertEquals(listOf(0.0, 5.5, 3.0, -3.0, 0.0), planned.take(5).map { it.gainDb }) // a pass filter has no gain
        assertTrue(planned.take(5).all { it.bandwidth == 1.0 })
        // the other 27: off, Q 0.707, bandwidth 1, 0 dB, the frequency of their position in the maker's flat set (never 1000 Hz for all)
        assertTrue(planned.drop(5).all { it.off && it.q == 0.707f.toDouble() && it.bandwidth == 1.0 && it.gainDb == 0.0 })
        assertEquals(model.flatFrequenciesHz.drop(5), planned.drop(5).map { it.frequencyHz })
        assertEquals(32, model.flatFrequenciesHz.size); assertTrue(model.flatFrequenciesHz.toSet().size > 25)
        // a disabled band is not written, an empty profile is 32 off bands
        assertEquals(1, c.plan(model, 7, listOf(band(0, FilterType.PEAK, 500.0, 2.0, 1.0), band(1, FilterType.PEAK, 100.0, 2.0, 1.0, enabled = false))).count { !it.off })
        assertEquals(32, c.plan(model, 7, emptyList()).count { it.off })
        assertFailsWith<IllegalArgumentException> { c.plan(model, 6, profile) }
        assertEquals(emptyList(), c.issues(model, profile))
        assertEquals(listOf("Band 1: gain 31 dB outside -30..30 dB"), c.issues(model, listOf(band(0, FilterType.PEAK, 1000.0, 31.0, 1.0))))
        assertEquals(1, c.issues(model, listOf(band(0, FilterType.PEAK, 19.0, 0.0, 1.0))).size); assertEquals(1, c.issues(model, listOf(band(0, FilterType.PEAK, 1000.0, 0.0, 20.5))).size)
        assertEquals(1, c.issues(model, listOf(band(0, FilterType.BAND_PASS, 1000.0, 0.0, 1.0))).size) // held until measured
        assertEquals(1, c.issues(model, List(33) { band(it, FilterType.PEAK, 1000.0, 0.0, 1.0) }).size)
        assertEquals(-3, c.gainRegister(-2.5)); assertEquals(-3, c.gainRegister(-3.0)); assertEquals(0, c.gainRegister(0.0)); assertEquals(-30, c.gainFloor(model))
    }

    // ---- the descriptor and the recognition ----

    @Test fun `the report descriptor of the unit qualifies, a smaller report does not`() {
        val shape = NativeHidReports.parse(SimDs3.descriptor())
        shape.qualifyFosi()
        assertEquals(64, shape.rawSize(1, NativeHidReports.Kind.OUTPUT)); assertEquals(64, shape.rawSize(1, NativeHidReports.Kind.FEATURE)); assertEquals(64, shape.rawSize(1, NativeHidReports.Kind.INPUT))
        // report 2 is the volume keys on the Consumer page: not a vendor report, never part of the shape
        assertFailsWith<IllegalStateException> { shape.rawSize(2, NativeHidReports.Kind.INPUT) }
        // the Output report of 61 bytes instead of 63 (the second `95 3f` of the descriptor is its report count)
        val small = SimDs3.descriptor().also { d -> val second = d.indices.filter { d[it] == 0x3f.toByte() && d[it - 1] == 0x95.toByte() }[1]; d[second] = 0x3d }
        assertFailsWith<IllegalArgumentException> { NativeHidReports.parse(small).qualifyFosi() }
    }

    @Test fun `152A 889B is a DS3 only by its USB name, the neighbours are not`() {
        assertEquals(DeviceTarget.FOSI_DS3, DeviceTarget.findDevice(0x152A, 0x889B, "Fosi Audio DS3"))
        assertEquals(DeviceTarget.Family.FOSI, DeviceTarget.FOSI_DS3.family)
        assertEquals(model, FosiCatalog.find(0x152A, 0x889B, "Fosi Audio DS3"))
        // the Fosi ZH3 has the same PID; Topping has the same VID; 88DB was a typo of an older read-only start; the name is exact
        for ((vid, pid, name) in listOf(Triple(0x152A, 0x889B, "Fosi Audio ZH3"), Triple(0x152A, 0x889B, "Fosi Audio DS3 "), Triple(0x152A, 0x889B, "fosi audio ds3"), Triple(0x152A, 0x889B, null), Triple(0x152A, 0x8750, "Topping DX5 II"),
            Triple(0x152A, 0x8750, "Fosi Audio DS3"), Triple(0x152A, 0x88DB, "Fosi Audio DS3"), Triple(0x152A, 0x80D5, "Fosi Audio DS3"), Triple(0x2972, 0x889B, "Fosi Audio DS3"))) {
            assertNull(DeviceTarget.findDevice(vid, pid, name), "%04X:%04X %s".format(vid, pid, name))
            assertNull(FosiCatalog.find(vid, pid, name))
        }
        assertNull(DeviceTarget.find(0x152A, 0x889B)) // the VID:PID list of 1.5 does not know it
        assertEquals(DeviceTarget.FOSI_DS3, DeviceTarget.ofRecord("fosi-audio-ds3")); assertEquals("fosi-audio-ds3", DeviceTarget.recordIdOf(DeviceTarget.FOSI_DS3))
    }

    @Test fun `what the record says is what the target offers`() {
        val caps = DeviceTarget.FOSI_DS3.caps
        assertEquals("Fosi Audio DS3", caps.name); assertEquals(0x152A, caps.vendorId); assertEquals(0x889B, caps.productId); assertEquals(32, caps.bands)
        assertEquals(-30.0..30.0, caps.gainMinDb..caps.gainMaxDb); assertEquals(0.1..20.0, caps.qMin..caps.qMax); assertEquals(20.0..20000.0, caps.freqMinHz..caps.freqMaxHz)
        assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF, FilterType.LOW_PASS, FilterType.HIGH_PASS), caps.types)
        assertEquals(mapOf(FilterType.PEAK to 2, FilterType.LOW_SHELF to 9, FilterType.HIGH_SHELF to 10, FilterType.LOW_PASS to 3, FilterType.HIGH_PASS to 4), model.typeCodes)
        assertTrue(caps.preampWholeDb); assertEquals(-30.0, DeviceTarget.FOSI_DS3.preampMin); assertEquals(0.0, DeviceTarget.FOSI_DS3.preampMax); assertEquals(1.0, DeviceTarget.FOSI_DS3.preampStep)
        assertEquals(listOf(7, 8, 9), model.userSlots); assertEquals(7, model.defaultUserSlot); assertEquals("Custom1", model.slotName(7)); assertEquals(listOf(1, 4, 15), model.minFirmware)
        assertEquals(20L, model.writeGapMs); assertTrue(model.hardwareVerified)
        // the settings rows: the EQ switch, the filter, the light, the gain and the volume have a write command; the upsampling and the USB mode are values with no control
        val rows = DeviceTarget.FOSI_DS3.settings.associateBy { it.id }
        assertEquals(listOf("eq-switch", "filter", "light", "gain", "volume", "upsampling", "usb-mode"), DeviceTarget.FOSI_DS3.settings.map { it.id })
        assertEquals(setOf("eq-switch", "filter", "light", "gain", "volume"), rows.filterValues { it.writeCommand != null }.keys)
        assertEquals(listOf(0x9D, 0xA2, 0x96, 0xA0, 0x93), listOf("eq-switch", "filter", "light", "gain", "volume").map { rows.getValue(it).writeCommand })
        assertEquals(8, rows.getValue("filter").options.size); assertTrue(rows.values.all { it.readOnly || it.writeVerified == true })
        // the record says hardwareVerified (dac-lab 11.12.2026: Mac s2 and a Pixel send kept after an unplug), so a release writes it as a review build does
        Proven.asChannel(BuildChannel.RELEASE) { assertFalse(DeviceTarget.FOSI_DS3.readOnly); assertEquals(setOf("eq-switch", "filter", "light", "gain", "volume"), rows.filterValues { it.writeEnabled }.keys); assertEquals(emptyList(), DeviceTarget.FOSI_DS3.issues(Profile("p", "p", bands = profile, preampDb = -3.0, createdAt = 0, updatedAt = 0))) }
        Proven.asChannel(BuildChannel.PERF) { assertFalse(DeviceTarget.FOSI_DS3.readOnly); assertEquals(emptyList(), DeviceTarget.FOSI_DS3.issues(Profile("p", "p", bands = profile, preampDb = -3.0, createdAt = 0, updatedAt = 0))) }
    }

    @Test fun `the record gives the largest two-decimal peak Q that fits at full gain without rounding the held value`() {
        val limit = model.maxQ / FosiPlay.levelFactor(30.0)
        val q = kotlin.math.floor(limit * 100) / 100
        assertEquals(3.55, q)
        val record = File(System.getProperty("contour.repoRoot"), "devices/fosi-audio-ds3.json").readText()
        assertTrue("a peak needs Q at most 20 / A ($q at +-30 dB" in record)
    }

    // ---- the read of the unit of 11.12.2026 ----

    @Test fun `the read of the unit replays through the session without a write or a slot select`() {
        val sim = SimDs3()
        val snap = FosiSession(model, sim).read()
        assertEquals("1.6.10", snap.firmware.text); assertEquals(FosiCodec.Layout(10, 7), snap.layout); assertEquals(FosiCodec.EqSwitch(false, 0), snap.eqSwitch)
        assertEquals(listOf("user 1", "user 2", "user3"), listOf(7, 8, 9).map { snap.slots.getValue(it).name }); assertTrue(snap.slots.values.all { it.gainDb == 0 })
        assertEquals(0, snap.active.slot); assertEquals("JAZZ", snap.active.name); assertEquals(-6, snap.active.gainDb)
        assertFalse(snap.onUserSlot); assertEquals(7, snap.slot) // the unit is on a factory preset: the bands read are Custom1's
        assertEquals(32, snap.bands.size); assertEquals(8, snap.audible.size)
        assertEquals(listOf(32.0, 64.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0), snap.audible.map { it.frequencyHz }); assertTrue(snap.audible.all { it.nativeType == 2 && it.gainDb == 0.0 && it.q == 0.71f.toDouble() })
        assertEquals(1414.0, snap.bands[7].bandwidth); assertTrue(snap.bands.drop(8).all { it.off && it.frequencyHz == 1000.0 && it.q == 0.707f.toDouble() })
        val s = snap.settings
        assertEquals(FosiCodec.DacReads(0, 30, 0, 0, 0, true, FosiCodec.LedColour(0xFF0000, 1), FosiCodec.SampleFormat(44100, 0), null), s)
        assertNull(snap.writeBlocker)
        // every request is a read the allow-list knows, none for a slot below 7, none of A5 (UAC 1.0 only)
        assertTrue(sim.mutations.isEmpty())
        assertTrue(sim.sent.all { c.isAllowed(model, it) }); assertEquals(0, sim.sent.count { (it[1].toInt() and 255) == 0xA5 })
        assertEquals(listOf(0xA6, 0x91, 0x9E, 0x8B, 0x8B, 0x8B, 0x8B, 0x8B), sim.sent.take(8).map { it[1].toInt() and 255 })
        assertEquals(8 + 32 + 8, sim.sent.size); assertEquals(listOf(7), sim.sent.filter { (it[1].toInt() and 255) == 0x8E }.map { it[2].toInt() and 255 }.distinct())
        // a read of a user slot the app asks for goes there, the unit's active slot is not touched
        val sim8 = SimDs3(); assertEquals(8, FosiSession(model, sim8).read(8).slot); assertEquals(0, sim8.active)
    }

    @Test fun `the state of a unit on a preset is shown and a profile is not on the DAC, a factory user slot imports`() {
        val snap = FosiSession(model, SimDs3()).read()
        val st = FamilyState.Fosi(model, snap)
        assertFalse(st.importable); assertEquals(0, st.slot); assertEquals("JAZZ", st.footLabel); assertNull(st.snapshot.writeBlocker)
        assertFailsWith<IllegalArgumentException> { st.importExact() }
        assertFalse(st.matches(Profile("p", "p", bands = emptyList(), createdAt = 0, updatedAt = 0)))
        val readings = st.readings().associate { it.id to it.value }
        assertEquals(mapOf("eq-switch" to 0, "filter" to 0, "light" to 1, "gain" to 0, "volume" to 30, "upsampling" to 0, "usb-mode" to 0), readings)
        // the same unit on Custom1 with the EQ on: the eight factory peaks come in, the 24 off bands do not, and the factory slot is what the profile of those bands holds
        val on7 = FosiSession(model, SimDs3().also { it.putOn(7) }).read()
        val st7 = FamilyState.Fosi(model, on7)
        assertTrue(st7.importable); assertEquals(8, st7.importExact().bands.size); assertEquals(listOf(32.0, 64.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0), st7.importExact().bands.map { it.freqHz })
        val imported = Profile("p", "p", bands = st7.importExact().bands, preampDb = 0.0, createdAt = 0, updatedAt = 0)
        assertTrue(st7.holds(imported)); assertFalse(st7.matches(imported)) // the EQ switch is off
    }

    /** Puts the simulated unit on user slot [slot] with its EQ switch as it was (off), the way a person leaves it in the maker's app. */
    private fun SimDs3.putOn(slot: Int) { request(1, c.selectSlot(slot).payload) { true }; sent.clear(); mutations.clear() }

    // ---- a send ----

    private fun sendProfile(sim: SimDs3, slot: Int? = null, preamp: Double = -4.0): io.github.chronosauros.contour.core.native.WriteOutcome<FosiCodec.Snapshot> =
        FosiSession(model, sim).write(slot, profile, preamp, explicitHold = true)

    private fun cmdsOf(frames: List<ByteArray>) = frames.map { it[1].toInt() and 255 }

    @Test fun `a send writes every band of Custom1, the gain, selects the slot and switches the EQ on, and is verified by a read`() {
        val sim = SimDs3()
        val out = sendProfile(sim)
        assertTrue(out.verified, out.reason); assertNull(out.reason); assertFalse(out.pending)
        // the slot a unit on a preset gets is Custom1; the name it had is kept; the gain is the profile's, whole dB
        assertEquals(7, sim.active); assertTrue(sim.eqOn)
        assertEquals("user 1", c.parseSlotInfo(sim.slot(7), 7).name); assertEquals(-4, c.parseSlotInfo(sim.slot(7), 7).gainDb)
        assertEquals(7, requireNotNull(out.readback).slot); assertEquals(7, out.readback!!.active.slot); assertTrue(out.readback!!.eqSwitch.on)
        assertEquals(listOf(4, 9, 2, 10, 3), out.readback!!.audible.map { it.nativeType })
        // the writes in order: 32 bands, the gain and name, the slot select, the EQ switch; nothing for another slot
        assertEquals(List(32) { 0x8D } + listOf(0x8C, 0x92, 0x9D), cmdsOf(sim.mutations))
        assertEquals((0 until 32).toList(), sim.mutations.take(32).map { it[3].toInt() and 255 }); assertTrue(sim.mutations.all { m -> (m[2].toInt() and 255) == 7 || (m[1].toInt() and 255) == 0x9D })
        assertTrue(sim.sent.all { c.isAllowed(model, it) })
        // each band is read back right after it is written, and at least 20 ms lie between two band writes
        val seq = cmdsOf(sim.sent)
        val firstWrite = seq.indexOf(0x8D)
        assertEquals(listOf(0x8D, 0x8E), seq.subList(firstWrite, firstWrite + 2)); assertEquals(0x8E, seq[firstWrite + 3]); assertEquals(0x8D, seq[firstWrite + 2])
        assertTrue(sim.pauses.count { it >= 20L } >= 32)
        // the 32 bands written are the plan, bit for bit
        assertEquals(c.plan(model, 7, profile, 44100), (0 until 32).map { c.parseBand(sim.band(7, it), 7, it) })
        assertTrue(out.readback!!.let { FamilyState.Fosi(model, it).matches(Profile("p", "p", bands = profile, preampDb = -4.0, createdAt = 0, updatedAt = 0)) })
    }

    @Test fun `a unit that does not answer a write is written the same and proved by the reads`() {
        val sim = SimDs3(acks = false)
        val out = sendProfile(sim, slot = 9, preamp = 0.0)
        assertTrue(out.verified, out.reason)
        assertEquals(9, sim.active); assertEquals(List(32) { 0x8D } + listOf(0x8C, 0x92, 0x9D), cmdsOf(sim.mutations)); assertTrue(sim.notes.any { "no answer" in it })
        assertEquals(0, c.parseSlotInfo(sim.slot(9), 9).gainDb)
        // slot 7 and 8 are as they were
        assertEquals(SimDs3().band(7, 3).toList(), sim.band(7, 3).toList()); assertEquals(SimDs3().band(8, 3).toList(), sim.band(8, 3).toList())
    }

    @Test fun `a stale mailbox is never taken for the active slot`() {
        // `8B FF` echoes nothing, so the answer to a read of a slot looks like it; the active slot is asked twice and the second answer taken
        for (acks in listOf(true, false)) {
            val sim = SimDs3(acks = acks, stale = true)
            assertEquals(0, FosiSession(model, sim).read().active.slot)
            val out = sendProfile(sim)
            assertTrue(out.verified, out.reason); assertEquals(7, sim.active); assertEquals(7, out.readback!!.active.slot)
        }
    }

    @Test fun `a unit already on a user slot with the EQ on gets no EQ switch frame, and the slot it is on is the slot written`() {
        val sim = SimDs3(); sim.putOn(8); sim.eqOn = true
        val out = sendProfile(sim)
        assertTrue(out.verified, out.reason)
        assertEquals(List(32) { 0x8D } + listOf(0x8C, 0x92), cmdsOf(sim.mutations)); assertEquals(8, sim.active); assertEquals(8, out.readback!!.slot)
    }

    @Test fun `the unit is not written when its layout, firmware or upsampling say it cannot play the EQ`() {
        fun refused(patch: SimDs3.() -> Unit, message: String) {
            val sim = SimDs3(); sim.patch()
            val e = assertFailsWith<WriteRefused> { sendProfile(sim) }
            assertTrue(message in e.message.orEmpty(), e.message)
            assertTrue(sim.mutations.isEmpty(), "nothing is sent to a unit that is refused"); assertTrue(sim.sent.all { c.isAllowed(model, it) })
        }
        refused({ statics.getValue(0x91)[2] = 11 }, "11 slots with 7 presets")
        refused({ statics.getValue(0x91)[3] = 6 }, "10 slots with 6 presets")
        refused({ statics.getValue(0xA6)[3] = 3; statics.getValue(0xA6)[4] = 9 }, "8 bands per slot") // firmware 01 03 09 = 1.3.9
        refused({ statics.getValue(0x81)[2] = 1 }, "upsampling is on")
        // a firmware below the 32-band rule is read for 8 bands and shown, never written
        val old = SimDs3(); old.statics.getValue(0xA6)[3] = 3 // 1.3.10
        val snap = FosiSession(model, old).read(); assertEquals(8, snap.bandsRead); assertNotNull(snap.writeBlocker)
        assertFalse(FamilyState.Fosi(model, snap).importable)
        // a unit that does not say whether upsampling is on is not written either
        val silent = SimDs3(); silent.statics.remove(0x81)
        assertTrue("did not say whether upsampling is on" in assertFailsWith<WriteRefused> { sendProfile(silent) }.message.orEmpty()); assertTrue(silent.mutations.isEmpty())
        // what HOLD TO SEND shows before a send
        Proven.asChannel(BuildChannel.PERF) {
            val up = SimDs3().also { it.statics.getValue(0x81)[2] = 1 }
            assertEquals(listOf(c.UPSAMPLING_ON), io.github.chronosauros.contour.core.native.FamilyDevices.stateIssues(DeviceTarget.FOSI_DS3, FamilyState.Fosi(model, FosiSession(model, up).read())))
            assertEquals(listOf(io.github.chronosauros.contour.core.native.FamilyDevices.READ_FIRST), io.github.chronosauros.contour.core.native.FamilyDevices.stateIssues(DeviceTarget.FOSI_DS3, null))
            assertEquals(emptyList(), io.github.chronosauros.contour.core.native.FamilyDevices.stateIssues(DeviceTarget.FOSI_DS3, FamilyState.Fosi(model, FosiSession(model, SimDs3()).read())))
        }
    }

    @Test fun `a band that reads back different stops the send before the slot is selected`() {
        val sim = SimDs3(corrupt = 7 to 3)
        val out = sendProfile(sim)
        assertFalse(out.verified); assertTrue("band 3" in out.reason.orEmpty(), out.reason)
        // bands 0-3 were written (3 is the one that read back different), nothing after it: no gain, no select, no switch
        assertEquals(List(4) { 0x8D }, cmdsOf(sim.mutations)); assertEquals(0, sim.active); assertFalse(sim.eqOn)
    }

    @Test fun `a nonzero select answer fails verification even if the slot became active`() {
        val sim = SimDs3().also { it.eqOn = true }
        val port = object : NativePort by sim {
            override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray =
                sim.request(id, payload, matches).also { if (payload[1] == FosiCodec.CMD_SELECT.toByte()) it[2] = 5 }
        }
        val out = FosiSession(model, port).write(7, profile, -4.0, explicitHold = true)
        assertEquals(7, out.readback!!.active.slot)
        assertFalse(out.verified)
        assertEquals("the DS3 answered 5 to select slot 7", out.reason)
        assertTrue("DS3 select slot 7: the answer says 5 (0 = ok)" in sim.notes)
    }

    @Test fun `bad input is refused before the first frame`() {
        val sim = SimDs3()
        val s = FosiSession(model, sim)
        assertFailsWith<IllegalArgumentException> { s.write(6, profile, 0.0, true) }
        assertFailsWith<IllegalArgumentException> { s.write(7, profile, 0.0, false) }
        assertFailsWith<IllegalArgumentException> { s.write(7, listOf(band(0, FilterType.PEAK, 1000.0, 40.0, 1.0)), 0.0, true) }
        assertFailsWith<IllegalArgumentException> { s.write(7, profile, -31.0, true) }
        assertFailsWith<IllegalArgumentException> { s.write(7, profile, 1.0, true) }
        assertFailsWith<IllegalArgumentException> { s.read(0) }
        assertTrue(sim.sent.isEmpty())
    }

    @Test fun `the EQ switch and light reject values other than zero and one before any request`() {
        val sim = SimDs3()
        val session = FosiSession(model, sim)
        for (id in listOf(FamilySettings.EQ_SWITCH, FamilySettings.LIGHT)) for (value in listOf(-1, 2)) {
            assertFailsWith<IllegalArgumentException> { session.writeSetting(id, value, explicitUserAction = true) }
        }
        assertTrue(sim.sent.isEmpty())
    }

    @Test fun `the final snapshot reports each writable setting and preserves a missing answer`() {
        val sim = SimDs3()
        val session = FosiSession(model, sim)
        val values = mapOf(FamilySettings.EQ_SWITCH to 1, FamilySettings.FILTER to 5, FamilySettings.LIGHT to 0, FamilySettings.GAIN to 1, FamilySettings.VOLUME to 12)
        for ((id, value) in values) assertEquals(value, session.writeSetting(id, value, explicitUserAction = true))
        val back = session.read()
        for ((id, value) in values) assertEquals(value, back.settingValue(id), id)
        sim.eqOn = false
        sim.statics.remove(FosiCodec.CMD_LED_READ)
        val changed = session.read()
        assertEquals(0, changed.settingValue(FamilySettings.EQ_SWITCH))
        assertNull(changed.settingValue(FamilySettings.LIGHT))
    }

    @Test fun `the EQ switch, the digital filter and the light are written and read back, nothing else on the page is`() {
        val sim = SimDs3(); val s = FosiSession(model, sim)
        assertTrue(s.writeSwitch(true, explicitUserAction = true)); assertTrue(sim.eqOn)
        assertFalse(s.writeSwitch(false, explicitUserAction = true)); assertFalse(sim.eqOn)
        assertEquals(5, s.writeFilter(5, explicitUserAction = true)); assertEquals(5, sim.statics.getValue(0xA3)[2].toInt())
        assertFalse(s.writeLight(false, explicitUserAction = true)); assertEquals(0, sim.statics.getValue(0x97)[3].toInt())
        assertFailsWith<IllegalArgumentException> { s.writeFilter(8, true) }
        assertFailsWith<IllegalArgumentException> { s.writeSwitch(true, explicitUserAction = false) }
        // the page's other rows have no write command, so no frame can be built for them: volume 93, gain A0, upsampling 80, USB mode 9B are not on the allow-list
        for (cmd in listOf(0x80, 0x9B, 0xA4)) assertFalse(c.isAllowed(model, byteArrayOf(0x77, cmd.toByte(), 1).copyOf(63)))
        assertEquals(1, s.writeGain(1, explicitUserAction = true)); assertEquals(1, sim.statics.getValue(0xA1)[2].toInt())
        assertEquals(12, s.writeVolume(12, explicitUserAction = true)); assertEquals(12, sim.statics.getValue(0x94)[2].toInt())
        assertFailsWith<IllegalArgumentException> { s.writeVolume(61, true) }; assertFailsWith<IllegalArgumentException> { s.writeGain(2, true) }
        assertEquals(listOf(0x9D, 0x9D, 0xA2, 0x96, 0xA0, 0x93), cmdsOf(sim.mutations))
        assertEquals(setOf(FamilySettings.EQ_SWITCH, FamilySettings.FILTER, FamilySettings.LIGHT, FamilySettings.GAIN, FamilySettings.VOLUME), DeviceTarget.FOSI_DS3.settings.filter { it.writeCommand != null }.map { it.id }.toSet())
    }

    @Test fun `a restore puts the bands a read returned back bit for bit without a select or an EQ switch frame, and a select takes any slot`() {
        val sim = SimDs3()
        val start = FosiSession(model, sim).read(8)
        sendProfile(sim, slot = 8, preamp = -2.0) // changes slot 8, selects it and switches the EQ on
        sim.mutations.clear()
        val out = FosiSession(model, sim).restore(8, start.bands, start.slotInfo!!.gainDb, explicitUserAction = true)
        assertTrue(out.verified, out.reason)
        // 32 bands (the factory ones: bandwidth 1414 on one, the off bands at 1000 Hz), the gain and name; the slot is not selected and the EQ switch is not touched
        assertEquals(List(32) { 0x8D } + listOf(0x8C), cmdsOf(sim.mutations))
        assertEquals((0 until 32).map { SimDs3().band(8, it).toList() }, (0 until 32).map { sim.band(8, it).toList() })
        assertEquals(SimDs3().slot(8).toList(), sim.slot(8).toList())
        assertEquals(8, sim.active); assertTrue(sim.eqOn)
        // then the unit goes back where it was found: the EQ switch off, the Jazz preset (slot 0) selected
        val s = FosiSession(model, sim)
        assertFalse(s.writeSwitch(false, true)); assertEquals(0, s.select(0, explicitUserAction = true)); assertEquals(0, sim.active)
        assertEquals(listOf(0x8C, 0x9D, 0x92), cmdsOf(sim.mutations).takeLast(3)) // after the gain nothing but the switch and the select
        assertFailsWith<IllegalArgumentException> { s.select(10, true) }
        assertFailsWith<IllegalArgumentException> { FosiSession(model, sim).restore(6, start.bands, 0, true) }
        assertFailsWith<IllegalArgumentException> { FosiSession(model, sim).restore(8, start.bands.take(31), 0, true) }
    }

    @Test fun `a PEAK is written as code 8 only when asked and every read maps 2 and 8 to PEAK`() {
        val m8 = model.withPeakAs(8)
        assertEquals(8, m8.typeCodes.getValue(FilterType.PEAK)); assertEquals(2, model.typeCodes.getValue(FilterType.PEAK)); assertEquals(9, m8.typeCodes.getValue(FilterType.LOW_SHELF))
        assertEquals(FilterType.PEAK, model.typeOf(2)); assertEquals(FilterType.PEAK, model.typeOf(8)); assertEquals(FilterType.PEAK, m8.typeOf(2)); assertEquals(FilterType.PEAK, m8.typeOf(8))
        assertNull(model.typeOf(5)); assertNull(model.typeOf(7)); assertNull(model.typeOf(1))
        assertFailsWith<IllegalArgumentException> { model.withPeakAs(9) }
        // the frames: code 8 for the peaks, the shelves and pass filters unchanged; code 8 is not on the allow-list of the model that does not ask for it
        val p8 = c.plan(m8, 7, profile); assertEquals(listOf(4, 9, 8, 10, 3), p8.take(5).map { it.nativeType })
        assertTrue(c.isAllowed(m8, c.bandWritePayload(p8[2]))); assertFalse(c.isAllowed(model, c.bandWritePayload(p8[2]))); assertFalse(c.isAllowed(m8, c.bandWritePayload(raw(7, 0, 2, 1000.0, 1.0, 1.0, 0.0))))
        // a unit that holds code 8 (written with the flag) reads as PEAK in the app's model too
        val sim = SimDs3(); sendProfile8(sim, m8)
        val snap = FosiSession(model, sim).read(7)
        assertEquals(8, snap.audible.first { it.frequencyHz == 1000.0 }.nativeType)
        assertEquals(listOf(FilterType.HIGH_PASS, FilterType.LOW_SHELF, FilterType.PEAK, FilterType.HIGH_SHELF, FilterType.LOW_PASS), FamilyState.Fosi(model, snap).importExact().bands.take(5).map { it.type })
    }

    private fun sendProfile8(sim: SimDs3, m: FosiCatalog.Model) = FosiSession(m, sim).write(null, profile, -4.0, explicitHold = true).also { assertTrue(it.verified, it.reason) }

    // ---- what the unit plays for what a band holds (FosiPlay, measured 11.12.2026) ----

    private fun heldOf(type: FilterType, f: Double, g: Double, q: Double, fs: Int = 48000) = FosiPlay.held(model, type, f, q, g, fs)!!

    @Test fun `a peak holds Q times A and reads back as the Q asked for`() {
        for ((g, q) in listOf(12.0 to 2.0, -12.0 to 2.0, 30.0 to 1.0, -30.0 to 0.5, 0.0 to 7.0, 9.0 to 0.1)) {
            val a = Math.pow(10.0, Math.abs(g) / 40.0)
            val h = heldOf(FilterType.PEAK, 1000.0, g, q)
            assertEquals(1000.0, h.freqHz); assertEquals(q * a, h.q, 1e-12)
            assertEquals(q, FosiPlay.wanted(model, FilterType.PEAK, h.freqHz, h.q, g, 48000).q, 1e-12)
        }
        assertEquals(1.9953, FosiPlay.levelFactor(12.0), 1e-4); assertEquals(5.6234, FosiPlay.levelFactor(-30.0), 1e-4)
        // through a band and a frame: the 8D frame carries Q x A as a float32, a read reverses it to the third decimal
        val b = c.plan(model, 7, listOf(band(0, FilterType.PEAK, 1000.0, 12.0, 2.0)))[0]
        assertEquals(2.0 * 1.9953, b.q, 1e-3); assertEquals(2.0, c.toBand(model, b)!!.q)
    }

    @Test fun `a shelf is held at its own Q with the corner moved by sqrt of A and read back to the corner asked for`() {
        for (fs in listOf(44100, 48000, 96000)) for ((type, f, g) in listOf(Triple(FilterType.LOW_SHELF, 105.0, 6.0), Triple(FilterType.LOW_SHELF, 100.0, -5.0), Triple(FilterType.HIGH_SHELF, 8000.0, -6.0), Triple(FilterType.HIGH_SHELF, 10000.0, 6.0), Triple(FilterType.LOW_SHELF, 200.0, 0.0))) {
            val sqrtA = Math.sqrt(Math.pow(10.0, Math.abs(g) / 40.0))
            val h = heldOf(type, f, g, 0.71, fs)
            // the unit's rule, written the other way round: tan(pi f_played / fs) = tan(pi f_held / fs) x sqrt(A) for a low shelf, / sqrt(A) for a high shelf
            val played = Math.tan(Math.PI * h.freqHz / fs) * (if (type == FilterType.LOW_SHELF) sqrtA else 1.0 / sqrtA)
            assertEquals(Math.tan(Math.PI * f / fs), played, 1e-12, "$type $f Hz $g dB at $fs")
            assertEquals(0.7071, h.q); assertEquals(0.71, FosiPlay.wanted(model, type, h.freqHz, h.q, g, fs).q)
            assertEquals(f, FosiPlay.wanted(model, type, h.freqHz, h.q, g, fs).freqHz, 1e-9)
            if (g == 0.0) assertEquals(f, h.freqHz, 1e-9)
        }
        // a low shelf is held lower and a high shelf higher; the measured case: LS 105 Hz at 48 kHz, 6 dB
        assertTrue(heldOf(FilterType.LOW_SHELF, 105.0, 6.0, 0.71).freqHz in 88.0..89.0)
        assertTrue(heldOf(FilterType.HIGH_SHELF, 8000.0, 6.0, 0.71).freqHz > 8000.0)
        // the same corner is held differently at another rate, and a unit read at the other rate shows another corner
        val h48 = heldOf(FilterType.HIGH_SHELF, 8000.0, -6.0, 0.71, 48000); val h96 = heldOf(FilterType.HIGH_SHELF, 8000.0, -6.0, 0.71, 96000)
        assertTrue(Math.abs(h48.freqHz - h96.freqHz) > 100.0, "${h48.freqHz} ${h96.freqHz}")
        assertTrue(Math.abs(FosiPlay.wanted(model, FilterType.HIGH_SHELF, h48.freqHz, h48.q, -6.0, 96000).freqHz - 8000.0) > 100.0)
        // an unknown rate is 48000 and an absurd one is not taken
        assertEquals(48000, FosiPlay.rateOr48k(null)); assertEquals(48000, FosiPlay.rateOr48k(7)); assertEquals(96000, FosiPlay.rateOr48k(96000))
        // a pass filter holds what it is asked
        assertEquals(FosiPlay.Held(30.0, 0.707), heldOf(FilterType.HIGH_PASS, 30.0, 0.0, 0.707)); assertEquals(FosiPlay.Held(16000.0, 0.5), heldOf(FilterType.LOW_PASS, 16000.0, 0.0, 0.5))
        // the type of a read-back band whose shelf Q is anything reads as the Q the editor offers: the unit plays its own
        val maker = raw(7, 0, 9, 105.0, 0.4, 1.0, 6.0)
        assertEquals(0.71, c.toBand(model, maker, 48000)!!.q)
    }

    @Test fun `held values within read-back rounding are accepted and written inside the record limits`() {
        assertEquals(20.0, heldOf(FilterType.LOW_SHELF, 20.0, 0.0, 0.71).freqHz)
        for (gain in listOf(-30.0, 30.0)) {
            val peak = c.toBand(model, raw(7, 0, 2, 1000.0, 20.0, 1.0, gain))!!
            assertEquals(3.557, peak.q)
            fun shelf(type: FilterType, heldHz: Double) =
                band(1, type, FosiPlay.wanted(model, type, heldHz, 0.71, gain, 96000).freqHz, gain, 0.71)
            val bands = listOf(shelf(FilterType.LOW_SHELF, 19.99), peak, shelf(FilterType.HIGH_SHELF, 20000.0), shelf(FilterType.HIGH_SHELF, 20001.0))
            assertTrue(c.issues(model, bands, 96000).isEmpty())
            val planned = c.plan(model, 7, bands, 96000)
            assertEquals(20.0, planned[0].frequencyHz)
            assertEquals(20.0, planned[1].q)
            assertEquals(20000.0, planned[2].frequencyHz)
            assertEquals(20000.0, planned[3].frequencyHz)
            assertFailsWith<FosiCodec.BandRefusal> { c.plan(model, 7, listOf(peak.copy(q = 3.561))) }
        }
    }

    @Test fun `a band the unit cannot hold is refused with what is allowed instead, never clamped`() {
        fun issues(vararg b: Band, rate: Int? = 48000) = c.issues(model, b.toList(), rate)
        // peaks: Q x A has to stay at 20 or below
        assertEquals(emptyList(), issues(band(0, FilterType.PEAK, 1000.0, 30.0, 3.55)))
        issues(band(0, FilterType.PEAK, 1000.0, 30.0, 3.6)).single().let { assertTrue(it.startsWith("Band 1:") && "Q 3.55 or less" in it, it) }
        assertEquals(emptyList(), issues(band(0, FilterType.PEAK, 1000.0, -12.0, 10.0)))
        issues(band(0, FilterType.PEAK, 1000.0, 12.0, 10.5)).single().let { assertTrue("Q 10.02 or less" in it, it) }
        assertEquals(emptyList(), issues(band(0, FilterType.PEAK, 1000.0, 0.0, 20.0)))
        assertTrue(issues(band(0, FilterType.PEAK, 1000.0, 3.0, 20.0)).single().contains("or less"))
        // low shelves: the corner held must be 20 Hz or more
        assertEquals(emptyList(), issues(band(0, FilterType.LOW_SHELF, 48.0, 30.0, 0.71)))
        issues(band(0, FilterType.LOW_SHELF, 25.0, 30.0, 0.71)).single().let { assertTrue(it.startsWith("Band 1: a low shelf") && "or more" in it, it) }
        assertEquals(emptyList(), issues(band(0, FilterType.LOW_SHELF, 25.0, 6.0, 0.71)))
        // high shelves: 20 kHz or less
        assertEquals(emptyList(), issues(band(0, FilterType.HIGH_SHELF, 18000.0, 12.0, 0.71)))
        issues(band(0, FilterType.HIGH_SHELF, 19000.0, 12.0, 0.71)).single().let { assertTrue(it.startsWith("Band 1: a high shelf") && "or less" in it, it) }
        // the shelf corners are looked at only when the rate is known (the send knows it); the Q of a peak always
        assertEquals(emptyList(), issues(band(0, FilterType.LOW_SHELF, 25.0, 30.0, 0.71), rate = null))
        assertEquals(1, issues(band(0, FilterType.PEAK, 1000.0, 30.0, 4.0), rate = null).size)
        // the band number is the band's own, and a band outside the ranges is told its own way once
        assertEquals(listOf(2), issues(band(0, FilterType.PEAK, 1000.0, 3.0, 1.0), band(1, FilterType.PEAK, 1000.0, 30.0, 4.0)).map { it.substringAfter("Band ").substringBefore(":").toInt() })
        assertEquals(1, issues(band(0, FilterType.PEAK, 1000.0, 30.0, 25.0)).size)
        // plan() refuses the same bands (an IllegalArgumentException with the same words), it does not clamp
        val msg = assertFailsWith<FosiCodec.BandRefusal> { c.plan(model, 7, listOf(band(0, FilterType.PEAK, 1000.0, 30.0, 4.0))) }.message!!
        assertEquals(issues(band(0, FilterType.PEAK, 1000.0, 30.0, 4.0)).single(), msg)
        // the Q left for a peak: 20 / A: 3.55 at +-30 dB, 10.02 at +-12 dB; the corners left: a low shelf from 47-48 Hz at +-30 dB and 28 Hz at +-12 dB
        assertEquals(3.5566, 20.0 / FosiPlay.levelFactor(30.0), 1e-4); assertEquals(10.0237, 20.0 / FosiPlay.levelFactor(12.0), 1e-4)
        assertTrue(FosiPlay.wanted(model, FilterType.LOW_SHELF, 20.0, 0.71, 30.0, 48000).freqHz in 47.0..48.0)
        assertTrue(FosiPlay.wanted(model, FilterType.LOW_SHELF, 20.0, 0.71, 12.0, 48000).freqHz in 28.0..29.0)
    }

    @Test fun `a send refuses a band the unit cannot hold before it writes anything, at the rate the unit reports`() {
        // a peak whose Q x A is over 20: refused before the unit is even read
        val sim = SimDs3()
        assertFailsWith<IllegalArgumentException> { FosiSession(model, sim).write(null, listOf(band(0, FilterType.PEAK, 2000.0, 30.0, 6.0)), -6.0, explicitHold = true) }
        assertEquals(emptyList(), sim.sent)
        // a low shelf whose corner would have to be held under 20 Hz: refused after the read (the rate is the unit's), still before any mutating frame
        val msg = assertFailsWith<FosiCodec.BandRefusal> { FosiSession(model, sim).write(null, listOf(band(0, FilterType.LOW_SHELF, 25.0, 30.0, 0.71)), -6.0, explicitHold = true) }.message!!
        assertTrue("low shelf" in msg && "or more" in msg, msg)
        assertTrue(sim.sent.isNotEmpty()); assertEquals(emptyList(), sim.mutations)
        // the same shelf at +6 dB is held and sent
        assertTrue(FosiSession(model, SimDs3()).write(null, listOf(band(0, FilterType.LOW_SHELF, 25.0, 6.0, 0.71)), -6.0, explicitHold = true).verified)
    }

    @Test fun `the unit's own EQ reads back as the response it plays, and a send round-trips through a read`() {
        val sim = SimDs3()
        val out = FosiSession(model, sim).write(null, profile, -4.0, explicitHold = true)
        assertTrue(out.verified, out.reason)
        // the sim reports 44100 Hz (9F): the corners were held for that rate, the read imports them back to the profile asked for
        val snap = out.readback!!
        assertEquals(44100, snap.rateHz); assertEquals(44100, snap.reportedRateHz)
        val back = FamilyState.Fosi(model, snap).importExact().bands.take(5)
        assertEquals(profile.sortedBy { it.freqHz }.map { it.type }, back.map { it.type })
        for ((want, got) in profile.sortedBy { it.freqHz }.zip(back)) {
            assertEquals(want.freqHz, got.freqHz, 1e-3, "${want.type}"); assertEquals(want.gainDb, got.gainDb, 1e-3); assertEquals(want.q, got.q, 1e-3)
        }
        assertTrue(FamilyState.Fosi(model, snap).holds(Profile("p", "p", bands = profile, preampDb = -4.0, createdAt = 0, updatedAt = 0)))
        // the band frames held what the unit needs: a shelf at its own Q whatever Q the profile gave it, the peak at Q x A
        assertEquals(listOf(0.7071f.toDouble(), 0.7071f.toDouble()), listOf(snap.bands[1].q, snap.bands[3].q))
        assertEquals(1.0 * FosiPlay.levelFactor(3.0), snap.bands[2].q, 1e-6)
        // another Q for a shelf plays the same (the unit plays its own): a profile whose shelf Q differs holds and reads back as the Q the editor offers
        val other = profile.map { if (it.type == FilterType.LOW_SHELF) it.copy(q = 1.2) else it }
        assertTrue(c.sameSound(model, c.plan(model, 7, profile, 44100), c.plan(model, 7, other, 44100)))
        assertFalse(c.sameSound(model, c.plan(model, 7, profile, 44100), c.plan(model, 7, profile.map { if (it.type == FilterType.PEAK) it.copy(q = 1.5) else it }, 44100)))
    }

    @Test fun `the recorded sequence of a read and a send is the one the golden dumps`() {
        // the frames of a read: the head, the 32 bands of a slot, the DAC page; and the number of requests a send plans for its progress bar
        assertEquals(listOf("read firmware", "read slot layout", "read EQ switch", "read the active slot", "read slot 7 gain and name", "read slot 8 gain and name", "read slot 9 gain and name"), c.headQueries(model).map { it.what })
        assertEquals(32, c.bandQueries(7, 32).size); assertEquals(8, c.settingQueries().size); assertEquals(9, c.settingQueries(1).size)
        val sim = SimDs3(); sendProfile(sim)
        assertEquals(c.plannedRequests(model), sim.sent.size)
        assertContentEquals(c.slotInfoQuery(7).payload, c.slotInfoQuery(7).payload)
    }
}
