package io.github.chronosauros.contour.ui.sheets

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.AddedDacs
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.native.TesterAnswers
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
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
import io.github.chronosauros.contour.ui.tune.DacCurve
import io.github.chronosauros.contour.usb.AddedStore
import io.github.chronosauros.contour.usb.ReportLink
import io.github.chronosauros.contour.usb.TestWatch
import io.github.chronosauros.contour.usb.DacCheck
import io.github.chronosauros.contour.usb.DacChecks
import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.usb.DeviceReport
import io.github.chronosauros.contour.usb.EqControl
import io.github.chronosauros.contour.usb.UnknownDac
import io.github.chronosauros.contour.usb.UsbLog

private val WELL_HEIGHT = 184.dp

/** The bands a read found, as the editor's [Band]: a type the app has no name for is left out of the curve (it stays in the report). */
private fun curveBands(read: UnknownRead.Result?): List<Band> = read?.bands.orEmpty().mapNotNull { b ->
    val type = runCatching { FilterType.valueOf(b.type) }.getOrNull() ?: return@mapNotNull null
    if (!b.enabled) null else Band("b${b.i}", type, b.f.toDouble(), b.g, b.q.coerceAtLeast(0.01))
}

/**
 * The ADD sheet (stage 2 of the DAC check): it opens on a DAC Contour does not support, asks for the USB permission and reads at once ([DacChecks.attach], read only). Title = the DAC's name. The well shows
 * what is going on: READING, the curve the DAC holds with its chip family and band count, the three steps of the test as they happen (SAVE YOUR EQ, SEND A TEST EQ, PUT YOUR EQ BACK), EQ WORKS, or one line when
 * something did not work. One button: TEST EQ (the tap is the consent to write one band, without a flash save, put back at the end; an interrupted test stays on the DAC until this sheet restores it), then SEND REPORT, which opens contoureq.app/add/ with the result in the link; TRY AGAIN when the
 * permission was refused. The technical rows of the old sheet and COPY are one collapsed row, DETAILS. The check lives in the process ([DacChecks]), not in this composition: closing the sheet in the middle
 * of the test does not stop it.
 */
@Composable
fun AddSheet(dac: UnknownDac, onDone: () -> Unit, onToast: (UiText) -> Unit, onAdded: (AddedDac) -> Unit = {}, restoreOnly: Boolean = false) {
    val c = pal
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val env = remember { DeviceReport.Env.current() }
    // by what the device is, not by its USB path; opening the sheet starts a fresh read unless a test runs
    val check = remember(DacChecks.idOf(dac)) { DacChecks.of(dac) }
    // started in an effect, never in the composition: a DAC that answers at once (an unknown chip, a silent one) wrote `state` from the work thread while the first composition had written it too, and Compose
    // closes the app on that ("Unsupported concurrent change during composition"). Until it is started the sheet shows READING, not the result of an earlier visit.
    var attached by remember(check) { mutableStateOf(false) }
    LaunchedEffect(check) { DacChecks.attach(context.applicationContext, dac); attached = true }
    val state = if (attached) check.state else DacCheck.State.Idle
    var detailsOpen by remember(DacChecks.idOf(dac)) { mutableStateOf(false) }
    // the tester's two answers (owner 09.12.2026): kept in the sheet for this DAC, sent with SEND REPORT; ADD TO CONTOUR carries nothing (the answers are asked again where the report goes, and kept in TestWatch)
    var model by remember(DacChecks.idOf(dac)) { mutableStateOf("") }
    var makerApp by remember(DacChecks.idOf(dac)) { mutableStateOf("") }
    val baseUrl = stringResource(R.string.report_url)
    val shape = RoundedCornerShape(Radii.M)
    val outcome: UnknownProbe.Outcome? = when (state) {
        is DacCheck.State.Read -> state.outcome
        is DacCheck.State.Testing -> state.outcome
        is DacCheck.State.Finished -> state.outcome
        else -> null
    }.let { o ->
        // a SnowSky row: the slot the test found by reading the banks is the report's `slot` (the slot query is stale on a USER slot and the read left it out)
        val found = (state as? DacCheck.State.Finished)?.test?.foundSlot
        val r = o?.read
        if (o != null && r != null && found != null) UnknownProbe.Outcome(o.hids, o.plan, r.withSlot(found)) else o
    }
    // a read that answered but may not be tested (a KT chip with another register layout, bands that do not look like bands, ...): the report says why no write was made
    val notOffered = (state as? DacCheck.State.Read)?.takeUnless { it.restoreOwed }?.let { stateRead ->
        val o = stateRead.outcome
        o.plan?.writeRefusal ?: o.read?.takeIf { it.answered }?.let { UnknownTest.offer(it, o.plan, dac.name, dac.pid) }
    }
    val test = (state as? DacCheck.State.Finished)?.test ?: notOffered?.let { UnknownTest.Outcome(UnknownTest.Status.SKIPPED, null, null, it, false) }
    // after a passed test, a DAC whose chip Contour knows can be added at once (marked TEST); the others send the report only
    val finished = state as? DacCheck.State.Finished
    // a KT Micro report says which design rate was used and whether it is measured on this product id, taken from the chip name or assumed for the tone probe, or why it is report only (KtDesignRates)
    val rateNote = if (outcome?.plan?.family == UnknownProbe.Family.KT_MICRO) KtDesignRates.note(dac.vid, dac.pid, dac.name, outcome?.read?.bands.orEmpty().map { it.f.toInt() }) else null
    val template: AddedDac? = finished?.takeIf { it.test.passed }?.let { f ->
        val plan = f.outcome.plan; val read = f.outcome.read
        if (plan != null && read != null) AddedDacs.templateFor(read, plan, dac.name, dac.pid) else null
    }

    fun sendReport() {
        val url = DeviceReport.link(baseUrl, dac, env, outcome, test, rateNote, template?.let { TestWatch.noteOf(it.vid, it.pid, it.name) }, TesterAnswers(model, makerApp))
        if (Proven.channel == BuildChannel.PERF) UsbLog.line("report link: $url")
        // no INTERNET permission here: the browser takes the page, or the share menu the link when no browser did (1.9.6); neither = the snackbar
        ReportLink.message(ReportLink.open(context, url), R.string.report_no_browser)?.let { onToast(UiText.res(it)) }
    }

    SheetFrame(onDone, doneHandle = true) {
        Text((dac.name?.takeIf { it.isNotBlank() } ?: DeviceReport.fallbackName(dac)).uppercase(), style = Type.rowName, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("add_title"))
        Box(
            Modifier
                .fillMaxWidth()
                .height(WELL_HEIGHT)
                .clip(shape)
                .background(c.sunken, shape)
                .sink(shape)
                .testTag("add_well"),
        ) { WellContent(state, dac) }
        if (restoreOnly) {
            when (state) {
                is DacCheck.State.Refused, is DacCheck.State.Failed -> LightButton(stringResource(R.string.add_read_dac), "add_read") { DacChecks.read(context.applicationContext, dac) }
                is DacCheck.State.Read -> LightButton(stringResource(R.string.add_restore), "add_read") { DacChecks.read(context.applicationContext, dac) }
                else -> Spacer(Modifier.height(Grid.ROW))
            }
            return@SheetFrame
        }
        // the two fields stand above every SEND REPORT, not above ADD TO CONTOUR
        val sendShown = when (state) {
            is DacCheck.State.Read -> !state.restoreOwed && UnknownTest.offer(state.outcome.read, state.outcome.plan, dac.name, dac.pid) != null
            is DacCheck.State.Finished -> !state.test.backupKept && template == null
            else -> false
        }
        if (sendShown) AnswerFields(model, makerApp, { model = it }, { makerApp = it })
        when (state) {
            // no button while it reads or tests; its room stays, so the sheet does not jump
            is DacCheck.State.Idle, is DacCheck.State.Reading, is DacCheck.State.Testing -> Spacer(Modifier.height(Grid.ROW))
            is DacCheck.State.Refused, is DacCheck.State.Failed -> LightButton(stringResource(R.string.add_read_dac), "add_read") { DacChecks.read(context.applicationContext, dac) }
            is DacCheck.State.Read -> when {
                state.restoreOwed -> LightButton(stringResource(R.string.add_restore), "add_read") { DacChecks.read(context.applicationContext, dac) }
                UnknownTest.offer(state.outcome.read, state.outcome.plan, dac.name, dac.pid) == null -> LightButton(stringResource(R.string.add_test), "add_test") { DacChecks.test(context.applicationContext, dac) }
                else -> LightButton(stringResource(R.string.report_send), "add_send") { sendReport() }
            }
            is DacCheck.State.Finished -> when {
                state.test.backupKept -> LightButton(stringResource(R.string.add_restore), "add_read") { DacChecks.read(context.applicationContext, dac) }
                template != null -> LightButton(stringResource(R.string.add_to_contour), "add_to_contour") {
                    AddedStore.add(context.applicationContext, template)
                    // the report as it would be sent, kept for the sheet and the card after the unplug (owner 07.12.2026: nothing opens now; the report goes once, with the result of the replug)
                    TestWatch.onAdded(context.applicationContext, template, DeviceReport.payloadJson(dac, env, outcome, test, rateNote))
                    onAdded(template)
                    onDone()
                }
                else -> LightButton(stringResource(R.string.report_send), "add_send") { sendReport() }
            }
        }
        // the risk notice stands under the two buttons that lead to a write on a DAC nobody has tested (owner 03.12.2026), so it is read before the tap; it stays while the test runs, so the sheet does not jump
        val offersTest = state is DacCheck.State.Read && !state.restoreOwed && UnknownTest.offer(state.outcome.read, state.outcome.plan, dac.name, dac.pid) == null
        if (offersTest || state is DacCheck.State.Testing || (finished != null && !finished.test.backupKept && template != null)) OwnRiskNotice()
        // DETAILS: the technical rows of the old sheet and COPY, collapsed
        val rowShape = RoundedCornerShape(Radii.L)
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .lift(rowShape, Lift.RAISED)
                .clip(rowShape)
                .background(c.surface)
                .clickable(role = Role.Button) { haptics.tap(); detailsOpen = !detailsOpen }
                .padding(horizontal = 16.dp)
                .testTag("add_details"),
            contentAlignment = Alignment.CenterStart,
        ) { Text(stringResource(R.string.add_details), style = Type.label, color = c.textDim, maxLines = 1) }
        if (detailsOpen) {
            val eq = when (dac.eqControl) {
                EqControl.HID_REPORTS -> stringResource(R.string.report_eq_hid_reports, dac.largestReport)
                EqControl.HID -> stringResource(R.string.report_eq_hid)
                EqControl.BUTTONS_ONLY -> stringResource(R.string.report_eq_buttons)
                EqControl.NO_HID -> stringResource(R.string.report_eq_none)
            }
            val usbName = dac.name.orEmpty()
            val usbNameShown = when {
                usbName.isEmpty() -> "-"
                usbName != usbName.trim() || "  " in usbName -> "\"$usbName\""
                else -> usbName
            }
            val phone = env.phone.replaceFirstChar { it.uppercase() } + " · Android " + env.android
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(c.sunken, shape)
                    .sink(shape)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("add_details_box"),
            ) {
                ReportRow(stringResource(R.string.report_row_name), usbName.ifEmpty { DeviceReport.fallbackName(dac) }, "report_name")
                dac.maker?.let { ReportRow(stringResource(R.string.report_row_maker), it, "report_maker") }
                ReportRow(stringResource(R.string.report_row_usb_id), DeviceReport.usbId(dac), "report_usb_id")
                ReportRow(stringResource(R.string.report_row_usb_name), usbNameShown, "report_usb_name")
                ReportRow(stringResource(R.string.report_row_eq_control), eq, "report_eq")
                ReportRow(stringResource(R.string.report_row_phone), phone, "report_phone")
                ReportRow(stringResource(R.string.report_row_contour), env.app, "report_contour")
            }
            AppButton(
                stringResource(R.string.report_copy),
                onClick = {
                    val text = DeviceReport.text(dac, env, outcome, test)
                    runCatching { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Contour device report", text)) }
                    onToast(UiText.res(R.string.report_copied))
                },
                modifier = Modifier.fillMaxWidth().testTag("report_copy"),
            )
        }
    }
}

/** What the well shows for [state]: READING, the curve with the chip line, the steps, EQ WORKS, or one line. */
@Composable
private fun WellContent(state: DacCheck.State, dac: UnknownDac) {
    val c = pal
    when (state) {
        is DacCheck.State.Idle, is DacCheck.State.Reading -> Centered(stringResource(R.string.add_reading), "add_reading")
        is DacCheck.State.Refused -> Centered(stringResource(R.string.add_no_access), "add_line")
        is DacCheck.State.Failed -> Centered(stringResource(R.string.add_unreadable), "add_line")
        is DacCheck.State.Read -> when {
            state.restoreOwed -> Centered(stringResource(R.string.add_not_back), "add_line")
            else -> ReadView(state.outcome)
        }
        is DacCheck.State.Testing -> Column(Modifier.fillMaxSize().padding(horizontal = 20.dp), verticalArrangement = Arrangement.Center) {
            val steps = listOf(
                UnknownTest.Step.BACKUP_SAVED to R.string.add_step_saved,
                UnknownTest.Step.TEST_SENT to R.string.add_step_sent,
                UnknownTest.Step.RESTORED to R.string.add_step_back,
            )
            val current = steps.firstOrNull { it.first !in state.done }?.first
            steps.forEach { (step, res) -> StepRow(stringResource(res), if (step in state.done) 2 else if (step == current) 1 else 0, "add_step_${step.name.lowercase()}") }
        }
        is DacCheck.State.Finished -> {
            val t = state.test
            when {

                t.backupKept -> Centered(stringResource(R.string.add_not_back), "add_line")
                t.passed -> Works(state.outcome)
                t.status == UnknownTest.Status.SKIPPED -> ReadView(state.outcome)
                t.status == UnknownTest.Status.READBACK_MISMATCH || t.status == UnknownTest.Status.FAILED || t.status == UnknownTest.Status.RESTORE_MISMATCH ->
                    Centered(stringResource(R.string.add_not_read_back), "add_line")
                else -> Centered(stringResource(R.string.add_unreadable), "add_line")
            }
        }
    }
}

@Composable
private fun Centered(text: String, tag: String) {
    Box(Modifier.fillMaxSize().padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
        Text(text, style = Type.segment, color = pal.textDim, textAlign = TextAlign.Center, maxLines = 2, modifier = Modifier.testTag(tag))
    }
}

/** The curve the DAC holds with the chip family and the band count under it, or the one line that says why there is none. */
@Composable
private fun ReadView(outcome: UnknownProbe.Outcome) {
    val c = pal
    val read = outcome.read
    when {
        outcome.plan == null -> Centered(stringResource(R.string.add_unknown_chip), "add_line")
        read == null || !read.answered -> Centered(stringResource(R.string.add_no_answer), "add_line")
        else -> Column(Modifier.fillMaxSize()) {
            // the curve above, the chip line in a row of its own under it (the curve's own frequency labels sit at the foot of its plot)
            DacCurve(curveBands(read), Modifier.weight(1f).fillMaxWidth())
            Row(
                Modifier.fillMaxWidth().height(34.dp).padding(start = 16.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(read.family.label.uppercase(), style = Type.label, color = c.textDim, maxLines = 1, modifier = Modifier.testTag("add_chip"))
                Text(pluralStringResource(R.plurals.add_bands, read.bands.size, read.bands.size), style = Type.label, color = c.textDim, maxLines = 1, modifier = Modifier.testTag("add_band_count"))
            }
        }
    }
}

/** EQ WORKS with the chip family and the band count. */
@Composable
private fun Works(outcome: UnknownProbe.Outcome) {
    val c = pal
    val read = outcome.read
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 8.dp)) {
            Text(stringResource(R.string.add_works), style = Type.profileTitle, color = c.text, maxLines = 1, modifier = Modifier.testTag("add_works"))
            Spacer(Modifier.width(10.dp))
            Box(Modifier.size(12.dp).background(c.accent, CircleShape))
        }
        ReportRow(stringResource(R.string.report_row_chip), (read?.family?.label ?: "").uppercase(), "add_row_chip")
        ReportRow(stringResource(R.string.add_row_bands), (read?.bands?.size ?: 0).toString(), "add_row_bands")
    }
}

/** The notice of the ADD flow: a DAC nobody has tested is used at the person's own risk. Under TEST EQ and ADD TO CONTOUR, on the DAC page of an added DAC under TEST, and on the DAC page of a supported cable whose write is open for its testers only ([io.github.chronosauros.contour.core.native.MoondropGen1Catalog.MAY_TESTER_WRITE]). */
@Composable
internal fun OwnRiskNotice(modifier: Modifier = Modifier, align: TextAlign = TextAlign.Center) {
    Text(stringResource(R.string.add_own_risk), style = Type.notice, color = pal.text, textAlign = align, modifier = modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("add_own_risk"))
}

/** One step of the test: [state] 0 = to come, 1 = now, 2 = done. Also the rows of the steps on the TEST DAC page. */
@Composable
internal fun StepRow(text: String, state: Int, tag: String) {
    val c = pal
    Row(Modifier.fillMaxWidth().height(44.dp).testTag(tag), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            when (state) {
                2 -> Canvas(Modifier.size(22.dp)) {
                    drawCircle(c.text)
                    val p = Path().apply {
                        moveTo(size.width * 0.28f, size.height * 0.52f)
                        lineTo(size.width * 0.45f, size.height * 0.68f)
                        lineTo(size.width * 0.74f, size.height * 0.34f)
                    }
                    drawPath(p, c.bg, style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                1 -> Box(Modifier.size(20.dp).border(2.dp, c.accent, CircleShape))
                else -> Box(Modifier.size(20.dp).border(1.5.dp, c.textMute, CircleShape))
            }
        }
        Spacer(Modifier.width(14.dp))
        Text(text, style = Type.segment, color = if (state == 0) c.textMute else c.text, maxLines = 1)
    }
}


/** The light button of the sheet (the text colour as the fill, like the last action behind a swipe in the Library): TEST EQ, SEND REPORT, TRY AGAIN. */
@Composable
private fun LightButton(text: String, tag: String, onClick: () -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    val button = RoundedCornerShape(Radii.L)
    Box(
        Modifier
            .fillMaxWidth()
            .height(Grid.ROW)
            .lift(button, Lift.RAISED)
            .clip(button)
            .background(c.text)
            .clickable(role = Role.Button) { haptics.tap(); onClick() }
            .padding(horizontal = 16.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = Type.segment, color = c.bg, maxLines = 1) }
}
