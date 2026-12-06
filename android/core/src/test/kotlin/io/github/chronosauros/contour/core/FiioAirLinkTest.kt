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
        assertFalse(config.hardwareVerified); assertFalse(config.userSlotPicker); assertTrue(config.settings.isEmpty()); assertFalse(config.replyOnCollectionInputs)
        FiioCodec(config) // the configuration's invariants: user slots are neither stock nor the bypass slot
        if (!FiioAirLink.AIRLINK_TESTER) return
        val target = requireNotNull(DeviceTarget.FIIO_AIR_LINK)
        assertTrue(target.fiio!!.replyOnCollectionInputs) // the target drives the unit with FiioAirLink.CONFIG, the record with the flag
        assertEquals(config.copy(replyOnCollectionInputs = true), target.fiio)
        assertEquals(8, target.destinationSlot); assertEquals(10, target.caps.bands); assertEquals(DeviceTarget.Family.FIIO, target.family); assertFalse(target.isTest)
        assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF), target.caps.types)
        assertEquals(-12.0, target.caps.gainMinDb); assertEquals(12.0, target.caps.gainMaxDb)
        // nobody has confirmed a send: the switch opens the write in every build, and only for this record
        assertTrue(target.fiioTesterWrite); assertTrue(FiioAirLink.testerWrite(config))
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
