package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.model.transferFill
import io.github.chronosauros.contour.ui.asString
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.rememberShadowSteps
import io.github.chronosauros.contour.ui.steppedShadow
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.model.AppSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val HOLD_MS = 700

/** The usual time of a transfer that is not a send: a slot switch or a read. It is not measured. */
private const val READ_MS = 1200L

private class SendConfirmation(val profile: Profile, val epoch: Long, val slot: Int, val touches: Int)

/** Open only on release, so the opening press and its repeats never reach the dialog. */
@Composable
private fun Modifier.activateOnRelease(activate: () -> Unit): Modifier {
    var pressed by remember { mutableStateOf<Key?>(null) }
    return onFocusChanged { if (!it.isFocused) pressed = null }
        .onPreviewKeyEvent { event ->
            when (val key = event.key) {
                Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter -> {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) pressed = key
                    if (event.type == KeyEventType.KeyUp && pressed == key) {
                        pressed = null
                        if (!event.nativeKeyEvent.isCanceled) activate()
                    }
                    true
                }
                else -> false
            }
        }
}

/**
 * HOLD TO SEND: hold 700 ms, a shade fills left to right while the haptics draw a bow (one composition built at the touch-down,
 * [io.github.chronosauros.contour.ui.kit.Haptics.holdStart]) and the button sinks towards the page, a click and a fall at full (the shot), then send and verify, a thud when the
 * DAC confirms it (owner 14.11.2026). The only place in the app (besides the service
 * screen) that writes to the DAC. White while it can send (orange fills it as it is held) and while it saves (the orange fill
 * runs on the time a send to this DAC usually takes and closes when the DAC confirms it), orange once the profile is on the DAC; grey for FAILED / TAP TO CONNECT;
 * flat grey (no shadow) for NO DAC.
 */
@Composable
internal fun HoldToSend(
    model: AppModel,
    p: Profile,
    device: AppSession,
    sender: Sender,
    button: TuneButton,
    onDetails: () -> Unit,
    onPresets: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val c = pal
    val scope = rememberCoroutineScope()
    val fill = remember { Animatable(0f) }
    val label = button.label(device).asString()
    val buttonNow = rememberUpdatedState(button)
    val presets = rememberUpdatedState(onPresets)
    val profile = rememberUpdatedState(p)
    val details = rememberUpdatedState(onDetails)
    // White while it can send and orange fills it as it is held; orange once the profile is on the DAC (as the slot pill, owner 14.10.2026).
    val saving = button == TuneButton.Saving || button == TuneButton.Reading // same look, other words
    val white = button == TuneButton.Send || saving
    val orange = button is TuneButton.OnDac || (button is TuneButton.Preset && button.onDac)
    // The fill of the saving state, never backwards within one transfer. It is read in the layout phase: a frame of a long send
    // must not recompose the button.
    var shown by remember { mutableFloatStateOf(0f) }
    val sending = sender.sendingId == p.id
    val confirmed = sending && sender.confirmed
    LaunchedEffect(saving, sending, confirmed) {
        if (saving && confirmed) {
            animate(shown, 1f, animationSpec = tween(150)) { value, _ -> shown = value }
            return@LaunchedEffect
        }
        shown = if (saving && sending) sender.sendProgress else 0f
        if (!saving) return@LaunchedEffect
        val start = withFrameMillis { it }
        while (true) withFrameMillis { now ->
            shown = if (sending) sender.sendProgress
                else maxOf(shown, transferFill(now - start, READ_MS * device.follower.switches))
        }
    }
    // The end of a send this button started (owner 14.11.2026): the thud when the DAC confirmed it, the failure pattern when it did not - once per send.
    var sendAwaited by remember(p.id) { mutableStateOf(false) }
    var pending by remember { mutableStateOf<SendConfirmation?>(null) }
    DisposableEffect(device) { onDispose { pending = null } }
    val action = button.touch(device.busy, device.tapToConnect)
    val enabled = action != HoldAction.WAIT && action != HoldAction.REJECT
    val sendLabel = stringResource(R.string.action_send)

    fun liveAction(): HoldAction {
        val current = model.current ?: return HoldAction.REJECT
        if (current != p) return HoldAction.REJECT
        val playback = tunePlayback(current, device, sender)
        val issues = if (playback.target.checkIssues) device.sendIssues(current) else emptyList()
        return tuneButton(playback, sendStatus(current, device, sender), issues)
            .touch(device.busy, device.tapToConnect)
    }

    fun activate() {
        if (pending != null || liveAction() != action) return
        when (action) {
            HoldAction.CONNECT -> if (!device.connect()) haptics.reject()
            HoldAction.PRESETS -> { haptics.tap(); presets.value() }
            HoldAction.HOLD -> {
                if (sender.busy || device.connected == null) return
                val slot = device.destinationSlot() ?: return
                pending = SendConfirmation(p, device.connectionEpoch, slot, model.touches)
            }
            HoldAction.WAIT, HoldAction.REJECT -> Unit
        }
    }

    pending?.let { request ->
        fun valid() = !sender.busy && device.connectionEpoch == request.epoch &&
            device.destinationSlot() == request.slot && model.touches == request.touches &&
            model.current == request.profile && p == request.profile && action == HoldAction.HOLD

        fun dismiss() { if (pending === request) pending = null }
        if (!valid()) {
            SideEffect { dismiss() }
        } else {
            val slot = request.slot
            val slotLabel = device.slotLabels[slot]?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.tune_slot_fallback_label, slot)
            val slotName = if (device.slotNames) device.slotName(slot)?.takeIf { it.isNotBlank() } ?: slotLabel else slotLabel
            val cancel = remember { FocusRequester() }
            fun confirm() {
                if (pending !== request) return
                pending = null
                if (!valid() || liveAction() != HoldAction.HOLD) return
                haptics.release()
                sender.send(request.profile)
                if (sender.sendingId == request.profile.id) sendAwaited = true
            }
            AlertDialog(
                onDismissRequest = ::dismiss,
                shape = RoundedCornerShape(Radii.L),
                containerColor = c.surface2,
                titleContentColor = c.text,
                textContentColor = c.textDim,
                title = { Text(stringResource(R.string.hold_confirm_title), style = Type.rowName) },
                text = {
                    Text(stringResource(R.string.hold_confirm_question, request.profile.name, slotName, device.protocol.caps.name))
                },
                confirmButton = {
                    TextButton(onClick = ::confirm, modifier = Modifier.activateOnRelease(::confirm)) {
                        Text(sendLabel, style = Type.segment, color = c.accent)
                    }
                },
                dismissButton = {
                    TextButton(onClick = ::dismiss, modifier = Modifier.focusRequester(cancel).activateOnRelease(::dismiss)) {
                        Text(stringResource(R.string.action_cancel), style = Type.segment, color = c.textDim)
                    }
                    LaunchedEffect(cancel) { cancel.requestFocus() }
                },
            )
        }
    }
    LaunchedEffect(p.id, sending, sendAwaited) {
        if (sendAwaited && !sending) {
            sendAwaited = false
            if (sender.failedId == p.id) haptics.fail() else haptics.land()
        }
    }
    val flat = button == TuneButton.NoDac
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
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (enabled) onClick(label = sendLabel.takeIf { action == HoldAction.HOLD }) { activate(); true }
                else disabled()
            }
            // ::activate compares equal across recompositions even when the captured action or profile changes.
            .activateOnRelease { activate() }
            .focusable(enabled)
            .pointerInput(device) { // reads the live profile, touches, slot and epoch at touch-down: no restart per drag step
                awaitEachGesture {
                    val down = awaitFirstDown()
                    // Only this EQ on this connection and slot can be sent by this hold.
                    val held = profile.value
                    val heldTouches = model.touches // also catches an edit and undo before the next composition
                    val heldSlot = device.destinationSlot()
                    val heldEpoch = device.connectionEpoch
                    down.consume()
                    val currentButton = buttonNow.value
                    when (currentButton.touch(device.busy, device.tapToConnect)) {
                        HoldAction.REJECT -> { haptics.reject(); return@awaitEachGesture }
                        HoldAction.WAIT -> return@awaitEachGesture
                        HoldAction.PRESETS -> {
                            if (waitUp(down)) { haptics.tap(); presets.value() }
                            return@awaitEachGesture
                        }
                        HoldAction.CONNECT -> {
                            if (waitUp(down) && !device.connect()) haptics.reject()
                            return@awaitEachGesture
                        }
                        HoldAction.HOLD -> Unit
                    }
                    val failed = currentButton == TuneButton.Failed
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
                .layout { box, room ->
                    val width = (room.maxWidth * if (saving) maxOf(fill.value, shown) else fill.value).roundToInt()
                    val placed = box.measure(room.copy(minWidth = width, maxWidth = width))
                    layout(width, placed.height) { placed.place(0, 0) }
                }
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
