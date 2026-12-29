package io.github.chronosauros.contour.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.BuildConfig
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.BypassNoticeRow
import io.github.chronosauros.contour.ui.GraphZoomRow
import io.github.chronosauros.contour.ui.KeepZoomRow
import io.github.chronosauros.contour.ui.NewSliderRow
import io.github.chronosauros.contour.ui.TuneOptions
import io.github.chronosauros.contour.ui.HapticsRow
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.SoundbloomsBy
import io.github.chronosauros.contour.ui.SoundbloomsWordmark
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.openSoundblooms
import io.github.chronosauros.contour.ui.UsbAttachRow
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal

/**
 * The grey raised button of the bottom and of the empty slot (owner 26.11.2026): AppButton's look (surface2, RAISED, the button type) at the size of every control
 * of the bottom - 48 dp, M corners. [onClick] null = the row around it takes the tap (the empty slot); with it the whole button is the target (one tap haptic).
 */
@Composable
internal fun GreyButton(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable BoxScope.() -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    val shape = RoundedCornerShape(Radii.M)
    Box(
        modifier
            .lift(shape, Lift.RAISED)
            .clip(shape)
            .background(c.surface2)
            .let { if (onClick == null) it else it.clickable(role = Role.Button) { haptics.tap(); onClick() } },
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/** REORDER PROFILES: a 64 dp row with the grey button of 48 dp in it (8 dp of air), the text in the accent colour. */
@Composable
private fun ReorderRow(onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(ROW_H).padding(Grid.GAP)) {
        GreyButton(Modifier.fillMaxSize().testTag("reorder_profiles"), onClick) {
            Text(stringResource(R.string.library_reorder_profiles), style = Type.segment, color = pal.accent, maxLines = 1)
        }
    }
}

/** A full-width grey button row of the bottom, as REORDER PROFILES. */
@Composable
private fun FootButtonRow(text: String, tag: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(ROW_H).padding(Grid.GAP)) {
        GreyButton(Modifier.fillMaxSize().testTag(tag), onClick) {
            Text(text, style = Type.segment, color = pal.accent, maxLines = 1)
        }
    }
}

/**
 * The bottom of the Library (owner 26.11.2026): one block in the language of the profile list, [Grid.GROUP] under the lists as the EQ and DAC pages separate their groups,
 * with full-width lines between its rows - REORDER PROFILES (the same grey button as the "+" of the list), BACKUP (the whole library to one file, the same kind of row; owner 27.11.2026 -
 * its way back, RESTORE FROM BACKUP, is in NEW PROFILE under the "+"), OPEN CONTOUR with an OFF | ON well and HAPTIC FEEDBACK as a menu
 * like FILTER on the DAC page, SHOW BAND BYPASS NOTICE with an OFF | ON well, rows like those of the DAC page - then [EqPageGroup] and under it the ABOUT line.
 */
@Composable
internal fun LibraryBottom(optionW: Dp, onReorder: () -> Unit, onBackup: () -> Unit, onAbout: () -> Unit) {
    val c = pal
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(start = SIDE, end = SIDE, top = Grid.GROUP).lift(BLOCK, Lift.CARD).background(c.surface, BLOCK).testTag("library_foot")) {
            ReorderRow(onReorder)
            FootHairline()
            FootButtonRow(stringResource(R.string.library_backup), "library_backup", onBackup)
            FootHairline()
            UsbAttachRow(optionW)
            FootHairline()
            HapticsRow(optionW)
            FootHairline()
            BypassNoticeRow(optionW)
        }
        EqPageGroup(optionW)
        // the way to the privacy policy and the open-source notices, always visible at the foot of the library, with the version (centred, one line)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = SIDE)
                .height(Grid.ROW)
                .clip(BLOCK)
                .clickable(onClick = onAbout)
                .testTag("licences"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${stringResource(R.string.library_about)} · ${BuildConfig.VERSION_NAME}",
                style = Type.small, color = c.textMute, maxLines = 2, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
            )
        }
        SoundbloomsFoot()
    }
}

/** The switches of [TuneOptions] in a card of their own under a small header, as the sections of the DAC page (owner 29.12.2026: "powinniśmy jakoś pogrupować i rozdzielić"). */
@Composable
private fun EqPageGroup(optionW: Dp) {
    val c = pal
    Text(
        stringResource(R.string.freq_graph_header), style = Type.small, color = c.textDim, maxLines = 1,
        modifier = Modifier.padding(start = SIDE + 6.dp, end = SIDE, top = Grid.GROUP + Grid.GAP).semantics { heading() }.testTag("freq_graph_header"),
    )
    Column(Modifier.fillMaxWidth().padding(start = SIDE, end = SIDE, top = Grid.GAP).lift(BLOCK, Lift.CARD).background(c.surface, BLOCK).testTag("freq_graph_settings")) {
        NewSliderRow(optionW)
        FootHairline()
        GraphZoomRow(optionW)
        if (TuneOptions.autoZoom(LocalContext.current).value) {
            FootHairline()
            KeepZoomRow(optionW)
        }
    }
}

/**
 * The very bottom of the Library, under the ABOUT line (owner 14.12.2026: "Contour by soundblooms - nasze logo", under it "see more: www.soundblooms.com"): the lockup of
 * contoureq.app's header - Contour, "by" and the Soundblooms wordmark with its living face (skill soundblooms-mark) - and a line that opens soundblooms.com in the browser.
 */
@Composable
private fun SoundbloomsFoot() {
    val c = pal
    val context = LocalContext.current
    val url = stringResource(R.string.soundblooms_url)
    // the two lines sit close together (owner 14.12.2026: "to powinno być blisko siebie, te dwa wiersze"); the whole block is the one tap target, so it stays over 48 dp
    Column(
        Modifier.fillMaxWidth().padding(horizontal = SIDE).padding(top = Grid.GAP).clip(BLOCK).clickable { openSoundblooms(context, url) }.padding(vertical = 8.dp).testTag("library_soundblooms"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // the lockup is a brand line, "Contour by soundblooms" in this order on a right-to-left phone too
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row {
                Text("Contour", style = Type.rowName, color = c.text, maxLines = 1, modifier = Modifier.alignByBaseline())
                SoundbloomsBy(15.sp, c.textDim, Modifier.alignByBaseline().padding(start = 8.dp, end = 6.dp))
                SoundbloomsWordmark(15.sp, c.textDim, Modifier.alignByBaseline())
            }
        }
        Text(
            buildAnnotatedString {
                append(stringResource(R.string.library_see_more))
                append(' ')
                withStyle(SpanStyle(color = c.accent)) { append(stringResource(R.string.library_see_more_site)) }
            },
            style = Type.small, color = c.textMute, maxLines = 1, modifier = Modifier.padding(top = 4.dp).testTag("library_soundblooms_link"),
        )
    }
}

@Composable
private fun FootHairline() {
    // edge to edge (owner 25.11.2026: a line that starts after the icon column and ends at the edge looks lopsided)
    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.grid))
}
