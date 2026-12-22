package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec
import io.github.chronosauros.contour.family.moondropgen1.Gen1TestLink
import kotlin.test.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class Gen1PlaybackTest {
    private val custom = SlotRef(0, SlotKind.USER)
    private fun profile(gain: Double) = curve.copy(bands = listOf(
        Band("bass", FilterType.LOW_SHELF, 109.7, gain, 0.7),
        Band("peak", FilterType.PEAK, 1700.0, -2.5, 1.0)))

    private suspend fun TestScope.coldRead(id: String) {
        val link = Gen1TestLink()
        val before = HubFixture(this)
        val endpoint = before.usb(id)
        before.attach(endpoint, link)
        val original = profile(3.1)
        val sent = assertIs<SendResult.AwaitingReturn>(before.send.send(original, custom, before.epoch, true))
        before.show()
        before.show(endpoint)
        assertIs<VerificationResult.Verified>(sent.awaitVerification())
        before.hub.close()

        val cold = HubFixture(this)
        cold.attach(endpoint, link)
        val read = cold.read
        assertEquals(custom, cold.slot)
        assertEquals(-3.0, read.bands[1].gainDb)
        val tx = link.tx.size
        fun changed(band: Band) = original.copy(bands = listOf(band, original.bands[1]))
        val b = original.bands.first()
        val sameLabels = profile(3.2)
        val candidates = listOf(original, sameLabels, curve.copy(bands = read.bands), profile(3.5),
            changed(b.copy(freqHz = 111.0)), changed(b.copy(q = 0.71)), changed(b.copy(type = FilterType.PEAK)))
        assertEquals(listOf(true, true, true, false, false, false, false),
            cold.hub.matches(read, candidates, cold.epoch))
        assertTrue(cold.hub.matches(read, candidates, cold.epoch, requireExact = true).none { it })
        assertEquals(9, read.bands.size)
        assertEquals(read.bands.take(2), read.playback?.bands)
        assertEquals(tx, link.tx.size)
        assertNull(cold.hub.uiState.value.verification)
        val again = assertIs<SendResult.AwaitingReturn>(cold.send.send(sameLabels, custom, cold.epoch, true))
        assertNotEquals(sent.departure.expected.fingerprint, again.departure.expected.fingerprint)
        val commands = link.tx.drop(tx)
        assertEquals(10, commands.count { Gen1Codec.at(it, 5) == Gen1Codec.FLAG_READ })
        assertEquals(56, commands.count { Gen1Codec.at(it, 5) == Gen1Codec.FLAG_WRITE })
        assertEquals(2, link.tx.count(Gen1Codec::isRestartingCommit))
        cold.show()
        cold.show(endpoint)
        assertIs<VerificationResult.Verified>(again.awaitVerification())
        cold.hub.close()
    }

    @Test fun duskColdReadMatchesRoundedLabelsButNeverSkipsDifferentCoefficients() = runTest {
        coldRead("moondrop-dusk")
    }

    @Test fun mayColdReadUsesItsOwnBankAndPadding() = runTest { coldRead("moondrop-may") }

    @Test fun duskPresetPlaysItsTableEvenThoughTheCableReadsCustom() = runTest {
        val f = HubFixture(this)
        f.attach(f.usb("moondrop-dusk"), Gen1TestLink())
        val preset = curve.copy(bands = listOf(
            Band("1", FilterType.PEAK, 1400.0, -3.0, 0.8),
            Band("2", FilterType.PEAK, 5400.0, -3.0, 2.0),
            Band("3", FilterType.PEAK, 14000.0, -5.0, 2.0)))
        val zero = Band("pad", FilterType.PEAK, 250.0, 0.0, 1.0)
        val candidates = listOf(preset, preset.copy(bands = preset.bands.reversed() + zero),
            preset.copy(bands = preset.bands + zero.copy(type = FilterType.HIGH_PASS)),
            preset.copy(bands = preset.bands.drop(1)), curve, profile(3.1))
        assertEquals(listOf(true, true, false, false, false, false), f.hub.matches(f.read, candidates, f.epoch))
        assertTrue(f.hub.matches(f.read, candidates, f.epoch, requireExact = true).none { it })
    }
}
