package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HardeningFollowupTest {
    private fun profile(band: Band) = Profile("p", "Test", bands = listOf(band), createdAt = 0, updatedAt = 0)

    @Test fun gen1MinimumQFits() {
        val band = Band("b", FilterType.PEAK, 1000.0, 1.0, 51 / 256.0)
        val target = DeviceTarget.MOONDROP_DUSK
        assertTrue(DeviceFit.blockIssues(target, profile(band)).isEmpty())
        assertTrue(DeviceFit.forSend(target, profile(band)) is DeviceFit.Out.AsIs)
        assertFalse(target.caps.acceptsQ(band.type, 50 / 256.0))
        assertFalse(target.caps.copy(productId = 0).acceptsQ(band.type, band.q))
    }

    @Test fun volumeFollowsReportedSteps() {
        fun read(volume: Int, steps: Int): SettingReading {
            val port = object : NativeIntegrationTest.FakePort() {
                override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) = error("Unexpected write")
                override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
                    val value = when (payload[4].toInt()) { 0x02 -> volume; 0x0C -> steps; else -> 0 }
                    return finishedRequest(byteArrayOf(0xBB.toByte(), 0x0B, 0, 0, payload[4], 1, value.toByte(), 0, 0xEE.toByte()), matches)
                }
            }
            return NativeSession(DeviceTarget.KA15, port).readSettings().single { it.id == "volume" }
        }
        val invalid = SettingReading("volume", null, "unparsable reply")
        assertEquals(invalid, read(61, 0))
        assertEquals(invalid, read(61, 255))
        assertEquals(60, read(60, 0).value)
        assertEquals(120, read(120, 1).value)
    }

    @Test fun bypassedPassMatchesOnlyNeutralReadback() {
        val hp = Band("b", FilterType.HIGH_PASS, 1000.0, 0.0, 0.71)
        val on = profile(hp).copy(preampDb = 0.0)
        val off = on.copy(bands = listOf(hp.copy(enabled = false)))
        val usb = NativeSession(DeviceTarget.KA15, NativeIntegrationTest.FiioPort(DeviceTarget.KA15))
        val bt = FiioGaiaSession(DeviceTarget.RETRO_NANO, GaiaFakeUnit())
        fun checkSend(send: (Profile) -> NativeWriteResult) {
            assertFalse(requireNotNull(send(on).readback).matches(off))
            val result = send(off)
            assertTrue(result.verified, result.reason)
            val back = result.readback as NativeState.Fiio
            assertEquals(FiioRegisters(0, 100, 0, 100, 0), back.raw.bands.first())
            assertTrue(back.matches(off))
            assertFalse(back.matches(on))
        }
        checkSend { usb.write(it, explicitHold = true) }
        checkSend { bt.write(it, explicitHold = true) }
    }

    @Test fun ds3WholeDbShelves() {
        val target = DeviceTarget.FOSI_DS3
        for (type in listOf(FilterType.LOW_SHELF, FilterType.HIGH_SHELF)) {
            for (gain in listOf(6.0, 30.0)) for (q in listOf(0.70, 0.7071, 0.71)) {
                val p = profile(Band("s", type, 1000.0, gain, q))
                assertEquals(-gain, target.shownPreamp(p), "$type +$gain Q $q")
                assertTrue(target.issues(p).isEmpty())
            }
        }
        assertEquals(-7.0, target.shownPreamp(profile(Band("s", FilterType.LOW_SHELF, 1000.0, 6.01, 0.71))))
    }

    @Test fun narrowBassPeakKeepsCentreGain() {
        for (hz in 20..40) {
            val peak = Band("p", FilterType.PEAK, hz.toDouble(), 12.0, 10.0)
            assertEquals(-12, Preamp.auto(listOf(peak), ShelfForm.Q), "$hz Hz")
            // At 20 Hz the old calculation put +11.1 below +11 dB and left the preamp a dB short.
            assertEquals(-12, Preamp.auto(listOf(peak.copy(gainDb = 11.1)), ShelfForm.SLOPE), "$hz Hz")
            assertTrue(DeviceTarget.TINY_A.issues(profile(peak)).isEmpty())
        }
    }
}
