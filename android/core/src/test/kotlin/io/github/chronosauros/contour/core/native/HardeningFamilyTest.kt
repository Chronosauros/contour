package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.moondrop.FreeDspMiniCodec
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec as MoondropGen1Codec
import io.github.chronosauros.contour.family.fosi.FosiCodec
import io.github.chronosauros.contour.core.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HardeningFamilyTest {
    private val peak = Band("p", FilterType.PEAK, 1000.0, 0.0, 1.0)
    private fun profile(bands: List<Band>, preamp: Double? = 0.0) =
        Profile("p", "EQ", bands = bands, preampDb = preamp, createdAt = 0, updatedAt = 0)

    @Test fun gaiaDrainsBeforeVerificationSwitchRead() {
        val unit = GaiaFakeUnit()
        unit.afterWrite = { if (it.u(0) == GaiaCodec.SUB_PRESET) unit.eqOn = false }
        val stale = GaiaFrame(0x8403, byteArrayOf(0, 1, 1)).encode()
        unit.chunker = { bytes -> if (unit.sent.last() == GaiaCodec.writePreset(0xA1)) listOf(bytes, stale) else listOf(bytes) }
        val result = FiioGaiaSession(TestDac.RETRO_NANO, unit).write(profile(listOf(peak)), true, 161)
        assertFalse(result.verified)
        assertEquals(11, result.readback?.slot)
    }

    @Test fun gaiaIgnoresPresetQueuedWithSwitchReply() {
        val unit = GaiaFakeUnit()
        unit.afterWrite = { if (it.u(0) == GaiaCodec.SUB_PRESET) unit.preset = 0xA2 }
        val stale = GaiaFrame(0x8403, byteArrayOf(0, 4, 0xA1.toByte())).encode()
        unit.chunker = { bytes ->
            if (unit.preset == 0xA2 && unit.sent.last() == GaiaCodec.readEqSwitch()) listOf(bytes + stale) else listOf(bytes)
        }
        val result = FiioGaiaSession(TestDac.RETRO_NANO, unit).write(profile(listOf(peak)), true, 161)
        assertFalse(result.verified)
        assertEquals(162, result.readback?.slot)
        assertEquals(1, unit.sent.count { it == GaiaCodec.readPreset() })
    }

    @Test fun supplementaryLettersProtectSlotName() {
        assertFalse(FiioCodec.nameFitsSlot("\uD840\uDC00 4"))
        assertFalse(FiioCodec.nameFitsSlot("EQ \uD840\uDC00"))
        assertTrue(FiioCodec.nameFitsSlot("Żółć 4"))
    }

    private val ds3 = FosiFixtures.ds3
    private val raw = FosiCodec.plan(ds3, 7, listOf(peak)).first()

    private fun slot(first: FosiCodec.RawBand, gain: Int = 0): FamilyState.Fosi {
        val info = FosiCodec.SlotInfo(7, gain, ByteArray(ds3.nameBytes))
        val bands = List(ds3.bandCount) { if (it == 0) first else FosiCodec.unusedBand(ds3, 7, it) }
        val settings = FosiCodec.DacReads(0, 30, 0, 0, 0, true, null, FosiCodec.SampleFormat(44100, 0), null)
        return FamilyState.Fosi(ds3, FosiCodec.Snapshot(ds3, FosiCodec.Firmware(ds3.minFirmware), FosiCodec.Layout(ds3.slotsTotal, ds3.slotsPredefined),
            FosiCodec.EqSwitch(true, 7), mapOf(7 to info), info, 7, bands, settings))
    }

    @Test fun rateChangeInvalidatesOnlyDependentSends() {
        fun send(band: Band): Boolean {
            val sim = SimDs3()
            val rate = ByteBuffer.wrap(sim.statics.getValue(FosiCodec.CMD_FORMAT)).order(ByteOrder.LITTLE_ENDIAN)
            rate.putInt(2, 48000)
            val port = object : NativePort by sim {
                override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
                    if (payload[1] == FosiCodec.CMD_BAND_WRITE.toByte()) rate.putInt(2, 96000)
                    return sim.request(id, payload, matches)
                }
            }
            val result = FosiSession(ds3, port).write(7, listOf(band), 0.0, true)
            assertEquals(96000, result.readback?.rateHz)
            return result.verified
        }
        assertFalse(send(peak.copy(type = FilterType.BAND_PASS, freqHz = 10000.0, q = 2.0)))
        assertFalse(send(peak.copy(type = FilterType.HIGH_SHELF, gainDb = 3.0, q = 0.71)))
        assertTrue(send(peak))
    }

    @Test fun ds3RefusesInvalidOrRoundedZeroBands() {
        val bp = peak.copy(type = FilterType.BAND_PASS, freqHz = 20000.0, q = 0.25)
        val wide = FosiCodec.plan(ds3, 7, listOf(bp), 96000).first()
        for (bad in listOf(wide, raw.copy(qBits = 0), raw.copy(qBits = (-1f).toRawBits()), raw.copy(qBits = Float.NaN.toRawBits()),
            raw.copy(frequencyBits = 0), raw.copy(frequencyBits = Float.NaN.toRawBits()),
            raw.copy(gainBits = Float.POSITIVE_INFINITY.toRawBits()), raw.copy(bandwidthBits = Float.NaN.toRawBits()))) {
            val state = slot(bad)
            assertNotNull(state.importIssue)
            assertNull(state.importExact())
        }
    }

    @Test fun ds3KeepsQuietSlotGain() {
        val eq = assertNotNull(slot(raw, -40).importExact())
        assertEquals(-40.0, eq.preampDb)
        val backup = LibraryFile.encode(listOf(LibraryEntry(profile(eq.bands, eq.preampDb))), "test", 0)
        assertEquals(-40.0, (LibraryFile.decode(backup) as LibraryRead.Library).entries.single().profile.preampDb)
        assertEquals(-30, FosiCodec.gainFloor(ds3))
    }

    @Test fun ds3ShelfMatchUsesAcceptedQ() {
        val shelf = peak.copy(type = FilterType.LOW_SHELF, freqHz = 105.0, gainDb = 6.0, q = 0.71)
        val state = slot(FosiCodec.plan(ds3, 7, listOf(shelf), 44100).first())
        for (q in listOf(0.70, 0.707, 0.71, 0.72, 0.75, 1.2)) {
            val p = profile(listOf(shelf.copy(q = q)))
            assertEquals(q <= 0.72, state.holds(p))
            assertEquals(q <= 0.72, state.matches(p))
        }
    }

    @Test fun ds3MatchesImportedPeaksButVerifiesRawBits() {
        for (band in listOf(raw.copy(nativeType = 8), raw.copy(frequencyBits = 20f.toRawBits(), gainBits = 9.7f.toRawBits()))) {
            val state = slot(band)
            val eq = assertNotNull(state.importExact())
            val p = profile(eq.bands.map { it.copy(id = "local") }, eq.preampDb)
            assertTrue(state.holds(p))
            assertTrue(state.matches(p))
            assertFalse(state.holds(profile(listOf(p.bands.single().copy(q = 1.5)))))
            val plan = FosiCodec.plan(ds3, 7, p.bands, state.snapshot.rateHz)
            assertTrue(FosiCodec.mismatches(plan, 7, 0, ByteArray(ds3.nameBytes), state.snapshot).isNotEmpty())
        }
    }

    private val dusk = Gen1Fixtures.duskSp
    private val kt = requireNotNull(TestDac.ALLEGRO_MINI.ktMicro)
    private fun ktRead(hz: Int) = KtMicroCodec.Snapshot(kt, "kt", List(kt.bandCount) {
        KtMicroCodec.RawBand(it, 0, if (it == 0) hz else 100, 1000, 0)
    }, emptyList(), 3, null)

    @Test fun duskCountsPassAndStopFilters() {
        val state = FamilyState.Dusk(dusk, MoondropGen1Codec.Snapshot(dusk, 1, emptyList()))
        val table = state.importExact().bands
        for (type in FilterType.entries.filter { it.isPass }) {
            val band = peak.copy(type = type)
            assertFalse(state.matches(profile(table + band)))
            assertTrue(state.holds(profile(table + band.copy(enabled = false))))
        }
    }

    @Test fun familyImportsRejectNonpositiveBands() {
        val mini = MoonFixtures.freedspMini
        val bands = List(mini.bandCount) { FreeDspMiniCodec.Band(it, 1000, if (it == 0) -1 else 256, 0, 2, 7) }
        val custom = MoondropGen1Codec.plan(dusk, emptyList()).map {
            MoondropGen1Codec.RawBand(it.index, it.meta.freqHz, if (it.index == 1) 0 else it.meta.qRaw, it.meta.type, it.meta.gainDb)
        }
        val states = listOf(FamilyState.Allegro(kt, ktRead(0)),
            FamilyState.FreeDspMini(mini, FreeDspMiniCodec.Read(null, 7, bands, null, emptyList())),
            FamilyState.Dusk(dusk, MoondropGen1Codec.Snapshot(dusk, dusk.customIndex, custom)))
        for (state in states) {
            assertFalse(state.importable)
            assertTrue(assertNotNull(state.importIssue).startsWith("Band 1:"))
            assertFailsWith<IllegalArgumentException> { state.importExact() }
        }
    }

    @Test fun invalidSettingsStayUnknown() {
        fun decode(target: TestDac, id: String, a: Int, b: Int = 0): Int? {
            val read = target.settings.single { it.id == id }.read as SettingRead.FiioGet
            return read.decode(ByteArray(6) + byteArrayOf(a.toByte(), b.toByte()))
        }
        assertNull(decode(TestDac.KA15, "brightness", 255))
        assertNull(decode(TestDac.KA15, "balance", 0, 255))
        assertNull(decode(TestDac.FIIO_JA11, "volume", 61))
        assertEquals(120, decode(TestDac.KA15, "volume", 120))
        val badGain = KtMicroCodec.RegisterValue(KtMicroCodec.GLOBAL_GAIN_REGISTER, listOf(13, 1, 0, 0))
        assertNull(FamilyState.Allegro(kt, ktRead(100), badGain).globalGainStep)
        val sim = SimDs3()
        for (cmd in listOf(FosiCodec.CMD_VOLUME, FosiCodec.CMD_GAIN, FosiCodec.CMD_FILTER_READ, FosiCodec.CMD_UPSAMPLING, FosiCodec.CMD_USB_MODE))
            sim.statics.getValue(cmd)[2] = 0xff.toByte()
        val session = FosiSession(ds3, sim)
        val snapshot = session.read()
        for (id in listOf("volume", "gain", "filter", "upsampling", "usb-mode")) {
            assertNull(snapshot.settingValue(id))
            assertNull(session.readSetting(id))
        }
        assertTrue(sim.mutations.isEmpty())
    }
}
