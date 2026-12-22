package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.model.Link
import io.github.chronosauros.contour.ui.tune.TuneButton.*

/** A factory bank may be playing while the only write destination is Custom. */
internal data class TuneTarget(
    val link: Link,
    val readOnly: Boolean,
    val slotPicker: Boolean,
    val playingSlot: Int?,
    val chosenSlot: Int?,
    val destinationSlot: Int?,
    val playingPreset: Int? = null,
    val needsUac2: Boolean = false,
    /** The DAC is still on its way to the slot tapped last. What it plays says nothing about the pill. */
    val following: Boolean = false,
) {
    /** A factory preset plays while the pill marks the slot HOLD TO SEND writes. */
    val presetElsewhere get() = playingPreset != null && chosenSlot != playingPreset
    val showSlots get() = link == Link.CONNECTED && slotPicker
    val needsSlot get() = slotPicker && (chosenSlot == null || destinationSlot == null)
    val checkIssues get() = link == Link.CONNECTED && (!slotPicker || destinationSlot != null || readOnly)
    // READ ONLY stands alone, unless the person can end it: a DAC that needs UAC 2.0 says so.
    val showIssue get() = checkIssues && (!readOnly || needsUac2)
}

/**
 * Both matches refer to the profile being edited, including its current EQ.
 * [matchesRead] includes published preset curves. A preset name or a write destination alone proves nothing.
 */
internal data class TunePlayback(
    val target: TuneTarget,
    val matchesRead: Boolean,
    val chosenMatches: Boolean,
    val busy: Boolean,
) {
    // A selected slot can be highlighted while the DAC is following a tap.
    private val selectedMatch get() = target.chosenSlot != null && chosenMatches
    val highlightSlot get() = matchesRead && !target.presetElsewhere && !target.following || selectedMatch
    val onDac get() = target.link == Link.CONNECTED &&
        !target.following && (matchesRead || (target.playingSlot != null || busy) && selectedMatch)

    fun title(profileName: String, localSlotTitle: String?, openedSlotName: String?): String =
        (if (onDac) localSlotTitle else openedSlotName) ?: profileName
}

internal data class SendStatus(
    val verifyingSave: Boolean,
    val sending: Boolean,
    val transferring: Boolean,
    val reading: Boolean,
    val scanning: Boolean,
    val hasRead: Boolean,
    val failed: Boolean,
    val viaBluetooth: Boolean,
    val preset: String?,
)

internal enum class HoldAction { REJECT, WAIT, CONNECT, PRESETS, HOLD }

/** What the bottom control does is independent of its translated label. */
internal sealed class TuneButton(private val action: HoldAction) {
    data object TapToConnect : TuneButton(HoldAction.CONNECT)
    data object Saving : TuneButton(HoldAction.WAIT)
    data object Reading : TuneButton(HoldAction.WAIT)
    data object NoDac : TuneButton(HoldAction.CONNECT)
    data class ReadOnly(val issues: List<String>) : TuneButton(HoldAction.REJECT)
    data object ChooseSlot : TuneButton(HoldAction.REJECT)
    data class Preset(val label: String, val onDac: Boolean) : TuneButton(HoldAction.PRESETS)
    data object TapToRead : TuneButton(HoldAction.CONNECT)
    data class Blocked(val issues: List<String>) : TuneButton(HoldAction.REJECT)
    data object Failed : TuneButton(HoldAction.HOLD)
    /** [away]: the DAC still reads its other slots and plays them meanwhile. The EQ is on it, the cable has to stay. */
    data class OnDac(val viaBluetooth: Boolean, val away: Boolean = false) : TuneButton(HoldAction.HOLD)
    data object Send : TuneButton(HoldAction.HOLD)

    /** Recheck activity at finger down. Presets still navigate and saving ignores touches. */
    fun touch(busy: Boolean, tapToConnect: Boolean): HoldAction = when {
        action == HoldAction.PRESETS || action == HoldAction.WAIT -> action
        busy && !tapToConnect -> HoldAction.REJECT
        else -> action
    }
}

internal fun tuneButton(playback: TunePlayback, status: SendStatus, issues: List<String>): TuneButton {
    val target = playback.target
    val connect = target.link == Link.NEEDS_PERMISSION
    return when {
        // After a SAVE reboot, wait for a new read and offer permission if required.
        status.verifyingSave -> if (connect) TapToConnect else Saving
        status.sending -> Saving
        status.transferring -> if (status.reading) Reading else Saving
        connect -> TapToConnect
        target.link == Link.NO_DAC -> NoDac
        target.readOnly -> ReadOnly(issues)
        target.needsSlot -> ChooseSlot
        status.preset != null -> Preset(status.preset, playback.matchesRead)
        !status.hasRead -> TapToRead
        issues.isNotEmpty() -> Blocked(issues)
        status.failed -> Failed
        // Only offer the unplug message when nothing is running. A repeat send is still possible.
        !playback.busy && playback.onDac && !target.presetElsewhere -> OnDac(status.viaBluetooth, away = status.scanning)
        else -> Send
    }
}
