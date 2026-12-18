package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import kotlin.math.ceil
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.setType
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

/** Filter type: a pressed-in well with a raised orange pill that slides to the chosen type. */
@Composable
internal fun TypeRow(model: AppModel, type: FilterType, enabled: Boolean) {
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
internal val TYPE_CELL_PAD = 10.dp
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
