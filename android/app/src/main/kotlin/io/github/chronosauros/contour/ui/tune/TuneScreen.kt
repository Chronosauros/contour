package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.chronosauros.contour.ui.TuneOptions
import io.github.chronosauros.contour.ui.simplifiedNote
import io.github.chronosauros.contour.ui.oneDecimalDb
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.beginGesture
import io.github.chronosauros.contour.model.endGesture
import io.github.chronosauros.contour.model.transformBandIfCurrent
import io.github.chronosauros.contour.model.DacEditor
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.asString
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.pressStart
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.model.Link

/** What Tune asks of the app shell. */
interface TuneActions {
    fun edit(id: String)
    fun value(param: Param)
    /** A band was held: switch its bypass. */
    fun bypass(index: Int)
    fun sendDetails()
    fun service()
}

private val SIDE = Grid.SIDE
internal val GAP = Grid.GAP
internal val ROW_H = Grid.ROW
private val GRAPH_MIN = 200.dp
/** The graph goes down to this while SEND INTERRUPTED stands on the page: the whole message comes first, and it goes with a tap. */
private val GRAPH_MIN_INTERRUPTED = 120.dp
private val BAND_PARAMS = listOf(Param.FREQ, Param.GAIN, Param.Q)

/** Tune: the current profile - graph, bands, the selected band's values, preamp, HOLD TO SEND. */
@Composable
fun TuneScreen(model: AppModel, device: AppSession, sender: Sender, editor: DacEditor, actions: TuneActions, top: Dp, bottom: Dp) {
    val p = model.current
    var holding by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val newSlider = TuneOptions.newSlider(context).value
    val zoom = rememberGraphZoom(model, TuneOptions.autoZoom(context).value, newSlider, !TuneOptions.keepZoom(context).value)
    val axis = { zoom?.axis ?: FreqAxis.FLAT }
    val bottomPad = bottom + (Grid.GROUP - GAP)
    val fade = remember { IslandFade() }
    val gestures = Modifier
        .fillMaxSize()
        // One touch = one UNDO step: opened before any child sees the first finger, closed after every
        // child (a drag's lift-off value included) has handled the last finger going up.
        .pointerInput(model) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    if (e.changes.any { it.changedToDown() }) {
                        model.beginGesture()
                        fade.down(model.current?.bands)
                    }
                }
            }
        }
        .pointerInput(model) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Final)
                    if (e.changes.none { it.pressed }) {
                        model.endGesture()
                        fade.up()
                    }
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
            TuneHeader(model, p, sender, actions, false)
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
    val playback = tunePlayback(p, device, sender)
    val title = playback.title(p.name, device.localSlotTitle, editor.openedSlotName)
    // EQ simplified: what the DAC plays instead of the profile on screen; holding the name and ON DAC shows it on the graph
    val simplified = if (playback.onDac) sender.simplifiedOnDac(p) else null
    val previewing = simplified != null && holding
    val bandsEnabled = !sender.bypassed && !sender.abBusy
    val slots = playback.target.showSlots
    // The block message and the button share one preflight. The controller checks again at send time.
    val issues = if (playback.target.checkIssues) {
        remember(p, device.protocol, device.snapshot, playback.target.destinationSlot) { device.sendIssues(p) }
    } else emptyList()
    val graphMin = if (device.interruptedSend != null) GRAPH_MIN_INTERRUPTED else GRAPH_MIN
    // Header, band strip, type, parameters and preamp. The graph adds one more item, so there are as many gaps as rows.
    val rows = 4 + BAND_PARAMS.size
    // The page is two parts: the scrolling one (header, graph, controls) and the foot (slot caption and row, HOLD TO SEND), which sits right above the page bar whatever the caption says
    // and takes its height off the scrolling part (owner, run 2026-10-23-fiio-k13-r2r-01-phone: "USER10: <name>" pushed HOLD TO SEND under the bar).
    // Short screens scroll to keep at least graphMin for the graph.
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
                            { TuneHeader(model, p, sender, actions, playback.onDac, simplifiedNote(simplified), title) { holding = it } },
                            {
                                // The graph is not mirrored on a right-to-left phone (Material: charts and graphs keep their direction): low
                                // frequencies on the left, the dB scale on the left edge, and A/B in the top right corner, clear of that scale.
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Box {
                                        ResponseGraph(model, p, Modifier.fillMaxSize(), bypassed = sender.bypassed, enabled = bandsEnabled,
                                            axis = axis, onNodeDrag = { zoom?.hold(it) }, fade = fade,
                                            dac = if (previewing) simplified.bands else null)
                                        if (sender.canAb(p)) AbButton(sender, p, Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 8.dp))
                                        // A/B takes 80 dp of the other corner, its EQ OFF form more.
                                        EffectIsland(model, device, sender, fade, Modifier.align(Alignment.TopStart),
                                            endTaken = if (!sender.canAb(p)) 0.dp else if (sender.bypassed) 220.dp else 80.dp)
                                        if (previewing) SimplifiedPill(simplified, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp, start = 12.dp, end = 12.dp))
                                        else GraphNotice(model, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp, start = 12.dp, end = 12.dp))
                                    }
                                }
                            },
                            { TuneControls(model, p, device, sender, actions, bandsEnabled, spacing, issues, playback.target.showIssue, zoom, newSlider) },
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
                        val gh = maxOf(graphMin.roundToPx(), free)
                        val g = graph.first().measure(Constraints.fixed(cs.maxWidth, gh))
                        layout(cs.maxWidth, h.height + gap + gh + gap + r.height) {
                            h.place(0, 0)
                            g.place(0, h.height + gap)
                            r.place(0, h.height + gap + gh + gap)
                        }
                    }
                }
            },
            { Box(Modifier.padding(horizontal = SIDE).padding(top = GAP, bottom = bottom)) { TuneFoot(model, p, device, sender, editor, actions, playback, issues) } },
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

/** Band controls, preamp and notices in the scrolling part of Tune. */
@Composable
private fun TuneControls(
    model: AppModel, p: Profile, device: AppSession, sender: Sender, actions: TuneActions,
    bandsEnabled: Boolean, spacing: Dp, issues: List<String>, showIssue: Boolean, zoom: GraphZoomState?, newSlider: Boolean,
) {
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
                // On a DAC whose Q range follows the frequency (the Air Link) only the Q row gets a new scale while FREQ is dragged; everywhere else the range never changes.
                val qRange = caps.qRange(b.type, b.freqHz)
                val qScale = remember(caps, b.type, qRange) { Param.Q.scaleFor(caps, b.type, b.freqHz)!! }
                // ids, not this pass's profile and band objects: a callback that holds those is a new one on every step of a drag, and its row is never skipped
                val profileId = p.id
                val bandId = b.id
                BAND_PARAMS.forEachIndexed { k, param ->
                    ParamRow(param, param.of(b), enabled = bandsEnabled, scale = if (param == Param.Q) qScale else scales[k], onTap = { actions.value(param) },
                        gainStep = if (param == Param.GAIN && b.type == FilterType.HIGH_SHELF) model.protocol.highShelfStepDb else null,
                        locked = b.type.isPass && param == Param.GAIN, bandId = bandId, zoom = if (param == Param.FREQ && newSlider) zoom else null) { v ->
                        if (param == Param.FREQ && !newSlider) zoom?.follow(v)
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
                Text(stringResource(R.string.tune_preamp_outside_range, UiText.Core(model.protocol.preampLabel).asString(), Param.PREAMP.number(db, model.protocol.preampStep >= 1.0)), color = pal.textDim, style = Type.small)
            }
        }
        // Keep the blocked-send reason and DAC notices above the fixed slot row and send button.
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
            if (showIssue) {
                issues.firstOrNull()?.let { Text(stringResource(R.string.tune_send_blocked, UiText.Core(it).asString()), color = pal.textDim, style = Type.small) }
            }
        }
        device.error?.let { Text(it.asString(), color = pal.textDim, style = Type.small) }
    }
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
            .semantics { liveRegion = LiveRegionMode.Polite } // a screen reader reads it when it appears
            .testTag("graph_notice"),
    )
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
