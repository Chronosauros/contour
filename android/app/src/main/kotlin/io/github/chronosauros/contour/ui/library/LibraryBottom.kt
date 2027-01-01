package io.github.chronosauros.contour.ui.library

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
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
import io.github.chronosauros.contour.ui.BypassNoticeRow
import io.github.chronosauros.contour.ui.GraphZoomRow
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.HapticsRow
import io.github.chronosauros.contour.ui.KeepZoomRow
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.NewSliderRow
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.SoundbloomsBy
import io.github.chronosauros.contour.ui.SoundbloomsWordmark
import io.github.chronosauros.contour.ui.TuneOptions
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.UsbAttachRow
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.openSoundblooms
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.rememberOptionWidth
import io.github.chronosauros.contour.ui.tryOpenLink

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

/** Profile actions stay one tap away. Only preferences live under Options. */
@Composable
internal fun LibraryBottom(onReorder: () -> Unit, onBackup: () -> Unit, onAbout: () -> Unit, onExpand: () -> Unit) {
    val c = pal
    var expanded by rememberSaveable { mutableStateOf(false) }
    val optionW = if (expanded) rememberOptionWidth() else 0.dp
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(start = SIDE, end = SIDE, top = Grid.GROUP)
                .lift(BLOCK, Lift.CARD).background(c.surface, BLOCK).testTag("library_foot"),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(Grid.GAP).height(IntrinsicSize.Min).heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(Grid.GAP),
            ) {
                GreyButton(Modifier.weight(1f).fillMaxHeight().testTag("reorder_profiles"), onReorder) {
                    Text(stringResource(R.string.library_reorder_profiles), style = Type.segment, color = c.text, textAlign = TextAlign.Center)
                }
                GreyButton(Modifier.weight(1f).fillMaxHeight().testTag("library_backup"), onBackup) {
                    Text(stringResource(R.string.library_backup), style = Type.segment, color = c.text, textAlign = TextAlign.Center)
                }
            }
            FootHairline()
            OptionsRow(expanded) {
                expanded = !expanded
                if (expanded) onExpand()
            }
            if (expanded) {
                FootHairline()
                UsbAttachRow(optionW)
                FootHairline()
                HapticsRow(optionW)
                FootHairline()
                BypassNoticeRow(optionW)
            }
        }
        if (expanded) EqPageGroup(optionW)
        CommunityLinks()
        Box(
            Modifier.fillMaxWidth().padding(horizontal = SIDE).heightIn(min = 48.dp).clip(BLOCK)
                .clickable(role = Role.Button, onClick = onAbout).testTag("licences"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "${stringResource(R.string.library_about)} · ${BuildConfig.VERSION_NAME}",
                style = Type.small, color = c.textDim, textAlign = TextAlign.Center,
            )
        }
        SoundbloomsFoot()
    }
}

@Composable
private fun OptionsRow(expanded: Boolean, toggle: () -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = Grid.ROW).clip(BLOCK)
            .clickable(role = Role.Button) { haptics.tap(); toggle() }
            .semantics {
                if (expanded) collapse { toggle(); true } else expand { toggle(); true }
            }.testTag("library_options").padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Rounded.Tune, null, tint = c.textDim, modifier = Modifier.size(20.dp))
        Text(stringResource(R.string.library_options), style = Type.segment, color = c.text, modifier = Modifier.weight(1f))
        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = c.textDim)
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

private val DiscordBlurple = Color(0xFF5865F2)

/** Only a handoff to a browser clears NEW, once per app version. No network request from Contour. */
@Composable
private fun CommunityLinks() {
    val c = pal
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val discord = stringResource(R.string.discord_url)
    val notes = stringResource(R.string.patch_notes_url)
    val prefs = remember(context) { context.getSharedPreferences("ui", Context.MODE_PRIVATE) }
    val version = BuildConfig.VERSION_NAME
    var isNew by remember { mutableStateOf(prefs.getString("patchNotesOpened", null) != version) }

    fun open(url: String): Boolean {
        haptics.tap()
        if (tryOpenLink(context, url)) return true
        Toast.makeText(context, R.string.library_link_error, Toast.LENGTH_SHORT).show()
        return false
    }

    Column(
        Modifier.fillMaxWidth().padding(start = SIDE, end = SIDE, top = Grid.GROUP),
        verticalArrangement = Arrangement.spacedBy(Grid.GAP),
    ) {
        if (discord.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = Grid.ROW).lift(BLOCK, Lift.RAISED).clip(BLOCK)
                    .background(DiscordBlurple).clickable(role = Role.Button) { open(discord) }
                    .testTag("library_discord").padding(horizontal = 18.dp, vertical = Grid.GAP),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            ) {
                Icon(painterResource(R.drawable.ic_discord_white), null, tint = Color.Unspecified)
                Text(
                    stringResource(R.string.library_discord), style = Type.segment, color = Color.White,
                    textAlign = TextAlign.Center, modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = Grid.ROW).lift(BLOCK, Lift.RAISED).clip(BLOCK)
                .background(c.surface2).clickable(role = Role.Button) {
                    if (open(notes) && isNew) {
                        prefs.edit().putString("patchNotesOpened", version).apply()
                        isNew = false
                    }
                }.testTag("library_patch_notes").padding(horizontal = 18.dp, vertical = Grid.GAP),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        ) {
            Text(
                stringResource(R.string.library_patch_notes), style = Type.segment, color = c.text,
                textAlign = TextAlign.Center, modifier = Modifier.weight(1f, fill = false),
            )
            if (isNew) {
                Text(
                    stringResource(R.string.library_new), style = Type.small, color = c.onAccent,
                    modifier = Modifier.background(c.accent, RoundedCornerShape(Radii.S)).padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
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
