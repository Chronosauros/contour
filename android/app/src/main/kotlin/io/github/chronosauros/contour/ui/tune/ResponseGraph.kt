package io.github.chronosauros.contour.ui.tune

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import io.github.chronosauros.contour.ui.UiText
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DeviceFit
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.DacDsp
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.core.isShelf
import io.github.chronosauros.contour.ui.DarkPalette
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.addBand
import io.github.chronosauros.contour.model.transformBandIfCurrent
import io.github.chronosauros.contour.model.update
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.kit.LiftGuard
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.LocalPagerLock
import io.github.chronosauros.contour.ui.kit.holdsPager
import io.github.chronosauros.contour.ui.kit.NodeFeel
import io.github.chronosauros.contour.ui.kit.QFeel
import io.github.chronosauros.contour.ui.kit.Scale
import kotlin.math.abs

internal val NODE_RADIUS = 12.dp
private val GRAPH_SHAPE = RoundedCornerShape(Radii.L)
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
internal fun ResponseGraph(model: AppModel, profile: Profile, modifier: Modifier = Modifier, bypassed: Boolean = false, enabled: Boolean = true,
    /** The frequency scale, read in every frame it is drawn. */
    axis: () -> FreqAxis = { FreqAxis.FLAT },
    /** A node is being dragged, or no longer: the scale must stand still under it. */
    onNodeDrag: (Boolean) -> Unit = {},
    /** The buttons over the graph, which fade while a band is moved under them. */
    fade: IslandFade? = null,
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
    val path = remember { Path() }
    val prof = rememberUpdatedState(profile)
    val protocol = model.protocol
    val caps = protocol.caps
    val dsp = protocol.dsp
    val bands = profile.bands
    val selected = model.selectedBand
    val selection = bands.getOrNull(selected)
    val response = remember(bands, dsp) { runCatching { Dsp.responseDb(bands, dsp, CurveGrid.grid) } }
    val curve = response.getOrNull()
    val dacCurve = remember(dac, dsp) { dac?.let { runCatching { Dsp.responseDb(it, dsp, CurveGrid.grid) }.getOrNull() } }
    val levels = remember(bands, selected, dsp) { NodeLevels(bands, dsp, selected, curve) }
    val liveLevels = rememberUpdatedState(levels)
    // The second boundary is the rest when enabled, or the hypothetical sum when disabled.
    val boundary = remember(curve, selection, dsp, dac) {
        if (curve == null || selection == null || dac != null) null else runCatching {
            val own = Dsp.bandDb(selection, dsp, CurveGrid.grid)
            for (i in own.indices) own[i] = if (selection.enabled) curve[i] - own[i] else curve[i] + own[i]
            own.takeIf { it.all(Double::isFinite) }
        }.getOrNull()
    }
    // Match the manual value displayed by PreampRow, including register rounding.
    val ceiling = profile.preampDb?.let { stored ->
        -when {
            !protocol.preampFits(bands, stored) -> stored
            model.roundedPreamp -> model.shownPreamp(profile)
            else -> protocol.heldPreamp(stored)
        }
    }
    val exceeds = ceiling != null && curve != null && (0..CurveGrid.LAST).any { curve[it] > ceiling + 0.05 }
    val base = PlotMap.range(caps)
    var dragging by remember(enabled, profile.id, protocol) { mutableStateOf(false) }
    val range = animatedRange(base.fit(curve, levels.db, dacCurve, ceiling = ceiling), dragging)
    val numberStyle = Type.node
    val scale = rememberUpdatedState(axis)
    var widthPx by remember { mutableIntStateOf(0) }
    var heightPx by remember { mutableIntStateOf(0) }
    val labels = labelAlphas(scale, widthPx, measurer)
    val nodeDrag = rememberUpdatedState(onNodeDrag)
    if (fade != null) WatchIsland(fade, bands, selected, curve, levels) { dpPx ->
        if (widthPx == 0) null else PlotMap(widthPx.toFloat(), heightPx.toFloat(), dpPx, range.value, axis())
    }

    Canvas(
        modifier
            .lift(GRAPH_SHAPE)
            .clip(GRAPH_SHAPE)
            .background(c.surface)
            .testTag("graph")
            .onSizeChanged { widthPx = it.width; heightPx = it.height }
            // a node drag that starts near a screen edge must not become the system back gesture
            .systemGestureExclusion()
            .then(if (enabled) Modifier.holdsPager(pagerLock) else Modifier)
            .pointerInput(enabled, profile.id, protocol) {
                nodeDrag.value(false)
                if (!enabled) return@pointerInput
                val hitR = 24.dp.toPx()
                val axisSlop = 1.dp.toPx()
                var lastTapTime = 0L
                var lastTapBand: String? = null
                val nodeGuard = LiftGuard<Pair<Double, Double>>(density, "NODE")
                val pinchGuard = LiftGuard<Double>(density, "PINCH")
                awaitEachGesture {
                    dragging = false
                    nodeDrag.value(false)
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    // The plot as it is when the finger comes down. Taken before the wait, it was the plot of the moment the previous touch ended: after the graph
                    // changed height (the slot row appears with a DAC) or range (another DAC), the first touch then looked for the nodes where they used to be.
                    var map = PlotMap(size.width.toFloat(), size.height.toFloat(), density, range.value, scale.value())
                    // the DAC's own ranges for a dragged node, as on the sliders
                    val freqScale = Param.FREQ.scaleFor(caps)!!
                    val held = prof.value
                    val bands0 = held.bands
                    fun Profile.liveBand(i: Int): Band? {
                        val original = bands0.getOrNull(i) ?: return null
                        return this.bands.getOrNull(i)?.takeIf { it.id == original.id && it.type == original.type }
                    }
                    val selectedAtDown = model.selectedBand
                    val points = map.positions(bands0, liveLevels.value)
                    fun distance(i: Int) = (points[i] - down.position).getDistance()
                    val nearest = points.indices.minByOrNull(::distance)
                    val hit = nearest?.takeIf { distance(it) <= hitR }?.let {
                        if (selectedAtDown in points.indices && distance(selectedAtDown) <= minOf(hitR, distance(it) + 6.dp.toPx()))
                            selectedAtDown else it
                    }
                    val slop = viewConfiguration.touchSlop
                    val longMs = viewConfiguration.longPressTimeoutMillis
                    val t0 = down.uptimeMillis
                    var mode = 0 // 0 = undecided, 1 = node drag, 2 = pinch, 3 = moved on empty space / done
                    var grabX = 0f
                    var gainAtGrab = 0.0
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
                    val nodeFeel = NodeFeel(haptics, freqScale, gScale, base.lo, base.hi, size.width.toFloat(), density)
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
                                val f = Math.round(map.f(down.position.x)).toDouble().coerceIn(caps.freqMinHz, caps.freqMaxHz)
                                val sum = runCatching { Dsp.responseDb(p.bands, dsp, Dsp.FreqGrid(doubleArrayOf(f)))[0] }.getOrDefault(0.0)
                                model.addBand(f, (map.g(down.position.y) - sum).coerceIn(caps.gainMinDb, caps.gainMaxDb))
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
                                qScale = Param.Q.scaleFor(caps, pinchBand.type, pinchBand.freqHz)!!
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
                                        dragging = true
                                        // the scale stops where it is now and stays there until the finger lifts
                                        nodeDrag.value(true)
                                        map = PlotMap(size.width.toFloat(), size.height.toFloat(), density, range.value, scale.value())
                                        grabX = map.x(node.freqHz) - dragStart.x
                                        gainAtGrab = node.gainDb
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
                                val x = ch.position.x + grabX
                                val rawF = map.f(x)
                                val k = if (b.type.isShelf) 2 else 1
                                val rawG = gainAtGrab + k * (dragStart.y - ch.position.y) * map.dbPerPx
                                val f = if (movedF) freqScale.quantize(rawF) else b.freqHz
                                val g = if (movedG) gScale.quantize(rawG).onGainGrid(gainStep) else b.gainDb
                                if (f != b.freqHz || g != b.gainDb) moveNode(f, g)
                                nodeGuard.move(ch.uptimeMillis, ch.position, f to g)
                                // the plot's or the range's edge pushed past: the edge click plays once even when the node cannot move on
                                nodeFeel.step(
                                    f, g,
                                    pushedF = movedF && (x < map.left || x > map.right || rawF < freqScale.min || rawF > freqScale.max),
                                    pushedG = movedG && (rawG < gScale.min - 1e-9 || rawG > gScale.max + 1e-9),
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
        val drawn = axis()
        val map = PlotMap(size.width, size.height, density, range.value, drawn, strip = true)
        val ceilingY = ceiling?.takeIf {
            it >= map.range.lo && it < map.range.hi && (it > 0 || exceeds)
        }?.let(map::y)
        if (ceilingY != null) {
            // On the light page sunken is almost the page colour and the card looked cut off at the limit: a shade of the card instead.
            if (c == DarkPalette) drawRect(c.sunken, size = Size(size.width, ceilingY), alpha = 0.72f)
            else drawRect(c.text, size = Size(size.width, ceilingY), alpha = 0.12f)
        }
        drawAxes(map, c, measurer)
        if (ceilingY != null) {
            drawLine(c.textMute, Offset(0f, ceilingY), Offset(size.width, ceilingY), 1.5.dp.toPx())
        }
        val ghostAlpha = if (bypassed || dacCurve != null) 0.24f else 1f
        val stroke = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        if (curve != null) {
            if (boundary != null && selection != null) {
                val rest = if (selection.enabled) boundary else curve
                map.trace(path, rest, fill = true)
                drawPath(path, c.text, alpha = ghostAlpha * (if (c == DarkPalette) 0.11f else 0.10f))
                if (selection.enabled) {
                    map.trace(path, curve, rest)
                    drawPath(path, c.accent, alpha = ghostAlpha * 0.34f)
                    map.trace(path, rest)
                    drawPath(path, c.textMute, alpha = ghostAlpha, style = Stroke(1.25.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                } else {
                    map.trace(path, boundary)
                    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                    drawPath(path, c.accent, alpha = ghostAlpha, style = Stroke(1.5.dp.toPx(), pathEffect = dash))
                }
            }
            map.trace(path, curve)
            drawPath(path, c.text, alpha = ghostAlpha, style = stroke)
            if (ceilingY != null && exceeds) clipRect(bottom = ceilingY) {
                drawPath(path, c.accent, alpha = ghostAlpha,
                    style = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        } else {
            val reasons = DeviceFit.blockIssues(protocol, profile).ifEmpty { listOfNotNull(response.exceptionOrNull()?.message) }
            drawText(measurer, UiText.Core(protocol.invalidEqHeadline(profile, reasons)).resolve(context),
                Offset(map.left, map.top), Type.graph.copy(color = c.text))
        }
        if (dacCurve != null) {
            map.trace(path, dacCurve)
            drawPath(path, c.accent, style = stroke)
        }
        // the flat line of the bypass, drawn over the nodes below, goes on into the strip too
        if (bypassed) drawLine(c.text, Offset(map.right, map.y(0.0)), Offset(size.width, map.y(0.0)), 2.5.dp.toPx())
        drawStrip(map, c)
        drawLabels(map, labels.value, c, measurer)

        val r = NODE_RADIUS.toPx()
        val points = map.positions(bands, levels)
        val dots = bands.size > NUMBERED_BANDS
        if (dots) {
            bands.forEachIndexed { i, b ->
                if (i != selected) drawCircle(if (b.enabled) c.fill else c.textMute, r / 4f, points[i], alpha = ghostAlpha)
            }
        } else {
            for (i in points.indices) for (j in i + 1 until points.size) {
                val a = map.x(bands[i].freqHz)
                val b = map.x(bands[j].freqHz)
                if (points[i].x == a && points[j].x == b) continue
                if (abs(a - b) < 10.dp.toPx() && (points[i] - points[j]).getDistance() <= 2 * r) {
                    drawLine(c.track, points[i], points[j], 30.dp.toPx(), cap = StrokeCap.Round, alpha = ghostAlpha)
                }
            }
        }
        // nodes stand a little above the plot: a small soft shadow under each enabled node
        val shadowA = 0.5f * c.shadowAlpha * ghostAlpha
        fun drawNode(i: Int) {
            val b = bands[i]
            val o = points[i]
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
        if (!dots) for (i in bands.indices) if (i != selected) drawNode(i)
        if (selection != null) drawNode(selected)
        if (bypassed) drawLine(c.text, Offset(map.left, map.y(0.0)), Offset(map.right, map.y(0.0)), 2.5.dp.toPx(), cap = StrokeCap.Round)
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
    val curve = remember(bands) { runCatching { Dsp.responseDb(bands, DacDsp(ShelfForm.SLOPE), CurveGrid.grid) }.getOrNull() }
    val path = remember { Path() }
    val range = animatedRange(PlotRange(-12.0, 12.0).fit(curve))
    Canvas(modifier.testTag("add_curve")) {
        val map = PlotMap(size.width, size.height, density, range.value)
        drawAxes(map, c, measurer)
        drawLabels(map, PLAIN_LABELS, c, measurer)
        if (curve != null) {
            map.trace(path, curve)
            drawPath(path, c.text, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
