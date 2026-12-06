package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.NativeSession
import io.github.chronosauros.contour.core.native.WalkPlaySession
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every hardware run of the TEST DACs was a perf build, where [Proven] opens writes. Here each added kind (Echo path, Max path, Tiny, KT) is built and sent in the RELEASE channel, which is what the release AND the beta
 * builds run (the beta is a release channel with its own application id): it is not read only, its issues are empty for a PEAK profile, and a send is written and read back as VERIFIED (KT: ends at SAVE, pending).
 */
class AddedChannelTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private val peaks = Profile("id", "t", bands = listOf(
        Band("a", FilterType.PEAK, 105.0, 4.0, 0.9), Band("b", FilterType.PEAK, 1000.0, -3.0, 2.0), Band("c", FilterType.PEAK, 8000.0, 2.5, 1.2)), preampDb = -3.0, createdAt = 0, updatedAt = 0)

    @Test fun `each added kind is writable and not read only in the release channel, and a send is VERIFIED`() {
        Proven.asChannel(BuildChannel.RELEASE) {
            assertTrue(Proven.channel == BuildChannel.RELEASE)
            // Echo path
            val echo = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x1230, "Test Echo Path", 8)))
            assertFalse(echo.readOnly); assertTrue(echo.issues(peaks).isEmpty())
            val ep = requireNotNull(echo.walkplayProfile)
            val re = WalkPlaySession(ep, WalkPlaySessionTest.FakeDac(ep, 101)).write(peaks, explicitHold = true)
            assertTrue(re.verified, re.reason)
            // Max path
            val max = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Test Max Path", 10)))
            assertFalse(max.readOnly); assertTrue(max.issues(peaks).isEmpty())
            val mp = requireNotNull(max.walkplayProfile)
            val rm = WalkPlaySession(mp, WalkPlaySessionTest.FakeDac(mp, 0)).write(peaks, explicitHold = true)
            assertTrue(rm.verified, rm.reason)
            // Tiny
            val tiny = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0999, "SNOWSKY TINY B", 10)))
            assertFalse(tiny.readOnly); assertTrue(tiny.issues(peaks).isEmpty())
            val rt = NativeSession(tiny, NativeIntegrationTest.FiioPort(tiny)).write(peaks, true)
            assertTrue(rt.verified, rt.reason)
            // KT Micro: the write ends at SAVE (the DAC leaves the bus), so the proof is the read after it
            val kt = assertNotNull(DeviceTarget.forAdded(AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0113, "Kiwi Ears AD1 Pro", 5, 48000)))
            assertFalse(kt.readOnly); assertTrue(kt.issues(peaks.copy(preampDb = 0.0)).isEmpty())
            val model = requireNotNull(kt.ktMicro)
            val unit = AddedAd1ProTest.Ad1Pro(1)
            val plan = KtMicroCodec.compile(peaks.copy(preampDb = 0.0), KtMicroSession(model, unit).read(), model.sendEqEnabled)
            val w = KtMicroSession(model, unit).write(peaks.copy(preampDb = 0.0), explicitHold = true, eqEnabled = model.sendEqEnabled)
            assertTrue(w.pending)
            assertTrue(KtMicroCodec.mismatches(plan, KtMicroSession(model, unit).read()).isEmpty())
        }
    }
}
