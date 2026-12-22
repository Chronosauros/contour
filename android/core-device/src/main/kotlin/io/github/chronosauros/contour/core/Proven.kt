package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.device.ChannelPolicy
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.device.Stage

/** Which build the app is: the release (and beta) code only does what is proven on hardware, the review ("perf") and debug builds also do what is not proven yet. */
enum class BuildChannel { RELEASE, PERF }

/**
 * THE gate of every write, reset and widened limit that no unit has proven yet. One policy, one function:
 *
 *   `Proven.on(flag)` = the feature's own flag is true (proven on hardware), or the build is a review build.
 *
 * Stored filter types and preamp limits come from each device's v2 record. These describe registers,
 * not acoustic measurements. Write verification, shelves and reset have separate evidence.
 *
 * The app sets [releaseChannel] in `Application.onCreate` from BuildConfig.CHANNEL; everything else (the bench, the tests) is a release.
 * A feature that is on only because the build is a review build keeps its "not verified on hardware" wording: the gate decides whether it runs, not what it is called.
 * A release never shows that wording (owner 27.10.2026): it offers what is proven and stays silent about the rest.
 */
object Proven {
    @kotlin.concurrent.Volatile
    var releaseChannel: ReleaseChannel = ReleaseChannel.RELEASE

    fun releaseChannelFor(channelName: String): ReleaseChannel = when (channelName) {
        "REVIEW" -> ReleaseChannel.REVIEW
        "BETA" -> ReleaseChannel.BETA
        else -> ReleaseChannel.RELEASE
    }

    private fun BuildChannel.toReleaseChannel() =
        if (this == BuildChannel.PERF) ReleaseChannel.REVIEW else ReleaseChannel.RELEASE

    // One backing field. Legacy gates must keep beta at release permissions.
    var channel: BuildChannel
        get() = if (ChannelPolicy.allows(Stage.REPORT, releaseChannel)) BuildChannel.PERF else BuildChannel.RELEASE
        set(value) {
            releaseChannel = value.toReleaseChannel()
        }

    /** The channel of an app build type: "perf" (Contour Private) and "debug" are review builds; "release", "beta" and anything unknown are releases. */
    fun channelFor(buildType: String): BuildChannel = if (buildType == "perf" || buildType == "debug") BuildChannel.PERF else BuildChannel.RELEASE

    /** The decision for [channel]: proven features always, unproven ones in a review build only. */
    fun allows(proven: Boolean, channel: BuildChannel): Boolean = proven || channel == BuildChannel.PERF

    /** The decision for this process: true when [proven] is true or this is a review build. */
    fun on(proven: Boolean): Boolean = allows(proven, channel)

    /** Runs [block] on [ch] and puts the channel back (tests). */
    fun <T> asChannel(ch: BuildChannel, block: () -> T): T {
        return asReleaseChannel(ch.toReleaseChannel(), block)
    }

    fun <T> asReleaseChannel(ch: ReleaseChannel, block: () -> T): T {
        val before = releaseChannel
        releaseChannel = ch
        try { return block() } finally { releaseChannel = before }
    }
}
