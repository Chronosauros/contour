package io.github.chronosauros.contour.ui.dac

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import android.content.Context
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.ui.CoreText
import io.github.chronosauros.contour.ui.SoundbloomsWordmark
import io.github.chronosauros.contour.ui.openSoundblooms
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.asString
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.native.DacSetting
import io.github.chronosauros.contour.core.native.FamilySettings
import io.github.chronosauros.contour.ui.sheets.SheetFrame
import io.github.chronosauros.contour.core.native.SettingKind
import io.github.chronosauros.contour.core.native.SettingReading
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.core.native.VolumeTrim
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.DacFeel
import io.github.chronosauros.contour.ui.kit.LiftGuard
import io.github.chronosauros.contour.ui.kit.placeFill
import io.github.chronosauros.contour.ui.kit.sliderSign
import io.github.chronosauros.contour.ui.kit.pressStart
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.kit.LocalPagerLock
import io.github.chronosauros.contour.ui.kit.detectHorizontalDragWithEnds
import io.github.chronosauros.contour.ui.kit.holdsPager
import io.github.chronosauros.contour.ui.lift
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.AppButton
import io.github.chronosauros.contour.ui.sheets.ChoiceSheet
import io.github.chronosauros.contour.ui.sheets.OwnRiskNotice
import io.github.chronosauros.contour.ui.sink
import io.github.chronosauros.contour.ui.tune.StackedValue
import io.github.chronosauros.contour.ui.tune.VALUE_W
import io.github.chronosauros.contour.usb.DeviceController
import io.github.chronosauros.contour.usb.Link
import kotlin.math.abs
import kotlin.math.roundToInt

/** What the page can say about one setting. */
private enum class Shown { VALUE, NO_REPLY, PENDING, NONE }

private val CARD = RoundedCornerShape(Radii.L)

/** Height of the footer line's slot above the page bar. */
private val FOOTER_H = 22.dp

/** A queued write can outlive the pager's DAC page. Keep its controls and retries with the connection. */
internal class DacEdits {
    val pending = mutableStateMapOf<String, Int>()
    val sending = HashMap<String, Pair<Int, Int>>()
    var sendCount = 0
    val noReply = HashMap<String, SettingReading>()
    var scaleChange by mutableIntStateOf(0)
    var stepsBeforeWrite: Int? = null
    var volumeHeldThroughPass = -1
}

/**
 * DAC Settings: the settings of the connected DAC, left of EQ. The rows come from the device's own list
 * ([DeviceController.dacSettings]), so the page shows exactly what this DAC can do. Round 1 only READS: a tap or a drag on a real
 * DAC sends nothing, says so ([onNotSent]) and leaves the control on the value read. In the review preview
 * ([DeviceController.dacIsPreview]) the controls move locally and nothing touches USB.
 */
@Composable
/** [onBack]: a row whose write takes the DAC off the bus (KA15 USB AUDIO, JA11 IN-LINE MIC) removes this page until the DAC is back; called when it is back and read, so the app can return here. */
internal fun DacScreen(device: DeviceController, edits: DacEdits, top: Dp, bottom: Dp, onNotSent: (UiText) -> Unit, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val target = device.dacTarget ?: return // the DAC went away while the page was leaving
    // the target's own settings, and MAX VOLUME first on the Protocol Micro (DeviceController.pageRows)
    val settings = device.dacSettings
    val name = target.caps.name
    val preview = device.dacIsPreview
    // a review build names the gate ("not verified"); a release only says the setting is read only (owner 27.10.2026: no gating wording in stable)
    val review = Proven.channel == BuildChannel.PERF
    val soundblooms = remember(target) { DeviceTarget.soundbloomsUrlOf(target) }
    val blocked = { label: String -> if (review) UiText.Plain("Not sent - $label is not verified on $name yet") else UiText.res(R.string.dac_not_sent_read_only, UiText.Core(label)) }
    val c = pal
    // Preview only: what the user moved, starting from the values this DAC showed on hardware (plus the header ids "rate" and "fw").
    val local = remember(preview, target) {
        mutableStateMapOf<String, Int>().also { m ->
            if (preview) {
                settings.filter { it.read != null }.forEach { m[it.id] = when (it.kind) {
                    SettingKind.TOGGLE -> 1
                    SettingKind.CHOICE -> 0
                    SettingKind.LEVEL -> it.min + (it.max - it.min) * 2 / 5
                    SettingKind.BALANCE -> 0
                } }
                m.putAll(target.settingsPreview)
            }
        }
    }
    // The list a long choice (FILTER, SCREEN OFF) has open; null = none.
    var choosing by remember(target) { mutableStateOf<String?>(null) }
    // A real DAC and a setting that is writeVerified: the value the user just set stays on the control until its write is answered
    // (the DAC's read-back then replaces it, or the control goes back to the value read). Taps made during a write wait their turn in the
    // controller's queue, the last choice per row wins (owner 16.11.2026: they used to be dropped); a drag sends only on release.
    val pending = edits.pending
    fun valueOf(id: String): Int? = if (preview) local[id] else pending[id] ?: device.settingValues[id]?.value
    // The newest write asked for each row that has no answer yet: its number and value. An answer settles the control only when it is the answer of that
    // newest write - an older write of the same value answering first does not (review 18.11.2026: tap 1, tap 2, tap 1 again, the first 1 read back 0).
    val sending = edits.sending
    var confirmMode by remember(target, device.link) { mutableStateOf<Pair<DacSetting, Int>?>(null) }
    fun send(s: DacSetting, v: Int, confirmed: Boolean = false) {
        val other = target.fosi?.switchesOff(s.id, v)
        if (!confirmed && target.fosi != null && (s.reconnectsAfterWrite || (other != null && valueOf(other) == 1))) {
            confirmMode = s to v
            return
        }
        // MAX VOLUME sends the EQ on the DAC again under the new level: a DAC holding an EQ Contour cannot open has none to send, so the slider goes back and says why
        if (s.id == VolumeTrim.ID && device.trimNeedsSend()) {
            pending.remove(s.id)
            sending[s.id]?.let { pending[s.id] = it.second }
            onNotSent(UiText.res(R.string.dac_max_volume_send_first, name))
            return
        }
        val n = ++edits.sendCount
        val changesScale = s.id == "volume-steps"
        if (changesScale) {
            if (s.id !in sending) edits.stepsBeforeWrite = device.settingValues[s.id]?.value
            edits.scaleChange++
        }
        sending[s.id] = n to v
        pending[s.id] = v
        // a newer choice for the row keeps the control; an answer for an older one only reports a problem
        val settle = {
            if (sending[s.id]?.first == n) {
                sending.remove(s.id)
                if (pending[s.id] == v) pending.remove(s.id)
            }
        }
        device.writeSetting(s.id, v, confirmed = confirmed, onDropped = { settle() }) { outcome ->
            if (outcome == SettingWriteOutcome.NoReply) {
                // Remember only the readings still shown. The controller decides whether a retry actually needs a SET.
                device.settingValues[s.id]?.let { edits.noReply[s.id] = it }
                if (other != null) device.settingValues[other]?.let { edits.noReply[other] = it }
            } else if (outcome != null) edits.noReply -= s.id
            // A changed scale needs its coupled reread, even if the volume comes back identical. A queued
            // choice matching the previous answer is also Verified, but the queue skips the write and reread.
            if (changesScale) {
                if (outcome != SettingWriteOutcome.Verified) edits.volumeHeldThroughPass = -1
                else if (edits.stepsBeforeWrite != v) edits.volumeHeldThroughPass = device.settingsPasses
                edits.stepsBeforeWrite = device.settingValues[s.id]?.value
            }
            settle()
            // the DAC left the bus with this write and the page went with it: back to it once the DAC is back and read
            if (s.reconnectsAfterWrite && (outcome == SettingWriteOutcome.Verified || outcome is SettingWriteOutcome.Mismatch)) onBack()
            when (outcome) {
                SettingWriteOutcome.Verified -> Unit
                is SettingWriteOutcome.Mismatch -> onNotSent(UiText.res(R.string.dac_not_set_reads, UiText.Core(s.label), format(context, s, outcome.read)))
                SettingWriteOutcome.NoReply -> onNotSent(UiText.res(R.string.dac_not_set_no_reply, name))
                SettingWriteOutcome.NotQuiet -> onNotSent(UiText.res(if (device.alarmVolumeFixed) R.string.dac_not_set_not_quiet_no_alarm else R.string.dac_not_set_not_quiet, UiText.Core(s.label)))
                null -> onNotSent(UiText.res(R.string.dac_not_set_busy, name))
            }
        }
    }
    fun pick(s: DacSetting, v: Int) {
        if (preview) local[s.id] = v
        else if (v != valueOf(s.id) || (s.id !in sending && edits.noReply[s.id]?.let { it === device.settingValues[s.id] } == true)) send(s, v)
    }
    // The scroll area starts under the status bar (rows never draw behind the clock) and ends above the footer strip; a new DAC starts at the top.
    val scroll = remember(target) { ScrollState(0) }
    val bottomPad = bottom + FOOTER_H + Grid.GAP
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(top = top)
                .verticalScroll(scroll)
                .padding(bottom = bottomPad)
                .padding(horizontal = Grid.SIDE),
            verticalArrangement = Arrangement.spacedBy(Grid.GAP),
        ) {
            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.padding(start = 6.dp).testTag("dac_title")) {
                    BasicText(
                        name.uppercase(),
                        style = Type.profileTitle.copy(color = c.text),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        autoSize = TextAutoSize.StepBased(minFontSize = 17.sp, maxFontSize = Type.profileTitle.fontSize, stepSize = 1.sp),
                    )
                    // DAC SETTINGS - 48 kHz - FW 1.2.0: a part the DAC did not answer is left out
                    val header = (listOf(stringResource(R.string.dac_settings_header)) + target.info.mapNotNull { i -> valueOf(i.id)?.let(i.format) }.map { CoreText.translate(context, it) }).joinToString(" · ")
                    Text(header, style = Type.small, color = c.textDim, maxLines = 1, modifier = Modifier.testTag("dac_header"))
                }
            }
            // the FreeDSP Mini: the page says what the build writes (Custom EQ, slot 7, only); its slot and PRE GAIN rows below stay read only
            if (target.moondrop?.freedspMini == true) Text(UiText.Core(io.github.chronosauros.contour.core.native.MoondropCatalog.FREEDSP_MINI_NOTICE).asString(), style = Type.small, color = c.textDim, modifier = Modifier.padding(start = 6.dp).testTag("dac_read_only_note"))
            // a cable nobody has written yet (the Kiwi Ears AD1 Pro was confirmed in 1.9.6-test4, the FiiO Air Link in 1.9.6-test7 and the Moondrop MAY in the Beta 1.9.9-test1: none of them has the notice now): the risk notice of an added DAC (TestDacPage), gone with the first confirmed send
            if (target.gen1?.testerWrite == true || target.ktMicro?.testerWrite == true || target.fiioTesterWrite) OwnRiskNotice(Modifier.padding(start = 6.dp), align = TextAlign.Start)
            // Capture the pass with the displayed value so a drag cannot use the old volume before recomposition.
            val settingsPass = device.settingsPasses
            settings.forEachIndexed { i, s ->
                val shown: Shown
                val value: Int?
                if (preview) {
                    value = local[s.id]
                    shown = if (value != null) Shown.VALUE else Shown.NONE
                } else if (s.read == null) {
                    value = null; shown = Shown.NONE
                } else if (device.link != Link.CONNECTED) {
                    value = null; shown = Shown.PENDING
                } else {
                    val r = pending[s.id] ?: device.settingValues[s.id]?.value
                    value = r
                    shown = when {
                        r != null -> Shown.VALUE
                        s.id == FamilySettings.SAMPLE_FORMAT && device.settingValues[s.id]?.note != null -> Shown.NONE // format answered, rate unknown
                        device.settingsRead -> Shown.NO_REPLY
                        else -> Shown.PENDING
                    }
                }
                val dim = shown == Shown.NONE || (shown == Shown.PENDING && device.link != Link.CONNECTED)
                // the slider top may follow another setting (the Tiny A volume follows VOLUME STEPS); no reply there = the setting's own max
                val levelMax = s.maxFor { id -> valueOf(id) }
                val epoch = device.connectionEpoch
                val scaleChange = edits.scaleChange
                // preview: the controls move locally; real DAC: only a setting that passed the write self-test (writeVerified) or, in a review build, any row with a write frame is sent
                val writable = !preview && s.writeEnabled && s.read != null && device.link == Link.CONNECTED
                val groupGap = if (i > 0 && s.group != settings[i - 1].group) Grid.GROUP - Grid.GAP else 0.dp
                // A section's small caps header sits above its first row, after the gap that separates the groups.
                val section = s.section
                if (section != null) Text(
                    CoreText.translate(context, section), style = Type.small, color = c.textDim, maxLines = 1,
                    modifier = Modifier.padding(start = 6.dp, top = groupGap).testTag("dac_section_${section.lowercase()}"),
                )
                if (s.kind == SettingKind.CHOICE && s.inlineChoice) InlineChoice(
                    s, value, preview || writable, dim,
                    onPick = { v -> pick(s, v) },
                    onBlocked = { onNotSent(blocked(s.label)) },
                    modifier = Modifier.padding(top = if (section != null) 0.dp else groupGap),
                ) else SettingRow(
                    s, value, shown, dim, preview || writable, levelMax,
                    detail = when {
                        target.fosi == null -> null
                        s.id == FamilySettings.UPSAMPLING -> stringResource(R.string.ds3_upsampling)
                        s.id == FamilySettings.LED_COLOUR || s.id == FamilySettings.SAMPLE_FORMAT -> device.settingValues[s.id]?.note
                        else -> null
                    },
                    // This predicate is retained from touch-down and checked again at lift, even before recomposition.
                    canDrag = check@{
                        if (device.connectionEpoch != epoch || device.dacIsPreview != preview || device.dacTarget != target) return@check false
                        if (preview) return@check true
                        if (device.link != Link.CONNECTED) return@check false
                        val reading = device.settingValues[s.id] ?: return@check false
                        val read = reading.value ?: return@check false
                        val rule = s.maxRule ?: return@check true
                        val steps = device.settingValues[rule.settingId]?.value ?: return@check false
                        scaleChange == edits.scaleChange && rule.settingId !in pending && !device.settingsReading &&
                            settingsPass > edits.volumeHeldThroughPass && rule.maxima.getOrNull(steps) == levelMax && read in s.min..levelMax
                    },
                    onMove = { v -> if (preview) local[s.id] = v else pending[s.id] = v },
                    // let go on the value the DAC holds: still through the queue, so a write of this row that waits is replaced (the controller sends nothing for it)
                    onCommit = { v -> if (!preview) send(s, v) },
                    // a drag the system took away (no lift) sends nothing: the control goes back to the write still waiting for this row, else to what the DAC holds
                    onCancel = { if (!preview) { pending.remove(s.id); sending[s.id]?.let { pending[s.id] = it.second } } },
                    onPick = { v -> pick(s, v) },
                    onBlocked = { onNotSent(blocked(s.label)) },
                    onOpen = { choosing = s.id },
                    modifier = Modifier.padding(top = if (section != null) 0.dp else groupGap),
                )
                // MAX VOLUME is not a register of its own: one line says what it does (owner's sketch A, 25.11.2026)
                if (s.id == VolumeTrim.ID) Text(
                    stringResource(R.string.dac_max_volume_note), style = Type.small, color = c.textDim,
                    modifier = Modifier.padding(start = 6.dp).testTag("dac_note_${s.id}"),
                )
            }
            // the FreeDSP Mini: what was read (firmware, slot, pre-gain, every band) as plain text, so a user without adb can screenshot it; it wraps and the page scrolls
            (device.snapshot?.familyState as? io.github.chronosauros.contour.core.native.FamilyState.FreeDspMini)?.let { mini ->
                Text(mini.pageLines().joinToString("\n") { CoreText.translate(context, it) }, style = Type.small, color = c.textDim, modifier = Modifier.padding(start = 6.dp, top = 8.dp).testTag("dac_mini_read"))
            }
            // SnowSky Melody and Tiny A, FiiO KA15 and the WalkPlay Micro, Echo-A and TRN: the factory reset. Dimmed (a tap only says why) until the reset is proven (FiioReset.VERIFIED,
            // WalkPlayReset.VERIFIED) or the build is a review build, which opens it and still says NOT VERIFIED; the sheet (ContourApp) runs the flow.
            // A release shows the row only once the reset is proven.
            if (device.resetOffered && (review || device.resetEnabled)) ResetRow(
                enabled = device.resetEnabled && device.link == Link.CONNECTED,
                verified = device.resetEnabled,
                proven = device.resetProven,
                onTap = {
                    if (!device.resetEnabled) onNotSent(UiText.Plain("Not sent - FACTORY RESET is not verified on $name yet")) // review builds only: a release shows the row once the reset is proven
                    else device.askFactoryReset()
                },
                modifier = Modifier.padding(top = Grid.GROUP - Grid.GAP),
            )
            // this DAC's page in the soundblooms.com catalog (specs, the page contoureq.app links too): none for an added (TEST) DAC or a record
            // with no catalog page
            soundblooms?.let { url -> SoundbloomsRow(url, Modifier.padding(top = Grid.GROUP - Grid.GAP)) }
        }
        confirmMode?.let { (row, value) ->
            val choice = CoreText.translate(context, row.options[value])
            SheetFrame(onDismiss = { confirmMode = null }) {
                Text(when (row.id) {
                    FamilySettings.UPSAMPLING -> stringResource(R.string.ds3_enable_upsampling)
                    FamilySettings.EQ_SWITCH -> stringResource(R.string.ds3_enable_eq)
                    FamilySettings.USB_MODE -> stringResource(R.string.ds3_usb_restart, choice)
                    else -> stringResource(R.string.ds3_game_disconnect, choice)
                })
                val action = if (row.reconnectsAfterWrite) stringResource(R.string.ds3_switch, choice) else stringResource(R.string.ds3_turn_on)
                AppButton(action, {
                    confirmMode = null
                    send(row, value, confirmed = true)
                }, Modifier.fillMaxWidth(), primary = true)
                AppButton(stringResource(R.string.action_cancel), { confirmMode = null }, Modifier.fillMaxWidth())
            }
        }
        choosing?.let { id -> settings.firstOrNull { it.id == id } }?.let { s ->
            val current = valueOf(s.id)
            ChoiceSheet(
                CoreText.translate(context, s.label), s.options.map { CoreText.translate(context, it) }, current,
                onPick = { i ->
                    if (preview) local[s.id] = i
                    else if (s.writeEnabled && device.link == Link.CONNECTED) pick(s, i)
                    else if (i != current) onNotSent(blocked(s.label))
                },
                onDone = { choosing = null },
            )
        }
        // The one small line at the bottom of the page.
        val line = when {
            device.writeTestLine != null -> device.writeTestLine
            preview -> "PREVIEW - NOTHING IS SENT" // review hook only
            device.tapToConnect -> stringResource(R.string.dac_footer_tap_to_connect)
            device.link == Link.CONNECTED && device.settingsReading -> stringResource(R.string.dac_footer_reading)
            // a review build writes rows no unit has proven yet: the page keeps saying so
            device.link == Link.CONNECTED && settings.any { it.writeEnabled && !it.writeVerified } -> "WRITES NOT VERIFIED ON HARDWARE"
            else -> null
        }
        // A strip in the page colour from the screen bottom up past the line: rows that scroll under it end clean, the line never
        // sits on a row, and nothing shows through the page bar's rounded corners.
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(bottom + FOOTER_H).background(c.bg))
        if (line != null) Text(
            line,
            style = Type.small,
            color = c.textDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = Grid.SIDE)
                .padding(bottom = bottom + 2.dp)
                .then(if (device.tapToConnect && !preview) Modifier.clickable { device.connect() } else Modifier)
                .testTag("dac_footer"),
        )
    }
}

/** The text of a value: OFF / ON, the option, the raw number, CENTER / L n / R n. */
private fun format(context: Context, s: DacSetting, v: Int): String = when (s.kind) {
    SettingKind.TOGGLE -> CoreText.translate(context, s.options.getOrElse(v) { "--" })
    SettingKind.CHOICE -> CoreText.translate(context, s.shortOption(v))
    SettingKind.LEVEL -> s.valueText?.invoke(v) ?: if (s.scale > 1) "%.1f".format(java.util.Locale.ROOT, v.toDouble() / s.scale) else v.toString() // dB rows hold tenths (scale 10); a row with valueText words its own value
    SettingKind.BALANCE -> if (v == 0) context.getString(R.string.dac_balance_center) else if (v < 0) context.getString(R.string.dac_balance_left, -v) else context.getString(R.string.dac_balance_right, v) // the side the sound moves to, like FiiO Control
}

/**
 * A choice whose options are few and picked all the time (the DUSK-SP presets, [DacSetting.inlineChoice]): every option is a full-width button on the page itself, the current one in the selected style;
 * one tap picks it. No dropdown, no sheet, no row label (the buttons are the row).
 */
@Composable
private fun InlineChoice(s: DacSetting, value: Int?, live: Boolean, dim: Boolean, onPick: (Int) -> Unit, onBlocked: () -> Unit, modifier: Modifier) {
    Column(modifier.fillMaxWidth().alpha(if (dim) 0.4f else 1f).testTag("dac_inline_${s.id}"), verticalArrangement = Arrangement.spacedBy(Grid.GAP)) {
        s.options.forEachIndexed { i, label ->
            AppButton(
                label,
                { if (live) onPick(i) else if (i != value) onBlocked() },
                Modifier.fillMaxWidth().testTag("dac_inline_${s.id}_$i"),
                primary = i == value,
            )
        }
    }
}

/** A row in the language of TuneScreen's ParamRow: the label over the value on the left, the control in a well on the right. */
@Composable
private fun SettingRow(
    s: DacSetting, value: Int?, shown: Shown, dim: Boolean, live: Boolean, max: Int, detail: String?, canDrag: () -> Boolean,
    onMove: (Int) -> Unit, onCommit: (Int) -> Unit, onCancel: () -> Unit, onPick: (Int) -> Unit, onBlocked: () -> Unit, onOpen: () -> Unit, modifier: Modifier,
) {
    val context = LocalContext.current
    val c = pal
    Row(
        modifier
            .fillMaxWidth()
            .height(Grid.ROW)
            .lift(CARD)
            .background(c.surface, CARD)
            .padding(start = Grid.TEXT)
            .testTag("dac_row_${s.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // A writable toggle already shows its state in the well. Keep the warning in the row's label column.
        val warning = detail?.takeIf { s.id == FamilySettings.UPSAMPLING && !s.readOnly && shown == Shown.VALUE }
        val labelWidth = if (warning != null) Modifier.fillMaxWidth(0.45f) else Modifier.width(VALUE_W - Grid.TEXT)
        Box(labelWidth.fillMaxHeight().testTag("dac_value_${s.id}"), contentAlignment = Alignment.CenterStart) {
            if (warning != null) Column {
                Text(CoreText.translate(context, s.label), style = Type.paramLabel, color = c.textDim, maxLines = 1)
                BasicText(warning, style = Type.small.copy(color = c.text), maxLines = 2,
                    autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = Type.small.fontSize, stepSize = 1.sp))
            } else when (shown) {
                Shown.VALUE -> StackedValue(CoreText.translate(context, s.label), format(context, s, requireNotNull(value)), if (s.kind == SettingKind.LEVEL) s.unit else "", c.text, fit = s.kind == SettingKind.CHOICE || detail != null)
                else -> androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.Center) {
                    Text(CoreText.translate(context, s.label), style = Type.paramLabel, color = c.textDim, maxLines = 1)
                    Text(
                        when (shown) { Shown.NO_REPLY -> stringResource(R.string.dac_no_reply); Shown.PENDING -> "..."; else -> "--" },
                        style = if (shown == Shown.NO_REPLY) Type.segment else Type.value, color = c.textDim, maxLines = 1, softWrap = false,
                    )
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight().padding(Grid.INSET).alpha(if (dim) 0.4f else 1f)) {
            if (s.readOnly) ReadOnlyWell(s, detail)
            else when (s.kind) {
                SettingKind.TOGGLE, SettingKind.CHOICE ->
                    if (s.longChoice) ChoiceButton(s, value, onOpen) else OptionWell(s, value, live, onPick, onBlocked)
                SettingKind.LEVEL -> DacSlider(s, value, s.min, max, false, live, canDrag, onMove, onCommit, onCancel, onBlocked)
                SettingKind.BALANCE -> DacSlider(s, value, -s.max, s.max, true, live, canDrag, onMove, onCommit, onCancel, onBlocked)
            }
        }
    }
}

/** FACTORY RESET: a row in the page's card language; the label over what the tap does, the whole row is the button. */
@Composable
private fun ResetRow(enabled: Boolean, verified: Boolean, proven: Boolean, onTap: () -> Unit, modifier: Modifier) {
    val haptics = LocalHaptics.current
    val detail = if (!verified) "NOT VERIFIED YET" else if (!proven) "NOT VERIFIED · SAVES A COPY" else stringResource(R.string.dac_factory_reset_detail)
    TapRow(
        stringResource(R.string.dac_factory_reset),
        onClick = {
            if (!verified) { haptics.reject(); onTap() } // dimmed: the tap only says why
            else if (enabled) { haptics.tap(); onTap() }
        },
        modifier = modifier.testTag("dac_row_factory_reset"),
        dim = !verified,
    ) { Text(detail, style = Type.segment, color = pal.text, maxLines = 1, softWrap = false) }
}

/** This DAC's page in the soundblooms.com catalog ([url]): a row like FACTORY RESET (owner 14.12.2026); the tap opens the page in the browser with the app's source marker ([openSoundblooms]). */
@Composable
private fun SoundbloomsRow(url: String, modifier: Modifier) {
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    // under the label the Soundblooms wordmark itself, not the address (owner 14.12.2026: "dajmy tam nasze logo soundblooms zamiast soundblooms.com")
    TapRow(
        stringResource(R.string.dac_soundblooms_label),
        onClick = { haptics.tap(); openSoundblooms(context, url) },
        modifier = modifier.testTag("dac_soundblooms"),
    ) { SoundbloomsWordmark(17.sp, pal.text) }
}

/** A row in the page's card language that is one button: the label over [detail], what the tap does (FACTORY RESET, this DAC on soundblooms.com). [dim]: shown at 40%, the tap only says why. */
@Composable
private fun TapRow(label: String, onClick: () -> Unit, modifier: Modifier, dim: Boolean = false, detail: @Composable () -> Unit) {
    val c = pal
    Row(
        modifier
            .fillMaxWidth()
            .height(Grid.ROW)
            .lift(CARD)
            .background(c.surface, CARD)
            .clip(CARD)
            .clickable(onClick = onClick)
            .padding(horizontal = Grid.TEXT)
            .alpha(if (dim) 0.4f else 1f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(label, style = Type.paramLabel, color = c.textDim, maxLines = 1)
            detail()
        }
    }
}

/** A choice with more options than fit side by side: a pressed-in well with the current option in full; a tap opens the list. */
@Composable
private fun ChoiceButton(s: DacSetting, value: Int?, onOpen: () -> Unit) {
    val context = LocalContext.current
    val c = pal
    val haptics = LocalHaptics.current
    val well = RoundedCornerShape(Radii.M)
    Row(
        Modifier
            .fillMaxSize()
            .clip(well)
            .background(c.track)
            .sink(well)
            .clickable { haptics.tap(); onOpen() }
            .padding(horizontal = Grid.TEXT)
            .testTag("dac_choice_${s.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // a long option name (EMBER-01 FILTER: SHORT DELAY SHARP ROLL-OFF) steps down to the app's smaller text sizes before it is cut, like the profile name on Tune
        BasicText(
            value?.let { CoreText.translate(context, s.options.getOrElse(it) { "--" }) } ?: "--",
            style = Type.segment.copy(color = c.text), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            autoSize = TextAutoSize.StepBased(minFontSize = Type.small.fontSize, maxFontSize = Type.segment.fontSize, stepSize = 1.sp),
        )
        Icon(Icons.Outlined.ExpandMore, contentDescription = null, tint = c.textDim)
    }
}

/** A row no build can write (USB AUDIO: [DacSetting.readOnly]): the value stays on the left; the right side is a still well that says so, with nothing to tap and no list behind it. */
@Composable
private fun ReadOnlyWell(s: DacSetting, detail: String?) {
    val c = pal
    val well = RoundedCornerShape(Radii.M)
    Box(Modifier.fillMaxSize().clip(well).background(c.track).testTag("dac_readonly_${s.id}"), contentAlignment = Alignment.Center) {
        Text(detail ?: stringResource(R.string.dac_read_only), style = Type.small, color = c.textDim, maxLines = 1, softWrap = false)
    }
}

/** OFF | ON, or the 2-3 options: a pressed-in well with a raised orange pill on the chosen one (the filter type row's language). */
@Composable
private fun OptionWell(s: DacSetting, value: Int?, live: Boolean, onPick: (Int) -> Unit, onBlocked: () -> Unit) {
    val context = LocalContext.current
    val c = pal
    val haptics = LocalHaptics.current
    val well = RoundedCornerShape(Radii.M)
    val pill = RoundedCornerShape(Radii.S)
    val at by animateFloatAsState((value ?: 0).toFloat(), label = "dac-option")
    BoxWithConstraints(
        Modifier.fillMaxSize().clip(well).background(c.track).sink(well).padding(Grid.INSET).testTag("dac_well_${s.id}"),
    ) {
        val w = maxWidth / s.options.size
        if (value != null) Box(
            Modifier.offset(x = w * at).width(w).fillMaxHeight().lift(pill, Lift.RAISED).background(c.accent, pill),
        )
        Row(Modifier.fillMaxSize()) {
            s.options.forEachIndexed { i, label ->
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(pill)
                        // the pair: the start at the press, the end 120 ms later (the pick may reach the well late or not at all)
                        .pressStart(live) { if (i != value) haptics.segTap() }
                        .clickable {
                            if (live) onPick(i)
                            else if (i != value) { haptics.reject(); onBlocked() }
                        }
                        .testTag("dac_option_${s.id}_$i"),
                    contentAlignment = Alignment.Center,
                ) {
                    val color = if (i == value) c.onAccent else c.text
                    if (s.id == FamilySettings.GAME || s.id == FamilySettings.UPSAMPLING) {
                        val option = if (s.id == FamilySettings.UPSAMPLING && i == 1) stringResource(R.string.ds3_on_no_eq) else CoreText.translate(context, label)
                        BasicText(option, style = Type.segment.copy(color = color), maxLines = 1,
                            autoSize = TextAutoSize.StepBased(minFontSize = Type.small.fontSize, maxFontSize = Type.segment.fontSize, stepSize = 1.sp))
                    } else Text(CoreText.translate(context, label), style = Type.segment, color = color, maxLines = 1)
                }
            }
        }
    }
}

/**
 * A tall slider in the language of RelSlider: a pressed-in track, the value as the light fill, a relative drag (touch-down never
 * moves it), the finger holds the pager ([holdsPager]) and lifting it keeps the value ([LiftGuard]). [centered]: the fill grows
 * from the middle (balance). On a real DAC ([preview] false) the drag never changes the value: it reports [onBlocked] and the
 * control stays on what was read. One finger travel across the track is the whole range.
 */
@Composable
private fun DacSlider(
    s: DacSetting, value: Int?, min: Int, max: Int, centered: Boolean, live: Boolean, canDrag: () -> Boolean,
    onMove: (Int) -> Unit, onCommit: (Int) -> Unit, onCancel: () -> Unit, onBlocked: () -> Unit,
) {
    val p = pal
    val haptics = LocalHaptics.current
    val pagerLock = LocalPagerLock.current
    val shape = RoundedCornerShape(Radii.M)
    val v = rememberUpdatedState(value)
    val move = rememberUpdatedState(onMove)
    val commit = rememberUpdatedState(onCommit)
    val cancel = rememberUpdatedState(onCancel)
    val blocked = rememberUpdatedState(onBlocked)
    val applies = rememberUpdatedState(live)
    val eligible = rememberUpdatedState(canDrag)
    val pos = if (value == null) 0f else ((value - min).toFloat() / (max - min)).coerceIn(0f, 1f)
    val signed = if (value == null) 0f else (value.toFloat() / max).coerceIn(-1f, 1f)
    val description = stringResource(R.string.slider_description, CoreText.translate(LocalContext.current, s.label))
    // -1 on a right-to-left phone: a level slider is mirrored there, a finger moving left raises it ([io.github.chronosauros.contour.ui.kit.MIRROR_VALUE_SLIDERS]); BALANCE is physical
    // (the left ear, the right ear) and never mirrors
    val sign = if (centered) 1f else sliderSign()
    Box(
        Modifier
            .fillMaxSize()
            .testTag("dac_slider_${s.id}")
            .semantics { contentDescription = description }
            // a drag that starts at the screen edge (the volume slider reaches it) must not become the system back gesture (hardware 21.10.2026: start at x > 1200 of 1280)
            .systemGestureExclusion()
            .holdsPager(pagerLock)
            .pointerInput(Unit) { detectTapGestures(onTap = { if (!applies.value) blocked.value() }) }
            .pointerInput(s.id, min, max, sign) {
                val guard = LiftGuard<Int>(density, s.label)
                var raw = 0.0
                val feel = DacFeel(haptics, min, max, centered)
                var speed = 0f // dp/ms, smoothed like BandDrag
                // A drag that ends without a lift - cancelled by the system, or this gesture restarted under the finger when a VOLUME STEPS write moved the
                // slider's top - sends nothing, and the value it showed goes back ([onCancel]); before 1.8.1 it stayed on the control (review 18.11.2026).
                var dragging = false
                var start: Int? = null
                var valid = eligible.value
                try {
                detectHorizontalDragWithEnds(
                    onDown = {
                        valid = eligible.value
                        start = v.value?.takeIf { applies.value && valid() && it in min..max }
                        if (start != null) haptics.grab()
                    },
                    onStart = { down ->
                        if (!applies.value) blocked.value()
                        val initial = start
                        if (initial == null || !valid()) return@detectHorizontalDragWithEnds
                        raw = initial.toDouble()
                        speed = 0f
                        dragging = true
                        feel.start(raw.roundToInt())
                        guard.start(down.uptimeMillis, down.position, raw.roundToInt())
                    },
                    // lifting the finger is the one moment a value is sent (a real DAC); the LiftGuard may take the last jitter back first
                    onEnd = { up ->
                        if (!dragging) return@detectHorizontalDragWithEnds
                        dragging = false
                        if (up != null && applies.value && valid()) {
                            val last = guard.lastValue
                            val settled = guard.release(up)?.also { move.value(it) }
                            (settled ?: last)?.let { commit.value(it) }
                        } else cancel.value()
                    },
                ) { ch, dx ->
                    ch.consume()
                    if (!dragging) return@detectHorizontalDragWithEnds
                    if (!applies.value || !valid()) {
                        dragging = false
                        cancel.value()
                        return@detectHorizontalDragWithEnds
                    }
                    raw += sign * dx.toDouble() * (max - min) / size.width.coerceAtLeast(1)
                    val pastEnd = raw < min || raw > max
                    raw = raw.coerceIn(min.toDouble(), max.toDouble())
                    val next = raw.roundToInt()
                    if (next != guard.lastValue) move.value(next)
                    guard.move(ch.uptimeMillis, ch.position, next)
                    speed = 0.6f * speed + 0.4f * (abs(dx) / density / (ch.uptimeMillis - ch.previousUptimeMillis).coerceAtLeast(1L))
                    if (!guard.settling(ch.uptimeMillis)) feel.move(next, pastEnd, speed.coerceAtMost(1f))
                }
                } finally {
                    if (dragging) cancel.value()
                }
            }
            .clip(shape)
            .background(p.track)
            .sink(shape),
    ) {
        if (centered) Box(Modifier.align(Alignment.Center).width(2.dp).fillMaxHeight(0.5f).background(p.textMute))
        if (value != null) Box(
            Modifier
                .layout { m, cs ->
                    val h = cs.maxHeight
                    if (centered) {
                        val half = cs.maxWidth / 2
                        val w = (abs(signed) * half).roundToInt()
                        val pl = m.measure(Constraints.fixed(w, h))
                        layout(cs.maxWidth, h) { if (w > 0) pl.place(if (signed < 0) half - w else half, 0) }
                    } else {
                        val w = (h + (cs.maxWidth - h) * pos).roundToInt().coerceIn(h, cs.maxWidth)
                        val pl = m.measure(Constraints.fixed(w, h))
                        layout(cs.maxWidth, h) { placeFill(pl) } // from the low end whatever the layout direction
                    }
                }
                .lift(shape, Lift.RAISED)
                .background(p.fill, shape),
        )
    }
}
