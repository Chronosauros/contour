package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import io.github.chronosauros.contour.ui.simplifiedNote
import io.github.chronosauros.contour.ui.oneDecimalDb
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.ceil
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.core.BandStripPlan
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.addBand
import io.github.chronosauros.contour.model.beginGesture
import io.github.chronosauros.contour.model.canRedo
import io.github.chronosauros.contour.model.canUndo
import io.github.chronosauros.contour.model.clearEq
import io.github.chronosauros.contour.model.deleteBand
import io.github.chronosauros.contour.model.endGesture
import io.github.chronosauros.contour.model.isClear
import io.github.chronosauros.contour.model.redo
import io.github.chronosauros.contour.model.setPreamp
import io.github.chronosauros.contour.model.setPreampAuto
import io.github.chronosauros.contour.model.setType
import io.github.chronosauros.contour.model.transformBandIfCurrent
import io.github.chronosauros.contour.model.undo
import io.github.chronosauros.contour.model.Page
import io.github.chronosauros.contour.model.DacEditor
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.asString
import io.github.chronosauros.contour.ui.AppButton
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
import io.github.chronosauros.contour.ui.kit.SegmentTravel
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.model.Link

/** What Tune asks of the app shell. */
interface TuneActions {
    fun edit(id: String)
    fun value(param: Param)
    fun band(index: Int)
    fun sendDetails()
    fun service()
}

private val SIDE = Grid.SIDE
private val GAP = Grid.GAP
private val ROW_H = Grid.ROW
private val COMPACT_H = ROW_H - Grid.INSET * 2
private val ROW_SHAPE = RoundedCornerShape(Radii.L)
private val GRAPH_MIN = 200.dp
private val BAND_PARAMS = listOf(Param.FREQ, Param.GAIN, Param.Q)

/**
 * What the band strip shows of a profile: how many bands it has and which are enabled. It is equal on every step of a FREQ / GAIN / Q drag, so the strip
 * (a cell per band, laid out from the row width) is skipped then instead of being composed again with each new copy of the profile.
 */
@Immutable
private data class BandFlags(val enabled: List<Boolean>) {
    val size: Int get() = enabled.size
}

/** Tune: the current profile - graph, bands, the selected band's values, preamp, HOLD TO SEND. */
@Composable
fun TuneScreen(model: AppModel, device: AppSession, sender: Sender, editor: DacEditor, actions: TuneActions, top: Dp, bottom: Dp) {
    val p = model.current
    val onDac = playsOnDac(device, sender, p)
    val slotTitle = if (onDac) device.localSlotTitle else editor.openedSlotName
    // EQ simplified: what the DAC plays instead of the profile on screen; holding the name and ON DAC shows it on the graph
    val simplified = if (onDac && p != null) sender.simplifiedOnDac(p) else null
    var holding by remember { mutableStateOf(false) }
    val previewing = simplified != null && holding
    val bottomPad = bottom + (Grid.GROUP - GAP)
    val gestures = Modifier
        .fillMaxSize()
        // One touch = one UNDO step: opened before any child sees the first finger, closed after every
        // child (a drag's lift-off value included) has handled the last finger going up.
        .pointerInput(model) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    if (e.changes.any { it.changedToDown() }) model.beginGesture()
                }
            }
        }
        .pointerInput(model) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Final)
                    if (e.changes.none { it.pressed }) model.endGesture()
                }
            }
        }
    // The model outlives this page: a touch whose last finger never came up here (the page left composition under it) is closed when the page goes.
    DisposableEffect(model) { onDispose { model.endGesture() } }
    if (p == null) {
        Column(
            gestures.padding(top = top, bottom = bottomPad).padding(horizontal = SIDE),
            verticalArrangement = Arrangement.spacedBy(GAP),
        ) {
            Header(model, p, sender, actions, false)
            Box(Modifier.fillMaxWidth().weight(1f).testTag("tune_empty"), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.tune_no_profile),
                    textAlign = TextAlign.Center,
                    color = pal.textDim,
                )
            }
        }
        return
    }
    val bandsEnabled = !sender.bypassed && !sender.abBusy
    val slots = device.slotPicker && device.link == Link.CONNECTED
    // The block message and the button share one preflight. The controller checks again at send time.
    val issues = if (device.link == Link.CONNECTED && (!slots || device.destinationSlot() != null || device.readOnly)) {
        remember(p, device.protocol, device.snapshot, device.destinationSlot()) { device.sendIssues(p) }
    } else emptyList()
    // Header, band strip, type, parameters and preamp. The graph adds one more item, so there are as many gaps as rows.
    val rows = 4 + BAND_PARAMS.size
    // The page is two parts: the scrolling one (header, graph, controls) and the foot (slot caption and row, HOLD TO SEND), which sits right above the page bar whatever the caption says
    // and takes its height off the scrolling part (owner, run 2026-10-23-fiio-k13-r2r-01-phone: "USER10: <name>" pushed HOLD TO SEND under the bar).
    // Short screens scroll to keep at least GRAPH_MIN for the graph.
    Layout(
        contents = listOf(
            {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val viewport = constraints.maxHeight
                    // A caption can still leave too little room after the footer gaps have closed. Divide the
                    // remaining pixels evenly, rounding down so the last card fits even at fractional densities.
                    val spacing = if (!slots) GAP else with(LocalDensity.current) {
                        val room = viewport - top.roundToPx() - GRAPH_MIN.roundToPx() - rows * ROW_H.roundToPx()
                        (room / rows).toDp().coerceIn(Grid.INSET, GAP)
                    }
                    Layout(
                        contents = listOf(
                            // the setter is always there: a release that comes while the DAC no longer holds the simplified version (an edit with a second finger) must still end the hold
                            { Header(model, p, sender, actions, onDac, simplifiedNote(simplified), slotTitle) { holding = it } },
                            {
                                // The graph is not mirrored on a right-to-left phone (Material: charts and graphs keep their direction): low
                                // frequencies on the left, the dB scale on the left edge, and A/B in the top right corner, clear of that scale.
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Box {
                                        ResponseGraph(model, p, Modifier.fillMaxSize(), bypassed = sender.bypassed, enabled = bandsEnabled,
                                            dac = if (previewing) simplified.bands else null)
                                        if (sender.canAb(p)) AbButton(sender, p, Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 8.dp))
                                        if (previewing) SimplifiedPill(simplified, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp, start = 12.dp, end = 12.dp))
                                        else GraphNotice(model, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp, start = 12.dp, end = 12.dp))
                                    }
                                }
                            },
                            { TuneControls(model, p, device, sender, editor, actions, bandsEnabled, spacing, issues) },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(top = top)
                            .padding(horizontal = SIDE),
                    ) { (header, graph, controls), cs ->
                        val gap = spacing.roundToPx()
                        val loose = Constraints(maxWidth = cs.maxWidth)
                        val h = header.first().measure(loose)
                        val r = controls.first().measure(loose)
                        val free = viewport - top.roundToPx() - h.height - r.height - gap * 2
                        val gh = maxOf(GRAPH_MIN.roundToPx(), free)
                        val g = graph.first().measure(Constraints.fixed(cs.maxWidth, gh))
                        layout(cs.maxWidth, h.height + gap + gh + gap + r.height) {
                            h.place(0, 0)
                            g.place(0, h.height + gap)
                            r.place(0, h.height + gap + gh + gap)
                        }
                    }
                }
            },
            { Box(Modifier.padding(horizontal = SIDE).padding(top = GAP, bottom = bottom)) { TuneFoot(model, p, device, sender, editor, actions, slots, issues) } },
        ),
        modifier = gestures,
    ) { (scrolling, foot), cs ->
        val f = foot.first().measure(Constraints(maxWidth = cs.maxWidth))
        // The foot already has GAP on each side (bottom includes the page bar gap). Only spend the extra
        // space up to GROUP when the picker leaves enough room for the entire editor at the graph minimum.
        val available = cs.maxHeight - f.height
        val extra = (Grid.GROUP - GAP).roundToPx()
        val margin = if (!slots) extra else {
            val needed = top.roundToPx() + GRAPH_MIN.roundToPx() + rows * (ROW_H.roundToPx() + GAP.roundToPx())
            ((available - needed) / 2).coerceIn(0, extra)
        }
        val sc = scrolling.first().measure(Constraints.fixed(cs.maxWidth, (available - 2 * margin).coerceAtLeast(0)))
        layout(cs.maxWidth, cs.maxHeight) {
            sc.place(0, 0)
            f.place(0, available - margin)
        }
    }
}

/** The profile on screen is what the DAC plays: ON DAC on a DAC without slots, the chosen slot (playing) holding it on one with slots. */
internal fun playsOnDac(device: AppSession, sender: Sender, p: Profile?): Boolean {
    if (p == null || device.link != Link.CONNECTED) return false
    if (sender.isOnDac(p)) return true
    val slot = device.chosenSlot ?: return false
    return (device.destinationActive || device.busy) && device.holds(slot, p)
}

/** Everything under the graph: bands, the selected band's values, preamp, HOLD TO SEND. */
@Composable
private fun TuneControls(model: AppModel, p: Profile, device: AppSession, sender: Sender, editor: DacEditor, actions: TuneActions, bandsEnabled: Boolean, spacing: Dp, issues: List<String>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(spacing)) {
        Column(Modifier.alpha(if (sender.bypassed) 0.4f else 1f), verticalArrangement = Arrangement.spacedBy(spacing)) {
            BandStrip(model, BandFlags(p.bands.map { it.enabled }), actions, bandsEnabled)
            val i = model.selectedBand
            val b = p.bands.getOrNull(i)
            if (b != null) {
                TypeRow(model, b.type, bandsEnabled)
                // One scale object per DAC range: a DAC with its own range gets a new Scale from every scaleFor call, and a row given a new object is
                // never skipped (all three rows were recomposed on each step of a drag instead of the one being dragged).
                val caps = model.protocol.caps
                val scales = remember(caps, b.type) { BAND_PARAMS.map { it.scaleFor(caps, b.type)!! } }
                // ids, not this pass's profile and band objects: a callback that holds those is a new one on every step of a drag, and its row is never skipped
                val profileId = p.id
                val bandId = b.id
                BAND_PARAMS.forEachIndexed { k, param ->
                    ParamRow(param, param.of(b), enabled = bandsEnabled, scale = scales[k], onTap = { actions.value(param) },
                        gainStep = if (param == Param.GAIN && b.type == FilterType.HIGH_SHELF) model.protocol.highShelfStepDb else null,
                        locked = b.type.isPass && param == Param.GAIN, bandId = bandId) { v ->
                        if (!sender.bypassed && !sender.abBusy)
                            model.transformBandIfCurrent(profileId, i, bandId) { current -> param.set(current, v) }
                    }
                }
            }
        }
        // An analog gain register alone does not provide an EQ preamp.
        if (model.protocol.hasPreamp) PreampRow(model, p, sender, actions)
        // AUTO that needs more than the device takes: it stays AUTO (MANUAL does not swap in -30) and says why.
        if (p.preampDb == null) model.protocol.autoRefusal(p.bands)?.let {
            Text(stringResource(R.string.tune_auto_preamp_refusal, UiText.Core(it).asString()), color = pal.textDim, style = Type.small)
        }
        p.preampDb?.let { db ->
            if (!model.protocol.preampFits(p.bands, db)) {
                Text(stringResource(R.string.tune_preamp_outside_range, UiText.Core(model.protocol.preampLabel).asString(), Param.PREAMP.number(db, model.protocol.preampStep == 1.0)), color = pal.textDim, style = Type.small)
            }
        }
        // Show the reason for a blocked send,
        // a note or failure from the DAC, and the USER slot row right above HOLD TO SEND (one group, so the page fits).
        // A send that did not finish stays on the page, DAC or no DAC, until a send is verified or it is tapped away.
        device.interruptedSend?.let { why ->
            Text(
                stringResource(if (device.interruptedReadAgain) R.string.tune_send_interrupted_read_again else R.string.tune_send_interrupted, why.asString()),
                color = pal.text, style = Type.small,
                modifier = Modifier.fillMaxWidth().clickable { device.dismissInterruptedSend() }.padding(vertical = 8.dp).testTag("send_interrupted"),
            )
        }
        device.bluetoothRefusedName?.let { name ->
            Text(stringResource(R.string.bt_refused, name), color = pal.text, style = Type.small,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("bt_refused"))
        }
        if (device.verifyingSave) Text(stringResource(R.string.tune_verifying_save), color = pal.textDim, style = Type.small)
        if (device.link == Link.CONNECTED) {
            if (device.caps?.fixed48kStreamNote == true)
                Text(stringResource(R.string.tune_allegro_note), color = pal.textDim, style = Type.small)
            device.snapshot?.raw?.notices.orEmpty().forEach {
                Text(UiText.Core(it).asString(), color = pal.textDim, style = Type.small)
            }
            // CHOOSE A SLOT already covers a factory preset. Show send problems once there is a destination.
            if ((!device.slotPicker || device.destinationSlot() != null) && !device.readOnly) {
                issues.firstOrNull()?.let { Text(stringResource(R.string.tune_send_blocked, UiText.Core(it).asString()), color = pal.textDim, style = Type.small) }
            }
        }
        device.error?.let { Text(it.asString(), color = pal.textDim, style = Type.small) }
    }
}

/**
 * The foot of the page: the chosen slot's caption, the USER slot row and HOLD TO SEND. It is laid out apart from the scrolling part and stays above the page bar whatever the caption says
 * (a long "USER10: <name>" is cut to one line; it never pushes the button down), the graph and the controls above it give way instead.
 */
@Composable
private fun TuneFoot(model: AppModel, p: Profile, device: AppSession, sender: Sender, editor: DacEditor, actions: TuneActions, slots: Boolean, issues: List<String>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GAP)) {
        // The slot row says which slot is chosen (white) and whether this profile is on it (orange, as ON DAC) - no slot text.
        // With more than five unnamed slots the chosen slot's last verified profile is
        // centred in the gap above the row (owner 14.10.2026). Only there: the caption belongs to the numbered row (the same rule as
        // SlotRow's numbers), never on a short row.
        val numbered = !device.slotNames && device.pickerSlots.size > 5
        val remembered = if (slots && numbered) device.chosenSlot?.let { slot -> device.slotName(slot)?.let { slot to it } } else null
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
        if (slots) SlotRow(device, p, sender, editor, sender.isOnDac(p))
        HoldToSend(model, p, device, sender, issues, actions::sendDetails, onPresets = { model.pageRequest = Page.DAC },
            modifier = Modifier.fillMaxWidth().height(ROW_H))
    }
}

@Composable
private fun Header(model: AppModel, p: Profile?, sender: Sender, actions: TuneActions, onDac: Boolean, note: String? = null, slotTitle: String? = null, onHold: ((Boolean) -> Unit)? = null) {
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
                        slotTitle ?: p.name,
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

/** USER slots, a well like the filter type row: the chosen slot (the one tapped, else the one playing) sits on the pill - orange
 * when it holds the profile on screen, white when it does not - and HOLD TO SEND writes it. A tap switches the DAC to the slot
 * and puts what it holds on the graph. Named slots show the name with the slot number
 * in the rename dialog. More than five unnamed slots show numbers in one row, the chosen one with
 * a small USER under its number. Long press = rename the slot (only where the DAC stores names). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SlotRow(device: AppSession, p: Profile, sender: Sender, editor: DacEditor, onDac: Boolean, modifier: Modifier = Modifier) {
    val c = pal
    val haptics = LocalHaptics.current
    val epoch = device.connectionEpoch
    val slots = device.pickerSlots
    if (slots.isEmpty()) return
    val labels = device.slotLabels
    val names = slots.associateWith { device.slotName(it).orEmpty() }
    val target = device.chosenSlot
    // The chosen slot is a white pill (like MANUAL) when it does not hold the profile on screen (unsent edits, or another library
    // profile picked), orange when it does (ON DAC, or as last read or sent).
    val chosenHolds = onDac || (target != null && device.holds(target, p))
    val fill by animateColorAsState(if (chosenHolds) c.accent else c.fill, tween(220), label = "slot-fill")
    val ink by animateColorAsState(if (chosenHolds) c.onAccent else c.bg, tween(220), label = "slot-ink")
    // Highlight the active slot. Show every slot at full brightness when the selection is unknown.
    val playing = device.playingSlot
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
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(pill)
                        .pressStart(enabled = !sender.busy) { if (!sel) haptics.segPress(atState, i) }
                        .combinedClickable(
                            // DAC traffic never refuses a tap: the editor shows the slot at once and the DAC follows. Refused only while a send runs,
                            // during A/B, during the connect read and during a rename.
                            enabled = !sender.busy,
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
                    Text(text, style = Type.segment, color = if (sel) ink else if (playing != null && slot != playing) c.textDim else c.text, maxLines = 1)
                    if (numbers && sel) Text(stringResource(R.string.tune_slot_user), style = Type.small, color = ink, maxLines = 1)
                    // Another slot holds the profile on screen: a short orange line under its name.
                    if (!sel && device.holds(slot, p)) Box(Modifier.padding(top = 4.dp).width(18.dp).height(3.dp).background(c.accent, RoundedCornerShape(2.dp)))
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

/** While the preview of EQ simplified is held: "SIMPLIFIED 10 TO 8 BANDS" over "MAX DIFFERENCE 0.6 dB", in the graph notice's place and look (owner's pick 08.12.2026, "Dwie krzywe"). */
@Composable
private fun SimplifiedPill(s: Sender.OnDacSimplified, modifier: Modifier) {
    val note = simplifiedNote(s) ?: return
    // two lines: the band counts, then the difference (a wrap of its own put "dB" alone on the second line)
    val text = note + "\n" + stringResource(R.string.simplified_preview_max, oneDecimalDb(s.info.maxErrorDb))
    Text(
        text,
        style = Type.label,
        color = pal.text,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clip(RoundedCornerShape(Radii.L))
            .background(pal.surface2.copy(alpha = 0.85f))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("simplified_preview"),
    )
}

/** [AppModel.graphNotice] on the graph: 1.5 s fully visible, then a light fade; touches pass through to the graph. */
@Composable
private fun GraphNotice(model: AppModel, modifier: Modifier) {
    val notice = model.graphNotice ?: return
    val alpha = remember(notice) { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(notice) {
        kotlinx.coroutines.delay(1500)
        alpha.animateTo(0f, tween(450))
        if (model.graphNotice === notice) model.graphNotice = null
    }
    Text(
        notice.first.asString(),
        style = Type.label,
        color = pal.text,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .alpha(alpha.value)
            .clip(RoundedCornerShape(Radii.L))
            .background(pal.surface2.copy(alpha = 0.85f))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("graph_notice"),
    )
}

/**
 * The bands 1..N and then "+" and "-" in one well like PEAK / USER: the chosen band on the orange pill, 20 sp numbers,
 * 36 dp cells that scroll when they do not fit, "+" and "-" pinned at the well's right end so they stay in reach
 * whatever the band count. Tap = select; tap on the selected band, or a long press on any, = BYPASS / ENABLE / DELETE
 * sheet; "-" = delete the selected band (UNDO brings it back). A bypassed band is an outline (accent when chosen) -
 * like its ring on the graph.
 */
@Composable
private fun BandStrip(model: AppModel, bands: BandFlags, actions: TuneActions, enabled: Boolean) {
    val c = pal
    val haptics = LocalHaptics.current
    val well = RoundedCornerShape(Radii.L)
    val showPlus = bands.size < model.maxBands
    // "-" is muted while it is the only band and while sending or A/B is busy (when "+" is dead too)
    val canDelete = enabled && bands.size > 1
    // Left to right on a right-to-left phone too, as the graph above it (owner 16.11.2026: "like the graph"): band 1 on the left, "+" and "-" at the right end.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(ROW_H)) {
            val plan = BandStripPlan.plan(maxWidth.value.toDouble(), bands.size, showPlus)
            val numbers = plan.numbersDp.dp
            Row(Modifier.fillMaxSize().clip(well).background(c.track).sink(well)) {
                BandNumbers(model, bands, actions, enabled, plan.cellDp.dp, plan.scroll, numbers, Modifier.width(numbers))
                if (showPlus) PmCell(Icons.Rounded.Add, stringResource(R.string.tune_add_band), enabled, "chip_add") { haptics.tap(); model.addBand() }
                PmCell(Icons.Rounded.Remove, stringResource(R.string.tune_delete_band), canDelete, "chip_remove") { haptics.tap(); model.deleteBand(model.selectedBand) }
            }
        }
    }
}

/**
 * The scrolling numbers of [BandStrip] inside their well. The well's inset is padding inside the scrolled content, so a
 * band scrolled into view keeps the inset around it and its pill (with its shadow) never looks cut at the edge.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BandNumbers(model: AppModel, bands: BandFlags, actions: TuneActions, enabled: Boolean, cellW: Dp, scrolls: Boolean, view: Dp, modifier: Modifier) {
    val c = pal
    val haptics = LocalHaptics.current
    val density = LocalDensity.current
    val pill = RoundedCornerShape(Radii.M)
    val scroll = rememberScrollState()
    // the selected band stays in view with the inset on both sides: a band just added at the end, or one picked on the graph
    LaunchedEffect(model.selectedBand, bands.size, cellW, scrolls, view) {
        if (!scrolls) return@LaunchedEffect
        val start = with(density) { (cellW * model.selectedBand).toPx() }
        val end = with(density) { (Grid.INSET * 2 + cellW * (model.selectedBand + 1)).toPx() }
        val width = with(density) { view.toPx() }
        if (start < scroll.value) scroll.animateScrollTo(start.toInt())
        else if (end > scroll.value + width) scroll.animateScrollTo(ceil(end - width).toInt())
    }
    val atState = animateFloatAsState(model.selectedBand.toFloat(), label = "band")
    val at by atState
    SegmentTravel(atState, model.selectedBand)
    val selEnabled = bands.enabled.getOrNull(model.selectedBand) == true
    Box(
        modifier
            .fillMaxHeight()
            .then(if (scrolls) Modifier.horizontalScroll(scroll) else Modifier)
            .padding(Grid.INSET),
    ) {
        // the pill rides in the scrolled content, so it stays under its band
        if (selEnabled) Box(
            Modifier
                .offset(x = cellW * at)
                .width(cellW)
                .fillMaxHeight()
                .lift(pill, Lift.RAISED)
                .background(c.accent, pill),
        )
        Row(Modifier.fillMaxHeight()) {
            bands.enabled.forEachIndexed { i, on ->
                val sel = i == model.selectedBand
                Box(
                    Modifier
                        .width(cellW)
                        .fillMaxHeight()
                        .clip(pill)
                        .let { if (on) it else it.border(2.dp, if (sel) c.accent else c.textMute, pill) }
                        .pressStart(enabled) { if (!sel) haptics.segPress(atState, i) }
                        .combinedClickable(
                            enabled = enabled,
                            // a first tap selects (the pair starts at the press, [pressStart]); a tap on the band that is already selected opens its sheet
                            onClick = { if (sel) { haptics.tap(); actions.band(i) } else { haptics.segCommit(atState, i); model.selectBand(i) } },
                            onLongClick = { haptics.longPress(); if (!sel) haptics.segCommit(atState, i); model.selectBand(i); actions.band(i) },
                        )
                        .testTag("chip_${i + 1}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "${i + 1}",
                        style = Type.chip,
                        color = if (on) (if (sel) c.onAccent else c.text) else (if (sel) c.accent else c.textMute),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** "+" or "-": a cell at the right end of the band well; [live] = the action would do something (muted icon when not). */
@Composable
private fun PmCell(icon: androidx.compose.ui.graphics.vector.ImageVector, name: String, live: Boolean, tag: String, onClick: () -> Unit) {
    Box(
        Modifier
            .width(BandStripPlan.BUTTON.dp)
            .fillMaxHeight()
            .padding(vertical = Grid.INSET)
            .clip(RoundedCornerShape(Radii.M))
            .clickable(enabled = live, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, name, tint = if (live) pal.text else pal.textMute, modifier = Modifier.size(26.dp))
    }
}

/** Filter type: a pressed-in well with a raised orange pill that slides to the chosen type. */
@Composable
private fun TypeRow(model: AppModel, type: FilterType, enabled: Boolean) {
    // A DAC with pass filters gets the icon bar; every other device keeps this text bar exactly as it is.
    if (model.protocol.caps.types.any { it.isPass }) {
        PassTypeRow(model, type, enabled)
        return
    }
    val c = pal
    val haptics = LocalHaptics.current
    val types = listOf(FilterType.PEAK to R.string.filter_peak, FilterType.LOW_SHELF to R.string.filter_low_shelf, FilterType.HIGH_SHELF to R.string.filter_high_shelf)
        .filter { it.first in model.protocol.caps.types }
    val well = RoundedCornerShape(Radii.L)
    val pill = RoundedCornerShape(Radii.M)
    val idx = types.indexOfFirst { it.first == type }.coerceAtLeast(0)
    val atState = animateFloatAsState(idx.toFloat(), label = "type")
    val at by atState
    SegmentTravel(atState, idx)
    // a band of a type this DAC does not offer (made for another DAC) has no cell here: no pill, as on the icon bar - it sat under PEAK and said the band was one
    val offered = types.any { it.first == type }
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(ROW_H)
            .clip(well)
            .background(c.track)
            .sink(well)
            .padding(Grid.INSET),
    ) {
        val w = maxWidth / types.size
        if (offered) Box(
            Modifier
                .offset(x = w * at)
                .width(w)
                .fillMaxHeight()
                .lift(pill, Lift.RAISED)
                .background(c.accent, pill),
        )
        Row(Modifier.fillMaxSize()) {
            types.forEachIndexed { i, (t, label) ->
                val sel = t == type
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(pill)
                        .pressStart(enabled) { if (!sel) haptics.segPress(atState, i) }
                        .clickable(enabled = enabled) { if (!sel) { haptics.segCommit(atState, i); model.setType(t) } }
                        .testTag("type_${t.name.lowercase()}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(stringResource(label), style = Type.segment, color = if (sel && t in model.protocol.caps.types) c.onAccent else c.text, maxLines = 1)
                }
            }
        }
    }
}

/** Response curve of each filter type in a 30 x 20 box (SVG path syntax). */
private val TYPE_ICON_PATHS = mapOf(
    FilterType.PEAK to "M2 14 C9 14 10 4 15 4 C20 4 21 14 28 14",
    FilterType.LOW_SHELF to "M2 5 L9 5 C14 5 15 14 20 14 L28 14",
    FilterType.HIGH_SHELF to "M2 14 L10 14 C15 14 16 5 21 5 L28 5",
    FilterType.HIGH_PASS to "M4 18 C8 9 10 6 16 6 L28 6",
    FilterType.LOW_PASS to "M2 6 L14 6 C20 6 22 9 26 18",
    // A hill that falls to the bottom on both sides: narrower and taller than the PEAK bump.
    FilterType.BAND_PASS to "M3 18 C8 18 10 4 15 4 C20 4 22 18 27 18",
    // Flat magnitude (the line) with a loop in the middle for the phase turn; it must not read as a shelf.
    FilterType.ALL_PASS to "M2 10 H10 C10 4.5 20 4.5 20 10 C20 15.5 10 15.5 10 10 M20 10 H28",
    FilterType.NOTCH to "M2 5 H9 C13 5 13 18 15 18 C17 18 17 5 21 5 H28",
    FilterType.BAND_STOP to "M2 5 C8 5 7 17 12 17 H18 C23 17 22 5 28 5",
)

/** The type bar of a DAC that offers pass filters: icons only, the chosen cell widens to show its name. */
private val PASS_TYPES = listOf(
    FilterType.PEAK to R.string.filter_peak, FilterType.LOW_SHELF to R.string.filter_low_shelf, FilterType.HIGH_SHELF to R.string.filter_high_shelf,
    FilterType.HIGH_PASS to R.string.filter_high_pass, FilterType.LOW_PASS to R.string.filter_low_pass,
    FilterType.BAND_PASS to R.string.filter_band_pass, FilterType.ALL_PASS to R.string.filter_all_pass,
    FilterType.NOTCH to R.string.filter_notch, FilterType.BAND_STOP to R.string.filter_band_stop,
)
private val TYPE_ICON_W = 30.dp
private val TYPE_ICON_H = 20.dp
private val TYPE_ICON_GAP = 6.dp
private val TYPE_CELL_PAD = 10.dp
/** Weight of the chosen cell against 1 for the others; raised per name when the name needs more room. */
private const val TYPE_CHOSEN_WEIGHT = 2.3f

@Composable
private fun FilterIcon(type: FilterType, name: String, color: Color) {
    val path = remember(type) { PathParser().parsePathString(TYPE_ICON_PATHS.getValue(type)).toPath() }
    Canvas(Modifier.size(TYPE_ICON_W, TYPE_ICON_H).semantics { contentDescription = name }) {
        scale(size.width / 30f, size.width / 30f, pivot = Offset.Zero) {
            drawPath(path, color, style = Stroke(width = 2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
private fun PassTypeRow(model: AppModel, type: FilterType, enabled: Boolean) {
    val c = pal
    val haptics = LocalHaptics.current
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val cells = PASS_TYPES.filter { it.first in model.protocol.caps.types }
    val offered = type in model.protocol.caps.types
    val scroll = rememberScrollState()
    val well = RoundedCornerShape(Radii.L)
    val pill = RoundedCornerShape(Radii.M)
    val idx = cells.indexOfFirst { it.first == type }.coerceAtLeast(0)
    val atState = animateFloatAsState(idx.toFloat(), label = "type")
    val at by atState
    SegmentTravel(atState, idx)
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(ROW_H)
            .clip(well)
            .background(c.track)
            .sink(well)
            .padding(Grid.INSET),
    ) {
        val view = maxWidth
        val name = if (offered) stringResource(cells[idx].second) else ""
        val need = remember(name, density) {
            val text = with(density) { measurer.measure(name, Type.segment, maxLines = 1, softWrap = false).size.width.toDp() }
            TYPE_ICON_W + TYPE_ICON_GAP + text + TYPE_CELL_PAD * 2
        }
        // Keep 48 dp for each icon even when the record offers nine shapes. The pill scrolls with the cells.
        val others = cells.size - 1
        val minChosen = if (offered) maxOf(need, 48.dp * TYPE_CHOSEN_WEIGHT) else 48.dp
        val total = maxOf(view, minChosen + 48.dp * others)
        val chosen = if (offered) maxOf(TYPE_CHOSEN_WEIGHT, others * need.value / (total - need).coerceAtLeast(1.dp).value) else 1f
        LaunchedEffect(idx, total, view, chosen) {
            if (total <= view || !offered) return@LaunchedEffect
            val unit = total / (others + chosen)
            val start = with(density) { (unit * idx).toPx() }
            val end = with(density) { (unit * (idx + chosen) - view).toPx() }
            if (start < scroll.value) scroll.animateScrollTo(start.toInt())
            else if (end > scroll.value) scroll.animateScrollTo(ceil(end).toInt())
        }
        Box(Modifier.horizontalScroll(scroll).width(total).fillMaxHeight()) {
            val weights = cells.mapIndexed { i, _ -> animateFloatAsState(if (i == idx) chosen else 1f, label = "typeWeight$i").value }
            val unit = total / weights.sum()
            fun left(i: Int) = unit * weights.take(i).sum()
            val lo = at.toInt().coerceIn(0, cells.size - 1)
            val hi = (lo + 1).coerceAtMost(cells.size - 1)
            val f = (at - lo).coerceIn(0f, 1f)
            if (offered) Box(
                Modifier
                    .offset(x = left(lo) + (left(hi) - left(lo)) * f)
                    .width(unit * weights[lo] + unit * (weights[hi] - weights[lo]) * f)
                    .fillMaxHeight()
                    .lift(pill, Lift.RAISED)
                    .background(c.accent, pill),
            )
            Row(Modifier.fillMaxSize()) {
                cells.forEachIndexed { i, (t, label) ->
                    val sel = t == type
                    val labelAlpha by animateFloatAsState(if (sel) 1f else 0f, label = "typeLabel$i")
                    val color = if (sel) c.onAccent else c.text
                    Box(
                        Modifier
                            .weight(weights[i].coerceAtLeast(0.01f))
                            .fillMaxHeight()
                            .clip(pill)
                            .pressStart(enabled) { if (!sel) haptics.segPress(atState, i) }
                            .clickable(enabled = enabled) { if (!sel) { haptics.segCommit(atState, i); model.setType(t) } }
                            .testTag("type_${t.name.lowercase()}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(Modifier.wrapContentWidth(unbounded = true), verticalAlignment = Alignment.CenterVertically) {
                            FilterIcon(t, stringResource(label), color)
                            if (labelAlpha > 0f) {
                                Spacer(Modifier.width(TYPE_ICON_GAP))
                                Text(stringResource(label), style = Type.segment, color = color, maxLines = 1, softWrap = false, modifier = Modifier.alpha(labelAlpha))
                            }
                        }
                    }
                }
            }
        }
    }
}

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
private fun ParamRow(param: Param, value: Double, enabled: Boolean, scale: io.github.chronosauros.contour.ui.kit.Scale, onTap: () -> Unit, gainStep: Double?, locked: Boolean = false, bandId: String? = null, onChange: (Double) -> Unit) {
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
        RelSlider(param, value, onChange, Modifier.weight(1f).fillMaxHeight().padding(Grid.INSET), enabled = live, scale = scale, owner = bandId, gainStep = gainStep)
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
private fun PreampRow(model: AppModel, p: Profile, sender: Sender, actions: TuneActions) {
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
                db?.let { Param.PREAMP.number(it, model.protocol.preampStep == 1.0) } ?: "--", // -4, not -4.0, on a whole-dB DAC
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

/** 40 dp visual pill inside a 48 dp target; fixed right edge, B grows only to the left. */
@Composable
private fun AbButton(sender: Sender, p: Profile, modifier: Modifier) {
    val c = pal
    val haptics = LocalHaptics.current
    val shape = RoundedCornerShape(Radii.M)
    val enabled = !sender.busy
    val bypassed = sender.bypassed
    val abPress = remember { Any() }
    Box(
        modifier.height(48.dp).widthIn(min = 72.dp)
            .clip(shape)
            .pressStart(enabled) { haptics.segPress(abPress) }
            .clickable(enabled = enabled) { haptics.segCommit(abPress); sender.toggleAb(p) }
            .padding(4.dp)
            .testTag("ab_toggle"),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.height(40.dp).widthIn(min = 64.dp)
                .lift(shape, Lift.RAISED)
                .background(if (bypassed) c.surface2 else c.accent, shape)
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (bypassed) {
                Text(stringResource(R.string.tune_ab_eq_off), style = Type.small, color = c.textDim, maxLines = 1, softWrap = false)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.tune_ab_preamp_kept), style = Type.segment, color = c.text, maxLines = 1, softWrap = false)
            } else {
                Text(stringResource(R.string.tune_ab), style = Type.segment, color = c.onAccent, maxLines = 1, softWrap = false)
            }
        }
    }
}
