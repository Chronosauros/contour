package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.ui.UiText

/** Read the same profile and slot facts for the title, picker and send control. */
internal fun tunePlayback(p: Profile, device: AppSession, sender: Sender): TunePlayback {
    val target = TuneTarget(
        link = device.link,
        readOnly = device.readOnly,
        slotPicker = device.slotPicker,
        playingSlot = device.playingSlot,
        chosenSlot = device.chosenSlot,
        destinationSlot = device.destinationSlot(),
        playingPreset = device.playingPreset,
        needsUac2 = device.caps?.uac2Control != null,
        following = device.follower.wanted != null,
    )
    return TunePlayback(
        target = target,
        matchesRead = sender.isOnDac(p),
        chosenMatches = target.chosenSlot?.let { device.holds(it, p) } == true,
        busy = device.busy,
    )
}

internal fun sendStatus(p: Profile, device: AppSession, sender: Sender) = SendStatus(
    verifyingSave = device.verifyingSave,
    sending = sender.sendingId == p.id,
    transferring = device.transferring,
    reading = device.reading,
    scanning = device.scanning,
    hasRead = device.snapshot != null,
    failed = sender.failedFor(p),
    viaBluetooth = device.viaBluetooth,
    preset = sender.presetFoot(p),
)

internal fun TuneButton.label(device: AppSession): UiText = when (this) {
    TuneButton.TapToConnect -> UiText.res(R.string.hold_tap_to_connect)
    TuneButton.Saving -> UiText.res(R.string.hold_saving)
    TuneButton.Reading -> UiText.res(R.string.dac_footer_reading)
    TuneButton.NoDac -> UiText.res(R.string.hold_no_dac)
    is TuneButton.ReadOnly -> UiText.res(R.string.dac_read_only)
    TuneButton.ChooseSlot -> UiText.res(R.string.hold_choose_slot)
    is TuneButton.Preset -> UiText.Plain(label)
    TuneButton.TapToRead -> UiText.res(R.string.hold_tap_to_read)
    is TuneButton.Blocked -> device.blockLabel(issues)
    TuneButton.Failed -> UiText.res(R.string.hold_failed)
    // No cable to pull over Bluetooth.
    is TuneButton.OnDac -> UiText.res(if (viaBluetooth || away) R.string.tune_on_dac_marker else R.string.hold_on_dac)
    TuneButton.Send -> UiText.res(R.string.hold_send)
}
