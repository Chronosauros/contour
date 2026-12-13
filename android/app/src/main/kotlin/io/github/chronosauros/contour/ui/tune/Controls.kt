package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.semantics
import io.github.chronosauros.contour.core.DevicePlan
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.native.FamilyDevices
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import android.os.SystemClock
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.asString
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.rememberShadowSteps
import io.github.chronosauros.contour.ui.steppedShadow
import io.github.chronosauros.contour.ui.kit.LiftGuard
import io.github.chronosauros.contour.ui.kit.placeFill
import io.github.chronosauros.contour.ui.kit.sliderSign
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.LocalPagerLock
import io.github.chronosauros.contour.ui.kit.QFeel
import io.github.chronosauros.contour.ui.kit.Scale
import io.github.chronosauros.contour.ui.kit.FreqFeel
import io.github.chronosauros.contour.ui.kit.GainFeel
import io.github.chronosauros.contour.ui.kit.detectHorizontalDragWithEnds
import io.github.chronosauros.contour.ui.kit.holdsPager
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink
import io.github.chronosauros.contour.usb.DeviceController
import io.github.chronosauros.contour.usb.Link
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val SPEED_FINE = 0.25f // dp per ms
private const val SPEED_FAST = 1.8f

/** PREAMP's speed ramp: 0 at or below [SPEED_FINE], 1 at or above [SPEED_FAST], smooth between. */
internal fun speedRamp(speedDp: Float): Float {
    val t = ((speedDp - SPEED_FINE) / (SPEED_FAST - SPEED_FINE)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

/** From [a] at [s] = 0 to [b] at 1, evenly in ratio: each step of speed multiplies the gain by the same amount. */
internal fun ratioLerp(a: Float, b: Float, s: Float): Float = a * (b / a).pow(s)

/**
 * FREQ / GAIN / Q drag, ported from EQ Sweep's Bands table (owner 03.10: refined further there). The value moves
 * a fixed amount per dp of finger travel, whatever the slider's width - an octave per 60 dp (FREQ), 1 dB per
 * 10 dp (GAIN), a factor of 2 per 80 dp (Q) - times a multiplier by smoothed finger speed: a slow finger (at or
 * below 0.25 dp/ms) gets 0.1 (0.1 dB per 10 dp; FREQ at most [Scale.fineMax] Hz a dp, so the top octave stays
 * adjustable), easing gently into 1.25 at a normal 0.6 dp/ms (-10 to +10 dB in about 160 dp) and 1.5 at a quick
 * 1.2 dp/ms. Replaces 26.09's fill-relative gain (0.1 - 2.2 of the track over 0.25 - 1.8 dp/ms).
 */
internal class BandDrag(private val param: Param, initial: Double, private val scale: Scale = param.scale!!) {
    private var raw = initial
    private var speed = 0f

    /** The smoothed finger speed in dp per ms; [io.github.chronosauros.contour.ui.kit.GainFeel] takes it (owner 14.11.2026). */
    val speedDp: Float get() = speed

    /** The last [move] pushed past an end of the scale. */
    var pastEnd = false
        private set

    val value: Double get() = scale.quantize(raw)

    fun move(dxDp: Float, dtMs: Long): Double {
        speed = 0.6f * speed + 0.4f * (abs(dxDp) / dtMs.coerceAtLeast(1L))
        val slow = scale.fineMax?.takeIf { param == Param.FREQ }
            ?.let { minOf(SLOW, it * 60.0 / (raw * ln(2.0))) } ?: SLOW
        val gain = if (speed <= 0.6f) {
            blend(slow, 1.25, ((speed - 0.25f) / (0.6f - 0.25f)).coerceIn(0f, 1f).pow(1.15f))
        } else {
            blend(1.25, 1.5, (speed - 0.6f) / (1.2f - 0.6f))
        }
        val dx = dxDp * gain
        val next = when (param) {
            Param.FREQ -> raw * 2.0.pow(dx / 60.0)
            Param.GAIN -> raw + dx / 10.0
            Param.Q -> raw * 2.0.pow(dx / 80.0)
            Param.PREAMP -> error("PREAMP has its own drag")
        }
        pastEnd = next < scale.min || next > scale.max
        raw = next.coerceIn(scale.min, scale.max)
        return value
    }

    private fun blend(from: Double, to: Double, progress: Float): Double {
        val t = progress.coerceIn(0f, 1f).toDouble()
        return from + (to - from) * t * t * (3 - 2 * t)
    }

    private companion object {
        const val SLOW = 0.1
    }
}

/**
 * A tall horizontal slider with RELATIVE drag: touch-down never moves the value, the drag moves it by the
 * distance moved, scaled by finger speed ([BandDrag]). The value is the light fill in a pressed-in track;
 * at the minimum the fill is a square nub. Quantized; haptics: GAIN by [GainFeel], FREQ by [FreqFeel], Q by [QFeel] (owner 14.11.2026, haptics design).
 * Lifting the finger off a value keeps that value ([LiftGuard]). Horizontal drags inside it never reach the pager.
 *
 * [scale] is the connected DAC's range: the drag stops at its ends and ticks at its marks (1.6.5 dragged on the default scale whatever the DAC, so GAIN
 * stopped at +-10 dB on a DAC that takes -24..+12, and a value beyond +-10 jumped to it at the first touch). [owner] names what the value belongs to
 * (the band): when it changes under a finger - another finger picked another band - the drag in progress ends instead of writing into the new one.
 */
@Composable
fun RelSlider(param: Param, value: Double, onChange: (Double) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, scale: Scale = param.scale!!, owner: Any? = null, gainStep: Double? = null) {
    val haptics = LocalHaptics.current
    val pagerLock = LocalPagerLock.current
    val p = pal
    val v = rememberUpdatedState(value)
    val change = rememberUpdatedState(onChange)
    val shape = RoundedCornerShape(Radii.M)
    val description = stringResource(R.string.slider_description, param.label.asString())
    // -1 on a right-to-left phone: the slider is mirrored there, a finger moving left raises the value ([io.github.chronosauros.contour.ui.kit.MIRROR_VALUE_SLIDERS])
    val sign = sliderSign()
    Box(
        modifier
            .testTag("slider_${param.name.lowercase()}")
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), scale.min.toFloat()..scale.max.toFloat())
                if (!enabled) disabled()
                setProgress { requested ->
                    if (!enabled || !requested.isFinite()) false else {
                        val next = scale.quantize(requested.toDouble().coerceIn(scale.min, scale.max))
                        if (next != value) onChange(next)
                        true
                    }
                }
            }
            .then(if (enabled) Modifier.holdsPager(pagerLock) else Modifier)
            .pointerInput(param, enabled, scale.min, scale.max, owner, sign, gainStep) {
                if (!enabled) return@pointerInput
                val guard = LiftGuard<Double>(density, param.name)
                var drag = BandDrag(param, v.value, scale)
                // Drag haptics by parameter: [GainFeel], [FreqFeel], [QFeel] (rounds 1, 2 and 4 of the haptics design, 14.11.2026).
                val gainFeel = if (param == Param.GAIN) GainFeel(haptics, scale) else null
                val freqFeel = if (param == Param.FREQ) FreqFeel(haptics, scale) else null
                val qFeel = if (param == Param.Q) QFeel(haptics, scale) else null
                detectHorizontalDragWithEnds(
                    onDown = { if (gainFeel != null || freqFeel != null || qFeel != null) haptics.grab() },
                    onStart = { down ->
                        drag = BandDrag(param, v.value, scale)
                        gainFeel?.start(v.value)
                        freqFeel?.start(v.value)
                        qFeel?.start(v.value)
                        guard.start(down.uptimeMillis, down.position, v.value)
                    },
                    onEnd = { up -> if (up != null) guard.release(up)?.let { change.value(it) } },
                ) { ch, dx ->
                    ch.consume()
                    val next = drag.move(sign * dx / density, ch.uptimeMillis - ch.previousUptimeMillis).onGainGrid(gainStep)
                    if (next != guard.lastValue) change.value(next)
                    guard.move(ch.uptimeMillis, ch.position, next)
                    // no haptics while the finger lifts ([LiftGuard.settling])
                    if (!guard.settling(ch.uptimeMillis)) {
                        gainFeel?.move(next, drag.pastEnd, drag.speedDp)
                        freqFeel?.move(next, drag.pastEnd, drag.speedDp)
                        qFeel?.move(next, drag.pastEnd, drag.speedDp)
                    }
                }
            }
            .clip(shape)
            .background(p.track)
            .sink(shape),
    ) {
        Box(
            Modifier
                .layout { m, c ->
                    val h = c.maxHeight
                    val w = (h + (c.maxWidth - h) * scale.toPos(v.value)).roundToInt().coerceIn(h, c.maxWidth)
                    val pl = m.measure(Constraints.fixed(w, h))
                    // the fill starts at the slider's low end whatever the layout direction ([placeFill])
                    layout(c.maxWidth, h) { placeFill(pl) }
                }
                .lift(shape, Lift.RAISED)
                .background(p.fill, shape),
        )
    }
}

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

fun holdView(p: Profile, device: DeviceController, sender: Sender, issues: List<String>): HoldView {
    // A write that ended at SAVE (Allegro Mini) is not proven until the DAC is back and read: saving, or TAP TO CONNECT when the system needs a tap to let it in again.
    if (device.verifyingSave) return if (device.tapToConnect) HoldView(HoldKind.TAP_TO_CONNECT, UiText.res(R.string.hold_tap_to_connect)) else HoldView(HoldKind.SAVING, UiText.res(R.string.hold_saving))
    // A send, the DAC following a slot tap, the connect read, a rename: every DAC transfer the user can see (not the background scan alone).
    // (SAVING: white, an orange fill grows - a send: the frames written, [Sender.sendProgress]; the rest: a time ramp.)
    if (sender.sendingId == p.id || device.transferring) return HoldView(HoldKind.SAVING, UiText.res(R.string.hold_saving))
    // Something to connect -> TAP TO CONNECT; nothing attached -> NO DAC (owner, 14.10.2026).
    if (device.tapToConnect) return HoldView(HoldKind.TAP_TO_CONNECT, UiText.res(R.string.hold_tap_to_connect))
    if (device.link == Link.NO_DAC) return HoldView(HoldKind.NO_DAC, UiText.res(R.string.hold_no_dac))
    // Read-only EQ has no hold or send, even when some DAC settings are writable.
    if (device.protocol.eqReadOnly) return HoldView(HoldKind.READ_ONLY, UiText.Core(FamilyDevices.readOnlyLabel(device.protocol)), eqBlocked = true, issues = issues)
    // A slot DAC with no slot chosen yet (a SnowSky right after plug-in, a stock preset): a tap on a slot chooses where HOLD TO SEND writes.
    if (device.slotPicker && (device.chosenSlot == null || device.destinationSlot() == null)) return HoldView(HoldKind.CHOOSE_SLOT, UiText.res(R.string.hold_choose_slot), eqBlocked = true)
    // DUSK-SP: until a profile is picked, imported or edited after the last read or send, the foot names the cable's preset instead of offering a send (this is the foot label logic of that cable)
    sender.presetFoot(p)?.let { return HoldView(HoldKind.PRESET, UiText.Plain(it), onDac = sender.isOnDac(p)) } // the preset's own name (CUSTOM EQ, DUSK-DEFAULT): the maker's words
    // A FiiO DAC whose state is not read yet: a tap reads it, not a dead READ THE DAC FIRST (owner, 14.10.2026).
    if (issues.singleOrNull() == FamilyDevices.READ_FIRST) return HoldView(HoldKind.TAP_TO_READ, UiText.res(R.string.hold_tap_to_read))
    if (issues.isNotEmpty()) {
        // Native DACs (FiiO) say which band or the preamp is out of range; Micro and Max keep the generic wording.
        val label = if (device.protocol.native) UiText.Core(DeviceTarget.blockLabel(issues)) else UiText.res(R.string.core_label_invalid_eq_edit_band)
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
fun HoldToSend(model: AppModel, p: Profile, device: DeviceController, sender: Sender, issues: List<String>, onDetails: () -> Unit, onPresets: () -> Unit = {}, modifier: Modifier = Modifier) {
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
    // The full issue list goes to the USB log once per block, so a logcat capture shows why a send is blocked.
    LaunchedEffect(view.issues) { device.logSendBlock(view.issues) }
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
    LaunchedEffect(saving, sending, device.transferActive, device.transferEndMs) {
        if (!saving || sending) return@LaunchedEffect
        if (!device.transferActive) {
            if (shown.value < 1f) shown.animateTo(1f, tween(150))
        } else if (shown.value < TRANSFER_RAMP_TO) {
            val left = (device.transferEndMs - SystemClock.elapsedRealtime()).coerceAtLeast(120L).toInt()
            shown.animateTo(TRANSFER_RAMP_TO, tween(left, easing = LinearEasing))
        }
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
            .pointerInput(Unit) { // reads the live profile, touches, slot and epoch at touch-down: no restart per drag step
                awaitEachGesture {
                    val down = awaitFirstDown()
                    // Only this EQ on this connection and slot can be sent by this hold.
                    val held = profile.value
                    val heldTouches = model.touches // also catches an edit and undo before the next composition
                    val heldSlot = device.destinationSlot()
                    val heldEpoch = device.connectionEpoch
                    down.consume()
                    if (eqBlockedNow.value) { haptics.reject(); return@awaitEachGesture }
                    // the DUSK-SP preset foot sends nothing: a tap (hold or not) opens the DAC page, where the presets are
                    if (presetNow.value) {
                        if (waitUp(down)) { haptics.tap(); presets.value() }
                        return@awaitEachGesture
                    }
                    // A slot tap is reading the DAC: no send until it is done.
                    if (device.busy && kindNow.value != HoldKind.SAVING) { haptics.reject(); return@awaitEachGesture }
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
