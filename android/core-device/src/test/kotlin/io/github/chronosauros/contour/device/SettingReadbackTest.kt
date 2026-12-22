package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.device.GuardedWriteOutcome.Completed
import kotlin.test.*

class SettingReadbackTest {
    @Test fun noSettingReadbackCannotEstablishADifference() = runSync {
        with(GuardFixture()) {
            assertTrue(readBack.settings.isEmpty())
            val result = assertIs<Completed>(setting("gain")).verification
            assertEquals(VerificationResult.NotConfirmed("Setting unavailable"), result)
            assertEquals(1, reads)
            assertEquals(listOf("SETTING"), events)
        }
    }

    @Test fun anotherChangedReadingCannotStandInForTheWrittenSetting() = runSync {
        with(GuardFixture()) {
            readBack = before.copy(settings = mapOf("gain" to 3, "volume" to 12))
            val current = session.readState()
            readBack = current.copy(settings = mapOf("volume" to 17))
            val action = token(WriteGuard.settingFingerprint("gain", 1))
            val result = guard.writeSetting(action, 7, unit, transport, platform, "gain", 1, current, session,
                quietAudioConfirmed = true)
            assertEquals(VerificationResult.NotConfirmed("Setting unavailable"), assertIs<Completed>(result).verification)
            assertEquals(2, reads)
            assertEquals(listOf("SETTING"), events)
        }
    }
}
