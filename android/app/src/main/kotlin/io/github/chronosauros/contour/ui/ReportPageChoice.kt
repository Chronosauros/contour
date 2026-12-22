package io.github.chronosauros.contour.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R

@Composable
internal fun ReportPageChoice(onAnswer: (open: Boolean) -> Unit) {
    val cancel = { onAnswer(false) }
    AlertDialog(
        onDismissRequest = cancel,
        shape = RoundedCornerShape(Radii.L),
        containerColor = pal.surface2,
        confirmButton = {
            TextButton(onClick = { onAnswer(true) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.report_open_page), style = Type.segment, color = pal.accent)
            }
        },
        dismissButton = {
            TextButton(onClick = cancel, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.action_cancel), style = Type.segment, color = pal.textDim)
            }
        },
    )
}
