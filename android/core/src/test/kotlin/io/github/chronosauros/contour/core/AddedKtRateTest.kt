package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FamilyDevices
import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A KT Micro whose own bands contradict [KtDesignRates]: "CDS KTAudio" of issue 32 (31B2:0111, firmware "V01.", Contour 1.9.1), the registers of its report. The table says 24 000 Hz for 31B2:0111, and a DSP that designs at 24 000 Hz has no
 * band above 12 000 Hz, but the unit holds one at register 15655. It is report only, and an entry stored by 1.9.x is read and never written. And the units of the tone probe ([KtDesignRates.ktRateEnabled]): 31B2:0111 under a USB name that is not
 * the Allegro Mini's or the JM12's (issues 39, 50 and 32) and a product id outside the table (31B2:0021, issue 37), in both positions of the switch, whatever its value in this build; the registers are those of the reports
 * (https://github.com/Chronosauros/contour/issues/39, /50, /32 and /37; a reply ends at its last non-zero byte).
 */
class AddedKtRateTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()); AddedDacs.setReviewRealHardware(false) }

    private val name = "CDS KTAudio"
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
    private val descriptor = unhex("05 0C 09 01 A1 01 85 01 15 00 25 01 75 01 95 02 09 E9 09 EA 81 02 95 02 09 CD 09 CF 81 02 95 04 81 01 06 01 FF 85 4B 75 08 95 0A 09 01 81 03 95 0A 09 02 91 02 " +
        "85 54 75 08 95 0A 09 03 81 03 95 0A 09 04 91 02 C0")
    private fun plan() = assertNotNull(UnknownProbe.plan(0x31B2, listOf(UnknownProbe.Hid(3, descriptor)), false))
    private val peak = Profile("id", "t", bands = listOf(Band("a", FilterType.PEAK, 1000.0, 3.0, 1.0)), preampDb = 0.0, createdAt = 0, updatedAt = 0)

    /** The unit of issue 32, with the frequency register of its last band at [last] (the report: 15655 = 0x3D27). */
    private fun unit(last: Int = 15655) = AddedAd1ProTest.Ad1Pro(3).also { u ->
        for ((reg, v) in listOf(0x26 to "00 00 27 00", 0x27 to "C3 02 00 00", 0x28 to "FD FF 9E 00", 0x29 to "4C 04 00 00", 0x2A to "FF FF 32 0D", 0x2B to "DC 05 00 00", 0x2C to "04 00 92 1F", 0x2D to "C3 02 00 00",
            0x2E to "FD FF %02X %02X".format(last and 255, last shr 8), 0x2F to "C3 02 00 00", 0x04 to "56 30 31 2E", 0x66 to "00 02 00 00", 0x01 to "00 02 00 00")) u.regs[reg] = unhex(v)
    }

    private val allegroName = requireNotNull(Discovery.usb("kiwi-ears-allegro-mini").productName)
    private val registers32 = listOf(39, 158, 3378, 8082, 15655)
    private val factory = listOf("00 00 E8 03", "C3 02 00 00", "00 00 D0 07", "C3 02 00 00", "00 00 88 13", "C3 02 00 00", "00 00 40 1F", "C3 02 00 00", "00 00 10 27", "C3 02 00 00")

    /** A unit of the reports 39, 50 and 37 (the factory bands 1000, 2000, 5000, 8000 and 10000 Hz): the switch 0x24 as reported ([switch]) and the firmware text 0x04. */
    private fun factoryUnit(switch: String, firmware: String) = AddedAd1ProTest.Ad1Pro(3).also { u ->
        u.regs.clear()
        factory.forEachIndexed { i, v -> u.regs[0x26 + i] = unhex(v).copyOf(4) }
        u.regs[0x24] = unhex(switch).copyOf(4); u.regs[0x04] = unhex(firmware).copyOf(4); u.regs[0x66] = unhex("00 02 00 00"); u.regs[0x01] = unhex("00 02 00 00")
    }

    private val store = object : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    @Test fun `the unit of issue 32 passes the test and is report only on the table's rate, with the reason in the note of the report`() {
        val read = UnknownRead.read(plan(), unit())
        assertEquals(listOf(39L, 158L, 3378L, 8082L, 15655L), read.bands.map { it.f })
        assertTrue(UnknownTest.run(UnknownTest.Consent.fromTap(), plan(), unit(), store, name, 0x0111).passed, "as in the report")
        // under the Allegro Mini's name the table row says 24 000 Hz and the band at register 15655 does not fit it: report only, the reason in the note
        val note = KtDesignRates.note(0x31B2, 0x0111, allegroName, registers32)
        assertEquals("design rate 24000 Hz does not fit this unit: a band is at register 15655, above 12000: report only", note); assertTrue(note.length <= 120)
        assertNull(KtDesignRates.rateFor(0x31B2, 0x0111, allegroName, registers32, ktRateTester = true))
        // under its own name 31B2:0111 is not measured, and without the tone probe it is report only
        assertNull(AddedDacs.templateFor(read, plan(), name, 0x0111, ktRateTester = false), "SEND REPORT, not ADD TO CONTOUR")
        // up to half the rate, and at 48 000 Hz (the AD1 Pro's row), the same registers are no contradiction
        assertEquals(24000, KtDesignRates.rateFor(0x31B2, 0x0111, allegroName, listOf(39, 12000), ktRateTester = false)?.hz)
        assertNotNull(AddedDacs.templateFor(UnknownRead.read(plan(), unit(15655)), plan(), name, 0x0113, ktRateTester = false))
        assertEquals("design rate 24000 Hz: measured on this product id", KtDesignRates.note(0x31B2, 0x0111, allegroName, listOf(39, 12000)))
    }

    @Test fun `31B2_0111 under a USB name other than the Allegro Mini's and the JM12's, issues 39 and 50, is report only without the tone probe and 24000 Hz assumed with it`() {
        for ((issue, usbName, unit) in listOf(Triple(39, "KT-384/32 HIFI", factoryUnit("02", "31 2E 30 2E")), Triple(50, "CDS.KT USB Audio", factoryUnit("03", "43 44 53 56")))) {
            val read = UnknownRead.read(plan(), unit)
            assertEquals(listOf(1000L, 2000L, 5000L, 8000L, 10000L), read.bands.map { it.f }, "issue $issue")
            assertTrue(UnknownTest.run(UnknownTest.Consent.fromTap(), plan(), unit, store, usbName, 0x0111).passed, "issue $issue")
            val regs = read.bands.map { it.f.toInt() }
            assertNull(AddedDacs.templateFor(read, plan(), usbName, 0x0111, ktRateTester = false), "issue $issue")
            assertNull(KtDesignRates.rateFor(0x31B2, 0x0111, usbName, regs, ktRateTester = false))
            assertEquals("design rate: 31B2:0111 is measured on the Allegro Mini and the JCally JM12 only: report only", KtDesignRates.note(0x31B2, 0x0111, usbName, regs, ktRateTester = false))
            val added = assertNotNull(AddedDacs.templateFor(read, plan(), usbName, 0x0111, ktRateTester = true), "issue $issue")
            assertEquals(AddedDac.Kind.KT_MICRO, added.kind); assertEquals(24000, added.designRateHz); assertEquals(usbName, added.name); assertEquals(5, added.bands)
            assertEquals(KtDesignRates.Basis.ASSUMED, KtDesignRates.rateFor(0x31B2, 0x0111, usbName, regs, ktRateTester = true)?.basis)
            assertEquals("design rate 24000 Hz assumed for the tone probe: not known for this product", KtDesignRates.note(0x31B2, 0x0111, usbName, regs, ktRateTester = true))
            assertTrue(assertNotNull(TestDac.forAdded(added)).isTest, "added as TEST")
        }
    }

    @Test fun `the unit of issue 32 is report only without the tone probe and 48000 Hz assumed with it, and a send of a profile compiles on it`() = Proven.asChannel(BuildChannel.RELEASE) {
        val read = UnknownRead.read(plan(), unit())
        assertNull(AddedDacs.templateFor(read, plan(), name, 0x0111, ktRateTester = false))
        val added = assertNotNull(AddedDacs.templateFor(read, plan(), name, 0x0111, ktRateTester = true))
        assertEquals(48000, added.designRateHz)
        assertEquals("design rate 48000 Hz assumed for the tone probe: not known for this product", KtDesignRates.note(0x31B2, 0x0111, name, registers32, ktRateTester = true))
        // through the target and the planning of a send: not READ ONLY (the band at register 15655 fits 48 000 Hz), the frames are made and written
        val target = assertNotNull(TestDac.forAdded(added, ktRateTester = true))
        val model = requireNotNull(target.ktMicro)
        assertTrue(target.isTest); assertFalse(target.readOnly); assertTrue(target.issues(peak).isEmpty())
        val u = unit()
        val snapshot = KtMicroSession(model, u).read()
        assertTrue(FamilyDevices.stateIssues(target, FamilyState.Allegro(model, snapshot)).isEmpty(), "not READ ONLY")
        assertNull(snapshot.writeBlocker)
        val plan = KtMicroCodec.compile(peak, snapshot, model.sendEqEnabled)
        assertEquals(1000, plan.frames.first { (it.payload[0].toInt() and 255) == 0x26 && (it.payload[4].toInt() and 255) == KtMicroCodec.WRITE }.let { (it.payload[8].toInt() and 255) or ((it.payload[9].toInt() and 255) shl 8) }, "1000 Hz at 48 000 Hz is register 1000")
        assertTrue(KtMicroSession(model, u).write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled).pending)
        assertTrue(u.writes.isNotEmpty())
    }

    @Test fun `a product id outside the table, 31B2_0021 of issue 37, is report only without the tone probe and 24000 Hz assumed with it`() {
        val usbName = "KT USB Audio"
        val unit = factoryUnit("00", "31 2E 30 2E")
        val read = UnknownRead.read(plan(), unit)
        assertTrue(UnknownTest.run(UnknownTest.Consent.fromTap(), plan(), unit, store, usbName, 0x0021).passed)
        assertNull(AddedDacs.templateFor(read, plan(), usbName, 0x0021, ktRateTester = false))
        assertEquals("design rate unknown for this product id: report only", KtDesignRates.note(0x31B2, 0x0021, usbName, listOf(1000, 2000, 5000, 8000, 10000), ktRateTester = false))
        assertEquals(24000, assertNotNull(AddedDacs.templateFor(read, plan(), usbName, 0x0021, ktRateTester = true)).designRateHz)
        // a chip of another register layout is never given an assumed rate
        assertNull(AddedDacs.templateFor(read, plan(), "KT Other", 0x3001, ktRateTester = true))
        assertNull(KtDesignRates.rateFor(0x31B2, 0x3001, "KT Other", ktRateTester = true))
        // bands that contradict both rates (above 24 000 Hz) give none
        assertNull(KtDesignRates.rateFor(0x31B2, 0x0021, usbName, listOf(30000), ktRateTester = true))
    }

    @Test fun `3302_20C1 of issue 120, sold as the JCally JM12 and as a bare KT02H20 adapter, is report only until a tone probe settles its rate`() {
        // the three reports carry the same frames: the factory bands, which a 24 000 Hz and a 48 000 Hz unit both hold, so nothing in them says which one this is
        val usbName = "USB Audio"
        val plan = assertNotNull(UnknownProbe.plan(0x3302, listOf(UnknownProbe.Hid(3, descriptor)), false))
        val unit = factoryUnit("02", "31 2E 30 2E")
        val read = UnknownRead.read(plan, unit)
        val regs = read.bands.map { it.f.toInt() }
        assertEquals(listOf(1000, 2000, 5000, 8000, 10000), regs)
        assertTrue(UnknownTest.run(UnknownTest.Consent.fromTap(), plan, unit, store, usbName, 0x20C1).passed, "as in the reports")
        for (hz in listOf(24000, 48000)) assertNull(KtDesignRates.contradiction(hz, regs))
        // it is not the record's DAC: the JM12 is 31B2:0111 under its own name
        assertNull(TestDac.findDevice(0x3302, 0x20C1, usbName))
        // release: the test and the report
        assertNull(AddedDacs.templateFor(read, plan, usbName, 0x20C1, ktRateTester = false))
        assertEquals("design rate unknown for this product id: report only", KtDesignRates.note(0x3302, 0x20C1, usbName, regs, ktRateTester = false))
        // Beta: ADD TO CONTOUR at an assumed 24 000 Hz, and the probe PEAK -12 dB at 1000 Hz goes to register 500. The tone that gets quiet says the rate: 1000 Hz is 24 000, 500 Hz is 48 000.
        assertEquals(KtDesignRates.Basis.ASSUMED, KtDesignRates.rateFor(0x3302, 0x20C1, usbName, regs, ktRateTester = true)?.basis)
        val added = assertNotNull(AddedDacs.templateFor(read, plan, usbName, 0x20C1, ktRateTester = true))
        assertEquals(24000, added.designRateHz)
        val target = assertNotNull(TestDac.forAdded(added, ktRateTester = true))
        val model = requireNotNull(target.ktMicro)
        assertTrue(target.isTest)
        val probe = peak.copy(bands = listOf(Band("a", FilterType.PEAK, 1000.0, -12.0, 3.0)))
        assertTrue(target.issues(probe).isEmpty())
        val session = KtMicroSession(model, unit)
        assertTrue(session.write(probe, explicitHold = true, eqEnabled = model.sendEqEnabled).pending)
        assertEquals("88 FF F4 01", unit.regs.getValue(0x26).joinToString(" ") { "%02X".format(it) })
        assertEquals("B8 0B 00 00", unit.regs.getValue(0x27).joinToString(" ") { "%02X".format(it) })
        assertTrue(KtMicroCodec.mismatches(requireNotNull(session.lastPlan), KtMicroSession(model, unit).read()).isEmpty())
    }

    @Test fun `31B2_0111 under the name of a record is measured at 24000 Hz whatever the tone probe says, and passes the review hook that ignores the records`() {
        val jm12 = requireNotNull(Discovery.usb("jcally-jm12").productName)
        val names = listOf(allegroName) + Discovery.usb("kiwi-ears-allegro-mini").nameAliases + jm12
        for (n in names) for (probe in listOf(false, true)) {
            val rate = assertNotNull(KtDesignRates.rateFor(0x31B2, 0x0111, n, ktRateTester = probe), n)
            assertEquals(24000, rate.hz); assertEquals(KtDesignRates.Basis.MEASURED, rate.basis)
            assertEquals("design rate 24000 Hz: measured on this product id", UnknownReport.rateNote(0x31B2, 0x0111, n))
        }
        val read = UnknownRead.read(plan(), factoryUnit("02", "31 2E 30 2E"))
        // a record's name: the record is the DAC and nothing is added; only the review hook (perf builds) lets it through, and then it gets the measured rate
        for (n in names) {
            assertNull(AddedDacs.templateFor(read, plan(), n, 0x0111, ktRateTester = false), n)
            Proven.asChannel(BuildChannel.PERF) {
                AddedDacs.setReviewRealHardware(true)
                for (probe in listOf(false, true)) assertEquals(24000, assertNotNull(AddedDacs.templateFor(read, plan(), n, 0x0111, ktRateTester = probe), "$n $probe").designRateHz)
                AddedDacs.setReviewRealHardware(false)
            }
        }
    }

    @Test fun `an entry stored by 1_9_x is read and never written while its bands contradict the rate, and the records are not asked`() = Proven.asChannel(BuildChannel.RELEASE) {
        val target = assertNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0111, name, 5, 24000), ktRateTester = true))
        val model = requireNotNull(target.ktMicro)
        assertTrue(target.issues(peak).isEmpty(), "the EQ itself is fine")
        val u = unit()
        val state = FamilyState.Allegro(model, KtMicroSession(model, u).read())
        val refused = FamilyDevices.stateIssues(target, state)
        assertEquals(listOf("CDS KTAudio is read only in Contour"), refused)
        assertEquals("READ ONLY", TestDac.blockLabel(refused))
        assertEquals(refused.single(), assertFailsWith<IllegalArgumentException> { KtMicroSession(model, u).write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled) }.message)
        assertTrue(u.writes.isEmpty(), "no write frame left")
        // the same entry on a unit that fits the table is written as before
        val fits = unit(last = 7800)
        assertTrue(FamilyDevices.stateIssues(target, FamilyState.Allegro(model, KtMicroSession(model, fits).read())).isEmpty())
        assertTrue(KtMicroSession(model, fits).write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled).pending)
        // the DACs with a record of the same rate were measured: another tool's band above 12 000 Hz blocks nothing there
        for (record in listOf(TestDac.ALLEGRO_MINI, TestDac.JCALLY_JM12, TestDac.KIWI_EARS_AD1)) {
            val m = requireNotNull(record.ktMicro)
            assertNull(KtMicroSession(m, unit()).read().writeBlocker, m.name)
        }
    }

    @Test fun `a stored entry whose rate nothing settles, 31B2_0111 under another name, 31B2_0021 and 3302_2017, is read only in a release with the tone probe off and written at its stored rate with it on`() = Proven.asChannel(BuildChannel.RELEASE) {
        val entries = listOf(
            AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0111, "KT-384/32 HIFI", 5, 24000), AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0021, "KT USB Audio", 5, 24000),
            AddedDac(AddedDac.Kind.KT_MICRO, 0x3302, 0x2017, "Any Name", 5, 24000), AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0111, "CDS KTAudio", 5, 48000),
        )
        for (entry in entries) {
            val off = assertNotNull(TestDac.forAdded(entry, ktRateTester = false), "the target exists: ${entry.name}")
            val model = requireNotNull(off.ktMicro)
            assertTrue(off.isTest); assertTrue(off.readOnly, entry.name); assertEquals(entry.designRateHz, model.designRateHz.toInt())
            val refused = "${entry.name} is read only in Contour"
            assertEquals(listOf(refused), off.issues(peak)); assertEquals(refused, off.readOnlyIssue)
            // it reads, and the state says the same READ ONLY the contradiction does
            val unit = factoryUnit("03", "31 2E 30 2E")
            val state = FamilyState.Allegro(model, KtMicroSession(model, unit).read())
            assertEquals(listOf(refused), FamilyDevices.stateIssues(off, state)); assertEquals("READ ONLY", TestDac.blockLabel(FamilyDevices.stateIssues(off, state)))
            // with the probe on the same entry is written with its stored rate
            val on = assertNotNull(TestDac.forAdded(entry, ktRateTester = true))
            assertFalse(on.readOnly, entry.name); assertTrue(on.issues(peak).isEmpty())
            val onModel = requireNotNull(on.ktMicro)
            assertEquals(entry.designRateHz, onModel.designRateHz.toInt())
            val onState = FamilyState.Allegro(onModel, KtMicroSession(onModel, unit).read())
            assertTrue(FamilyDevices.stateIssues(on, onState).isEmpty())
            assertTrue(KtMicroSession(onModel, unit).write(peak, explicitHold = true, eqEnabled = onModel.sendEqEnabled).pending, entry.name)
        }
    }

    @Test fun `an entry under the name of a record, or on a row of the table, is written at either value of the tone probe, and an entry of U3 follows its own row`() = Proven.asChannel(BuildChannel.RELEASE) {
        val rows = listOf(
            AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0111, allegroName, 5, 24000), AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0111, requireNotNull(Discovery.usb("jcally-jm12").productName), 5, 24000),
            AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0113, "Kiwi Ears AD1 Pro", 5, 48000), AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0117, "Allegro Nano", 5, 24000),
        )
        for (probe in listOf(false, true)) for (entry in rows) {
            val t = assertNotNull(TestDac.forAdded(entry, ktRateTester = probe), entry.name)
            assertFalse(t.readOnly, "${entry.name} $probe"); assertTrue(t.issues(peak).isEmpty())
        }
        val u3 = AddedDac(AddedDac.Kind.KT_MICRO, 0x3302, 0x2043, "MUSE HiFi U3", 5, 24000)
        assertFalse(assertNotNull(TestDac.forAdded(u3, ktRateTester = false, u3Tester = true)).readOnly)
        assertTrue(assertNotNull(TestDac.forAdded(u3, ktRateTester = false, u3Tester = false)).readOnly)
        assertFalse(assertNotNull(TestDac.forAdded(u3, ktRateTester = true, u3Tester = false)).readOnly)
        // an entry the code cannot drive at all is still no target
        assertNull(TestDac.forAdded(u3.copy(designRateHz = 44100), ktRateTester = true))
    }
}
