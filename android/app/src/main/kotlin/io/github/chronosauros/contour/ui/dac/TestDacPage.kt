package io.github.chronosauros.contour.ui.dac

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.native.TestSteps
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sheets.AnswerFields
import io.github.chronosauros.contour.ui.sheets.OwnRiskNotice
import io.github.chronosauros.contour.ui.sheets.StepRow
import io.github.chronosauros.contour.usb.ReportLink
import io.github.chronosauros.contour.usb.TestWatch
import kotlinx.coroutines.launch

private const val REMOVE_HOLD_MS = 700

/**
 * The DAC page of a DAC the person added after a passed TEST EQ (marked TEST): the DAC has no settings of its own here, so the page is its name with TEST and the risk notice, the five steps that are left (owner 09.12.2026: READ THE EQ,
 * TEST EQ, SEND A PROFILE WITH HOLD TO SEND, UNPLUG AND PLUG BACK IN, SEND THE REPORT; the current one in the accent ring, [TestWatch.pages] says which are done), the two answers of the report (MODEL, MAKER APP WITH EQ, kept in the record as
 * they are typed), SEND REPORT (the report of the card, built now: [TestWatch.open]) and REMOVE FROM CONTOUR, which is held like HOLD TO SEND. Removing forgets the added DAC ([onRemove]) and sends nothing to it.
 */
@Composable
fun TestDacPage(added: AddedDac, top: Dp, bottom: Dp, onToast: (UiText) -> Unit, onRemove: () -> Unit) {
    val c = pal
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val base = stringResource(R.string.report_url)
    // the page follows the record: a verified send, the verdict and the REPORT that opened the page change the steps
    val page = TestWatch.pages[TestWatch.Id(added.vid, added.pid, added.name)]
    val hasReport = page?.hasReport == true
    val steps = page?.steps ?: TestSteps.of(sent = false, verdict = false, reported = false)
    // the answers come from the record again when the sheet after unplugging was open (it keeps them there too)
    val sheetOpen = TestWatch.guide != null
    val opened = remember(added, sheetOpen) { TestWatch.answersOf(added.vid, added.pid, added.name) }
    var model by remember(added, sheetOpen) { mutableStateOf(opened.model.orEmpty()) }
    var makerApp by remember(added, sheetOpen) { mutableStateOf(opened.makerApp.orEmpty()) }
    fun keep() = TestWatch.setAnswers(context.applicationContext, added.vid, added.pid, added.name, TestWatch.answersOf(added.vid, added.pid, added.name).copy(model = model, makerApp = makerApp))
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(top = top + 16.dp, bottom = bottom + 16.dp, start = Grid.SIDE, end = Grid.SIDE).testTag("test_dac_page"),
        verticalArrangement = Arrangement.spacedBy(Grid.GAP),
    ) {
        Text(added.name.uppercase(), style = Type.rowName, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("test_dac_name"))
        Text(stringResource(R.string.status_test), style = Type.sub, color = c.accent, maxLines = 1, modifier = Modifier.testTag("test_dac_mark"))
        OwnRiskNotice(align = TextAlign.Start)
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("test_steps")) {
            listOf(R.string.test_step_read, R.string.test_step_test, R.string.test_step_send, R.string.test_step_replug, R.string.test_step_report).forEachIndexed { i, label ->
                StepRow(stringResource(label), if (steps.done[i]) 2 else if (steps.current == i) 1 else 0, "test_step_$i")
            }
        }
        if (hasReport) AnswerFields(model, makerApp, { model = it; keep() }, { makerApp = it; keep() })
        if (hasReport) {
            // the same report as the card's REPORT, built now: with the result of the replug when there is one (up to 1.9.6-test4 this button never carried it, GitHub #74)
            PageButton(stringResource(R.string.report_send), "test_dac_send") {
                ReportLink.message(TestWatch.open(context, base, added.vid, added.pid, added.name), R.string.report_no_browser)?.let { onToast(UiText.res(it)) }
            }
        }
        HoldRemove(added, stringResource(R.string.test_dac_remove), onRemove)
    }
}

@Composable
private fun PageButton(text: String, tag: String, onClick: () -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    val shape = RoundedCornerShape(Radii.L)
    Box(
        Modifier
            .fillMaxWidth()
            .height(Grid.ROW)
            .lift(shape, Lift.RAISED)
            .clip(shape)
            .background(c.text)
            .clickable(role = Role.Button) { haptics.tap(); onClick() }
            .padding(horizontal = 16.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = Type.segment, color = c.bg, maxLines = 1) }
}

/** A button that works only when held for [REMOVE_HOLD_MS]: the accent fills it from the left while it is held; let go early and nothing happens. */
@Composable
private fun HoldRemove(added: AddedDac, text: String, onDone: () -> Unit) {
    val c = pal
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val fill = remember { Animatable(0f) }
    val shape = RoundedCornerShape(Radii.L)
    Box(
        Modifier
            .fillMaxWidth()
            .height(Grid.ROW)
            .lift(shape, Lift.RAISED)
            .clip(shape)
            .background(c.surface2)
            .drawBehind { drawRect(c.accent, size = Size(size.width * fill.value, size.height)) }
            .testTag("test_dac_remove")
            .pointerInput(added) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    haptics.holdStart(REMOVE_HOLD_MS)
                    val job = scope.launch {
                        fill.snapTo(0f)
                        fill.animateTo(1f, tween(REMOVE_HOLD_MS, easing = LinearEasing))
                    }
                    var held = false
                    try {
                        // Only the pointer timeout authorizes removal, regardless of the animator duration scale.
                        held = withTimeoutOrNull(REMOVE_HOLD_MS.toLong()) {
                            while (true) {
                                val ch = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed || ch.isConsumed || ch.position.x < 0f || ch.position.x >= size.width ||
                                    ch.position.y < 0f || ch.position.y >= size.height) break
                                awaitPointerEvent(PointerEventPass.Final)
                                if (ch.isConsumed) break
                            }
                        } == null
                    } finally {
                        job.cancel()
                        if (!held) haptics.holdCancel(fill.value)
                        scope.launch { fill.snapTo(0f) }
                    }
                    if (held) { haptics.release(); onDone() }
                }
            },
        contentAlignment = Alignment.Center,
    ) { Text(text, style = Type.segment, color = c.text, maxLines = 1) }
}
