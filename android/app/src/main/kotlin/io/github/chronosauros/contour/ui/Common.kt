package io.github.chronosauros.contour.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.usb.DeviceController
import io.github.chronosauros.contour.usb.Link
import io.github.chronosauros.contour.usb.UnknownDac

/** The status LED when the DAC is connected. */
private val LED_ON = Color(0xFF46D17A)

/**
 * Device status in the Library (a pill: label + LED): tap = USB permission, long-press = service screen.
 * Matches CLEAR EQ's 48 dp height and M corners; NO DAC also matches its text-based width.
 * With no supported DAC but a USB audio device Contour does not know ([unknown]) the pill says NEW DAC (a likely EQ DAC, the dot filled with the accent) or USB AUDIO (a plain
 * adapter, the dot hollow as for NO DAC) and a tap opens REPORT THIS DAC ([onReport]) instead of connecting.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DeviceStatus(device: DeviceController, onService: () -> Unit, modifier: Modifier = Modifier, unknown: UnknownDac? = null, onReport: (UnknownDac) -> Unit = {}, unknownAlways: Boolean = false) {
    val haptics = LocalHaptics.current
    val p = pal
    val noDac = !device.busy && !device.tapToConnect && device.link == Link.NO_DAC
    // [unknownAlways] (review hook `simulate unknown-real`): the real DAC is the unknown device, so the pill says so whatever the link is
    val report = if (noDac || unknownAlways) unknown else null
    // a DAC on the shared list of rejected DACs is no NEW DAC: plain USB AUDIO, no accent dot; the tap still opens its sheet with the reason
    val newDac = report?.likelyEq == true && report.rejection(androidx.compose.ui.platform.LocalContext.current) == null
    val label = stringResource(when {
        device.busy -> R.string.status_busy
        device.tapToConnect -> R.string.status_tap_to_connect
        report != null -> if (newDac) R.string.status_new_dac else R.string.status_usb_audio
        noDac -> R.string.status_no_dac
        device.protocol.isTest && device.link == Link.CONNECTED -> R.string.status_test
        else -> R.string.status_connected
    })
    val on = device.link == Link.CONNECTED
    val shape = RoundedCornerShape(Radii.M)
    val textMeasurer = rememberTextMeasurer()
    val clearEq = stringResource(R.string.action_clear_eq)
    val compactWidth = with(LocalDensity.current) {
        textMeasurer.measure(clearEq, style = Type.segment).size.width.toDp()
    } + 32.dp
    Box(
        modifier
            .height(Grid.ROW - Grid.INSET * 2)
            .then(if (noDac && report == null) Modifier.width(compactWidth) else Modifier.widthIn(min = compactWidth))
            .lift(shape, Lift.RAISED)
            .clip(shape)
            .background(p.surface)
            .combinedClickable(
                indication = null,
                interactionSource = null,
                onClick = { if (report != null) onReport(report) else device.connect() },
                onLongClick = { haptics.longPress(); onService() },
            )
            .testTag("device_status"),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(label, style = Type.segment, color = p.textDim, maxLines = 1, softWrap = false)
            Canvas(Modifier.size(8.dp)) {
                val r = size.minDimension / 2
                if (newDac) drawCircle(p.accent, r)
                else if (on) drawCircle(LED_ON, r)
                else drawCircle(p.textMute, r - 0.75.dp.toPx(), style = Stroke(1.5.dp.toPx()))
            }
        }
    }
}

/**
 * The app's one standard button (every sheet button): [Grid.ROW] tall, L corners, a raised [Palette.surface2]
 * block with [Type.segment] text. [primary] = the orange of HOLD TO SEND. Disabled = muted text, same block.
 */
@Composable
fun AppButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, primary: Boolean = false) {
    val p = pal
    val haptics = LocalHaptics.current
    val shape = RoundedCornerShape(Radii.L)
    Box(
        modifier
            .height(Grid.ROW)
            .lift(shape, Lift.RAISED)
            .clip(shape)
            .background(if (primary) p.accent else p.surface2)
            .clickable(enabled = enabled, role = Role.Button) { haptics.tap(); onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = Type.segment,
            color = when {
                !enabled -> if (primary) p.onAccent.copy(alpha = 0.5f) else p.textMute
                primary -> p.onAccent
                else -> p.text
            },
            maxLines = 1,
        )
    }
}

/** A small real-response thumbnail of [bands] (enabled bands, -12..+12 dB), shelves drawn in [form] (the attached DAC's, [ShelfForm]); the key of the remembered curve holds both, so another DAC redraws it. */
@Composable
fun ResponseThumb(bands: List<Band>, form: ShelfForm, color: Color, modifier: Modifier = Modifier) {
    val db = remember(bands, form) { runCatching { Dsp.responseDb(bands, form, THUMB_GRID) }.getOrNull() }
    Canvas(modifier) {
        if (db == null) return@Canvas // Invalid response must never be drawn as a flat or NaN curve.
        val h = size.height
        val path = Path()
        for (i in db.indices) {
            val x = size.width * i / (db.size - 1)
            val y = (h / 2 - (db[i].coerceIn(-12.0, 12.0) / 12.0 * h / 2)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private val THUMB_GRID = Dsp.FreqGrid(Dsp.logFreqs(64))

/** The words after ON DAC when the DAC holds a simplified version of the profile ([io.github.chronosauros.contour.model.Sender.simplifiedOnDac]): "SIMPLIFIED 10 TO 8 BANDS", or "SIMPLIFIED" with the same count. */
@Composable
fun simplifiedNote(s: io.github.chronosauros.contour.model.Sender.OnDacSimplified?): String? {
    val info = s?.info ?: return null
    return if (info.fewer) androidx.compose.ui.res.pluralStringResource(R.plurals.on_dac_simplified_bands, info.to, info.from, info.to)
    else stringResource(R.string.on_dac_simplified)
}

/** dB with one decimal for the preview of EQ simplified ("0.6"), the same digits in every language. */
fun oneDecimalDb(db: Double): String = String.format(java.util.Locale.ROOT, "%.1f", db)
