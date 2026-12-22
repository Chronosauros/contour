package io.github.chronosauros.contour.device

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class ReleaseChannel { RELEASE, BETA, REVIEW }

@Serializable
enum class Stage {
    @SerialName("report") REPORT,
    @SerialName("beta") BETA,
    @SerialName("stable") STABLE,
}

object ChannelPolicy {
    fun allows(stage: Stage, channel: ReleaseChannel): Boolean = when (channel) {
        ReleaseChannel.RELEASE -> stage == Stage.STABLE
        ReleaseChannel.BETA -> stage == Stage.STABLE || stage == Stage.BETA
        ReleaseChannel.REVIEW -> true
    }

    fun requiresTesterWatch(stage: Stage, channel: ReleaseChannel, hardwareVerified: Boolean): Boolean =
        !hardwareVerified && stage != Stage.STABLE && allows(stage, channel)
}
