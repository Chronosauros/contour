package io.github.chronosauros.contour.ui.sheets

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.native.TesterAnswers
import io.github.chronosauros.contour.ui.AppButton
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.usb.TestWatch
import io.github.chronosauros.contour.usb.TonePlayer

/**
 * The two optional answers of every screen that sends a report (owner 09.12.2026, "Na każdym ekranie raportu"): MODEL as on the box and MAKER APP WITH EQ. What is typed goes into the public report ([TesterAnswers]); the callers keep it
 * (the sheets in their own state, the sheets of a DAC under test in TestWatch). At most [TesterAnswers.ANSWER_MAX] characters, as many as the site keeps.
 */
@Composable
internal fun AnswerFields(model: String, makerApp: String, onModel: (String) -> Unit, onMakerApp: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Grid.GAP)) {
        OutlinedTextField(
            value = model,
            onValueChange = { onModel(TesterAnswers.truncateAnswer(it)) },
            label = { Text(stringResource(R.string.answer_model_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            shape = FIELD,
            modifier = Modifier.fillMaxWidth().testTag("answer_model"),
        )
        OutlinedTextField(
            value = makerApp,
            onValueChange = { onMakerApp(TesterAnswers.truncateAnswer(it)) },
            label = { Text(stringResource(R.string.answer_maker_label)) },
            placeholder = { Text(stringResource(R.string.answer_maker_placeholder)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            shape = FIELD,
            modifier = Modifier.fillMaxWidth().testTag("answer_maker"),
        )
    }
}

/**
 * Whether a USB audio output is there now ([TonePlayer.hasUsbOutput]), kept up to date while the sheet is shown: the verdict sheet opens at the first read after the plug-in, and Android may list the DAC's audio output a moment
 * later than its HID interface; a value read once would then hide the tone check for good.
 */
@Composable
internal fun rememberUsbOutput(guide: TestWatch.Guide): Boolean {
    val context = LocalContext.current
    val audio = remember { context.applicationContext.getSystemService(android.media.AudioManager::class.java) }
    var has by remember(guide) { androidx.compose.runtime.mutableStateOf(TonePlayer.hasUsbOutput(context, guide)) }
    DisposableEffect(audio, guide) {
        val callback = object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) { has = TonePlayer.hasUsbOutput(context, guide) }
            override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) { has = TonePlayer.hasUsbOutput(context, guide) }
        }
        audio?.registerAudioDeviceCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
        onDispose { audio?.unregisterAudioDeviceCallback(callback) }
    }
    return has
}

/**
 * The tone check of the sheet after unplugging (owner 09.12.2026): the text, the three tones (a tap plays that sine through the DAC, one at a time) and the choice row. [tone] = the choice ("500", "1000", "2000", "none") or null; nothing is
 * chosen at first; a tap on the chosen one clears it. [anyOutput]: the review hook of the perf channel, the tones play to the default output.
 */
@Composable
internal fun ToneCheckSection(guide: TestWatch.Guide, tone: String?, onTone: (String?) -> Unit, anyOutput: Boolean) {
    val context = LocalContext.current
    val player = remember(guide) { TonePlayer(context, guide) }
    // the tone stops with the sheet and with the composable
    DisposableEffect(player) { onDispose { player.release() } }
    Text(stringResource(R.string.tone_text), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.fillMaxWidth().testTag("tone_text"))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Grid.GAP)) {
        listOf(500 to R.string.tone_play_500, 1000 to R.string.tone_play_1000, 2000 to R.string.tone_play_2000).forEach { (hz, label) ->
            AppButton(stringResource(label), { player.play(hz, anyOutput) }, Modifier.weight(1f).testTag("tone_play_$hz"))
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Grid.GAP)) {
        listOf(
            Triple("500", R.string.tone_choice_500, 1f), Triple("1000", R.string.tone_choice_1000, 1f),
            Triple("2000", R.string.tone_choice_2000, 1f), Triple("none", R.string.tone_choice_none, 1.7f),
        ).forEach { (value, label, weight) ->
            ChoiceButton(stringResource(label), tone == value, { onTone(if (tone == value) null else value) }, Modifier.weight(weight).testTag("tone_choice_$value"))
        }
    }
}

/** One choice of a row of four: the AppButton's block, the chosen one in the accent colour, less side padding and the small type, so NO DIFFERENCE fits a narrow phone on two lines. */
@Composable
private fun ChoiceButton(text: String, chosen: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val p = pal
    val haptics = LocalHaptics.current
    val shape = RoundedCornerShape(Radii.L)
    Box(
        modifier
            .height(Grid.ROW)
            .lift(shape, Lift.RAISED)
            .clip(shape)
            .background(if (chosen) p.accent else p.surface2)
            .clickable(role = Role.RadioButton) { haptics.tap(); onClick() }
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = Type.small, color = if (chosen) p.onAccent else p.text, textAlign = TextAlign.Center, maxLines = 2) }
}
