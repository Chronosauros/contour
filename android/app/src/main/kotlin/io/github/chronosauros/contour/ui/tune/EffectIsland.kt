package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.session.EffectIcon
import io.github.chronosauros.contour.session.EffectState
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.kit.EffectIcons
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.pressStart
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink

/** Where the island starts: past the dB scale of the graph, and under its top edge. */
private val START = 48.dp
private val TOP = 8.dp
private val CLEAR = 8.dp
private val PILL_H = 36.dp
private val ICON = 24.dp
private val SIDE = 8.dp
private val TEXT_START = 6.dp
private val TEXT_END = 4.dp
private val COLLAPSED = SIDE + ICON + SIDE
private val PAD = 3.dp
private val BETWEEN = 2.dp
/** A target reaches this far outside the field, so that a closed button is 48 dp wide. */
private val OUTSIDE = 5.dp
private val TOUCH = 48.dp
private val PILL = RoundedCornerShape(12.dp)
private val FIELD = RoundedCornerShape(15.dp)
private val EASE = CubicBezierEasing(0.3f, 0.7f, 0.2f, 1f)
private const val OPEN_MS = 280
private const val THROUGH = 0.5f

private val EffectState.picture get() = if (icon == EffectIcon.STEPS) EffectIcons.steps else EffectIcons.limiter

/**
 * What else changes the sound on the attached DAC ([EffectState]), in the top left corner of the graph: one button per effect, there
 * as long as a DAC with effects is connected; no effects, nothing drawn. A switched-on one opens to its name and setting. Where
 * the graph is too narrow to keep clear of what stands at its right ([endTaken]) the setting goes first, then the name. A tap asks
 * the DAC; the button changes only with what it reads back. While a band is moved under them the buttons are half through ([IslandFade]); a touch on them is theirs.
 */
@Composable
internal fun EffectIsland(model: AppModel, device: AppSession, sender: Sender, fade: IslandFade, modifier: Modifier, endTaken: Dp) {
    val effects = device.caps?.effects.orEmpty()
    if (effects.isEmpty()) return
    DisposableEffect(fade) { onDispose { fade.field = null } }
    val seen = animateFloatAsState(if (fade.through) THROUGH else 1f, tween(if (fade.through) 120 else 220, easing = EASE), label = "effect_through")
    val c = pal
    val enabled = !sender.busy && sender.sendingId == null && !device.settings.pending
    fun toggle(effect: EffectState) {
        val row = device.settings.rows.singleOrNull { it.id == effect.id } ?: return
        val name = device.settings.target?.caps?.name ?: return
        device.settings.writeSettingWithReason(row.id, if (effect.on == true) 0 else 1, confirmed = false, onDropped = {}) { outcome, reason ->
            // the same words as for this row on the DAC page
            when (outcome) {
                SettingWriteOutcome.Verified -> Unit
                is SettingWriteOutcome.Mismatch -> model.showOnGraph(UiText.res(R.string.dac_not_set_reads, UiText.Core(row.label),
                    UiText.Core(row.options.getOrElse(outcome.read) { outcome.read.toString() })))
                SettingWriteOutcome.NoReply -> model.showOnGraph(UiText.res(R.string.dac_change_not_confirmed))
                SettingWriteOutcome.NotQuiet -> model.showOnGraph(UiText.res(R.string.dac_not_set_busy, name))
                null -> model.showOnGraph(reason ?: UiText.res(R.string.dac_not_set_busy, name))
            }
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val nameStyle = Type.small.copy(fontWeight = FontWeight.Bold, lineHeight = Type.small.fontSize * 1.12f)
        val detailStyle = Type.small.copy(lineHeight = Type.small.fontSize * 1.12f)
        fun width(text: String, style: TextStyle): Dp = with(density) { measurer.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp() + 1.dp }
        /** The text of a switched-on button at [level] 2 (name and setting), 1 (name) or 0 (none). */
        fun textWidth(e: EffectState, level: Int): Dp = if (e.on != true || level == 0) 0.dp else
            maxOf(width(e.label, nameStyle), e.detail?.takeIf { level == 2 }?.let { width(it, detailStyle) } ?: 0.dp)
        val room = maxWidth - START - endTaken - CLEAR
        fun field(level: Int): Dp = effects.fold(PAD * 2 + BETWEEN * (effects.size - 1)) { sum, e ->
            val text = textWidth(e, level)
            sum + COLLAPSED + if (text > 0.dp) TEXT_START + text + TEXT_END else 0.dp
        }
        val level = if (field(2) <= room) 2 else if (field(1) <= room) 1 else 0

        Box(Modifier.padding(start = START - OUTSIDE, top = TOP - (TOUCH - PILL_H) / 2 + PAD)
            .onSizeChanged { fade.field = with(density) { Rect(Offset(START.toPx(), TOP.toPx()), Size(it.width - 2 * OUTSIDE.toPx(), (PILL_H + PAD * 2).toPx())) } }
            // one layer: the field, the buttons and what is on them fade as one
            .graphicsLayer { alpha = seen.value }
            .testTag("effect_island")) {
            Box(Modifier.matchParentSize().padding(horizontal = OUTSIDE, vertical = (TOUCH - PILL_H) / 2 - PAD)
                .background(c.sunken, FIELD).sink(FIELD))
            Row(verticalAlignment = Alignment.CenterVertically) {
                effects.forEachIndexed { i, effect ->
                    EffectButton(effect, textWidth(effect, level), level == 2, nameStyle, detailStyle, enabled,
                        start = if (i == 0) OUTSIDE + PAD else BETWEEN / 2,
                        end = if (i == effects.lastIndex) PAD + OUTSIDE else BETWEEN / 2,
                    ) { toggle(effect) }
                }
            }
        }
    }
}

/** A 36 dp button in a 48 dp target. Unknown (not read yet): muted and dead. While the DAC is being written it just does not answer. */
@Composable
private fun EffectButton(
    effect: EffectState, textWidth: Dp, withDetail: Boolean, nameStyle: TextStyle, detailStyle: TextStyle, enabled: Boolean,
    start: Dp, end: Dp, onTap: () -> Unit,
) {
    val c = pal
    val haptics = LocalHaptics.current
    val press = remember { Any() }
    val touches = remember { MutableInteractionSource() }
    val on = effect.on == true
    val live = enabled && effect.on != null
    val open by animateDpAsState(textWidth, tween(OPEN_MS, easing = EASE), label = "effect_open")
    val face by animateColorAsState(if (on) c.accent else c.accent.copy(alpha = 0f), tween(220), label = "effect_face")
    val ink by animateColorAsState(if (on) c.onAccent else if (effect.on == null) c.textMute else c.textDim, tween(220), label = "effect_ink")
    Box(
        Modifier.height(TOUCH)
            .pressStart(live) { haptics.segPress(press) }
            .toggleable(value = on, interactionSource = touches, indication = null, role = Role.Switch) {
                if (live) {
                    haptics.segCommit(press)
                    onTap()
                }
            }
            .semantics {
                contentDescription = effect.name
                if (effect.on == null) disabled()
            }
            .padding(start = start, end = end)
            .testTag("effect_${effect.id}"),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.height(PILL_H)
                .then(if (on) Modifier.lift(PILL, Lift.RAISED) else Modifier)
                .background(if (face.alpha > 0f) face else Color.Transparent, PILL)
                .then(if (live) Modifier.indication(touches, LocalIndication.current) else Modifier)
                .padding(horizontal = SIDE),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(effect.picture, null, Modifier.size(ICON), tint = ink)
            if (open > 0.dp) {
                // the gaps open with the text
                val share = if (textWidth > 0.dp) (open / textWidth).coerceIn(0f, 1f) else 0f
                Spacer(Modifier.width(TEXT_START * share))
                Box(Modifier.width(open).clipToBounds()) {
                    Column(Modifier.requiredWidth(maxOf(open, textWidth)).clearAndSetSemantics {}) {
                        Text(effect.label, style = nameStyle, color = ink, maxLines = 1, softWrap = false)
                        if (withDetail) effect.detail?.let {
                            Text(it, style = detailStyle, color = ink.copy(alpha = 0.78f), maxLines = 1, softWrap = false)
                        }
                    }
                }
                Spacer(Modifier.width(TEXT_END * share))
            }
        }
    }
}
