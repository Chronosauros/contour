package io.github.chronosauros.contour.ui.library

import androidx.compose.animation.core.tween
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.ui.DeviceStatus
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.layoutSign
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.kit.DongleIcon
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.usb.DeviceReport
import io.github.chronosauros.contour.model.Link
import io.github.chronosauros.contour.usb.UnknownDac

/**
 * LIBRARY and the connect chip on the right (tap = connect, long-press = service, as before: connecting is more frequent than managing the library);
 * under the title, only while a DAC is connected, its name and the profile on it ("TANCHJIM SPACE II · NIGHTFALL ON DAC", the profile part in accent).
 */
@Composable
internal fun LibraryHeader(model: AppModel, device: AppSession, onDac: Set<String>, actions: LibraryActions, reorder: Boolean, unknown: UnknownDac?, unknownAlways: Boolean) {
    val c = pal
    Row(
        // Same header height as Tune; the chip ends at the block's edge.
        Modifier.fillMaxWidth().height(Grid.ROW).padding(start = SIDE + 6.dp, end = SIDE),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.page_library), style = Type.screenTitle, color = c.text)
        Spacer(Modifier.weight(1f))
        DeviceStatus(device, actions::service, unknown = unknown, onReport = actions::report, unknownAlways = unknownAlways)
    }
    val connected = device.link == Link.CONNECTED
    // REORDER PROFILES: the line says what to do (it fades in over the DAC line)
    Crossfade(reorder, animationSpec = tween(200), label = "header") { arranging ->
    if (arranging) {
        Column {
            Box(Modifier.fillMaxWidth().height(36.dp).padding(start = SIDE + 6.dp, end = SIDE), contentAlignment = Alignment.CenterStart) {
                Text(stringResource(R.string.library_drag_to_reorder), style = Type.label, color = c.textMute, maxLines = 1, modifier = Modifier.testTag("drag_to_reorder"))
            }
            Spacer(Modifier.height(8.dp))
        }
    } else if (connected) {
        val dac = device.protocol.caps.name.uppercase()
        // twins (the same EQ under two names) are all ON DAC: the current one when it is among them, else the first in the library
        val profile = if (onDac.isEmpty()) null else device.localSlotTitle
            ?: (model.current?.takeIf { it.id in onDac } ?: model.profiles.firstOrNull { it.id in onDac })?.name
        val onDacWord = stringResource(R.string.library_on_dac)
        val profilePart = profile?.let { stringResource(R.string.library_header_on_dac, it, onDacWord) }
        val line = buildAnnotatedString {
            append(dac)
            if (profilePart != null) {
                append(" · ")
                withStyle(SpanStyle(color = c.accent)) { append(profilePart) }
            }
        }
        Column {
            Box(Modifier.fillMaxWidth().height(36.dp).padding(start = SIDE + 6.dp, end = SIDE), contentAlignment = Alignment.CenterStart) {
                Text(line, style = Type.label, color = c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("library_dac_line"))
            }
            Spacer(Modifier.height(8.dp))
        }
    } else {
        Spacer(Modifier.fillMaxWidth().height(8.dp))
    }
    }
}

/**
 * The card of a USB audio device that looks like a DAC with an EQ channel and that Contour does not support (owner 29.11.2026): above the profiles, raised, the accent edge of a selected
 * profile on its left, a dongle icon, the USB name of the device in capitals, NOT SUPPORTED BY CONTOUR YET, and ADD in the accent colour on the right. DFU runtime only offers REPORT.
 */
@Composable
internal fun ReportCard(d: UnknownDac, owed: Boolean, onClick: () -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    val rejected = !owed && d.rejection(LocalContext.current) != null
    val title = (d.name?.takeIf { it.isNotBlank() } ?: DeviceReport.fallbackName(d)).uppercase()
    val edge = with(LocalDensity.current) { 4.dp.toPx() }
    val rtl = layoutSign() < 0f
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = SIDE, end = SIDE, bottom = Grid.GAP)
            .height(ROW_H)
            .lift(BLOCK, Lift.CARD)
            .clip(BLOCK)
            .background(c.surface)
            .drawBehind { drawRect(c.accent, Offset(if (rtl) size.width - edge else 0f, 0f), Size(edge, size.height)) }
            .clickable(role = Role.Button) { haptics.tap(); onClick() }
            .padding(horizontal = ROW_PAD)
            .testTag("report_card"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(ICON_COL), contentAlignment = Alignment.CenterStart) {
            Icon(DongleIcon, contentDescription = null, tint = c.accent, modifier = Modifier.size(24.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(title, style = ROW_NAME, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(stringResource(if (owed) R.string.report_card_owed else if (rejected) R.string.rejected_title else R.string.report_card_status), style = Type.sub, color = c.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (!rejected) {
            Spacer(Modifier.width(10.dp))
            val action = when {
                d.passiveOnly -> R.string.test_card_action
                owed -> R.string.report_card_restore
                else -> R.string.report_card_action
            }
            Text(stringResource(action), style = Type.sub, color = c.accent, maxLines = 1)
        }
    }
}

/**
 * The card of an added (TEST) DAC after the unplug test: the DAC's name, EQ STAYED AFTER UNPLUGGING or EQ LOST AFTER UNPLUGGING, and REPORT in the accent colour. It looks like [ReportCard]. A tap on REPORT opens the sheet of the verdict (the tester's answers, then REPORT, which opens the report page with the result in the link:
 * `verify.replugTested`, `persistedAfterReplug`) and the card goes with that REPORT. Only REPORT and the X (an icon, no caption) act: a tap beside them and a swipe leave the card where it is, so it is not closed by a slip (owner 06.12.2026).
 */
@Composable
internal fun TestCard(card: io.github.chronosauros.contour.usb.TestWatch.Card, onNotice: (UiText) -> Unit) {
    val c = pal
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val edge = with(LocalDensity.current) { 4.dp.toPx() }
    val rtl = layoutSign() < 0f
    fun dismiss() = io.github.chronosauros.contour.usb.TestWatch.dismiss(context.applicationContext, card)
    // REPORT opens the sheet of the verdict (owner 09.12.2026: the questions of the report are asked on this path too); the sheet's REPORT opens the page, and the card and the sheet go with it
    fun send() { if (!io.github.chronosauros.contour.usb.TestWatch.showGuide(card)) onNotice(UiText.res(R.string.test_card_not_opened)) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = SIDE, end = SIDE, bottom = Grid.GAP)
            .height(ROW_H)
            .lift(BLOCK, Lift.CARD)
            .clip(BLOCK)
            .background(c.surface)
            .drawBehind { drawRect(c.accent, Offset(if (rtl) size.width - edge else 0f, 0f), Size(edge, size.height)) }
            .padding(start = ROW_PAD)
            .testTag("test_card"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(ICON_COL), contentAlignment = Alignment.CenterStart) {
            Icon(DongleIcon, contentDescription = null, tint = c.accent, modifier = Modifier.size(24.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(card.name.uppercase(), style = ROW_NAME, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(stringResource(if (card.kept) R.string.test_card_kept else R.string.test_card_lost), style = Type.sub, color = c.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("test_card_status"))
        }
        // REPORT and the X are the only places that act; each has the full 56 dp of the row grid as its touch target
        Box(
            Modifier.height(Grid.ROW).clickable(role = Role.Button) { haptics.tap(); send() }.padding(horizontal = 10.dp).testTag("test_card_report"),
            contentAlignment = Alignment.Center,
        ) { Text(stringResource(R.string.test_card_action), style = Type.sub, color = c.accent, maxLines = 1) }
        Box(
            Modifier.size(Grid.ROW).clickable(role = Role.Button) { haptics.tap(); dismiss() }.testTag("test_card_close"),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close), tint = c.textDim, modifier = Modifier.size(20.dp)) }
    }
}
