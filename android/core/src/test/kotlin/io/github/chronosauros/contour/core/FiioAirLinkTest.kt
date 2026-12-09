package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.native.FiioAirLink
import io.github.chronosauros.contour.core.native.FiioCatalog
import io.github.chronosauros.contour.core.native.FiioCodec
import io.github.chronosauros.contour.core.native.NativeHidReports
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The record of the FiiO Air Link (2972:0158, USB name "FIIO Air Link", https://github.com/Chronosauros/contour/issues/17) behind [FiioAirLink.AIRLINK_TESTER]. The tests hold whichever value the switch has: with it true the record is the DAC (a FiiO
 * with Output 7 and no Input 7, written to slots 8 and 9 in a release); with it false the record is nowhere and the unit is unrecognised, as in 1.9.2. The HID layout is the two reports of issue 17, as a synthetic descriptor.
 */
class FiioAirLinkTest {
    private val record = GeneratedDevices.FIIO_AIR_LINK
    private val name = record.productName
    private val recordId = GeneratedDevices.FIIO_AIR_LINK_USB.recordId

    private fun bytes(s: String) = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    /**
     * The HID layout of both reports of issue 17 (the sizes there are data bytes, without the report ID): collection A (vendor page 0xFF00, usage 1) with Input 2 and 6 of 62 bytes, Output 1 and 5 of 254 and Feature 3 and 4 of 62;
     * collection B (usage 3) with Input 8 and 9 and Output 7 of 446 bytes each.
     */
    private val airLinkDescriptor = bytes(
        "06 00 ff 09 01 a1 01 " +
            "85 02 75 08 95 3e 09 01 81 02 85 06 09 01 81 02 " +
            "85 01 95 fe 09 01 91 02 85 05 09 01 91 02 " +
            "85 03 95 3e 09 01 b1 02 85 04 09 01 b1 02 c0 " +
            "06 00 ff 09 03 a1 01 " +
            "85 08 75 08 96 be 01 09 01 81 02 85 09 09 01 81 02 " +
            "85 07 09 01 91 02 c0",
    )
    private val shape = NativeHidReports.parse(airLinkDescriptor, undefinedDesktop = true)
    private val out = NativeHidReports.Kind.OUTPUT
    private val input = NativeHidReports.Kind.INPUT

    @Test fun `the record is found by VID, PID and its exact USB name while the switch is on, and nowhere when it is off`() {
        assertEquals("FIIO Air Link", name)
        assertEquals(0x2972 to 0x0158, GeneratedDevices.FIIO_AIR_LINK_USB.vendorId to GeneratedDevices.FIIO_AIR_LINK_USB.productId)
        for (other in listOf(null, "FIIO AIR LINK", "FiiO Air Link", "FIIO Air Link ", "", "FIIO KA15")) assertNull(DeviceTarget.findDevice(0x2972, 0x0158, other), "$other")
        assertNull(DeviceTarget.find(0x2972, 0x0158)); assertNull(DeviceTarget.findDevice(0x2972, 0x0159, name)); assertNull(DeviceTarget.findDevice(0x31B2, 0x0158, name))
        val target = DeviceTarget.findDevice(0x2972, 0x0158, name)
        if (FiioAirLink.AIRLINK_TESTER) {
            assertEquals(DeviceTarget.FIIO_AIR_LINK, assertNotNull(target))
            assertEquals(target, DeviceTarget.findRecord(0x2972, 0x0158, name)); assertEquals(target, DeviceTarget.ofRecord(recordId)); assertEquals(recordId, DeviceTarget.recordIdOf(assertNotNull(target)))
            assertTrue(FiioCatalog.rules.any { it.productName == name })
        } else {
            // not recognised in any way: no target, no record id, no rule; the unit is an unknown device that can be reported
            assertNull(target); assertNull(DeviceTarget.findRecord(0x2972, 0x0158, name)); assertNull(DeviceTarget.findRecordUnfiltered(0x2972, 0x0158, name))
            assertNull(DeviceTarget.FIIO_AIR_LINK); assertNull(DeviceTarget.ofRecord(recordId)); assertTrue(FiioCatalog.rules.none { it.productName == name })
        }
    }

    @Test fun `the identity list of a build has the Air Link's row only while the switch is on, and nothing else changes with it`() {
        val on = DeviceTarget.usbRows(airLink = true); val off = DeviceTarget.usbRows(airLink = false)
        assertTrue(on.any { it.recordId == recordId }); assertTrue(off.none { it.recordId == recordId })
        assertEquals(on.filter { it.recordId != recordId }, off)
        // the generated record and its attach-filter line are in the build whatever the switch says
        assertTrue(GeneratedDevices.USB_IDS.any { it.recordId == recordId })
    }

    @Test fun `the config is ten bands, PEAK and both shelves at -12 to +12 dB, user slots 8 and 9, bypass 11, and a send is open in a release while the switch is on`() {
        val config = record
        assertEquals(7, config.reportId); assertEquals(25, config.saveCommand); assertEquals(10, config.maxFilters); assertTrue(config.fixedBandCount)
        assertEquals(-12.0, config.minGainDb); assertEquals(12.0, config.maxGainDb); assertEquals(0.1, config.minQ); assertEquals(10.0, config.maxQ)
        assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF), config.typeCodes.keys)
        assertEquals(mapOf(FilterType.PEAK to 0, FilterType.LOW_SHELF to 1, FilterType.HIGH_SHELF to 2), config.typeCodes)
        assertEquals(setOf(8, 9), config.userSlots); assertEquals(setOf(8, 9), config.declaredWritableSlots); assertEquals((0..7).toSet(), config.stockSlots); assertEquals(11, config.bypassSlot)
        assertEquals(1.0, config.shelfQScale); assertEquals(1.0, config.peakQScale); assertEquals(0.0, config.preampOffsetDb); assertTrue(config.preampWholeDb)
        assertEquals(300, config.writeGapMs); assertEquals(2000, config.afterSaveMs); assertFalse(config.consumeWriteEchoes); assertFalse(config.checksumFrames); assertTrue(config.needsAudioStream)
        assertTrue(config.hardwareVerified); assertFalse(config.userSlotPicker); assertTrue(config.settings.isEmpty()); assertFalse(config.replyOnCollectionInputs)
        FiioCodec(config) // the configuration's invariants: user slots are neither stock nor the bypass slot
        if (!FiioAirLink.AIRLINK_TESTER) return
        val target = requireNotNull(DeviceTarget.FIIO_AIR_LINK)
        assertTrue(target.fiio!!.replyOnCollectionInputs) // the target drives the unit with FiioAirLink.CONFIG, the record with the flag
        // FiioAirLink.CONFIG: the record plus the slot rules of 09.12.2026 (USER slots 8, 9 and 160-162, the active USER slot as the destination, patient slot check, 161 when 8 is not confirmed)
        assertEquals(config.copy(replyOnCollectionInputs = true, userSlots = setOf(8, 9, 160, 161, 162), declaredWritableSlots = setOf(8, 9, 160, 161, 162),
            slotLabels = config.slotLabels + mapOf(160 to "USER1", 161 to "USER2", 162 to "USER3"), writesActiveUserSlot = true, slotConfirmQueries = 6, fallbackDestination = 161), target.fiio)
        for (other in FiioCatalog.rules) { assertFalse(other.writesActiveUserSlot, other.productName); assertEquals(1, other.slotConfirmQueries, other.productName); assertNull(other.fallbackDestination, other.productName) }
        assertEquals(8, target.destinationSlot); assertEquals(10, target.caps.bands); assertEquals(DeviceTarget.Family.FIIO, target.family); assertFalse(target.isTest)
        assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF), target.caps.types)
        assertEquals(-12.0, target.caps.gainMinDb); assertEquals(12.0, target.caps.gainMaxDb)
        // confirmed by an owner's unit since 1.9.6-test7 (issue 56: the send of test6 kept over an unplug, a PEAK heard): hardwareVerified, so no tester write, no risk notice, no unplug check
        assertFalse(target.fiioTesterWrite); assertFalse(FiioAirLink.testerWrite(config)); assertFalse(target.underTest)
        Proven.asChannel(BuildChannel.RELEASE) { assertFalse(target.readOnly) }
        Proven.asChannel(BuildChannel.PERF) { assertFalse(target.readOnly) }
        for (other in listOf(DeviceTarget.KA15, DeviceTarget.K13, DeviceTarget.MELODY, DeviceTarget.TINY_A, DeviceTarget.FIIO_JA11, DeviceTarget.RETRO_NANO, DeviceTarget.FIIO_JIEZI)) {
            assertFalse(other.fiioTesterWrite, other.caps.name); assertFalse(other.fiio!!.replyOnCollectionInputs, other.caps.name)
        }
        assertTrue(FiioCatalog.rules.none { it.replyOnCollectionInputs }) // the rules are the records: the flag is in no one's but FiioAirLink.CONFIG
        // a profile of PEAK and both shelves plans to the user slot 8; a stock slot (4 is devicePEQ's USER1 label, 7 its Hip-hop) is never written
        val profile = Profile("id", "t", bands = listOf(Band("a", FilterType.PEAK, 100.0, 3.0, 1.0), Band("b", FilterType.HIGH_SHELF, 8000.0, -2.0, 0.8)), preampDb = -3.0, createdAt = 0, updatedAt = 0)
        assertTrue(target.issues(profile).isEmpty(), target.issues(profile).toString())
        val codec = FiioCodec(requireNotNull(target.fiio))
        assertEquals(8, codec.planOnExplicitSend(codec.padToDeviceCount(profile.bands), -3.0, 8, true).expected.activeSlot)
        for (slot in listOf(0, 4, 7, 10, 11)) {
            assertFailsWith<IllegalArgumentException>("slot $slot") { codec.selectUserSlot(slot) }
            assertFailsWith<IllegalArgumentException>("slot $slot") { codec.planOnExplicitSend(codec.padToDeviceCount(profile.bands), -3.0, slot, true) }
        }
    }

    /** A logical reply as the unit would send it: BB 0B, two opaque bytes, the command, the length, the data, one more byte, EE. */
    private fun reply(cmd: Int, vararg data: Int) = (listOf(0xBB, 0x0B, 0, 0, cmd, data.size) + data.toList() + listOf(0, 0xEE)).map { it.toByte() }.toByteArray()

    @Test fun `a read that finds the unit on slot 4 or 7 reads it as it is and never offers it to a write`() {
        val c = FiioCodec(record)
        for (slot in listOf(4, 7)) {
            val s = c.snapshot(reply(0x16, slot), reply(0x18, 0), reply(0x17, 0, 0), emptyList(), reply(0x16, slot))
            assertEquals(slot, s.activeSlot); assertEquals(0, s.count)
            assertFalse(slot in record.userSlots); assertTrue(slot in record.stockSlots)
        }
    }

    @Test fun `the layout of issue 17 qualifies the Air Link by Output 7 and the Input reports of its collection, and the strict rule still refuses it`() {
        // sizes with the report ID: the reports of issue 17 count data bytes
        assertEquals(447, shape.rawSize(7, out)); assertEquals(447, shape.rawSize(8, input)); assertEquals(447, shape.rawSize(9, input))
        assertEquals(255, shape.rawSize(1, out)); assertEquals(63, shape.rawSize(2, input)); assertEquals(63, shape.rawSize(6, input))
        assertTrue(shape.rawSizes.keys.none { it.id == 7 && it.kind == input }, "there is no Input 7")
        val target = DeviceTarget.FIIO_AIR_LINK ?: DeviceTarget.KA15 // the descriptor rule needs a target; with the switch off the KA15's minimum (17) is the same one
        // the Input reports of Output 7's own collection, nothing of collection A (Input 2 and 6 are 62 bytes, but in the other collection)
        assertEquals(listOf(8, 9), shape.collectionInputs(target, 7))
        assertEquals(listOf(8, 9), shape.qualifyCollectionReplies(target, 7))
        // collection A has its own Inputs 2 and 6: the rule reads the descriptor and fixes no id (the transport asks it for Output 7 only)
        assertEquals(listOf(2, 6), shape.collectionInputs(target, 1))
        // no Output 3 in the layout, and the same layout with Input 8, 9 and Output 7 cut to 8 bytes has no reply report of the size the protocol needs
        assertFailsWith<IllegalStateException> { shape.qualifyCollectionReplies(target, 3) } // no Output 3
        val short = NativeHidReports.parse(bytes(airLinkDescriptor.joinToString(" ") { "%02x".format(it.toInt() and 255) }.replace("96 be 01", "95 08")), undefinedDesktop = true)
        assertFailsWith<IllegalArgumentException> { short.qualifyCollectionReplies(target, 7) } // Input 8 and 9 and Output 7 are 8 bytes: below the FiiO minimum
        // the strict rule of every other FiiO: Input and Output 7 in one collection. This layout has no Input 7, so a KA15 is refused on it
        assertFailsWith<IllegalStateException> { shape.qualify(DeviceTarget.KA15, 7) }
        assertFailsWith<IllegalStateException> { shape.qualify(DeviceTarget.K13, 7) }
        // the wire: the frame is padded to Output 7's size behind the ID, and a reply on Input 8 or 9 is parsed with that report's own size
        val payload = ByteArray(17).also { it[0] = 0xAA.toByte(); it[1] = 0x0A }
        val wire = shape.wire(7, out, payload)
        assertEquals(447, wire.size); assertEquals(7, wire[0].toInt()); assertEquals(payload.toList(), wire.drop(1).take(17)); assertTrue(wire.drop(18).all { it == 0.toByte() })
        for (id in listOf(8, 9)) {
            val raw = ByteArray(447).also { it[0] = id.toByte(); it[1] = 0xBB.toByte() }
            assertEquals(446, shape.payload(id, input, raw).size)
            assertFailsWith<IllegalArgumentException> { shape.payload(id, input, raw.copyOf(63)) }
        }
        assertFailsWith<IllegalStateException> { shape.payloadSize(7, input) }
    }

    /**
     * The two HID interfaces of the unit on firmware 2.3.0 (USB 2972:4033), as Contour 1.9.2 on a Samsung SM-S731W read them (https://github.com/Chronosauros/contour/issues/56, the comment from the app): interface 0 is
     * vendor page 0xFF00 (collection usage 1: Output 1 of 62 bytes, Output 5 of 254, Input 2 of 16, Input 6 of 12, Feature 3 and 4 of 62; collection usage 3: Output 7 and Input 7 of 64 bytes; collection usage 3: Feature 0x20 of 255),
     * interface 1 the consumer-control HID (reports 0x11-0x16).
     */
    private val descriptor4033 = bytes(
        "06 00 FF 09 01 A1 01 15 00 26 FF 00 75 08 09 02 96 3E 00 85 01 91 02 09 02 96 FE 00 85 05 91 02 09 02 95 10 85 02 81 02 09 02 96 0C 00 85 06 81 02 09 02 95 3E 85 03 B1 02 09 02 95 3E 85 04 B1 02 C0 " +
            "09 03 A1 01 09 02 96 40 00 85 07 91 02 09 02 96 40 00 85 07 81 02 C0 09 03 A1 01 09 02 95 FF 85 20 B1 02 C0",
    )
    private val consumerDescriptor4033 = bytes(
        "05 0C 09 01 A1 01 85 11 15 00 25 01 09 CD 09 B5 09 B6 09 B7 75 01 95 04 81 02 15 00 25 01 09 B0 09 B1 09 B3 09 B4 75 01 95 04 81 22 15 00 25 01 09 E9 09 EA 75 01 95 02 81 02 09 E2 75 01 95 01 81 06 75 01 95 05 81 01 C0 " +
            "05 0B 09 05 A1 01 85 12 05 0B 15 00 25 01 09 2F 75 01 95 01 81 06 09 20 09 21 75 01 95 02 81 22 09 07 05 09 09 01 75 01 95 01 81 02 75 01 95 0C 81 01 05 08 75 01 85 13 09 09 95 01 91 22 95 07 91 01 85 16 09 20 95 01 91 22 95 07 91 01 " +
            "85 14 09 17 95 01 91 22 95 07 91 01 85 15 09 18 95 01 91 22 95 07 91 01 C0",
    )

    @Test fun `the unit on firmware 2_3_0 (4033) has Output 7 and Input 7 in one collection, and the reply rule finds exactly Input 7 there while 0158 keeps Input 8 and 9`() {
        val s = NativeHidReports.parse(descriptor4033, undefinedDesktop = true)
        // 64 data bytes each way, 65 with the ID, in the same collection; no Input 8 or 9
        assertEquals(65, s.rawSize(7, out)); assertEquals(65, s.rawSize(7, input)); assertEquals(s.owners.getValue(NativeHidReports.Key(7, out)), s.owners.getValue(NativeHidReports.Key(7, input)))
        assertTrue(s.rawSizes.keys.none { it.id == 8 || it.id == 9 }, "no Input 8 or 9")
        assertEquals(63, s.rawSize(1, out)); assertEquals(255, s.rawSize(5, out)); assertEquals(17, s.rawSize(2, input)); assertEquals(13, s.rawSize(6, input)); assertEquals(63, s.rawSize(3, NativeHidReports.Kind.FEATURE)); assertEquals(256, s.rawSize(0x20, NativeHidReports.Kind.FEATURE))
        val target = DeviceTarget.FIIO_AIR_LINK ?: DeviceTarget.KA15 // the descriptor rule needs a target; with the switch off the KA15's minimum (17) is the same one
        // the reply set of Output 7 is the Input reports of its own collection: Input 7 only (Input 2 is 17 raw bytes, big enough, but sits in the other collection; Input 6 is too small anyway)
        assertEquals(listOf(7), s.collectionInputs(target, 7)); assertEquals(listOf(7), s.qualifyCollectionReplies(target, 7))
        assertEquals(listOf(2), s.collectionInputs(target, 1))
        // the strict rule of the other FiiO DACs holds on this layout too (Input and Output 7 in one collection), so a refusal is never the descriptor's
        s.qualify(DeviceTarget.KA15, 7)
        // the frame goes out padded to Output 7's 65 bytes, and a reply on Input 7 is parsed with that report's size; one of any other size is refused
        val payload = ByteArray(17).also { it[0] = 0xAA.toByte(); it[1] = 0x0A }
        val wire = s.wire(7, out, payload)
        assertEquals(65, wire.size); assertEquals(7, wire[0].toInt()); assertEquals(payload.toList(), wire.drop(1).take(17)); assertTrue(wire.drop(18).all { it == 0.toByte() })
        val raw = ByteArray(65).also { it[0] = 7; it[1] = 0xBB.toByte(); it[2] = 0x0B }
        assertEquals(64, s.payload(7, input, raw).size); assertEquals(0xBB.toByte(), s.payload(7, input, raw)[0])
        assertFailsWith<IllegalArgumentException> { s.payload(7, input, raw.copyOf(63)) }
        // the transport takes a reply when its report id is in the set (HidTransport.requestNative): 7 for this unit, never 8 or 9; the 0158 layout stays 8 and 9, never 7
        val replies4033 = s.qualifyCollectionReplies(target, 7).toSet(); val replies0158 = shape.qualifyCollectionReplies(target, 7).toSet()
        assertEquals(setOf(7), replies4033); assertEquals(setOf(8, 9), replies0158)
        assertTrue(7 in replies4033 && 8 !in replies4033 && 9 !in replies4033); assertTrue(7 !in replies0158 && 8 in replies0158 && 9 in replies0158)
        // a reply as the KA15's: the frame BB 0B .. is the same, so the one codec reads what comes on Input 7
        val codec = FiioCodec(record)
        val snap = codec.snapshot(reply(0x16, 8), reply(0x18, 0), reply(0x17, 0, 0), emptyList(), reply(0x16, 8))
        assertEquals(8, snap.activeSlot)
        // interface 1 (consumer controls) has no vendor-page report: nothing there qualifies, so only interface 0 is the unit's
        val consumer = NativeHidReports.parse(consumerDescriptor4033, undefinedDesktop = true)
        assertTrue(consumer.rawSizes.isEmpty())
        assertFailsWith<IllegalStateException> { consumer.qualifyCollectionReplies(target, 7) }
        assertFailsWith<IllegalStateException> { consumer.qualify(DeviceTarget.KA15, 7) }
    }

    @Test fun `the record is also found as 2972_4033 under the same exact USB name, in the identity list while the switch is on only, and 0158 is as it was`() {
        val alt = GeneratedDevices.FIIO_AIR_LINK_ALT_USB.single()
        assertEquals(recordId, alt.recordId); assertEquals(0x2972 to 0x4033, alt.vendorId to alt.productId); assertEquals("FIIO Air Link", alt.productName); assertTrue(alt.matchByName); assertTrue(alt.writes)
        // the identity list: both PIDs of the record while the switch is on, none while it is off, and every other row is the same
        val on = DeviceTarget.usbRows(airLink = true); val off = DeviceTarget.usbRows(airLink = false)
        assertEquals(listOf(0x0158, 0x4033), on.filter { it.recordId == recordId }.map { it.productId }); assertTrue(off.none { it.recordId == recordId })
        assertEquals(on.filter { it.recordId != recordId }, off)
        // the generated attach filter has its line whatever the switch says (as 0158's has)
        assertTrue(GeneratedDevices.USB_IDS.any { it.recordId == recordId && it.productId == 0x4033 })
        // the lookup: only while the switch is on, only by VID, PID and the exact name; the target is the record's own and writes like it (no read-only identity)
        for (other in listOf(null, "FIIO AIR LINK", "FiiO Air Link", "FIIO Air Link ", "", "FIIO KA15")) assertNull(DeviceTarget.findDevice(0x2972, 0x4033, other), "$other")
        assertNull(DeviceTarget.find(0x2972, 0x4033)); assertNull(DeviceTarget.findDevice(0x2972, 0x4034, name)); assertNull(DeviceTarget.findDevice(0x31B2, 0x4033, name)); assertNull(DeviceTarget.findDevice(0x2972, 0x4032, name))
        val target = DeviceTarget.findDevice(0x2972, 0x4033, name)
        if (FiioAirLink.AIRLINK_TESTER) {
            assertEquals(DeviceTarget.FIIO_AIR_LINK, assertNotNull(target)); assertEquals(target, DeviceTarget.findDevice(0x2972, 0x0158, name)); assertFalse(target.usbWritesOff)
            assertEquals(recordId, DeviceTarget.recordIdOf(target)); assertTrue(FiioAirLink.isAirLink(target)); assertTrue(FiioAirLink.fallsBackToReport(target, firstRead = true)); assertFalse(FiioAirLink.fallsBackToReport(target, firstRead = false))
            assertEquals(DeviceTarget.FIIO_AIR_LINK, DeviceTarget.findDevice(0x2972, 0x0158, name))
        } else {
            assertNull(target); assertNull(DeviceTarget.findRecord(0x2972, 0x4033, name)); assertNull(DeviceTarget.findRecordUnfiltered(0x2972, 0x4033, name)); assertNull(DeviceTarget.findDevice(0x2972, 0x0158, name))
        }
    }

    @Test fun `only the Air Link falls back to the report path, and only on the first read of a connection`() {
        val airLink = DeviceTarget.FIIO_AIR_LINK
        if (airLink != null) {
            assertTrue(FiioAirLink.fallsBackToReport(airLink, firstRead = true)); assertFalse(FiioAirLink.fallsBackToReport(airLink, firstRead = false))
            assertTrue(FiioAirLink.isAirLink(airLink))
        }
        for (other in listOf(DeviceTarget.KA15, DeviceTarget.K13, DeviceTarget.MELODY, DeviceTarget.TINY_A, DeviceTarget.FIIO_JA11, DeviceTarget.RETRO_NANO, DeviceTarget.FIIO_JIEZI,
            DeviceTarget.MICRO, DeviceTarget.ALLEGRO_MINI, DeviceTarget.MOONDROP_DUSK)) {
            assertFalse(FiioAirLink.fallsBackToReport(other, firstRead = true), other.caps.name); assertFalse(FiioAirLink.isAirLink(other), other.caps.name)
        }
    }
}
