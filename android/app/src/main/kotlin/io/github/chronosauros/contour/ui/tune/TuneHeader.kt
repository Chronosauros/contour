package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.canRedo
import io.github.chronosauros.contour.model.canUndo
import io.github.chronosauros.contour.model.clearEq
import io.github.chronosauros.contour.model.isClear
import io.github.chronosauros.contour.model.redo
import io.github.chronosauros.contour.model.undo
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal

private val COMPACT_H = ROW_H - Grid.INSET * 2

@Composable
internal fun TuneHeader(
    model: AppModel,
    p: Profile?,
    sender: Sender,
    actions: TuneActions,
    onDac: Boolean,
    note: String? = null,
    title: String = p?.name.orEmpty(),
    onHold: ((Boolean) -> Unit)? = null,
) {
    val c = pal
    val haptics = LocalHaptics.current
    val press = remember { MutableInteractionSource() }
    val hold = rememberUpdatedState(onHold)
    // the preview ends when the finger lifts or the press is cancelled (a swipe to another page); one collector for the life of the header, so no release is missed
    LaunchedEffect(press) {
        press.interactions.collect { if (it is PressInteraction.Release || it is PressInteraction.Cancel) hold.value?.invoke(false) }
    }
    Row(Modifier.fillMaxWidth().height(ROW_H), verticalAlignment = Alignment.CenterVertically) {
        if (p != null) {
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(Radii.M))
                    // tap = the name sheet, as before; after a simplified send a long press shows what the DAC plays (EQ simplified preview) until the finger lifts
                    .combinedClickable(
                        interactionSource = press,
                        indication = LocalIndication.current,
                        onClick = { actions.edit(p.id) },
                        onLongClick = if (onHold == null || note == null) null else ({ haptics.longPress(); onHold(true) }),
                    )
                    .padding(start = 6.dp, end = 8.dp)
                    .testTag("tune_name"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // no profile icon before the name (owner 25.11.2026, "Bez ikony"): the profile icons live in the library
                Column {
                    // a long name steps down from the title size before it is cut (the header shares its row with UNDO/REDO)
                    BasicText(
                        title,
                        style = Type.profileTitle.copy(color = c.text),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        autoSize = TextAutoSize.StepBased(minFontSize = 17.sp, maxFontSize = Type.profileTitle.fontSize, stepSize = 1.sp),
                    )
                    // The profile on screen is what the DAC plays. The line is always there (invisible when not), so the header keeps its height.
                    Text(stringResource(R.string.tune_on_dac_marker) + (if (onDac && note != null) " · " + stringResource(R.string.on_dac_simplified) else ""),
                        style = Type.small, color = c.accent, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.alpha(if (onDac) 1f else 0f).testTag("on_dac_marker"))
                }
            }
        } else {
            Text(stringResource(R.string.tune_title), style = Type.profileTitle, color = c.text, modifier = Modifier.weight(1f).padding(start = 6.dp))
        }
        if (p != null) {
            HistoryButton(Icons.AutoMirrored.Rounded.Undo, "undo", stringResource(R.string.tune_undo), model.canUndo(p)) { sender.leaveAb { model.undo() } }
            HistoryButton(Icons.AutoMirrored.Rounded.Redo, "redo", stringResource(R.string.tune_redo), model.canRedo(p)) { sender.leaveAb { model.redo() } }
            Spacer(Modifier.width(4.dp))
        }
        val canClear = p != null && !model.isClear(p) && !sender.bypassed
        ClearEqButton(available = canClear, enabled = canClear && !sender.busy) {
            if (p != null && !sender.bypassed && !sender.busy) sender.leaveAb { restored ->
                if (restored && model.currentId == p.id) model.clearEq(p.id)
            }
        }
    }
}

/** Clear the current EQ in one undoable step; orange while there is an EQ to clear. */
@Composable
private fun ClearEqButton(available: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    val shape = RoundedCornerShape(Radii.M)
    // A brief USB operation blocks taps without flashing the colour; actual bypass/flat EQ dims the button.
    val fill by animateColorAsState(if (available) c.accent else c.surface, tween(220), label = "clear-eq-fill")
    val ink by animateColorAsState(if (available) c.onAccent else c.textMute, tween(220), label = "clear-eq-ink")
    Box(
        Modifier
            .height(COMPACT_H)
            .lift(shape, Lift.RAISED)
            .clip(shape)
            .background(fill)
            .clickable(enabled = enabled, role = Role.Button) { haptics.tap(); onClick() }
            .padding(horizontal = 16.dp)
            .testTag("clear_eq"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(R.string.action_clear_eq),
            style = Type.segment,
            color = ink,
            maxLines = 1,
        )
    }
}

/** UNDO / REDO in the header: bright when there is a step to take, dimmed (a reject tick) when not. */
@Composable
private fun HistoryButton(icon: androidx.compose.ui.graphics.vector.ImageVector, name: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    Box(
        Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(Radii.M))
            .clickable { if (enabled) { haptics.tap(); onClick() } else haptics.reject() }
            .testTag("history_$name"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = if (enabled) c.text else c.textMute, modifier = Modifier.size(26.dp))
    }
}
