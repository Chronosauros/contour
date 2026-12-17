package io.github.chronosauros.contour

import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.device.ChannelPolicy
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.device.Stage
import kotlin.test.Test
import kotlin.test.assertEquals

class BuildChannelTest {
    @Test fun generatedChannelMatchesBuildTypeAndPolicy() {
        val expected = when (BuildConfig.BUILD_TYPE) {
            "debug", "perf" -> ReleaseChannel.REVIEW
            "beta" -> ReleaseChannel.BETA
            else -> ReleaseChannel.RELEASE
        }
        assertEquals(expected.name, BuildConfig.CHANNEL)
        val channel = Proven.releaseChannelFor(BuildConfig.CHANNEL)
        assertEquals(expected, channel)
        assertEquals(expected == ReleaseChannel.REVIEW, ChannelPolicy.allows(Stage.REPORT, channel))
        assertEquals(expected != ReleaseChannel.RELEASE, ChannelPolicy.allows(Stage.BETA, channel))
        assertEquals(true, ChannelPolicy.allows(Stage.STABLE, channel))
    }
}
