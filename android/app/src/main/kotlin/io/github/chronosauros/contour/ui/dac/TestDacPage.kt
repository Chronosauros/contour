package io.github.chronosauros.contour.ui.dac

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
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
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sheets.OwnRiskNotice
import io.github.chronosauros.contour.usb.DeviceReport
import io.github.chronosauros.contour.usb.TestWatch
import kotlinx.coroutines.launch

private const val REMOVE_HOLD_MS = 700

/**
 * The DAC page of a DAC the person added after a passed TEST EQ (marked TEST): the DAC has no settings of its own here, so the page is its name with TEST, SEND REPORT (the report kept from ADD TO CONTOUR, again) and
 * REMOVE FROM CONTOUR, which is held like HOLD TO SEND. Removing forgets the added DAC ([onRemove]) and sends nothing to it.
 */
@Composable
fun TestDacPage(added: AddedDac, top: Dp, bottom: Dp, onToast: (UiText) -> Unit, onRemove: () -> Unit) {
    val c = pal
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val base = stringResource(R.string.report_url)
    val payload = remember(added) { TestWatch.payloadOf(added) }
    val shape = RoundedCornerShape(Radii.L)
    Column(
        Modifier.fillMaxSize().padding(top = top + 16.dp, bottom = bottom + 16.dp, start = Grid.SIDE, end = Grid.SIDE).testTag("test_dac_page"),
        verticalArrangement = Arrangement.spacedBy(Grid.GAP),
    ) {
        Text(added.name.uppercase(), style = Type.rowName, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("test_dac_name"))
        Text(stringResource(R.string.status_test), style = Type.sub, color = c.accent, maxLines = 1, modifier = Modifier.testTag("test_dac_mark"))
        OwnRiskNotice(align = TextAlign.Start)
        Spacer(Modifier.height(Grid.GAP))
        if (payload != null) {
            PageButton(stringResource(R.string.report_send), "test_dac_send") {
                val url = DeviceReport.linkOf(base, payload, null, TestWatch.noteOf(added.vid, added.pid, added.name))
                val opened = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.isSuccess
                if (!opened) onToast(UiText.res(R.string.report_no_browser))
            }
        }
        HoldRemove(stringResource(R.string.test_dac_remove), onRemove)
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
private fun HoldRemove(text: String, onDone: () -> Unit) {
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
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    haptics.holdStart(REMOVE_HOLD_MS)
                    val job = scope.launch {
                        fill.snapTo(0f)
                        fill.animateTo(1f, tween(REMOVE_HOLD_MS, easing = LinearEasing))
                        haptics.release()
                        onDone()
                    }
                    val released = tryAwaitRelease()
                    if (fill.value < 1f) {
                        job.cancel()
                        haptics.holdCancel(fill.value)
                        scope.launch { fill.snapTo(0f) }
                    }
                    released
                })
            },
        contentAlignment = Alignment.Center,
    ) { Text(text, style = Type.segment, color = c.text, maxLines = 1) }
}
