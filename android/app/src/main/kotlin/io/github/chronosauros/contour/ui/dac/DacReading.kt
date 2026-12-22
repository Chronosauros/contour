package io.github.chronosauros.contour.ui.dac

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.pal
import kotlinx.coroutines.delay

/** Delay only the visuals. Leaving the read cancels the delay and drops its state. */
@Composable
internal fun showDacReading(reading: Boolean): Boolean = reading && produceState(false) {
    delay(150)
    value = true
}.value

@Composable
internal fun DacReading(visible: Boolean) {
    val slot = Modifier.fillMaxWidth().height(22.dp)
    if (!visible) {
        Box(slot)
        return
    }
    val label = stringResource(R.string.dac_footer_reading)
    Box(slot.clearAndSetSemantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }) {
        BasicText(
            label, style = Type.label.copy(color = pal.text), maxLines = 1,
            modifier = Modifier.padding(start = 6.dp, bottom = 6.dp),
            autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = Type.label.fontSize, stepSize = 1.sp),
        )
        LinearProgressIndicator(
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp),
            color = pal.accent, trackColor = pal.track, strokeCap = StrokeCap.Round, gapSize = 0.dp,
        )
    }
}
