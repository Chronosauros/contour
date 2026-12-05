package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FamilyDevices
import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A KT Micro whose own bands contradict [KtDesignRates]: "CDS KTAudio" of issue 32 (31B2:0111, firmware "V01.", Contour 1.9.1), the registers of its report. The table says 24 000 Hz for 31B2:0111, and a DSP that designs at 24 000 Hz has no
 * band above 12 000 Hz, but the unit holds one at register 15655. It is report only, and an entry stored by 1.9.x is read and never written.
 */
class AddedKtRateTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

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

    @Test fun `the unit of issue 32 passes the test and is report only, with the reason in the note of the report`() {
        val read = UnknownRead.read(plan(), unit())
        assertEquals(listOf(39L, 158L, 3378L, 8082L, 15655L), read.bands.map { it.f })
        val store = object : UnknownTest.BackupStore {
            val files = HashMap<String, String>()
            override fun save(key: String, json: String) { files[key] = json }
            override fun load(key: String): String? = files[key]
            override fun delete(key: String) { files.remove(key) }
        }
        assertTrue(UnknownTest.run(UnknownTest.Consent.fromTap(), plan(), unit(), store, name, 0x0111).passed, "as in the report")
        assertNull(AddedDacs.templateFor(read, plan(), name, 0x0111), "SEND REPORT, not ADD TO CONTOUR")
        val note = KtDesignRates.note(0x31B2, 0x0111, read.bands.map { it.f.toInt() })
        assertEquals("design rate 24000 Hz does not fit this unit: a band is at register 15655, above 12000: report only", note); assertTrue(note.length <= 120)
        // up to half the rate, and at 48 000 Hz (the AD1 Pro's row), the same registers are no contradiction
        for ((last, pid) in listOf(12000 to 0x0111, 15655 to 0x0113)) assertNotNull(AddedDacs.templateFor(UnknownRead.read(plan(), unit(last)), plan(), name, pid), "$last %04X".format(pid))
        assertEquals("design rate 24000 Hz: measured on this product id", KtDesignRates.note(0x31B2, 0x0111, listOf(39, 12000)))
    }

    @Test fun `an entry stored by 1_9_x is read and never written while its bands contradict the rate, and the records are not asked`() = Proven.asChannel(BuildChannel.RELEASE) {
        val target = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0111, name, 5, 24000)))
        val model = requireNotNull(target.ktMicro)
        assertTrue(target.issues(peak).isEmpty(), "the EQ itself is fine")
        val u = unit()
        val state = FamilyState.Allegro(model, KtMicroSession(model, u).read())
        val refused = FamilyDevices.stateIssues(target, state)
        assertEquals(listOf("CDS KTAudio is read only in Contour"), refused)
        assertEquals("READ ONLY", DeviceTarget.blockLabel(refused))
        assertEquals(refused.single(), assertFailsWith<IllegalArgumentException> { KtMicroSession(model, u).write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled) }.message)
        assertTrue(u.writes.isEmpty(), "no write frame left")
        // the same entry on a unit that fits the table is written as before
        val fits = unit(last = 7800)
        assertTrue(FamilyDevices.stateIssues(target, FamilyState.Allegro(model, KtMicroSession(model, fits).read())).isEmpty())
        assertTrue(KtMicroSession(model, fits).write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled).pending)
        // the DACs with a record of the same rate were measured: another tool's band above 12 000 Hz blocks nothing there
        for (record in listOf(DeviceTarget.ALLEGRO_MINI, DeviceTarget.JCALLY_JM12, DeviceTarget.KIWI_EARS_AD1)) {
            val m = requireNotNull(record.ktMicro)
            assertNull(KtMicroSession(m, unit()).read().writeBlocker, m.name)
        }
    }
}
