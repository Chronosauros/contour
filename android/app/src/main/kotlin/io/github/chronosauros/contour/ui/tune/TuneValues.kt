package io.github.chronosauros.contour.ui.tune

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.setPreamp
import io.github.chronosauros.contour.model.setPreampAuto
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.asString
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.LiftGuard
import io.github.chronosauros.contour.ui.kit.SliderFillStart
import io.github.chronosauros.contour.ui.kit.sliderSign
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.LocalPagerLock
import io.github.chronosauros.contour.ui.kit.PreampFeel
import io.github.chronosauros.contour.ui.kit.pressStart
import io.github.chronosauros.contour.ui.kit.detectHorizontalDragWithEnds
import io.github.chronosauros.contour.ui.kit.holdsPager
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink

private val ROW_SHAPE = RoundedCornerShape(Radii.L)

/** A small label over the value: the number big, its unit small and dim beside it. [unit] is empty for Q. */
@Composable
internal fun StackedValue(label: String, number: String, unit: String, numberColor: Color, modifier: Modifier = Modifier, fit: Boolean = false) {
    val c = pal
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Text(label, style = Type.paramLabel, color = c.textDim, maxLines = 1)
        Spacer(Modifier.height(1.dp))
        val text = buildAnnotatedString {
            withStyle(SpanStyle(color = numberColor)) { append(number) }
            if (unit.isNotEmpty()) withStyle(SpanStyle(color = c.textDim, fontSize = Type.paramLabel.fontSize)) { append(" $unit") }
        }
        // [fit]: a long text (CLASS AB) steps its size down to the column instead of being cut
        if (fit) BasicText(
            text, style = Type.value, maxLines = 1, softWrap = false,
            autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = Type.value.fontSize, stepSize = 1.sp),
        ) else Text(text, style = Type.value, maxLines = 1, softWrap = false)
    }
}

/** Width of the label-and-value column: FREQ, GAIN, Q and PREAMP line up on it. */
internal val VALUE_W = 108.dp

/** One value row: the label over the value (tap = type it), and the slider as tall as the card allows. */
@Composable
internal fun ParamRow(param: Param, value: Double, enabled: Boolean, scale: io.github.chronosauros.contour.ui.kit.Scale, onTap: () -> Unit, gainStep: Double?, locked: Boolean = false, bandId: String? = null, zoom: GraphZoomState? = null, onChange: (Double) -> Unit) {
    val c = pal
    val live = enabled && !locked // a locked row (GAIN of a pass filter) is dimmed, not draggable, not tappable
    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (locked) 0.4f else 1f)
            .height(ROW_H)
            .lift(ROW_SHAPE)
            .background(c.surface, ROW_SHAPE)
            .padding(start = Grid.TEXT),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(VALUE_W - Grid.TEXT)
                .fillMaxHeight()
                .clip(RoundedCornerShape(Radii.S))
                .clickable(enabled = live, onClick = onTap)
                .testTag("value_${param.name.lowercase()}"),
            contentAlignment = Alignment.CenterStart,
        ) {
            StackedValue(param.label.asString(), param.number(value), param.unit, c.text)
        }
        val place = Modifier.weight(1f).fillMaxHeight().padding(Grid.INSET)
        if (zoom != null) LinkedSlider(value, onChange, zoom, scale, live, bandId, place)
        else RelSlider(param, value, onChange, place, enabled = live, scale = scale, owner = bandId, gainStep = gainStep)
    }
}

/** Manual preamp drag: dB per dp of travel for a fast finger (the 30 dB range in about a screen width)... */
private const val PREAMP_DB_PER_DP = 0.08

/** ...and the share of it for a slow finger (0.02 dB a dp: four times finer, like the sliders, owner 26.09). */
private const val PREAMP_SLOW = 0.25f

/**
 * PREAMP: the value, a slider like FREQ / GAIN / Q and the AUTO chip beside it ([PreampBar]).
 * A tap on the value types it (manual only).
 */
@Composable
internal fun PreampRow(model: AppModel, p: Profile, sender: Sender, actions: TuneActions) {
    val c = pal
    val auto = p.preampDb == null
    val autoDb = runCatching { model.shownPreamp(p.copy(preampDb = null)) }.getOrNull()
    val db = if (auto) autoDb else p.preampDb?.let { stored ->
        when {
            !model.protocol.preampFits(p.bands, stored) -> stored
            model.roundedPreamp -> model.shownPreamp(p) // register rounding includes emulated HIGH SHELF gains
            else -> model.protocol.heldPreamp(stored)
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .height(ROW_H)
            .lift(ROW_SHAPE)
            .background(c.surface, ROW_SHAPE)
            .padding(start = Grid.TEXT),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(VALUE_W - Grid.TEXT)
                .fillMaxHeight()
                .clip(RoundedCornerShape(Radii.S))
                .clickable(enabled = !auto && db != null) { actions.value(Param.PREAMP) }
                .testTag("value_preamp"),
            contentAlignment = Alignment.CenterStart,
        ) {
            // AUTO: a computed value, dimmed; manual: bright
            StackedValue(
                UiText.Core(model.protocol.preampLabel).asString(),
                db?.let { Param.PREAMP.number(it, model.protocol.preampStep >= 1.0) } ?: "--", // -4, not -4.0, on a whole-dB DAC
                if (db != null) Param.PREAMP.unit else "",
                if (auto) c.textDim else c.text,
            )
        }
        PreampBar(model, p, db, auto, autoDb != null, sender, Modifier.weight(1f).fillMaxHeight().padding(Grid.INSET))
    }
}

/** The AUTO chip at the end of the PREAMP row. */
private val PREAMP_CHIP_W = 84.dp

/**
 * The PREAMP slider and the AUTO chip (owner's pick of 11.11.2026, after a user report that the old bar - MANUAL and AUTO
 * inside the slider, AUTO a fixed half bar - looked out of proportion). The track is a slider like FREQ / GAIN / Q in both
 * modes: a fill from the left edge to the value over the device range. MANUAL: bright and dragged sideways (steps on the
 * DAC's grid, a tick at every whole dB, a strong one at 0 dB, a reject tick at the device limits; lifting the finger off a
 * value keeps it, [LiftGuard]). AUTO: the computed value, dimmed, not draggable. The chip is raised orange while AUTO is on
 * and pressed in while it is off; a tap toggles it.
 */
@Composable
private fun PreampBar(model: AppModel, p: Profile, db: Double?, auto: Boolean, valid: Boolean, sender: Sender, modifier: Modifier) {
    val c = pal
    val haptics = LocalHaptics.current
    val pagerLock = LocalPagerLock.current
    val prof = rememberUpdatedState(p)
    val shape = RoundedCornerShape(Radii.M)
    val adjustable = !auto && db != null && !sender.bypassed && !sender.abBusy
    val hs = model.protocol.shelfOffset(p.bands)
    val lo = model.protocol.preampMin - hs
    val hi = model.protocol.preampMax - hs
    val pos = if (db == null || hi <= lo) 0f else ((db - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f)
    // AUTO sits at the right of the bar: switching to it moves right, back to MANUAL left (no sliding indicator: the pair is played on the tap)
    val autoPress = remember { Any() }
    val switchTo = { toAuto: Boolean -> sender.leaveAb { model.setPreampAuto(toAuto) } }
    // -1 on a right-to-left phone: the slider is mirrored there, a finger moving left raises the preamp ([io.github.chronosauros.contour.ui.kit.MIRROR_VALUE_SLIDERS])
    val sign = sliderSign()
    // the drag that moves a MANUAL preamp
    val gesture = if (!adjustable) Modifier else Modifier.holdsPager(pagerLock).pointerInput(p.id, sign) {
                    val guard = LiftGuard<Double>(density, "PREAMP")
                    var acc = 0.0
                    var speed = 0f
                    val feel = PreampFeel(haptics)
                    // A stored value the device would not take (a preserved import, or a HIGH SHELF edit that pushed it out)
                    // is never touched by a drag: the slider would snap it into range and unblock the send.
                    var blocked = false
                    detectHorizontalDragWithEnds(
                        // the grab, unless the stored value is one the drag never touches (see [blocked])
                        onDown = { prof.value.preampDb?.let { if (model.protocol.preampFits(prof.value.bands, it)) haptics.grab() } },
                        onStart = { down ->
                            prof.value.preampDb?.let { start ->
                                blocked = !model.protocol.preampFits(prof.value.bands, start)
                                if (blocked) { haptics.reject(); return@let }
                                acc = start
                                speed = 0f
                                feel.start(start)
                                guard.start(down.uptimeMillis, down.position, acc)
                            }
                        },
                        onEnd = { up -> if (up != null && !blocked) guard.release(up)?.let { model.setPreamp(it) } },
                    ) { ch, dx ->
                        ch.consume()
                        if (blocked || prof.value.preampDb == null) return@detectHorizontalDragWithEnds
                        val hs = model.protocol.shelfOffset(prof.value.bands)
                        val lo = model.protocol.preampMin - hs
                        val hi = model.protocol.preampMax - hs
                        val dt = (ch.uptimeMillis - ch.previousUptimeMillis).coerceAtLeast(1L).toFloat()
                        speed = 0.6f * speed + 0.4f * (kotlin.math.abs(dx) / density / dt)
                        val rate = PREAMP_DB_PER_DP * ratioLerp(PREAMP_SLOW, 1f, speedRamp(speed))
                        val raw = acc + (sign * dx).toDp().value * rate
                        acc = raw.coerceIn(lo, hi)
                        val next = io.github.chronosauros.contour.core.Preamp.floorTo(acc, model.protocol.preampStep) // down: never louder than the finger
                        if (next != guard.lastValue) model.setPreamp(next)
                        guard.move(ch.uptimeMillis, ch.position, next)
                        if (!guard.settling(ch.uptimeMillis)) feel.move(next, lo, hi, raw < lo || raw > hi, speed)
                    }
                }
    Row(modifier.testTag("preamp_bar"), horizontalArrangement = Arrangement.spacedBy(GAP), verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().clip(shape).background(c.track).sink(shape).then(gesture)) {
            if (!valid || db == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.tune_preamp_invalid_eq), style = Type.segment, color = c.textDim, maxLines = 1)
                }
                return@BoxWithConstraints
            }
            // the fill is the track's full height, as the fill of the FREQ / GAIN / Q sliders above
            val fillW = maxHeight + (maxWidth - maxHeight) * pos
            Box(
                Modifier
                    .align(SliderFillStart)
                    .width(fillW)
                    .fillMaxHeight()
                    .then(if (auto) Modifier else Modifier.lift(shape, Lift.RAISED))
                    .background(if (auto) c.fill.copy(alpha = 0.28f) else c.fill, shape),
            )
        }
        // AUTO without a valid EQ has no value to switch to: the chip waits, as the old bar showed no switch then
        Box(
            Modifier
                .width(PREAMP_CHIP_W)
                .fillMaxHeight()
                .then(
                    if (auto) Modifier.lift(shape, Lift.RAISED).background(c.accent, shape).clip(shape)
                    else Modifier.clip(shape).background(c.track).sink(shape),
                )
                .pressStart(valid) { haptics.segPress(autoPress) }
                .clickable(enabled = valid) { haptics.segCommit(autoPress); switchTo(!auto) }
                .testTag("preamp_auto"),
            contentAlignment = Alignment.Center,
        ) { Text(stringResource(R.string.tune_preamp_auto), style = Type.segment, color = if (auto) c.onAccent else c.textDim, maxLines = 1) }
    }
}
