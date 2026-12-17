package io.github.chronosauros.contour.device

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.serialization.json.Json

class ChannelPolicyTest {
    @Test
    fun visibilityAndWatchForAllChannels() {
        val allowed = mapOf(
            ReleaseChannel.RELEASE to setOf(Stage.STABLE),
            ReleaseChannel.BETA to setOf(Stage.BETA, Stage.STABLE),
            ReleaseChannel.REVIEW to setOf(Stage.REPORT, Stage.BETA, Stage.STABLE),
        )
        val watched = mapOf(
            ReleaseChannel.RELEASE to emptySet(),
            ReleaseChannel.BETA to setOf(Stage.BETA),
            ReleaseChannel.REVIEW to setOf(Stage.REPORT, Stage.BETA),
        )
        for (stage in Stage.entries) {
            assertEquals("\"${stage.name.lowercase()}\"", Json.encodeToString(stage))
            for (channel in ReleaseChannel.entries) {
                val case = "$stage / $channel"
                assertEquals(stage in allowed.getValue(channel), ChannelPolicy.allows(stage, channel), case)
                assertEquals(stage in watched.getValue(channel), ChannelPolicy.requiresTesterWatch(stage, channel, false), case)
                assertFalse(ChannelPolicy.requiresTesterWatch(stage, channel, true), case)
            }
        }
    }
}
