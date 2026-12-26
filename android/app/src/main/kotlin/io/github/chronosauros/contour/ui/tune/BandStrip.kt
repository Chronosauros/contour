package io.github.chronosauros.contour.ui.tune

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import kotlin.math.ceil
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.core.BandStripPlan
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.addBand
import io.github.chronosauros.contour.model.deleteBand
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

/**
 * What the band strip shows of a profile: how many bands it has and which are enabled. It is equal on every step of a FREQ / GAIN / Q drag, so the strip
 * (a cell per band, laid out from the row width) is skipped then instead of being composed again with each new copy of the profile.
 */
@Immutable
internal data class BandFlags(val enabled: List<Boolean>) {
    val size: Int get() = enabled.size
}

/**
 * The bands 1..N and then "+" and "-" in one well like PEAK / USER: the chosen band on the orange pill, 20 sp numbers,
 * 36 dp cells that scroll when they do not fit, "+" and "-" pinned at the well's right end so they stay in reach
 * whatever the band count. Tap = select; a long press on any band selects it and switches its bypass on or off;
 * "-" = delete the selected band (UNDO brings it back). A bypassed band is an outline (accent when chosen) - like its
 * ring on the graph.
 */
@Composable
internal fun BandStrip(model: AppModel, bands: BandFlags, actions: TuneActions, enabled: Boolean) {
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
    val bypassAction = stringResource(R.string.band_bypass)
    val enableAction = stringResource(R.string.band_enable)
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
                            // a first tap selects (the pair starts at the press, [pressStart]); a tap on the band that is already selected does nothing
                            onClick = { if (!sel) { haptics.segCommit(atState, i); model.selectBand(i) } },
                            // what a screen reader says holding does
                            onLongClickLabel = if (on) bypassAction else enableAction,
                            onLongClick = { haptics.longPress(); if (!sel) haptics.segCommit(atState, i); model.selectBand(i); actions.bypass(i) },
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
