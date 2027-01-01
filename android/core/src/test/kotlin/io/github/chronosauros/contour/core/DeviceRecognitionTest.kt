package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.KtFixtures
import io.github.chronosauros.contour.core.native.FiioAirLink
import io.github.chronosauros.contour.core.native.FiioFixtures
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.oracle.records
import io.github.chronosauros.contour.device.ReleaseChannel
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The stable app recognises exactly seven USB identities; every other one is plain unrecognised (NO DAC). */
class DeviceRecognitionTest {
    private val k13 = 0x2972 to FiioFixtures.K13_R2R_PRODUCT_ID
    private val melody = 0x2972 to FiioFixtures.MELODY_PRODUCT_ID
    private val tinyA = 0x2972 to FiioFixtures.TINY_A_PRODUCT_ID
    private val expected = mapOf(
        (0x3302 to 0xC20F) to TestDac.MICRO, // CrinEar Protocol Micro
        (0x3302 to 0x43CC) to TestDac.MAX,   // CrinEar Protocol Max
        (0x3302 to 0x43E8) to TestDac.TRN,   // TRN Black Pearl (own write sequence, factory-flat spares)
        (0x2972 to 0x0104) to TestDac.KA15,  // FiiO KA15
        k13 to TestDac.K13,                  // FiiO K13 R2R (product ID: FiioFixtures.K13_R2R_PRODUCT_ID, measured on hardware)
        melody to TestDac.MELODY,            // SnowSky Melody (measured on hardware)
        tinyA to TestDac.TINY_A,             // SnowSky Tiny A (measured on hardware)
    )

    @Test fun `stable build recognises exactly Protocol Micro Protocol Max TRN Black Pearl FiiO KA15 FiiO K13 R2R SnowSky Melody and Tiny A`() {
        expected.forEach { (id, target) -> assertEquals(target, TestDac.find(id.first, id.second)) }
        // Every PID of both vendors, both byte orders of the three IDs, and the advBeta-only identities.
        val vendors = listOf(0x3302, 0x2972, 0x0A12, 0x0BDA, 0x31B2, 0x152A, 0x35D8, 0x262A, 0x0000, 0xFFFF)
        val found = HashSet<Pair<Int, Int>>()
        for (vid in vendors) for (pid in 0..0xFFFF) if (TestDac.find(vid, pid) != null) found += vid to pid
        for (pid in listOf(0xC20F, 0x43CC, 0x43E8, 0x0104, 0x0F2C, 0xCC43, 0x0401, k13.second, melody.second, tinyA.second)) for (vid in 0..0xFFFF)
            if (TestDac.find(vid, pid) != null) found += vid to pid
        assertEquals(expected.keys, found)
        // Near misses: the PID next to the TRN Black Pearl, other FiiO captures, KT Micro, Qudelix, swapped bytes; the Fosi DS3 (152A:889B, which the Fosi ZH3 shares) is found by its USB name only, through findDevice (FosiTest),
        // so this VID:PID list does not know it; 152A:88DB was the id of an earlier read-only start and is nobody's.
        for ((vid, pid) in listOf(0x3302 to 0x43E9, 0x2972 to 0x0128, 0x2972 to 0x0105, 0x2972 to 0x0127,
                0x31B2 to 0x0111, 0x152A to 0x88DB, 0x152A to 0x889B, 0x0A12 to 0x4005, 0x0233 to 0x0F2C, 0x7229 to 0x0401).filter { it != k13 && it != melody && it != tinyA })
            assertNull(TestDac.find(vid, pid), "%04X:%04X".format(vid, pid))
        // Structure behind "exactly": three WalkPlay entries and four native FiiO rules.
        assertEquals(listOf(WalkCase.MICRO, WalkCase.MAX, WalkCase.TRN, WalkCase.SPACE_2, WalkCase.EPZ_TP65, WalkCase.EMBER_01, WalkCase.OCTAVE, WalkCase.KEYX, WalkCase.SCHEME_15, WalkCase.SCHEME_16, WalkCase.SCHEME_18_SHELVES), WalkCase.entries.toList()) // the Space II, the TP65 and the EMBER-01 are found by findDevice only; SCHEME_15 and SCHEME_16 are templates of added DACs (the KEYX has a record of its own)
        assertEquals(listOf("FIIO KA15", "FIIO K13 R2R", "SNOWSKY Melody", "SNOWSKY TINY A", "JadeAudio JA11", "RETRO NANO", "JadeAudio JIEZI") + if (FiioAirLink.enabled) listOf("FIIO Air Link") else emptyList(), FiioFixtures.rules.map { it.productName })
        assertEquals(10610 to 260, FiioFixtures.KA15.capture!!.let { it.vendorId to it.productId })
        assertNull(FiioFixtures.JA11.capture); assertNull(TestDac.find(0x2972, 0x0102)) // the JA11 is found by findDevice only: the 1.5 list stays
        assertNull(FiioFixtures.RETRO_NANO.capture); assertNull(TestDac.find(0x0A12, 0x4007)) // the RETRO NANO (a generic Bluetooth-chip VID) and the JIEZI: findDevice only
        assertNull(FiioFixtures.JIEZI.capture); assertNull(TestDac.find(0x2972, 0x0151))
        assertNull(FiioFixtures.K13.capture) // no capture: its identity is the product ID constant
        assertNull(FiioFixtures.MELODY.capture); assertNull(FiioFixtures.TINY_A.capture)
    }

    /** The KA15 with USB AUDIO set to UAC 1.0 enumerates as 2972:0103: the same target, found by VID, PID and its exact USB name only (the 1.5 list keeps 2972:0104 alone). */
    @Test fun `KA15 in UAC1 mode is the KA15 found by its USB name`() {
        assertEquals(0x0103, FiioFixtures.KA15_UAC1_PRODUCT_ID)
        assertEquals(TestDac.KA15, TestDac.findDevice(0x2972, 0x0103, "FIIO KA15"))
        assertEquals(TestDac.KA15, TestDac.findDevice(0x2972, 0x0104, null))
        for (name in listOf(null, "FIIO KA15 ", "fiio ka15", "JadeAudio JA11", "FIIO KA13")) assertNull(TestDac.findDevice(0x2972, 0x0103, name), "2972:0103 \"$name\"")
        assertNull(TestDac.find(0x2972, 0x0103))
        assertNull(TestDac.findDevice(0x2972, 0x0105, "FIIO KA15"))
        assertEquals("fiio-ka15", TestDac.recordIdOf(assertNotNull(TestDac.findDevice(0x2972, 0x0103, "FIIO KA15"))))
    }

    /**
     * The JIEZI, the JA11, the SnowSky Melody and the SnowSky Tiny A with USB AUDIO set to UAC 1.0 enumerate as 2972:0150, 2972:0101, 2972:0127 and 2972:0146: the same targets, found by VID, PID and the exact USB name only.
     * The HID report descriptors are the ones the device reports carry (GitHub issues #21, #24 and #38) and, for the Tiny A, the one our unit gave a Pixel in UAC 1.0 (12.12.2026); the app opens the interface only when its descriptor passes [NativeHidReports.Shape.qualify].
     */
    @Test fun `JIEZI, JA11, Melody and Tiny A in UAC1 mode are their records found by the USB name, and the reported HID descriptors pass`() {
        data class Reported(val pid: Int, val mainPid: Int, val name: String, val target: TestDac, val recordId: String, val rawBytes: Int, val descriptor: String)
        val reported = listOf(
            Reported(0x0150, 0x0151, "JadeAudio JIEZI", TestDac.FIIO_JIEZI, "fiio-jiezi", 64,
                "05 0C 09 01 A1 01 85 03 15 00 25 03 75 01 95 02 09 E9 09 EA 81 02 95 04 09 CD 09 CF 09 B5 09 B6 81 02 95 02 81 01 06 01 FF 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 85 07 75 08 95 3F 09 03 81 03 95 3F 09 04 91 02 C0"),
            Reported(0x0101, 0x0102, "JadeAudio JA11", TestDac.FIIO_JA11, "fiio-ja11", 21,
                "05 0C 09 01 A1 01 85 01 15 00 25 01 75 01 95 02 09 E9 09 EA 81 02 95 02 09 CD 09 CF 81 02 95 04 81 01 06 01 FF 85 4B 75 08 95 0A 09 01 81 03 95 0A 09 02 91 02 85 54 75 08 95 0A 09 03 81 03 95 0A 09 04 91 02 85 02 75 08 95 14 09 01 81 03 95 14 09 02 91 02 C0"),
            Reported(0x0127, 0x0126, "SNOWSKY Melody", TestDac.MELODY, "snowsky-melody", 64,
                "05 0C 09 01 A1 01 85 03 15 00 25 03 75 01 95 02 09 E9 09 EA 81 02 95 04 09 CD 09 CF 09 B5 09 B6 81 02 95 02 81 01 06 01 FF 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 85 07 75 08 95 3F 09 03 81 03 95 3F 09 04 91 02 C0"),
            Reported(0x0146, 0x0147, "SNOWSKY TINY A", TestDac.TINY_A, "snowsky-tiny-a", 64,
                "05 0C 09 01 A1 01 85 03 15 00 25 03 75 01 95 02 09 E9 09 EA 81 02 95 04 09 CD 09 CF 09 B5 09 B6 81 02 95 02 81 01 06 01 FF 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 85 07 75 08 95 3F 09 03 81 03 95 3F 09 04 91 02 C0"),
        )
        for (r in reported) {
            val found = assertNotNull(TestDac.findDevice(0x2972, r.pid, r.name), r.name)
            // the JIEZI under 2972:0150 and the JA11 under 2972:0101 are their records' targets as the read-only variant (the UAC 1.0 identity is never written, see `JIEZI in UAC1 mode ...` below): same record, same FiiO config
            if (r.recordId == "fiio-jiezi" || r.recordId == "fiio-ja11") { assertTrue(found.readOnly); assertEquals(r.target.fiio, found.fiio); assertEquals(r.target.caps, found.caps) }
            else { assertEquals(r.target, found); assertEquals(TestDac.findDevice(0x2972, r.mainPid, r.name), found) }
            assertEquals(r.recordId, TestDac.recordIdOf(found))
            for (name in listOf(null, "", "${r.name} ", r.name.lowercase(), "FIIO KA15", reported.first { it != r }.name)) assertNull(TestDac.findDevice(0x2972, r.pid, name), "%04X \"%s\"".format(r.pid, name))
            assertNull(TestDac.find(0x2972, r.pid)); assertNull(TestDac.findDevice(0x0A12, r.pid, r.name))
            val fiio = assertNotNull(found.fiio)
            val shape = NativeHidReports.parse(r.descriptor.split(" ").map { it.toInt(16).toByte() }.toByteArray(), undefinedDesktop = true)
            shape.qualify(found, fiio.reportId)
            for (kind in listOf(NativeHidReports.Kind.OUTPUT, NativeHidReports.Kind.INPUT)) assertEquals(r.rawBytes, shape.rawSize(fiio.reportId, kind), r.name)
        }
    }

    /**
     * The JIEZI under its UAC 1.0 identity (2972:0150, the record's `usb.altIds[].writes: false`) is recognised and read as ever and never written (owner's hardware test of 06.12.2026: the band-count frame
     * gets no reply and the DAC hangs); under 2972:0151 (UAC 2.0) and the KA15's UAC 1.0 identity (2972:0103) nothing changes.
     */
    @Test fun `JIEZI in UAC1 mode is read only with the UAC 2 reason, UAC2 JIEZI and KA15 in UAC1 stay writable`() {
        val uac1 = assertNotNull(TestDac.findDevice(0x2972, 0x0150, "JadeAudio JIEZI"))
        val reason = "${uac1.caps.name} takes an EQ only in UAC 2.0: set UAC version to UAC 2.0 in FiiO Control" // %s = caps.name, "JadeAudio JIEZI"
        assertEquals("JadeAudio JIEZI takes an EQ only in UAC 2.0: set UAC version to UAC 2.0 in FiiO Control", reason)
        assertTrue(uac1.readOnly); assertEquals(reason, uac1.readOnlyIssue)
        val p = Profile("p", "x", bands = listOf(Band("b1", FilterType.PEAK, 1000.0, 1.0, 1.0)), preampDb = 0.0, createdAt = 0, updatedAt = 0)
        assertEquals(listOf(reason), uac1.issues(p))
        assertEquals("fiio-jiezi", TestDac.recordIdOf(uac1)); assertEquals(TestDac.FIIO_JIEZI, TestDac.ofRecord("fiio-jiezi"))
        // the DAC page keeps every row (values are read) but none can be written, in any build
        assertEquals(TestDac.FIIO_JIEZI.settings.map { it.id }, uac1.settings.map { it.id })
        assertTrue(uac1.settings.isNotEmpty() && uac1.settings.none { it.writeEnabled })
        assertTrue(TestDac.FIIO_JIEZI.settings.any { it.writeEnabled })
        // the main identity (UAC 2.0) is the writable target, as before; the KA15 in UAC 1.0 stays the KA15
        val uac2 = assertNotNull(TestDac.findDevice(0x2972, 0x0151, "JadeAudio JIEZI"))
        assertEquals(TestDac.FIIO_JIEZI, uac2); assertFalse(uac2.readOnly); assertTrue(uac2.issues(p).isEmpty())
        assertEquals(TestDac.KA15, TestDac.findDevice(0x2972, 0x0103, "FIIO KA15")); assertFalse(TestDac.KA15.readOnly)
        // the JA11 under its UAC 1.0 identity (2972:0101) is read only the same way (owner 06.12.2026: nobody has written one in this mode, and the JIEZI hung in it); 0102 stays the JA11's
        val ja11 = assertNotNull(TestDac.findDevice(0x2972, 0x0101, "JadeAudio JA11"))
        assertTrue(ja11.readOnly); assertEquals("${ja11.caps.name} takes an EQ only in UAC 2.0: set UAC version to UAC 2.0 in FiiO Control", ja11.readOnlyIssue)
        assertEquals("fiio-ja11", TestDac.recordIdOf(ja11)); assertEquals(TestDac.FIIO_JA11, TestDac.findDevice(0x2972, 0x0102, "JadeAudio JA11"))
    }

    /**
     * The USB attach prompt (the generated device_filter.xml) lists the seven 1.5 identities in their old order, then the three 1.6 ones, in decimal;
     * the list is the same as `usbCases`, and every one of those identities is a TestDac. Records without a `listOrder` follow these.
     */
    @Test fun `device filter lists exactly the recognised identities`() {
        val xml = java.io.File(requireNotNull(System.getProperty("contour.usbFilterXml")))
        val rows = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml).getElementsByTagName("usb-device")
        val named = mutableSetOf<Pair<Pair<Int, Int>, String>>()
        val listed = List(rows.length) { i ->
            val attrs = rows.item(i).attributes
            val id = attrs.getNamedItem("vendor-id").nodeValue.toInt() to attrs.getNamedItem("product-id").nodeValue.toInt()
            attrs.getNamedItem("product-name")?.let { named += id to it.nodeValue }
            id
        }
        // A row carries the USB name exactly where the record asks for it (usbMetadata.filterByProductName).
        val byName = records.filterValues {
            it["usbMetadata"]?.jsonObject?.get("filterByProductName")?.jsonPrimitive?.boolean == true
        }.keys
        assertEquals(usbCases.filter { it.recordId in byName && it.visible(ReleaseChannel.RELEASE) }
            .map { (it.vendorId to it.productId) to requireNotNull(it.productName) }.toSet(), named.toSet())
        val added = listOf(0x35D8 to 0x011D, 0x31B2 to 0x0111, 0x3302 to 0x12C5, 0x2972 to 0x0102, 0x35D8 to 0x1499, 0x0A12 to 0x4007, 0x2972 to 0x0151, 0x3302 to 0x20E3, 0x3302 to 0x4381, 0x3302 to 0x4325, 0x31B2 to 0x0113, 0x35D8 to 0x98D4, 0x2972 to 0x0103, 0x2972 to 0x0150, 0x2972 to 0x0101, 0x35D8 to 0x1497, 0x3302 to 0x44D9, 0x2972 to 0x0127, 0x2972 to 0x4033, 0x3302 to 0x39C3, 0x3302 to 0x12CA, 0x2972 to 0x0158, 0x3302 to 0x4362, 0x3302 to 0x43EF, 0x152A to 0x889B, 0x2972 to 0x0146, 0x20B1 to 0x80D5) // Dawn Pro 2, Allegro Mini, Echo-A, FiiO JA11, Moondrop DUSK-SP, SnowSky RETRO NANO, FiiO JIEZI, Kiwi Ears AD1, Tanchjim Space II, EPZ TP65 (experimental tester entry), Moondrop CHU II DSP, Moondrop FreeDSP Mini (tested entry, PEAK to Custom EQ), FiiO KA15, JIEZI and JA11 in UAC 1.0 mode, the Moondrop MAY, the AFUL EMBER-01, the SnowSky Melody in UAC 1.0 mode, the FiiO Air Link (a beta record: its attach line is generated whatever FiioAirLink.enabled says), the NiceHCK Octave and the Hi-MAX (1.9.4, records that run on an ADD template), the FiiO Air Link on firmware 2.3.0 (same beta record), KEYX and LC01, the Fosi Audio DS3 (found by VID, PID and its exact USB name: the Fosi ZH3 shares the PID), the SnowSky Tiny A in UAC 1.0 mode, the Fosi Audio DS3 in UAC 1.0 mode (XMOS VID 20B1, also found by its exact USB name)
        assertEquals(expected.keys.toList() + added, listed.take(expected.size + added.size))
        assertEquals(TestDac.usbRows().map { it.vendorId to it.productId }.toSet(), listed.toSet()) // one line per VID:PID: the JM12 shares the Allegro Mini's
        for ((vid, pid) in added) assertNull(TestDac.find(vid, pid), "%04X:%04X is not in the 1.5 list".format(vid, pid))
    }

    /** `findDevice` knows every record; the Dawn Pro 2, the Allegro Mini, the JM12 (the last two share 31B2:0111), the JA11, the DUSK-SP, the MAY, the RETRO NANO, the JIEZI, the AD1, the Space II, the TP65, the CHU II DSP and the EMBER-01 need their exact USB product name, the Echo-A and the FreeDSP Mini (VID and PID only) do not.
     * The channel controls [KtFixtures.ad1ProEnabled] and
     * [io.github.chronosauros.contour.core.native.Gen1Fixtures.mayEnabled].
     * MAY is stable in all channels since 1.9.9 (#26). */
    private val recordsOfThisBuild get() = TestDac.usbRows()

    @Test fun `findDevice recognises every record, the JM12 and the Allegro Mini told apart by the USB name`() {
        expected.forEach { (id, target) -> assertEquals(target, TestDac.findDevice(id.first, id.second, null)) }
        assertEquals(TestDac.DAWN_PRO_2, TestDac.findDevice(0x35D8, 0x011D, requireNotNull(Discovery.usb("moondrop-dawn-pro-2").productName)))
        assertEquals(TestDac.ALLEGRO_MINI, TestDac.findDevice(0x31B2, 0x0111, requireNotNull(Discovery.usb("kiwi-ears-allegro-mini").productName)))
        assertEquals(TestDac.ECHO_A, TestDac.findDevice(0x3302, 0x12C5, null))
        assertNull(TestDac.findDevice(0x35D8, 0x011D, null))
        assertNull(TestDac.findDevice(0x31B2, 0x0111, null))
        assertEquals(TestDac.JCALLY_JM12, TestDac.findDevice(0x31B2, 0x0111, "KT02H20 HIFI Audio"))
        assertEquals(TestDac.ALLEGRO_MINI, TestDac.findDevice(0x31B2, 0x0111, "Kiwi Ears-Allegro Mini"))
        for (other in listOf("KT02H20", "kt02h20 hifi audio", "Kiwi Ears-Allegro PRO", "")) assertNull(TestDac.findDevice(0x31B2, 0x0111, other), other)
        assertNull(TestDac.findDevice(0x31B2, 0x0112, "KT02H20 HIFI Audio")); assertNull(TestDac.find(0x31B2, 0x0111))
        // Every identity of the records resolves to its own target, and no two records resolve to one target.
        val targets = recordsOfThisBuild.map { u -> TestDac.findDevice(u.vendorId, u.productId, u.productName) ?: error("${u.recordId} is not recognised") }
        assertEquals(recordsOfThisBuild.map { it.recordId }.distinct().size, targets.map { it.ofRecordIdentity }.toSet().size)
        assertEquals(TestDac.MOONDROP_DUSK, TestDac.findDevice(0x35D8, 0x1499, "DUSK-SP")); assertNull(TestDac.findDevice(0x35D8, 0x1499, null))
        assertEquals(TestDac.RETRO_NANO, TestDac.findDevice(0x0A12, 0x4007, "RETRO NANO")); assertNull(TestDac.findDevice(0x0A12, 0x4007, null)); assertNull(TestDac.findDevice(0x0A12, 0x4007, "Retro Nano"))
        assertEquals(TestDac.KIWI_EARS_AD1, TestDac.findDevice(0x3302, 0x20E3, "AD1")); assertNull(TestDac.findDevice(0x3302, 0x20E3, null)); assertNull(TestDac.find(0x3302, 0x20E3))
        assertEquals(TestDac.MOONDROP_CHU_II_DSP, TestDac.findDevice(0x31B2, 0x0113, "Chu2 DSP")); assertNull(TestDac.findDevice(0x31B2, 0x0113, null)); assertNull(TestDac.findDevice(0x31B2, 0x0113, "Chu2 dsp")); assertNull(TestDac.find(0x31B2, 0x0113))
        assertEquals(TestDac.SPACE_2, TestDac.findDevice(0x3302, 0x4381, "TANCHJIM-SPACE II")); assertNull(TestDac.findDevice(0x3302, 0x4381, null)); assertNull(TestDac.find(0x3302, 0x4381))
        // The TP65 (experimental tester entry): its own PID and its exact USB name; another name on its PID, and its name on the Space II's PID, match nothing
        assertEquals(TestDac.EPZ_TP65, TestDac.findDevice(0x3302, 0x4325, "TP65")); assertNull(TestDac.findDevice(0x3302, 0x4325, null)); assertNull(TestDac.find(0x3302, 0x4325))
        assertNull(TestDac.findDevice(0x3302, 0x4325, "tp65")); assertNull(TestDac.findDevice(0x3302, 0x4325, "TANCHJIM-SPACE II")); assertNull(TestDac.findDevice(0x3302, 0x4381, "TP65"))
        assertEquals(TestDac.AFUL_EMBER_01, TestDac.findDevice(0x3302, 0x44D9, "AFUL EMBER-01")); assertNull(TestDac.findDevice(0x3302, 0x44D9, null)); assertNull(TestDac.findDevice(0x3302, 0x44D9, "aful ember-01")); assertNull(TestDac.find(0x3302, 0x44D9))
        assertEquals(TestDac.FIIO_JIEZI, TestDac.findDevice(0x2972, 0x0151, "JadeAudio JIEZI")); assertNull(TestDac.findDevice(0x2972, 0x0151, null)); assertNull(TestDac.findDevice(0x2972, 0x0151, "JadeAudio JA11"))
        // The FreeDSP Mini (read-only tester entry): VID 35D8 and PID 98D4 alone, whatever the product string says (it is logged, not trusted); another PID, another VID and the 1.5 list match nothing
        for (name in listOf(null, "FreeDSP Mini", "MOONDROP FreeDSP Mini", "FREEDSP MINI", "")) assertEquals(TestDac.FREEDSP_MINI, TestDac.findDevice(0x35D8, 0x98D4, name), "name $name")
        assertNull(TestDac.find(0x35D8, 0x98D4)); assertNull(TestDac.findDevice(0x35D8, 0x98D5, "FreeDSP Mini")); assertNull(TestDac.findDevice(0x3302, 0x98D4, "FreeDSP Mini"))
        assertEquals(io.github.chronosauros.contour.core.native.MoonFixtures.freedspMini, io.github.chronosauros.contour.core.native.MoonFixtures.find(0x35D8, 0x98D4, "MOONDROP FreeDSP Mini"))
        // the Dawn Pro 2 is recognised as it was: its exact name only, and the Mini's names do not reach it
        assertEquals(TestDac.DAWN_PRO_2, TestDac.findDevice(0x35D8, 0x011D, "DAWN PRO2")); assertNull(TestDac.findDevice(0x35D8, 0x011D, "FreeDSP Mini")); assertNull(TestDac.findDevice(0x35D8, 0x011D, "DAWN PRO 2"))
        assertEquals(io.github.chronosauros.contour.core.native.MoonFixtures.dawnPro2, io.github.chronosauros.contour.core.native.MoonFixtures.find(0x35D8, 0x011D, "DAWN PRO2"))
        assertNull(io.github.chronosauros.contour.core.native.MoonFixtures.find(0x35D8, 0x011D, null))
    }

    /** The TP65 tester entry since 1.8.1-tp65test3: written in every build (its own sequence, WalkPlaySessionTest); its preamp read is `80 03 01` (the form read on a unit), every other WalkPlay DAC keeps `80 03 00`. */
    @Test fun `the TP65 writes in a release and asks for its preamp with 80 03 01`() {
        Proven.asChannel(BuildChannel.RELEASE) { assertFalse(TestDac.EPZ_TP65.readOnly); assertFalse(TestDac.SPACE_2.readOnly); assertFalse(TestDac.MAX.readOnly) }
        Proven.asChannel(BuildChannel.PERF) { assertFalse(TestDac.EPZ_TP65.readOnly) }
        fun head(b: ByteArray) = b.copyOf(5).joinToString(" ") { "%02x".format(it) }
        assertEquals("4b 80 03 01 00", head(WalkCase.EPZ_TP65.preampRequest()))
        for (p in WalkCase.entries.filter { it != WalkCase.EPZ_TP65 }) assertEquals("4b 80 03 00 00", head(p.preampRequest()), p.name)
        assertEquals(WalkPlay.REPORT_SIZE, WalkCase.EPZ_TP65.preampRequest().size)
        // the reply its owner read on Windows: 4B 80 03 02 00 00, zero padded to 64 bytes -> offset 0 dB
        val reply = ByteArray(WalkPlay.REPORT_SIZE).also { r -> intArrayOf(0x4B, 0x80, 0x03, 0x02, 0x00, 0x00).forEachIndexed { i, v -> r[i] = v.toByte() } }
        assertTrue(WalkCase.EPZ_TP65.isReply(reply, WalkPlay.CMD_GLOBAL_GAIN))
        assertEquals(0, WalkCase.EPZ_TP65.parsePreamp(reply))
    }

    @Test fun `every record's target is kept and found again by its record id, one target per record`() {
        val ids = recordsOfThisBuild.map { it.recordId }.distinct()
        val targets = ids.map { id -> checkNotNull(TestDac.ofRecord(id)) { "no target for $id" } }
        assertEquals(ids.size, targets.toSet().size)
        for ((id, t) in ids.zip(targets)) assertEquals(id, TestDac.recordIdOf(t))
        // the targets the app finds on the bus are the ones kept
        for (t in expected.values + TestDac.FAMILIES + listOf(TestDac.SPACE_2, TestDac.KIWI_EARS_AD1, TestDac.FIIO_JIEZI, TestDac.RETRO_NANO, TestDac.FIIO_JA11))
            assertEquals(t, TestDac.ofRecord(checkNotNull(TestDac.recordIdOf(t)) { "no record id for ${t.caps.name}" }))
        assertNull(TestDac.ofRecord("no-such-dac"))
    }
}
