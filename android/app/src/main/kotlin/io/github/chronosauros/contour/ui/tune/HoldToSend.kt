package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.asString
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.rememberShadowSteps
import io.github.chronosauros.contour.ui.steppedShadow
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.model.Link
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What HOLD TO SEND is: the touch handler and the colours go by the kind, never by the words of the label. */
enum class HoldKind { TAP_TO_CONNECT, SAVING, NO_DAC, READ_ONLY, CHOOSE_SLOT, PRESET, TAP_TO_READ, BLOCKED, FAILED, ON_DAC, SEND }

/**
 * What HOLD TO SEND shows for [p] now, and why. [kind] says what the button is and [eqBlocked] is the state the touch handler keys on (the EQ cannot be sent),
 * [issues] the full list behind it; the [label] is only how that is worded and never decides what a touch does.
 */
data class HoldView(
    val kind: HoldKind, val label: UiText, val eqBlocked: Boolean = false, val issues: List<String> = emptyList(),
    /** [HoldKind.PRESET] only: the bank is the profile on screen (the orange style, else the neutral one). */
    val onDac: Boolean = false,
)

fun holdView(p: Profile, device: AppSession, sender: Sender, issues: List<String>): HoldView {
    // After a SAVE reboot, wait for a new read and offer permission if required.
    if (device.verifyingSave) return if (device.tapToConnect) HoldView(HoldKind.TAP_TO_CONNECT, UiText.res(R.string.hold_tap_to_connect)) else HoldView(HoldKind.SAVING, UiText.res(R.string.hold_saving))
    // A send, the DAC following a slot tap, the connect read, a rename: every DAC transfer the user can see (not the background scan alone).
    // (SAVING: white, an orange fill grows - a send: the frames written, [Sender.sendProgress]; the rest: a time ramp.)
    if (sender.sendingId == p.id || device.transferring) return HoldView(HoldKind.SAVING, UiText.res(R.string.hold_saving))
    // Something to connect -> TAP TO CONNECT; nothing attached -> NO DAC (owner, 14.10.2026).
    if (device.tapToConnect) return HoldView(HoldKind.TAP_TO_CONNECT, UiText.res(R.string.hold_tap_to_connect))
    if (device.link == Link.NO_DAC) return HoldView(HoldKind.NO_DAC, UiText.res(R.string.hold_no_dac))
    // Read-only EQ has no hold or send, even when some DAC settings are writable.
    if (device.readOnly) return HoldView(HoldKind.READ_ONLY, UiText.res(R.string.dac_read_only), eqBlocked = true, issues = issues)
    // Choose a USER slot before the first send from a factory preset.
    if (device.slotPicker && (device.chosenSlot == null || device.destinationSlot() == null)) return HoldView(HoldKind.CHOOSE_SLOT, UiText.res(R.string.hold_choose_slot), eqBlocked = true)
    // Show the firmware preset until the first profile selection or edit.
    sender.presetFoot(p)?.let { return HoldView(HoldKind.PRESET, UiText.Plain(it), onDac = sender.isOnDac(p)) }
    // A tap requests the missing read.
    if (device.snapshot == null) return HoldView(HoldKind.TAP_TO_READ, UiText.res(R.string.hold_tap_to_read))
    if (issues.isNotEmpty()) {
        // The fit supplies the blocking reason.
        val label = device.blockLabel(issues)
        return HoldView(HoldKind.BLOCKED, label, eqBlocked = true, issues = issues)
    }
    return when {
        sender.failedFor(p) -> HoldView(HoldKind.FAILED, UiText.res(R.string.hold_failed))
        // Answers "can I unplug now?" (owner, 14.10.2026): only once nothing runs on the DAC. Still holdable to send again.
        !device.busy && !device.scanning && playsOnDac(device, sender, p) -> HoldView(HoldKind.ON_DAC, UiText.res(if (device.viaBluetooth) R.string.tune_on_dac_marker else R.string.hold_on_dac)) // no cable to pull over Bluetooth
        else -> HoldView(HoldKind.SEND, UiText.res(R.string.hold_send))
    }
}

private const val HOLD_MS = 700

/** A transfer that is not a send fills to this mark on its expected time; the rest of the fill comes when it ends. */
private const val TRANSFER_RAMP_TO = 0.85f

/**
 * HOLD TO SEND: hold 700 ms, a shade fills left to right while the haptics draw a bow (one composition built at the touch-down,
 * [io.github.chronosauros.contour.ui.kit.Haptics.holdStart]) and the button sinks towards the page, a click and a fall at full (the shot), then send and verify, a thud when the
 * DAC confirms it (owner 14.11.2026). The only place in the app (besides the service
 * screen) that writes to the DAC. White while it can send (orange fills it as it is held) and while it saves (the orange fill
 * follows the real write progress), orange once the profile is on the DAC; grey for FAILED / TAP TO CONNECT;
 * flat grey (no shadow) for NO DAC.
 */
@Composable
fun HoldToSend(model: AppModel, p: Profile, device: AppSession, sender: Sender, issues: List<String>, onDetails: () -> Unit, onPresets: () -> Unit = {}, modifier: Modifier = Modifier) {
    val haptics = LocalHaptics.current
    val c = pal
    val scope = rememberCoroutineScope()
    val fill = remember { Animatable(0f) }
    val view = holdView(p, device, sender, issues)
    val label = view.label.asString()
    val kindNow = rememberUpdatedState(view.kind)
    val eqBlockedNow = rememberUpdatedState(view.eqBlocked)
    val presetNow = rememberUpdatedState(view.kind == HoldKind.PRESET)
    val presets = rememberUpdatedState(onPresets)
    val profile = rememberUpdatedState(p)
    val details = rememberUpdatedState(onDetails)
    // White while it can send and orange fills it as it is held; orange once the profile is on the DAC (as the slot pill, owner 14.10.2026).
    val saving = view.kind == HoldKind.SAVING
    val white = view.kind == HoldKind.SEND || saving
    val orange = view.kind == HoldKind.ON_DAC || (view.kind == HoldKind.PRESET && view.onDac)
    // The fill of the saving state, never backwards within one continuous period: a send follows its real frame progress; any other
    // transfer ramps to 85 % over its expected time (chained transfers extend it), then to 100 % when it ends.
    val shown = remember { Animatable(0f) }
    val sending = sender.sendingId == p.id
    LaunchedEffect(saving) { if (!saving) shown.snapTo(0f) }
    // The end of a send this button started (owner 14.11.2026): the thud when the DAC confirmed it, the failure pattern when it did not - once per send.
    var sendAwaited by remember(p.id) { mutableStateOf(false) }
    LaunchedEffect(p.id, sending, sendAwaited) {
        if (sendAwaited && !sending) {
            sendAwaited = false
            if (sender.failedId == p.id) haptics.fail() else haptics.land()
        }
    }
    LaunchedEffect(saving, sending, sender.sendProgress) {
        if (saving && sending && sender.sendProgress > shown.value) shown.animateTo(sender.sendProgress, tween(150))
    }
    LaunchedEffect(saving, sending) {
        if (saving && !sending && shown.value < TRANSFER_RAMP_TO)
            shown.animateTo(TRANSFER_RAMP_TO, tween(700, easing = LinearEasing))
    }
    val flat = view.kind == HoldKind.NO_DAC
    val shape = RoundedCornerShape(Radii.L)
    // a few shadow bitmaps for the whole hold, not a new one per frame (Theme.kt, ShadowSteps)
    val holdShadow = rememberShadowSteps(shape, c.shadow)
    Box(
        modifier
            .fillMaxWidth()
            .then(
                if (flat) Modifier
                // sinks while held: the shadow tightens as the fill runs
                else Modifier.steppedShadow(
                    holdShadow,
                    radiusDp = { 14f * (1f - 0.6f * fill.value) },
                    offsetYDp = { 5f * (1f - 0.7f * fill.value) },
                    alpha = { 0.55f * c.shadowAlpha },
                ),
            )
            .clip(shape)
            .background(if (orange) c.accent else if (white) c.fill else c.surface2)
            .testTag("hold_to_send")
            .pointerInput(device) { // reads the live profile, touches, slot and epoch at touch-down: no restart per drag step
                awaitEachGesture {
                    val down = awaitFirstDown()
                    // Only this EQ on this connection and slot can be sent by this hold.
                    val held = profile.value
                    val heldTouches = model.touches // also catches an edit and undo before the next composition
                    val heldSlot = device.destinationSlot()
                    val heldEpoch = device.connectionEpoch
                    down.consume()
                    if (eqBlockedNow.value) { haptics.reject(); return@awaitEachGesture }
                    // Tapping the preset opens its controls on the DAC page.
                    if (presetNow.value) {
                        if (waitUp(down)) { haptics.tap(); presets.value() }
                        return@awaitEachGesture
                    }
                    // A slot tap is reading the DAC: no send until it is done.
                    if (device.busy && !device.tapToConnect && kindNow.value != HoldKind.SAVING) { haptics.reject(); return@awaitEachGesture }
                    when (kindNow.value) {
                        HoldKind.SAVING -> return@awaitEachGesture
                        HoldKind.NO_DAC -> {
                            if (waitUp(down) && !device.connect()) haptics.reject()
                            return@awaitEachGesture
                        }
                        HoldKind.TAP_TO_CONNECT, HoldKind.TAP_TO_READ -> {
                            if (waitUp(down) && !device.connect()) haptics.reject()
                            return@awaitEachGesture
                        }
                        else -> Unit
                    }
                    val failed = kindNow.value == HoldKind.FAILED
                    // The whole build-up is ONE composition built now (owner 14.11.2026): a later vibrate() would cut it, so nothing ticks per frame.
                    haptics.holdStart(HOLD_MS)
                    val job: Job = scope.launch {
                        fill.snapTo(0f)
                        fill.animateTo(1f, tween(HOLD_MS, easing = LinearEasing))
                    }
                    var finished = false
                    var holdLive = true // the build-up still plays: a cancelled gesture must stop it, a finished one must not cut the release
                    try {
                        var quick = false
                        val done = withTimeoutOrNull(HOLD_MS.toLong() + 20) {
                            waitUp(down) { quick = it < 210L }
                        }
                        if (done == null) {
                            job.cancel()
                            holdLive = false
                            // Decide first, then one haptic (the old click was cut by the reject that followed it): the shot when the send goes, the failure pattern when it cannot.
                            val current = model.current
                            val goes = heldSlot == device.destinationSlot() && heldEpoch == device.connectionEpoch &&
                                heldTouches == model.touches && current != null && current.id == held.id &&
                                current.bands == held.bands && current.preampDb == held.preampDb
                            if (goes && !sender.busy) {
                                haptics.release()
                                sender.send(held)
                                // the end of this send (verified or failed) is felt once the Sender says so, below
                                if (sender.sendingId == held.id) sendAwaited = true
                            } else {
                                if (goes) sender.send(held) // busy: records the failure the label shows
                                sendAwaited = false // this gesture has had its failure haptic: the failedId it just set must not play a second one
                                haptics.fail()
                            }
                            scope.launch { fill.animateTo(0f, tween(250)) }
                            waitUp(down)
                        } else {
                            job.cancel()
                            holdLive = false
                            haptics.holdCancel(fill.value)
                            scope.launch { fill.animateTo(0f, tween(150)) }
                            if (quick && failed && done == true) details.value()
                        }
                        finished = true
                    } finally {
                        job.cancel()
                        if (holdLive) haptics.holdCancel(fill.value)
                        if (!finished) scope.launch { fill.snapTo(0f) }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxHeight()
                // while saving, the hold fill drains into the progress fill instead of dropping to nothing
                .fillMaxWidth(if (saving) maxOf(fill.value, shown.value) else fill.value)
                .background(if (orange) c.onAccent.copy(alpha = 0.18f) else c.accent),
        )
        Text(
            label,
            style = Type.button,
            color = when {
                orange -> Color.White // white on the orange button in both themes (owner, 14.10.2026)
                white -> c.bg
                flat -> c.textMute
                else -> c.text
            },
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
}

/** Only the initiating finger can finish a tap or hold. Leaving the button cancels it. */
private suspend fun AwaitPointerEventScope.waitUp(down: PointerInputChange, onUp: (Long) -> Unit = {}): Boolean {
    while (true) {
        val ch = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return false
        if (ch.isConsumed || ch.position.x < 0f || ch.position.x >= size.width ||
            ch.position.y < 0f || ch.position.y >= size.height) return false
        val released = ch.changedToUp()
        ch.consume()
        if (released) {
            onUp(ch.uptimeMillis - down.uptimeMillis)
            return true
        }
        if (!ch.pressed) return false
    }
}
