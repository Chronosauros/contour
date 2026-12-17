package io.github.chronosauros.contour.ui.tune

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import io.github.chronosauros.contour.ui.UiText
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DeviceFit
import io.github.chronosauros.contour.core.DeviceCapabilities
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.addBand
import io.github.chronosauros.contour.model.transformBandIfCurrent
import io.github.chronosauros.contour.model.update
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.kit.GRID_F
import io.github.chronosauros.contour.ui.kit.GRID_LIMIT_DB
import io.github.chronosauros.contour.ui.kit.LiftGuard
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.LocalPagerLock
import io.github.chronosauros.contour.ui.kit.holdsPager
import io.github.chronosauros.contour.ui.kit.NodeFeel
import io.github.chronosauros.contour.ui.kit.QFeel
import io.github.chronosauros.contour.ui.kit.Scale
import io.github.chronosauros.contour.ui.kit.gridDb
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln

/**
 * Plot frequency logarithmically from 20 Hz to 20 kHz and gain from [gainLo] to [gainHi], inside [PAD] on every side
 * (so the nodes at the edges stay whole). tools/ scripts use the same numbers to find nodes (-12..+12 DACs).
 */
class PlotMap(private val w: Float, private val h: Float, private val pad: Float, private val gainLo: Double = -12.0, private val gainHi: Double = 12.0) {
    private val span = ln(1000.0)
    private val gainSpan = gainHi - gainLo
    fun x(f: Double): Float = (pad + (w - 2 * pad) * ln(f.coerceAtLeast(Dsp.FMIN) / Dsp.FMIN) / span).toFloat()
    fun y(g: Double): Float = (pad + (h - 2 * pad) * (gainHi - g.coerceIn(gainLo, gainHi)) / gainSpan).toFloat()
    // Interpolate the same clipped line segment the graph draws on its log-spaced frequency grid.
    fun curveY(band: Band, curve: DoubleArray): Float {
        if (!curve[0].isFinite()) return y(band.gainDb)
        val index = (ln(band.freqHz / Dsp.FMIN) / span).coerceIn(0.0, 1.0) * curve.lastIndex
        val left = index.toInt().coerceAtMost(curve.lastIndex - 1)
        val start = y(curve[left])
        return start + (y(curve[left + 1]) - start) * (index - left).toFloat()
    }

    fun f(x: Float): Double = 20.0 * exp(((x - pad) / (w - 2 * pad)).coerceIn(0f, 1f) * span)
    fun g(y: Float): Double = gainHi - gainSpan * ((y - pad) / (h - 2 * pad)).coerceIn(0f, 1f)

    companion object {
        /** The plot's gain range for a DAC: its own bounds, never narrower than the old -12..+12. */
        fun range(caps: DeviceCapabilities): Pair<Double, Double> = minOf(-12.0, caps.gainMinDb) to maxOf(12.0, caps.gainMaxDb)
    }
}

private val PAD = 18.dp
private val NODE_RADIUS = 12.dp
private const val NUMBERED_BANDS = 10
private val GRAPH_SHAPE = RoundedCornerShape(Radii.L)
/**
 * Frequency labels. 2K and 5K between 1K and 10K (u/dla8 on Reddit, 15.11.2026: "it feels so cramped"; owner's pick 25.11.2026 of three: 1.8.0's 100 / 1K /
 * 10K, + 2K and 5K, + 2K / 4K / 6K): they sit on grid lines that are already there, so the node and slider haptics tick on them.
 */
private val LABEL_F = listOf(100.0 to "100", 1000.0 to "1K", 2000.0 to "2K", 5000.0 to "5K", 10_000.0 to "10K")
/** Texts the graph keeps laid out between frames: the axis labels (3 + one per 6 dB line) and the node numbers of the largest profile, with room to spare. */
private const val TEXT_CACHE = 64
private val NODE_NUMBERS = Array(TEXT_CACHE) { "${it + 1}" }
private fun nodeNumber(i: Int): String = NODE_NUMBERS.getOrNull(i) ?: "${i + 1}"

/**
 * The response graph of the current profile. Every gesture that starts inside it belongs to it (the pager
 * never gets it): drag a node = frequency / gain, tap = select, double-tap = 0 dB, long-press on an empty
 * spot = new PEAK band, pinch = Q of the selected band. Lifting the finger off a node or out of a pinch keeps
 * the value it rested on ([LiftGuard]). Haptics (owner 14.11.2026, haptics design): the node drag feels [NodeFeel] (round 2), the pinch [QFeel]
 * (round 4), without a grab click; the double tap to 0 dB is a click, like GAIN's zero.
 */
@Composable
fun ResponseGraph(model: AppModel, profile: Profile, modifier: Modifier = Modifier, bypassed: Boolean = false, enabled: Boolean = true,
    /** While the name with ON DAC is held after a simplified send: the bands the DAC plays instead of [profile] (EQ simplified preview), its curve in the accent over the profile ghosted. */
    dac: List<Band>? = null) {
    val c = pal
    val haptics = LocalHaptics.current
    val pagerLock = LocalPagerLock.current
    val context = LocalContext.current
    val nodePaint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
    // Every frame of a drag draws the same texts (the axis labels and a number per node): the cache must hold them all, or each one is laid out again
    // on every frame (the default of 8 entries is fewer than a 2-band profile needs).
    val measurer = rememberTextMeasurer(cacheSize = TEXT_CACHE)
    val curve = remember { DoubleArray(Dsp.DISPLAY_POINTS) }
    val path = remember { Path() }
    val dacCurve = remember { DoubleArray(Dsp.DISPLAY_POINTS) }
    val dacPath = remember { Path() }
    val prof = rememberUpdatedState(profile)
    // the DAC's own gain bounds (device record) for the plot, the nodes and a new band
    val protocol = model.protocol
    val caps = protocol.caps
    // Use the effective shelf form of the editor target.
    val shelfForm = model.protocol.shelfForm
    val (gainLo, gainHi) = PlotMap.range(caps)
    val gridLines = remember(gainLo, gainHi) { gridDb(gainLo, gainHi) }
    val gridLabels = remember(gridLines) { gridLines.filter { it != 0.0 }.map { g -> g to (if (g > 0) "+${g.toInt()}" else "${g.toInt()}") } }
    val selected = model.selectedBand
    val labelStyle = Type.graph.copy(color = c.textMute)
    val numberStyle = Type.node

    Canvas(
        modifier
            .lift(GRAPH_SHAPE)
            .clip(GRAPH_SHAPE)
            .background(c.surface)
            .testTag("graph")
            // a node drag that starts near a screen edge must not become the system back gesture
            .systemGestureExclusion()
            .then(if (enabled) Modifier.holdsPager(pagerLock) else Modifier)
            .pointerInput(enabled, profile.id, protocol) {
                if (!enabled) return@pointerInput
                val pad = PAD.toPx()
                val hitR = 24.dp.toPx()
                val axisSlop = 1.dp.toPx()
                var lastTapTime = 0L
                var lastTapBand: String? = null
                val nodeGuard = LiftGuard<Pair<Double, Double>>(density, "NODE")
                val pinchGuard = LiftGuard<Double>(density, "PINCH")
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    // The plot as it is when the finger comes down. Taken before the wait, it was the plot of the moment the previous touch ended: after the graph
                    // changed height (the slot row appears with a DAC) or range (another DAC), the first touch then looked for the nodes where they used to be.
                    val (lo, hi) = PlotMap.range(caps)
                    val map = PlotMap(size.width.toFloat(), size.height.toFloat(), pad, lo, hi)
                    // the DAC's own ranges for a dragged node, as on the sliders
                    val freqScale = Param.FREQ.scaleFor(caps)!!
                    val held = prof.value
                    val bands0 = held.bands
                    fun Profile.liveBand(i: Int): Band? {
                        val original = bands0.getOrNull(i) ?: return null
                        return bands.getOrNull(i)?.takeIf { it.id == original.id && it.type == original.type }
                    }
                    val selectedAtDown = model.selectedBand
                    fun distance(i: Int): Float {
                        val band = bands0[i]
                        val y = if (bands0.size > NUMBERED_BANDS && i != selectedAtDown) map.curveY(band, curve) else map.y(band.gainDb)
                        return hypot(map.x(band.freqHz) - down.position.x, y - down.position.y)
                    }
                    val hit = bands0.indices.minByOrNull { distance(it) }?.takeIf { distance(it) <= hitR }
                    val slop = viewConfiguration.touchSlop
                    val longMs = viewConfiguration.longPressTimeoutMillis
                    val t0 = down.uptimeMillis
                    var mode = 0 // 0 = undecided, 1 = node drag, 2 = pinch, 3 = moved on empty space / done
                    var grab = Offset.Zero
                    var dragStart = Offset.Zero
                    var movedF = false
                    var movedG = false
                    var pinchD0 = 0f
                    var pinchQ0 = 1.0
                    var total = Offset.Zero
                    var lastUptime = t0
                    var pinching = false
                    var pinchIndex = selectedAtDown
                    lateinit var qScale: Scale
                    lateinit var qFeel: QFeel
                    var pinchSpeed = 0f
                    var pinchD = 0f
                    // a node's gain scale: a shelf of a DAC measured narrower has its own range, as on the sliders
                    val hitBand = hit?.let { bands0.getOrNull(it) }
                    val gScale = Param.GAIN.scaleFor(caps, hitBand?.type)!!
                    val gainStep = if (hitBand?.type == FilterType.HIGH_SHELF) protocol.highShelfStepDb else null
                    val nodeFeel = NodeFeel(haptics, freqScale, gScale, lo, hi, size.width.toFloat(), density)
                    if (hitBand != null) nodeGuard.start(t0, down.position, hitBand.freqHz to hitBand.gainDb)
                    fun moveNode(f: Double, g: Double) {
                        val i = hit ?: return
                        // transformBandIfCurrent rounds even an untouched imported shelf gain. Only snap a moved axis.
                        model.update(held.id) { p ->
                            val b = p.liveBand(i)
                            if (model.currentId != held.id || b == null) p else {
                                val next = b.copy(freqHz = if (movedF) f else b.freqHz, gainDb = if (movedG) g else b.gainDb)
                                p.copy(bands = p.bands.toMutableList().also { it[i] = next })
                            }
                        }
                    }
                    while (true) {
                        val waitLong = mode == 0 && hit == null
                        val ev = if (waitLong) {
                            val left = longMs - (lastUptime - t0)
                            withTimeoutOrNull(left.coerceAtLeast(1)) { awaitPointerEvent() }
                        } else {
                            awaitPointerEvent()
                        }
                        val p = model.current ?: break
                        if (p.id != held.id || model.protocol != protocol) break
                        val node = if (hit == null) null else p.liveBand(hit) ?: break
                        if (ev == null) { // long press on an empty spot
                            mode = 3
                            if (p.bands.size >= model.maxBands) haptics.reject()
                            else {
                                haptics.longPress()
                                model.addBand(map.f(down.position.x), map.g(down.position.y).coerceIn(caps.gainMinDb, caps.gainMaxDb))
                            }
                            continue
                        }
                        ev.changes.forEach { it.consume() } // the graph owns every gesture (moves read with IgnoreConsumed)
                        lastUptime = ev.changes.first().uptimeMillis
                        val pressed = ev.changes.filter { it.pressed }
                        val pinchBand = if (pinching || pressed.size >= 2) {
                            if (model.selectedBand != pinchIndex) break
                            p.liveBand(pinchIndex) ?: break
                        } else null
                        if (pinching && pinchBand != null && pressed.size < 2) { // a pinch ends when a finger lifts
                            pinching = false
                            pinchGuard.release(lastUptime)?.let { q ->
                                model.transformBandIfCurrent(held.id, pinchIndex, pinchBand.id) { it.copy(q = q) }
                            }
                        }
                        if (pressed.isEmpty()) {
                            if (mode == 1) {
                                nodeGuard.release(lastUptime)?.let { (f, g) -> moveNode(f, g) }
                            }
                            if (mode == 0 && hit != null && node != null) {
                                val now = ev.changes.first().uptimeMillis
                                if (lastTapBand == node.id && now - lastTapTime < viewConfiguration.doubleTapTimeoutMillis) {
                                    haptics.centre()
                                    model.transformBandIfCurrent(held.id, hit, node.id) { it.copy(gainDb = 0.0) }
                                    lastTapBand = null
                                } else {
                                    haptics.tap()
                                    model.selectBand(hit)
                                    lastTapTime = now
                                    lastTapBand = node.id
                                }
                            }
                            break
                        }
                        if (pressed.size >= 2 && pinchBand != null) {
                            val d = (pressed[0].position - pressed[1].position).getDistance()
                            if (!pinching) { // a new pinch, also when a second finger comes back
                                mode = 2
                                pinching = true
                                pinchD0 = d.coerceAtLeast(1f)
                                qScale = Param.Q.scaleFor(caps, pinchBand.type)!!
                                pinchQ0 = pinchBand.q.coerceIn(qScale.min, qScale.max)
                                qFeel = QFeel(haptics, qScale)
                                qFeel.start(pinchQ0)
                                pinchSpeed = 0f
                                pinchD = d
                                pinchGuard.start(lastUptime, Offset(d, 0f), pinchQ0)
                            } else {
                                val rawQ = pinchQ0 * pinchD0 / d.coerceAtLeast(1f)
                                val q = qScale.quantize(rawQ)
                                if (q != pinchBand.q) model.transformBandIfCurrent(held.id, pinchIndex, pinchBand.id) { it.copy(q = q) }
                                pinchGuard.move(lastUptime, Offset(d, 0f), q)
                                // the rate of change of the distance between the fingers, dp/ms, smoothed like BandDrag
                                pinchSpeed = 0.6f * pinchSpeed + 0.4f * (abs(d - pinchD) / density / (lastUptime - ev.changes.first().previousUptimeMillis).coerceAtLeast(1L))
                                pinchD = d
                                if (qScale.min != qScale.max && !pinchGuard.settling(lastUptime)) qFeel.move(q, rawQ < qScale.min || rawQ > qScale.max, pinchSpeed.coerceAtMost(1f))
                            }
                            continue
                        }
                        val ch = pressed[0]
                        when (mode) {
                            0 -> {
                                total += ch.positionChangeIgnoreConsumed()
                                if (total.getDistance() > slop) {
                                    if (hit != null && node != null) {
                                        mode = 1
                                        model.selectBand(hit)
                                        pinchIndex = hit
                                        dragStart = ch.position
                                        grab = Offset(map.x(node.freqHz), map.y(node.gainDb)) - dragStart
                                        nodeGuard.move(ch.uptimeMillis, ch.position, node.freqHz to node.gainDb)
                                        nodeFeel.start(node.freqHz, node.gainDb)
                                        haptics.grab()
                                    } else {
                                        mode = 3
                                    }
                                }
                            }
                            1 -> {
                                val b = node ?: break
                                // Keep each original axis exact until the finger actually moves it.
                                movedF = movedF || abs(ch.position.x - dragStart.x) > axisSlop
                                movedG = movedG || (!b.type.isPass && abs(ch.position.y - dragStart.y) > axisSlop)
                                val pos = ch.position + grab
                                val rawF = map.f(pos.x)
                                val rawG = map.g(pos.y)
                                val f = if (movedF) freqScale.quantize(rawF) else b.freqHz
                                val g = if (movedG) gScale.quantize(rawG).onGainGrid(gainStep) else b.gainDb
                                if (f != b.freqHz || g != b.gainDb) moveNode(f, g)
                                nodeGuard.move(ch.uptimeMillis, ch.position, f to g)
                                // the plot's or the range's edge pushed past: the edge click plays once even when the node cannot move on
                                val fx = (pos.x - pad) / (size.width - 2 * pad)
                                val gy = (pos.y - pad) / (size.height - 2 * pad)
                                nodeFeel.step(
                                    f, g,
                                    pushedF = movedF && (fx < 0f || fx > 1f || rawF < freqScale.min || rawF > freqScale.max),
                                    pushedG = movedG && (gy < 0f || gy > 1f || rawG < gScale.min - 1e-9 || rawG > gScale.max + 1e-9),
                                    movePx = if (b.type.isPass) abs(ch.positionChangeIgnoreConsumed().x) else ch.positionChangeIgnoreConsumed().getDistance(),
                                    dtMs = ch.uptimeMillis - ch.previousUptimeMillis,
                                    silent = nodeGuard.settling(ch.uptimeMillis),
                                )
                            }
                        }
                    }
                }
            },
    ) {
        val pad = PAD.toPx()
        val map = PlotMap(size.width, size.height, pad, gainLo, gainHi)
        for (f in GRID_F) {
            val x = map.x(f)
            drawLine(c.grid, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
        }
        for (g in gridLines) {
            val y = map.y(g)
            drawLine(if (g == 0.0) c.track else c.grid, Offset(0f, y), Offset(size.width, y), if (g == 0.0) 1.5.dp.toPx() else 1.dp.toPx())
        }
        // every label starts just right of its grid line
        for ((f, s) in LABEL_F) {
            drawText(measurer, s, Offset(map.x(f) + 4.dp.toPx(), size.height - pad - 12.dp.toPx()), labelStyle)
        }
        for ((g, s) in gridLabels) {
            drawText(measurer, s, Offset(pad - 6.dp.toPx(), map.y(g) - 17.dp.toPx()), labelStyle)
        }

        val bands: List<Band> = profile.bands
        // EQ simplified preview: the profile's curve and nodes ghosted (as under A/B bypass), the DAC's curve over them in the accent
        val preview = dac != null && runCatching { Dsp.responseDb(dac, shelfForm, Dsp.DISPLAY_GRID, dacCurve) }.isSuccess
        val ghostAlpha = if (bypassed || preview) 0.24f else 1f
        val response = runCatching { Dsp.responseDb(bands, shelfForm, Dsp.DISPLAY_GRID, curve) }
        path.reset()
        val freqs = Dsp.DISPLAY_GRID.freqs
        if (response.isSuccess) {
            for (i in curve.indices) {
                val x = map.x(freqs[i])
                val y = map.y(curve[i])
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, c.text.copy(alpha = ghostAlpha), style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        } else {
            curve[0] = Double.NaN // no curve to place dots on
            val reasons = DeviceFit.blockIssues(model.protocol, profile).ifEmpty { listOfNotNull(response.exceptionOrNull()?.message) }
            drawText(measurer, UiText.Core(model.protocol.invalidEqHeadline(profile, reasons)).resolve(context), Offset(pad, pad), Type.graph.copy(color = c.text))
        }

        if (preview) {
            dacPath.reset()
            for (i in dacCurve.indices) {
                val x = map.x(freqs[i]); val y = map.y(dacCurve[i])
                if (i == 0) dacPath.moveTo(x, y) else dacPath.lineTo(x, y)
            }
            drawPath(dacPath, c.accent, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }

        val r = NODE_RADIUS.toPx()
        // Draw the dots first so the numbered selection stays on top, at its own draggable gain.
        val dots = bands.size > NUMBERED_BANDS
        if (dots) bands.forEachIndexed { i, b ->
            if (i != selected) {
                val center = Offset(map.x(b.freqHz), map.curveY(b, curve))
                drawCircle((if (b.enabled) c.fill else c.textMute).copy(alpha = ghostAlpha), r / 4f, center)
            }
        }
        // nodes stand a little above the plot: a small soft shadow under each enabled node
        val shadowA = 0.5f * c.shadowAlpha * ghostAlpha
        bands.forEachIndexed { i, b ->
            if (dots && i != selected) return@forEachIndexed
            val o = Offset(map.x(b.freqHz), map.y(b.gainDb))
            val sel = i == selected
            val fill = (if (sel) c.accent else c.fill).copy(alpha = ghostAlpha)
            if (b.enabled) {
                nodePaint.color = fill.toArgb()
                nodePaint.setShadowLayer(4.dp.toPx(), 0f, 1.5.dp.toPx(), c.shadow.copy(alpha = shadowA).toArgb())
                drawIntoCanvas { it.nativeCanvas.drawCircle(o.x, o.y, r, nodePaint) }
            } else {
                drawCircle(c.surface.copy(alpha = ghostAlpha), r, o)
                drawCircle(fill, r - 1.dp.toPx(), o, style = Stroke(2.dp.toPx()))
            }
            // one layout per number, whatever its colour: the colour is given when it is drawn
            val t = measurer.measure(nodeNumber(i), numberStyle)
            drawText(t, color = (if (!b.enabled) fill else if (sel) c.onAccent else c.bg).copy(alpha = ghostAlpha), topLeft = Offset(o.x - t.size.width / 2f, o.y - t.size.height / 2f))
        }
        if (bypassed) drawLine(c.text, Offset(pad, map.y(0.0)), Offset(size.width - pad, map.y(0.0)), 2.5.dp.toPx(), cap = StrokeCap.Round)
    }
}

/**
 * The curve a DAC holds, read only (the ADD sheet): the plot of the Tune graph - the same frequency grid and labels, the same gain lines, the same line - with no nodes and no gestures. [bands] are the bands the
 * read found, in the intended domain; the gain range grows past -12..+12 when a band needs it. It draws on whatever it stands on (the sheet's well).
 */
@Composable
fun DacCurve(bands: List<Band>, modifier: Modifier = Modifier) {
    val c = pal
    val measurer = rememberTextMeasurer(cacheSize = TEXT_CACHE)
    val curve = remember { DoubleArray(Dsp.DISPLAY_POINTS) }
    val path = remember { Path() }
    fun displayGain(b: Band) = if (abs(b.gainDb) <= GRID_LIMIT_DB) b.gainDb else 0.0
    val lo = minOf(-12.0, (bands.minOfOrNull(::displayGain) ?: 0.0).let { kotlin.math.floor(it / 6) * 6 })
    val hi = maxOf(12.0, (bands.maxOfOrNull(::displayGain) ?: 0.0).let { kotlin.math.ceil(it / 6) * 6 })
    val gridLines = remember(lo, hi) { gridDb(lo, hi) }
    val gridLabels = remember(gridLines) { gridLines.filter { it != 0.0 }.map { g -> g to (if (g > 0) "+${g.toInt()}" else "${g.toInt()}") } }
    val labelStyle = Type.graph.copy(color = c.textMute)
    Canvas(modifier.testTag("add_curve")) {
        val pad = PAD.toPx()
        val map = PlotMap(size.width, size.height, pad, lo, hi)
        for (f in GRID_F) {
            val x = map.x(f)
            drawLine(c.grid, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
        }
        for (g in gridLines) {
            val y = map.y(g)
            drawLine(if (g == 0.0) c.track else c.grid, Offset(0f, y), Offset(size.width, y), if (g == 0.0) 1.5.dp.toPx() else 1.dp.toPx())
        }
        for ((f, s) in LABEL_F) drawText(measurer, s, Offset(map.x(f) + 4.dp.toPx(), size.height - pad - 12.dp.toPx()), labelStyle)
        for ((g, s) in gridLabels) drawText(measurer, s, Offset(pad - 6.dp.toPx(), map.y(g) - 17.dp.toPx()), labelStyle)
        val response = runCatching { Dsp.responseDb(bands, io.github.chronosauros.contour.core.ShelfForm.SLOPE, Dsp.DISPLAY_GRID, curve) }
        if (response.isSuccess) {
            path.reset()
            val freqs = Dsp.DISPLAY_GRID.freqs
            for (i in curve.indices) {
                val x = map.x(freqs[i]); val y = map.y(curve[i])
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, c.text, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
