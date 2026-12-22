package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec as MoondropGen1Codec
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DeviceFit
import io.github.chronosauros.contour.core.TestDac
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.NativeIntegrationTest.FakePort
import io.github.chronosauros.contour.core.NativeIntegrationTest.FiioPort
import io.github.chronosauros.contour.core.Profile
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HardeningNativeTest {
    private val ka = TestDac.KA15
    private val config = requireNotNull(ka.fiio)

    private fun backup(c: FiioConfig = config, preamp: Int = 90): FiioResetBackup {
        val bands = List(c.maxFilters) { FiioRegisters(it, 1000, 0, 100, 0) }
        val slots = c.userSlots.sorted().map {
            FiioSlotBackup(it, c.slotLabels.getValue(it), FiioSnapshot(c.productName, it, bands.size, preamp, bands))
        }
        return FiioResetBackup(c.productName, 1L, slots.first().slot, slots, emptyMap())
    }

    @Test fun backupRejectsSlotDrift() {
        val dac = FiioPort(ka)
        dac.state = dac.state.copy(activeSlot = 8)
        val port = object : NativePort by dac {
            override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
                val cmd = payload[4].toInt()
                if (cmd !in FiioCodec.BAND..FiioCodec.COUNT && cmd != FiioCodec.NAME) throw IOException("Native request timed out")
                val reply = dac.request(id, payload, matches)
                // Change to USER2 immediately after confirming the USER1 switch.
                if (dac.selected && cmd == FiioCodec.SLOT && payload[0] == 0xBB.toByte() && reply[6].toInt() == 7)
                    dac.state = dac.state.copy(activeSlot = 8)
                return reply
            }
        }
        val error = assertFailsWith<IllegalArgumentException> { NativeSession(ka, port).captureForReset(true, 1L) }
        assertTrue(error.message.orEmpty().contains("slot 8"))
    }

    @Test fun failedStepsHoldVolume() {
        val dac = FiioPort(ka)
        val sets = mutableListOf<Int>()
        val port = object : NativePort by dac {
            override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
                val cmd = payload[4].toInt()
                if (cmd != 0x0C && cmd != 0x02) return dac.request(id, payload, matches)
                if (payload[0] == 0xAA.toByte()) { sets += cmd; return payload }
                val value = if (cmd == 0x0C) 0 else 30 // still 60 steps
                return byteArrayOf(0xBB.toByte(), 0x0B, 0, 0, cmd.toByte(), 1, value.toByte(), 0, 0xEE.toByte())
            }
        }
        val saved = backup().copy(settings = mapOf("volume" to 50, "volume-steps" to 1))
        val result = NativeSession(ka, port).restoreAfterReset(saved)
        assertEquals(listOf(0x0C), sets)
        assertFalse(result.ok)
        assertTrue(result.lines.any { it.startsWith("VOLUME: NOT restored") })
    }

    @Test fun fractionalPreampIsPartial() {
        val dac = FiioPort(ka)
        val saved = backup(preamp = 75)
        FiioResetFlow(config).begin(saved)
        val result = NativeSession(ka, dac).restoreAfterReset(saved)
        assertEquals(70, dac.state.preampTenths)
        assertFalse(result.ok)
        assertTrue(result.lines.any { "-5.0 dB" in it && "-4.5 dB" in it })
    }

    @Test fun failedNameOrReturnIsPartial() {
        for (failure in listOf("name", "slot", "timeout")) {
            val dac = FiioPort(ka)
            val port = object : NativePort by dac {
                var returning = false
                override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
                    val cmd = payload[4].toInt()
                    if (payload[0] == 0xAA.toByte()) {
                        if (failure == "name" && cmd == FiioCodec.NAME) return payload
                        if (cmd == FiioCodec.SLOT && dac.state.activeSlot == 9) {
                            returning = true
                            if (failure == "slot") return payload
                        }
                    } else if (returning && failure == "timeout") throw IOException("Native request timed out")
                    return dac.request(id, payload, matches)
                }
            }
            val result = NativeSession(ka, port).restoreAfterReset(backup())
            assertFalse(result.ok, failure)
            if (failure == "name") assertTrue(result.lines.any { "Slot name reads back" in it })
            else assertTrue(result.lines.last().contains("slot"), result.lines.toString())
        }
    }

    @Test fun resetShowsIntendedPreamp() {
        for (c in listOf(config, FiioFixtures.MELODY)) {
            val lines = FiioReset.diff(c, backup(c, 90), backup(c, 60))
            assertTrue(lines.any { "preamp -3.0 dB" in it && "preamp -6.0 dB" in it })
        }
    }

    @Test fun activePresetAloneCounts() {
        val saved = backup()
        assertEquals(listOf("PRESET: USER2 -> USER1"), FiioReset.diff(config, saved.copy(activeSlot = 8), saved))
        val melody = backup(FiioFixtures.MELODY)
        assertTrue(FiioReset.diff(FiioFixtures.MELODY, melody.copy(activeSlot = 9), melody).isEmpty())
    }

    @Test fun emberChecksBothChannels() {
        for (miss in listOf(-40 * 128, -20 * 128 - 1)) {
            val port = object : FakePort() {
                var sets = 0
                override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) = error("Unexpected HID write")
                override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean) = error("Unexpected HID request")
                override fun classRequest(toDevice: Boolean, request: Int, value: Int, entity: Int, data: ByteArray): Int {
                    if (toDevice) sets++ else {
                        val raw = if (sets == 0) -40 * 128 else if (value == 0x0201) -20 * 128 else miss
                        data[0] = raw.toByte()
                        data[1] = (raw shr 8).toByte()
                    }
                    return 2
                }
            }
            val result = WalkPlaySession(WalkPlayProfiles.ember01, port).writeSetting("volume", -20, explicitHold = true)
            assertFalse(result.verified)
            assertEquals(4, port.sets)
        }
    }

    @Test fun presetEchoIsNotARead() {
        val codec = MoondropGen1Codec
        assertFalse(codec.isPresetReply(codec.payload(0x5A, 0x80, 0x5A, 3)))
        assertEquals(1, codec.parsePreset(codec.payload(0x5A, 0x81, 0x5A, 1)))
    }

    @Test fun gen1MinimumQRoundTrips() {
        val model = Gen1Fixtures.duskSp
        val codec = MoondropGen1Codec
        val bank = codec.plan(model, listOf(Band("a", FilterType.PEAK, 1000.0, 1.0, 0.20))).map {
            MoondropGen1Codec.RawBand(it.index, it.meta.freqHz, it.meta.qRaw, it.meta.type, it.meta.gainDb)
        }
        val bands = FamilyState.Dusk(model, MoondropGen1Codec.Snapshot(model, model.customIndex, bank)).importExact().bands
        assertTrue(codec.issues(model, bands).isEmpty())
        assertEquals(51, codec.plan(model, bands).first().meta.qRaw)
        assertTrue(codec.issues(model, listOf(bands.first().copy(q = 50 / 256.0))).isNotEmpty())
    }

    @Test fun disabledKtBandIsNeutral() {
        for (target in listOf(TestDac.ALLEGRO_MINI, TestDac.JCALLY_JM12)) {
            val model = requireNotNull(target.ktMicro)
            val codec = KtMicroCodec
            val before = codec.snapshot(model, "kt", codec.readQueries(model).map { KtMicroCodec.Reply("kt", it.reportId, it.payload) })
            // Allegro Mini only takes peaks. JM12 accepts shelves within its own range.
            val q = if (target == TestDac.ALLEGRO_MINI) 1.0 else 10.5
            val shelf = Band("b", FilterType.HIGH_SHELF, 8000.0, 1.0, q, enabled = false)
            val eq = Profile("p", "p", bands = listOf(Band("a", FilterType.PEAK, 1000.0, 1.0, 1.0), shelf),
                preampDb = 0.0, createdAt = 0, updatedAt = 0)
            assertTrue(DeviceFit.block(target, eq).issues.isEmpty())
            val neutral = KtMicroCodec.RawBand(1, 0, 100, 1000, 0)
            assertEquals(neutral, codec.compile(eq, before).expectedBands[1])
            val legalOff = eq.copy(bands = listOf(eq.bands.first(), shelf.copy(type = FilterType.PEAK, q = 1.0)))
            assertEquals(neutral, codec.compile(legalOff, before).expectedBands[1])
            val enabled = eq.copy(bands = listOf(shelf.copy(enabled = true)))
            assertTrue(codec.issues(model, enabled).isNotEmpty())
            assertFailsWith<IllegalArgumentException> { codec.compile(enabled, before) }
        }
    }
}
