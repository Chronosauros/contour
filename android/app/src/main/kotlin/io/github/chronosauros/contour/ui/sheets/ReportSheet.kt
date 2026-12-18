package io.github.chronosauros.contour.ui.sheets

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.ui.AppButton
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink
import io.github.chronosauros.contour.core.native.TesterAnswers
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.usb.ChipCheck
import io.github.chronosauros.contour.usb.ChipResult
import io.github.chronosauros.contour.usb.DacChecks
import io.github.chronosauros.contour.usb.DeviceReport
import io.github.chronosauros.contour.usb.EqControl
import io.github.chronosauros.contour.usb.ReportLink
import io.github.chronosauros.contour.usb.UnknownDac
import io.github.chronosauros.contour.usb.UsbLog
import kotlinx.coroutines.launch

/**
 * REPORT THIS DAC (owner 29.11.2026): what Contour read from a USB audio device it does not support - names and ids from USB, the EQ channel, the phone and the app, never the serial
 * number or a profile - in a read-only box, no input field (the name for the device list and the contact are typed on the page), SEND REPORT (opens contoureq.app/add/ with the report in
 * the link, format v2: the app has no internet permission, the person sends it from the page) and COPY (the plain text on the clipboard). The format is [DeviceReport].
 * The CHIP row (stage 2): CHECK asks for the USB permission of the device and reads which chip family it answers as and the EQ it holds ([ChipCheck]: read-only, the read frames of a table of
 * [UnknownProbe.TABLE], never a write); the result goes into the report as its `probe`.
 */
/**
 * DFU runtime always uses the plain report, even with a large HID endpoint.
 */
@Composable
fun ReportSheet(dac: UnknownDac, onDone: () -> Unit, onToast: (UiText) -> Unit, onAdded: (io.github.chronosauros.contour.core.AddedDac) -> Unit = {}) {
    val context = LocalContext.current
    val rejection = dac.rejection(context)
    if (rejection == null) {
        if (dac.likelyEq && !dac.passiveOnly) AddSheet(dac, onDone, onToast, onAdded)
        else key(dac.passiveOnly) { PlainReportSheet(dac, onDone, onToast) }
        return
    }
    // A previous test's backup still takes priority. Recheck when the restore finishes.
    if (DacChecks.restoreOwed(dac)) {
        AddSheet(dac, onDone, onToast, restoreOnly = true)
        return
    }
    val haptics = LocalHaptics.current
    val url = stringResource(R.string.rejected_url).format(java.util.Locale.ROOT, rejection.issue)
    SheetFrame(onDone, doneHandle = true) {
        Text(stringResource(R.string.rejected_title), style = Type.rowName, color = pal.text)
        Text(rejection.reason, style = Type.segment, color = pal.text)
        Text(stringResource(R.string.rejected_prompt), style = Type.small, color = pal.textDim)
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
            haptics.tap()
            ReportLink.message(ReportLink.open(context, url), R.string.report_no_browser)?.let { onToast(UiText.res(it)) }
        }, contentAlignment = Alignment.CenterStart) {
            Text(stringResource(R.string.rejected_link, rejection.issue), style = Type.small, color = pal.accent)
        }
    }
}

@Composable
private fun PlainReportSheet(dac: UnknownDac, onDone: () -> Unit, onToast: (UiText) -> Unit) {
    val c = pal
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val env = remember { DeviceReport.Env.current() }
    val scope = rememberCoroutineScope()
    val chipCheck = if (dac.passiveOnly) null else remember { ChipCheck(context.applicationContext) }
    // keyed by what the device is, not by its USB path: a DAC that leaves the bus and returns gets a new path, and its result stays
    var chip by remember(dac.vid, dac.pid, dac.name) { mutableStateOf<UnknownProbe.Outcome?>(null) }
    var checking by remember(dac.vid, dac.pid, dac.name) { mutableStateOf(false) }
    var model by remember(dac.vid, dac.pid, dac.name) { mutableStateOf("") }
    var makerApp by remember(dac.vid, dac.pid, dac.name) { mutableStateOf("") }
    val baseUrl = stringResource(R.string.report_url)
    val shape = RoundedCornerShape(Radii.M)
    SheetFrame(onDone, doneHandle = true) {
        Text(stringResource(R.string.report_title), style = Type.rowName, color = c.text)
        val usbName = dac.name.orEmpty()
        // exact, spaces kept: a name with a space at either end or two in a row is shown in quotes so that it can be told
        val usbNameShown = when {
            usbName.isEmpty() -> "-"
            usbName != usbName.trim() || "  " in usbName -> "\"$usbName\""
            else -> usbName
        }
        val eq = when (dac.eqControl) {
            EqControl.HID_REPORTS -> stringResource(R.string.report_eq_hid_reports, dac.largestReport)
            EqControl.HID -> stringResource(R.string.report_eq_hid)
            EqControl.BUTTONS_ONLY -> stringResource(R.string.report_eq_buttons)
            EqControl.NO_HID -> stringResource(R.string.report_eq_none)
        }
        val chipPlan = chip?.plan
        val chipVersion = chip?.version
        val chipText = when {
            chip == null -> stringResource(R.string.report_chip_not_checked)
            chipPlan == null -> stringResource(R.string.report_chip_none)
            chipVersion != null -> stringResource(R.string.report_chip_version, chipPlan.family.label, chipVersion)
            chip?.answered == true -> stringResource(R.string.report_chip_answers, chipPlan.family.label)
            else -> stringResource(R.string.report_chip_shape, chipPlan.family.label)
        }
        val phone = env.phone.replaceFirstChar { it.uppercase() } + " · Android " + env.android
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(c.sunken, shape)
                .sink(shape)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("report_box"),
        ) {
            ReportRow(stringResource(R.string.report_row_name), usbName.ifEmpty { DeviceReport.fallbackName(dac) }, "report_name")
            dac.maker?.let { ReportRow(stringResource(R.string.report_row_maker), it, "report_maker") }
            ReportRow(stringResource(R.string.report_row_usb_id), DeviceReport.usbId(dac), "report_usb_id")
            ReportRow(stringResource(R.string.report_row_usb_name), usbNameShown, "report_usb_name")
            ReportRow(stringResource(R.string.report_row_eq_control), eq, "report_eq")
            if (chipCheck != null) ReportRow(stringResource(R.string.report_row_chip), chipText, "report_chip") {
                CheckButton(enabled = !checking) {
                    if (checking) return@CheckButton
                    checking = true
                    chip = null
                    scope.launch {
                        try {
                            chip = (chipCheck.run(dac) as? ChipResult.Done)?.outcome
                        } finally {
                            checking = false
                        }
                    }
                }
            }
            ReportRow(stringResource(R.string.report_row_phone), phone, "report_phone")
            ReportRow(stringResource(R.string.report_row_contour), env.app, "report_contour")
        }
        // the tester's two answers (owner 09.12.2026, "Na każdym ekranie raportu"), above SEND REPORT
        AnswerFields(model, makerApp, { model = it }, { makerApp = it })
        // SEND REPORT: the light button of the sheet (the last action behind a swipe in the Library is the same: the text colour as the fill)
        val button = RoundedCornerShape(Radii.L)
        Box(
            Modifier
                .fillMaxWidth()
                .height(Grid.ROW)
                .lift(button, Lift.RAISED)
                .clip(button)
                .background(c.text)
                .clickable(enabled = !checking, role = Role.Button) {
                    if (checking) return@clickable
                    haptics.tap()
                    val delivery = DeviceReport.delivery(baseUrl, dac, env, chip, answers = TesterAnswers(model, makerApp))
                    if (Proven.channel == BuildChannel.PERF && delivery is io.github.chronosauros.contour.session.TesterReport.Delivery.Url)
                        UsbLog.line("report link: ${delivery.url}")
                    // no INTERNET permission here: the browser takes the page, or the share menu the link when no browser did (1.9.6); neither = the snackbar
                    ReportLink.message(ReportLink.open(context, delivery), R.string.report_no_browser)?.let { onToast(UiText.res(it)) }
                }
                .padding(horizontal = 16.dp)
                .testTag("report_send"),
            contentAlignment = Alignment.Center,
        ) { Text(stringResource(R.string.report_send), style = Type.segment, color = c.bg, maxLines = 1) }
        AppButton(
            stringResource(R.string.report_copy),
            onClick = {
                val text = DeviceReport.text(dac, env, chip)
                runCatching { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Contour device report", text)) }
                onToast(UiText.res(R.string.report_copied))
            },
            modifier = Modifier.fillMaxWidth().testTag("report_copy"),
            enabled = !checking,
        )
    }
}

/** One row of the read-only box: the label small, capitals, dim on the left; the value on the right (it may take two lines). */
@Composable
internal fun ReportRow(label: String, value: String, tag: String, trailing: (@Composable () -> Unit)? = null) {
    val c = pal
    Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(vertical = 6.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(label, style = Type.label, color = c.textDim, maxLines = 1)
        Text(value, style = Type.segment, color = c.text, textAlign = TextAlign.End, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

/** CHECK: an outline button, 48 dp tall (the app's touch target), at the end of the CHIP row. */
@Composable
private fun CheckButton(enabled: Boolean, onClick: () -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    val shape = RoundedCornerShape(Radii.M)
    Box(
        Modifier
            .height(48.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(shape)
            .border(BorderStroke(1.5.dp, c.textMute), shape)
            .clickable(enabled = enabled, role = Role.Button) { haptics.tap(); onClick() }
            .padding(horizontal = 16.dp)
            .testTag("report_check"),
        contentAlignment = Alignment.Center,
    ) { Text(stringResource(R.string.report_check), style = Type.segment, color = c.text, maxLines = 1) }
}
