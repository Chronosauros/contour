package io.github.chronosauros.contour.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.session.HubState

/** Selection among simultaneous devices authorizes one read, never a write. */
@Composable
internal fun EndpointPicker(device: AppSession) {
    val choice = device.state.hub as? HubState.Ambiguous ?: return
    if (!device.picking) return
    val close = device::closePicker
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.dac_read_only)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                choice.endpoints.forEachIndexed { index, endpoint ->
                    val label = device.entry(endpoint)?.name ?: endpoint.productName ?: endpoint.name.orEmpty()
                    TextButton(onClick = { device.inspect(endpoint) }, enabled = !device.busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("${index + 1} · $label")
                    }
                }
                val read = device.inspected
                if (read != null) {
                    val id = read.unit.recordId
                    (device.app.catalog.entry(id)?.name ?: device.app.addedDac(id)?.name)?.let { Text(it) }
                    read.bands.forEach { Text("${it.freqHz} Hz  ${it.gainDb} dB  Q ${it.q}") }
                    Text(pluralStringResource(R.plurals.from_dac_notice, read.bands.size, read.bands.size))
                } else if (device.actions.active) {
                    Text(stringResource(R.string.dac_footer_reading))
                } else {
                    device.error?.let { Text(it.asString()) }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.action_done)) } })
}
