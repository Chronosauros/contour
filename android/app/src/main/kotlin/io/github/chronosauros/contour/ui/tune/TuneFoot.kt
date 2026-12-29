package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.rememberTextMeasurer
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.Page
import io.github.chronosauros.contour.model.DacEditor
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.pressStart
import io.github.chronosauros.contour.ui.kit.SegmentTravel
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink
import io.github.chronosauros.contour.model.AppSession

/**
 * The foot of the page: SEND INTERRUPTED, the chosen slot's caption, the USER slot row and HOLD TO SEND. It is laid out apart from the scrolling part and stays above the page bar whatever the caption says
 * (a long "USER10: <name>" is cut to one line; it never pushes the button down), the graph and the controls above it give way instead.
 */
@Composable
internal fun TuneFoot(
    model: AppModel, p: Profile, device: AppSession, sender: Sender, editor: DacEditor,
    actions: TuneActions, playback: TunePlayback, issues: List<String>,
) {
    val slots = playback.target.showSlots
    val button = tuneButton(playback, sendStatus(p, device, sender), issues)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GAP)) {
        // A send that did not finish stays on the page, DAC or no DAC, until a send is verified or it is tapped away. It stands here and not among the controls: they scroll, and
        // on a full page it was cut, or out of sight once the DAC was back with its slot row (owner 29.12.2026).
        if (device.interruptedSend != null) Text(
            stringResource(if (device.interruptedReadAgain) R.string.tune_send_interrupted_read_again else R.string.tune_send_interrupted),
            color = pal.text, style = Type.small,
            modifier = Modifier.fillMaxWidth().clickable { device.dismissInterruptedSend() }.padding(vertical = 5.dp).testTag("send_interrupted"),
        )
        // The slot row says which slot is chosen (white) and whether this profile is on it (orange, as ON DAC) - no slot text.
        // With more than five unnamed slots the chosen slot's last verified profile is
        // centred in the gap above the row (owner 14.10.2026). Only there: the caption belongs to the numbered row (the same rule as
        // SlotRow's numbers), never on a short row.
        val numbered = !device.slotNames && device.pickerSlots.size > 5
        val remembered = if (slots && numbered) playback.target.chosenSlot?.let { slot -> device.slotName(slot)?.let { slot to it } } else null
        if (slots && device.alternateBank) {
            Text(stringResource(R.string.ds3_uac1_eq), color = pal.textDim, style = Type.small,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        }
        remembered?.let { (slot, name) ->
            Text(
                stringResource(R.string.tune_slot_remembered, device.slotLabels[slot] ?: stringResource(R.string.tune_slot_fallback_label, slot), name),
                color = pal.text,
                style = Type.small.copy(lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                    androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center, androidx.compose.ui.text.style.LineHeightStyle.Trim.Both)),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (slots) SlotRow(device, p, sender, editor, playback)
        HoldToSend(model, p, device, sender, button, actions::sendDetails, onPresets = { model.pageRequest = Page.DAC },
            modifier = Modifier.fillMaxWidth().height(ROW_H))
    }
}

/** USER slots, a well like the filter type row: the chosen slot (the one tapped, else the one playing) sits on the pill - orange
 * when it holds the profile on screen, white when it does not - and HOLD TO SEND writes it. A tap switches the DAC to the slot
 * and puts what it holds on the graph. Named slots show the name with the slot number
 * in the rename dialog. More than five unnamed slots show numbers in one row, the chosen one with
 * a small USER under its number. Long press = rename the slot (only where the DAC stores names). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SlotRow(device: AppSession, p: Profile, sender: Sender, editor: DacEditor, playback: TunePlayback, modifier: Modifier = Modifier) {
    val c = pal
    val haptics = LocalHaptics.current
    val epoch = device.connectionEpoch
    val slots = device.pickerSlots
    if (slots.isEmpty()) return
    val labels = device.slotLabels
    val names = slots.associateWith { device.slotName(it).orEmpty() }
    val target = playback.target.chosenSlot
    // The chosen slot is a white pill (like MANUAL) when it does not hold the profile on screen (unsent edits, or another library
    // profile picked), orange when it does (ON DAC, or as last read or sent).
    val chosenHolds = playback.highlightSlot
    val fill by animateColorAsState(if (chosenHolds) c.accent else c.fill, tween(220), label = "slot-fill")
    val ink by animateColorAsState(if (chosenHolds) c.onAccent else c.bg, tween(220), label = "slot-ink")
    // Highlight the active slot. Show every slot at full brightness when the selection is unknown.
    // On its way to the slot tapped last the DAC may pass another one. Only the pill counts then.
    val playing = if (playback.target.following) target else playback.target.playingSlot ?: playback.target.playingPreset
    var renaming by remember(epoch) { mutableStateOf<Int?>(null) }
    renaming?.let { slot ->
        RenameSlotDialog(labels[slot] ?: stringResource(R.string.tune_slot_fallback_label, slot), names[slot].orEmpty(),
            device.nameLength, { renaming = null }) { if (device.connectionEpoch == epoch) device.renameSlot(slot, it) }
    }
    val named = device.slotNames
    val numbers = !named && slots.size > 5
    val well = RoundedCornerShape(Radii.L)
    val pill = RoundedCornerShape(Radii.M)
    val idx = slots.indexOf(target)
    val atState = animateFloatAsState(idx.coerceAtLeast(0).toFloat(), label = "slot")
    val at by atState
    SegmentTravel(atState, idx.coerceAtLeast(0))
    val loading = device.loadingSlot
    val entrance = rememberSlotEntrance(epoch, slots.size, idx, device)
    val localNames = if (!device.localNames) null else remember(names, slots) {
        slots.map { names.getValue(it) }
    }
    SlotWell(modifier.fillMaxWidth().height(ROW_H).clip(well).background(c.track).sink(well).padding(Grid.INSET),
        slots.size, localNames, idx) { w ->
        if (idx >= 0) Box(
            Modifier
                .offset(x = w * at)
                .width(w)
                .fillMaxHeight()
                .lift(pill, Lift.RAISED)
                .background(fill, pill),
        )
        Row(Modifier.fillMaxSize()) {
            slots.forEachIndexed { i, slot ->
                val sel = slot == target
                val label = labels[slot] ?: stringResource(R.string.tune_slot_fallback_label, slot)
                val text = when {
                    named -> names[slot]?.takeIf { it.isNotBlank() } ?: label
                    numbers -> label.removePrefix("USER")
                    else -> label
                }
                // Another slot holds the profile on screen: a short orange line under its name.
                val line = rememberSlotLine(epoch, slot == loading, !sel && device.holds(slot, p)) {
                    device.slotBands(slot)?.let { slotShape(it, device.protocol.dsp) }
                }
                val ripple = line.ripple()
                val lineColor = if (sel) ink else c.textDim
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(pill)
                        .drawBehind { with(line) { draw(ripple, lineColor, c.accent, numbers) } }
                        .pressStart(enabled = device.canTapSlot) { if (!sel) haptics.segPress(atState, i) }
                        .combinedClickable(
                            // DAC traffic never refuses a tap: the editor shows the slot at once and the DAC follows. Refused only while a send runs,
                            // during A/B, during the connect read and during a rename.
                            enabled = device.canTapSlot,
                            // A tap puts what the slot holds on the graph (also on the chosen slot: back from another profile).
                            // a new slot: the pair starts at the press ([pressStart]); the chosen one again only reads it back
                            onClick = {
                                if (sel) haptics.tap()
                                sender.leaveAb { restored ->
                                    if (restored) {
                                        if (!sel) haptics.segCommit(atState, i)
                                        editor.tapSlot(slot, epoch)
                                    }
                                }
                            },
                            onLongClick = if (device.canRenameSlot(slot) && !device.busy) ({ haptics.longPress(); renaming = slot }) else null,
                        )
                        .testTag("slot_$slot"),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(text, style = Type.segment, color = if (sel) ink else if (playing != null && slot != playing) c.textDim else c.text, maxLines = 1,
                        modifier = Modifier.graphicsLayer {
                            alpha = entrance.alpha(i)
                            translationY = (entrance.offset(i) - 4f * line.shown.value).dp.toPx()
                        })
                    if (numbers && sel && !line.rippling) Text(stringResource(R.string.tune_slot_user), style = Type.small, color = ink, maxLines = 1)
                }
            }
        }
    }
}

/** Local names use a scrolling row with the same pill and touch targets as fixed rows. */
@Composable
private fun SlotWell(modifier: Modifier, count: Int, localNames: List<String>?, idx: Int, content: @Composable (Dp) -> Unit) {
    BoxWithConstraints(modifier) {
        val view = maxWidth
        if (localNames == null) {
            content(view / count)
            return@BoxWithConstraints
        }
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val widest = remember(localNames, measurer, density) {
            val px = localNames.maxOf { measurer.measure(it, Type.segment, maxLines = 1, softWrap = false).size.width }
            with(density) { px.toDp() } + TYPE_CELL_PAD * 2
        }
        val w = maxOf(view / count, 48.dp, widest)
        val scroll = rememberScrollState()
        LaunchedEffect(idx, w, view, density) {
            if (idx < 0) return@LaunchedEffect
            val start = with(density) { (w * idx).roundToPx() }
            val end = with(density) { (w * (idx + 1) - view).roundToPx() }
            if (start < scroll.value) scroll.animateScrollTo(start)
            else if (end > scroll.value) scroll.animateScrollTo(end)
        }
        Box(Modifier.horizontalScroll(scroll).width(w * count).fillMaxHeight()) { content(w) }
    }
}

/** The device name codec counts A-Z and 0-9 characters. */
@Composable
private fun RenameSlotDialog(label: String, current: String, length: Int, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by remember { mutableStateOf(current) }
    val valid = name != current && name.isNotEmpty()
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radii.L),
        containerColor = pal.surface2,
        titleContentColor = pal.text,
        textContentColor = pal.textDim,
        title = { Text(stringResource(R.string.tune_rename_title, label), style = Type.rowName) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = name,
                onValueChange = { name = io.github.chronosauros.contour.model.sanitizedSlotName(it, length) },
                label = { Text(stringResource(R.string.tune_rename_field_label, length)) },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Characters,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                ),
                shape = RoundedCornerShape(Radii.M),
                modifier = Modifier.fillMaxWidth().testTag("slot_name"),
            )
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = valid,
                onClick = { onDismiss(); onRename(name) },
                modifier = Modifier.testTag("slot_rename_confirm"),
            ) { Text(stringResource(R.string.action_rename), style = Type.segment, color = if (valid) pal.accent else pal.textMute) }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), style = Type.segment, color = pal.textDim) }
        },
    )
}
