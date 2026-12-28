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
import io.github.chronosauros.contour.ui.CoreText
import io.github.chronosauros.contour.ui.SoundbloomsWordmark
import io.github.chronosauros.contour.ui.openSoundblooms
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.asString
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.session.EditorSetting
import io.github.chronosauros.contour.ui.sheets.SheetFrame
import io.github.chronosauros.contour.session.EditorKind
import io.github.chronosauros.contour.core.native.SettingReading
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Radii
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.DacFeel
import io.github.chronosauros.contour.ui.kit.LiftGuard
import io.github.chronosauros.contour.ui.kit.placeFill
import io.github.chronosauros.contour.ui.kit.sliderFill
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
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.model.Link
import kotlin.math.abs
import kotlin.math.roundToInt

/** What the page can say about one setting. */
private enum class Shown { VALUE, TEXT, NO_REPLY, PENDING, NONE }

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
 * ([AppSession.dacSettings]), so the page shows exactly what this DAC can do. Round 1 only READS: a tap or a drag on a real
 * DAC sends nothing, says so ([onNotSent]) and leaves the control on the value read. In the review preview
 * ([AppSession.dacIsPreview]) the controls move locally and nothing touches USB.
 */
@Composable
/** [onBack] returns to the page once the DAC reconnects and its settings have been read. */
internal fun DacScreen(device: AppSession, edits: DacEdits, top: Dp, bottom: Dp, onNotSent: (UiText) -> Unit, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val target = device.settings.target ?: return // the DAC went away while the page was leaving
    // MAX VOLUME precedes device settings when available.
    val settings = device.settings.rows
    val name = target.caps.name
    val preview = device.settings.isPreview
    val epoch = device.connectionEpoch
    val reading = !preview && device.link == Link.CONNECTED && device.settings.reading
    val showReading = showDacReading(reading)
    // a review build names the gate ("not verified"); a release only says the setting is read only (owner 27.10.2026: no gating wording in stable)
    val review = Proven.channel == BuildChannel.PERF
    val soundblooms = remember(target) { target.soundbloomsUrl }
    val blocked = { label: String -> if (review) UiText.Plain("Not sent - $label is not verified on $name yet") else UiText.res(R.string.dac_not_sent_read_only, UiText.Core(label)) }
    val c = pal
    // Preview only: what the user moved, starting from the values this DAC showed on hardware (plus the header ids "rate" and "fw").
    val local = remember(preview, target) {
        mutableStateMapOf<String, Int>().also { m ->
            if (preview) {
                settings.filter { it.readable }.forEach { m[it.id] = when (it.kind) {
                    EditorKind.TOGGLE -> 1
                    EditorKind.CHOICE -> 0
                    EditorKind.LEVEL -> it.min + (it.max - it.min) * 2 / 5
                    EditorKind.BALANCE -> 0
                } }
                m.putAll(target.settingsPreview)
            }
        }
    }
    // The list a long choice (FILTER, SCREEN OFF) has open; null = none.
    var choosing by remember(target, device.connectionEpoch) { mutableStateOf<String?>(null) }
    // A real DAC and a setting that is writeVerified: the value the user just set stays on the control until its write is answered
    // (the DAC's read-back then replaces it, or the control goes back to the value read). Taps made during a write wait their turn in the
    // controller's queue, the last choice per row wins (owner 16.11.2026: they used to be dropped); a drag sends only on release.
    val pending = edits.pending
    fun valueOf(id: String): Int? = if (preview) local[id] else pending[id] ?: device.settings.values[id]?.value
    // The newest write asked for each row that has no answer yet: its number and value. An answer settles the control only when it is the answer of that
    // newest write - an older write of the same value answering first does not (review 18.11.2026: tap 1, tap 2, tap 1 again, the first 1 read back 0).
    val sending = edits.sending
    var confirmMode by remember(target, device.connectionEpoch) { mutableStateOf<Pair<EditorSetting, Int>?>(null) }
    fun send(s: EditorSetting, v: Int, confirmed: Boolean = false) {
        val other = device.settings.switchesOff(s.id, v)
        if (!confirmed && (device.settings.confirmRestart(s) || (other != null && valueOf(other) == 1))) {
            confirmMode = s to v
            return
        }
        // MAX VOLUME sends the EQ on the DAC again under the new level: a DAC holding an EQ Contour cannot open has none to send, so the slider goes back and says why
        if (s.id == EditorSetting.TRIM && device.settings.trimNeedsSend()) {
            pending.remove(s.id)
            sending[s.id]?.let { pending[s.id] = it.second }
            onNotSent(UiText.res(R.string.dac_max_volume_send_first, name))
            return
        }
        val n = ++edits.sendCount
        val changesScale = s.id == "volume-steps"
        if (changesScale) {
            if (s.id !in sending) edits.stepsBeforeWrite = device.settings.values[s.id]?.value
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
        device.settings.writeSettingWithReason(s.id, v, confirmed = confirmed, onDropped = { settle() }) { outcome, reason ->
            if (outcome == SettingWriteOutcome.NoReply) {
                // Remember only the readings still shown. The controller decides whether a retry actually needs a SET.
                device.settings.values[s.id]?.let { edits.noReply[s.id] = it }
                if (other != null) device.settings.values[other]?.let { edits.noReply[other] = it }
            } else if (outcome != null) edits.noReply -= s.id
            // A changed scale needs its coupled reread, even if the volume comes back identical. A queued
            // choice matching the previous answer is also Verified, but the queue skips the write and reread.
            if (changesScale) {
                if (outcome != SettingWriteOutcome.Verified) edits.volumeHeldThroughPass = -1
                else if (edits.stepsBeforeWrite != v) edits.volumeHeldThroughPass = device.settings.passes
                edits.stepsBeforeWrite = device.settings.values[s.id]?.value
            }
            settle()
            // the DAC left the bus with this write and the page went with it: back to it once the DAC is back and read
            if (s.reconnectsAfterWrite && (outcome == SettingWriteOutcome.Verified || outcome is SettingWriteOutcome.Mismatch)) onBack()
            when (outcome) {
                SettingWriteOutcome.Verified -> Unit
                is SettingWriteOutcome.Mismatch -> onNotSent(UiText.res(R.string.dac_not_set_reads, UiText.Core(s.label), format(context, s, outcome.read)))
                SettingWriteOutcome.NoReply -> onNotSent(UiText.res(R.string.dac_change_not_confirmed))
                SettingWriteOutcome.NotQuiet -> onNotSent(UiText.res(if (device.settings.alarmVolumeFixed) R.string.dac_not_set_not_quiet_no_alarm else R.string.dac_not_set_not_quiet, UiText.Core(s.label)))
                null -> onNotSent(reason ?: UiText.res(R.string.dac_not_set_busy, name))
            }
        }
    }
    fun pick(s: EditorSetting, v: Int) {
        if (preview) local[s.id] = v
        else if (v != valueOf(s.id) || (s.id !in sending && edits.noReply[s.id]?.let { it === device.settings.values[s.id] } == true)) send(s, v)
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
            if (!preview && device.link == Link.CONNECTED) DacReading(showReading)
            if (device.readOnly) Text(stringResource(R.string.dac_read_only),
                style = Type.small, color = c.textDim, modifier = Modifier.padding(start = 6.dp).testTag("dac_read_only_note"))
            if (device.requiresWatch) OwnRiskNotice(Modifier.padding(start = 6.dp), align = TextAlign.Start)
            // Capture the pass with the displayed value so a drag cannot use the old volume before recomposition.
            val settingsPass = device.settings.passes
            settings.forEachIndexed { i, s ->
                val shown: Shown
                val value: Int?
                if (preview) {
                    value = local[s.id]
                    shown = if (value != null) Shown.VALUE else Shown.NONE
                } else if (!s.readable) {
                    value = null; shown = Shown.NONE
                } else if (device.link != Link.CONNECTED) {
                    value = null; shown = Shown.PENDING
                } else {
                    val r = pending[s.id] ?: device.settings.values[s.id]?.value
                    value = r
                    shown = when {
                        r != null -> Shown.VALUE
                        s.noteAsValue -> Shown.TEXT
                        device.settings.values[s.id]?.note != null -> Shown.NONE // answered without a number
                        (device.snapshot != null && !device.settings.unread) -> Shown.NO_REPLY
                        else -> Shown.PENDING
                    }
                }
                val dim = !showReading && (shown == Shown.NONE || (shown == Shown.PENDING && device.link != Link.CONNECTED))
                // The slider maximum can follow VOLUME STEPS. Fall back to the row maximum.
                val levelMax = s.maxFor { id -> valueOf(id) }
                val scaleChange = edits.scaleChange
                // preview: the controls move locally; real DAC: only a setting that passed the write self-test (writeVerified) or, in a review build, any row with a write frame is sent
                val writable = !preview && s.writeEnabled && s.readable && device.link == Link.CONNECTED
                val groupGap = if (i > 0 && s.group != settings[i - 1].group) Grid.GROUP - Grid.GAP else 0.dp
                // A section's small caps header sits above its first row, after the gap that separates the groups.
                val section = s.section
                if (section != null) Text(
                    CoreText.translate(context, section), style = Type.small, color = c.textDim, maxLines = 1,
                    modifier = Modifier.padding(start = 6.dp, top = groupGap).testTag("dac_section_${section.lowercase()}"),
                )
                val row = Modifier.padding(top = if (section != null) 0.dp else groupGap)
                    .then(if (reading) Modifier.semantics { disabled() } else Modifier)
                    .alpha(if (showReading) 0.4f else 1f)
                if (s.kind == EditorKind.CHOICE && s.inlineChoice) InlineChoice(
                    s, value, preview || writable, dim, enabled = !reading,
                    onPick = { v -> pick(s, v) },
                    onBlocked = { onNotSent(blocked(s.label)) },
                    modifier = row,
                ) else SettingRow(
                    s, value, shown, dim, preview || writable, levelMax, enabled = !reading,
                    detail = when {
                        s.noteAsValue -> device.settings.values[s.id]?.note
                        s.id == EditorSetting.UPSAMPLING -> stringResource(R.string.ds3_upsampling)
                        else -> device.settings.values[s.id]?.note?.let { CoreText.translate(context, it) }
                    },
                    // This predicate is retained from touch-down and checked again at lift, even before recomposition.
                    canDrag = check@{
                        if (device.connectionEpoch != epoch || device.settings.isPreview != preview || device.settings.target != target) return@check false
                        if (preview) return@check true
                        if (device.link != Link.CONNECTED || device.settings.reading) return@check false
                        val read = device.settings.values[s.id]?.value ?: return@check false
                        val rule = s.maxRule ?: return@check true
                        val steps = device.settings.values[rule.settingId]?.value ?: return@check false
                        scaleChange == edits.scaleChange && rule.settingId !in pending &&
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
                    modifier = row,
                )
                // MAX VOLUME is not a register of its own: one line says what it does (owner's sketch A, 25.11.2026)
                if (s.id == EditorSetting.TRIM) Text(
                    stringResource(R.string.dac_max_volume_note), style = Type.small, color = c.textDim,
                    modifier = Modifier.padding(start = 6.dp).testTag("dac_note_${s.id}"),
                )
            }
            if (device.readOnly) device.snapshot?.let {
                Text(it.describe(), style = Type.small, color = c.textDim,
                    modifier = Modifier.padding(start = 6.dp, top = 8.dp).testTag("dac_mini_read"))
            }
            if (device.reset.canReopen) AppButton(
                stringResource(R.string.reset_compare_copy), { device.reset.reopen(epoch) },
                Modifier.fillMaxWidth().padding(top = Grid.GROUP - Grid.GAP), enabled = !device.busy && !device.abBypassed,
            )
            if (device.reset.offered && (review || device.reset.enabled)) ResetRow(
                enabled = device.reset.enabled && device.link == Link.CONNECTED,
                verified = device.reset.enabled,
                proven = device.reset.proven,
                onTap = {
                    if (!device.reset.enabled) onNotSent(UiText.Plain("Not sent - FACTORY RESET is not verified on $name yet")) // review builds only: a release shows the row once the reset is proven
                    else device.reset.ask()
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
                    EditorSetting.UPSAMPLING -> stringResource(R.string.ds3_enable_upsampling)
                    EditorSetting.EQ_SWITCH -> stringResource(R.string.ds3_enable_eq)
                    EditorSetting.USB_MODE -> stringResource(R.string.ds3_usb_restart, choice)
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
            preview -> "PREVIEW - NOTHING IS SENT" // review hook only
            device.tapToConnect -> stringResource(R.string.dac_footer_tap_to_connect)
            reading -> null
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
private fun format(context: Context, s: EditorSetting, v: Int): String = when (s.kind) {
    EditorKind.TOGGLE -> CoreText.translate(context, s.options.getOrElse(v) { "--" })
    EditorKind.CHOICE -> CoreText.translate(context, s.shortOption(v))
    EditorKind.LEVEL -> s.valueText?.invoke(v) ?: if (s.scale > 1) "%.1f".format(java.util.Locale.ROOT, v.toDouble() / s.scale) else v.toString() // dB rows hold tenths (scale 10); a row with valueText words its own value
    EditorKind.BALANCE -> if (v == 0) context.getString(R.string.dac_balance_center) else if (v < 0) context.getString(R.string.dac_balance_left, -v) else context.getString(R.string.dac_balance_right, v)
}

/**
 * For [EditorSetting.inlineChoice] each option has a full-width button with a selected style for the current one.
 * One tap selects the value.
 */
@Composable
private fun InlineChoice(s: EditorSetting, value: Int?, live: Boolean, dim: Boolean, enabled: Boolean, onPick: (Int) -> Unit, onBlocked: () -> Unit, modifier: Modifier) {
    Column(modifier.fillMaxWidth().alpha(if (dim) 0.4f else 1f).testTag("dac_inline_${s.id}"), verticalArrangement = Arrangement.spacedBy(Grid.GAP)) {
        s.options.forEachIndexed { i, label ->
            AppButton(
                label,
                { if (live) onPick(i) else if (i != value) onBlocked() },
                Modifier.fillMaxWidth().testTag("dac_inline_${s.id}_$i"),
                enabled = enabled,
                primary = i == value,
            )
        }
    }
}

/** A row in the language of TuneScreen's ParamRow: the label over the value on the left, the control in a well on the right. */
@Composable
private fun SettingRow(
    s: EditorSetting, value: Int?, shown: Shown, dim: Boolean, live: Boolean, max: Int, enabled: Boolean, detail: String?, canDrag: () -> Boolean,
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
        val warning = detail?.takeIf { s.id == EditorSetting.UPSAMPLING && !s.readOnly && shown == Shown.VALUE }
        val labelWidth = if (warning != null) Modifier.fillMaxWidth(0.45f) else Modifier.width(VALUE_W - Grid.TEXT)
        Box(labelWidth.fillMaxHeight().testTag("dac_value_${s.id}"), contentAlignment = Alignment.CenterStart) {
            if (warning != null) Column {
                Text(CoreText.translate(context, s.label), style = Type.paramLabel, color = c.textDim, maxLines = 1)
                BasicText(warning, style = Type.small.copy(color = c.text), maxLines = 2,
                    autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = Type.small.fontSize, stepSize = 1.sp))
            } else when (shown) {
                Shown.TEXT -> StackedValue(CoreText.translate(context, s.label), detail.orEmpty(), "", c.text, fit = true)
                Shown.VALUE -> StackedValue(CoreText.translate(context, s.label), format(context, s, requireNotNull(value)), if (s.kind == EditorKind.LEVEL) s.unit else "", c.text, fit = s.kind == EditorKind.CHOICE || detail != null)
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
            if (s.readOnly) ReadOnlyWell(s, detail.takeUnless { s.noteAsValue })
            else when (s.kind) {
                EditorKind.TOGGLE, EditorKind.CHOICE ->
                    if (s.longChoice) ChoiceButton(s, value, enabled, onOpen) else OptionWell(s, value, live, enabled, onPick, onBlocked)
                EditorKind.LEVEL -> DacSlider(s, value, s.min, max, false, live, enabled, canDrag, onMove, onCommit, onCancel, onBlocked)
                EditorKind.BALANCE -> DacSlider(s, value, -s.max, s.max, true, live, enabled, canDrag, onMove, onCommit, onCancel, onBlocked)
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
private fun ChoiceButton(s: EditorSetting, value: Int?, enabled: Boolean, onOpen: () -> Unit) {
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
            .clickable(enabled = enabled) { haptics.tap(); onOpen() }
            .padding(horizontal = Grid.TEXT)
            .testTag("dac_choice_${s.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Long options step down through the smaller text sizes before they are clipped.
        BasicText(
            value?.let { CoreText.translate(context, s.options.getOrElse(it) { "--" }) } ?: "--",
            style = Type.segment.copy(color = c.text), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            autoSize = TextAutoSize.StepBased(minFontSize = Type.small.fontSize, maxFontSize = Type.segment.fontSize, stepSize = 1.sp),
        )
        Icon(Icons.Outlined.ExpandMore, contentDescription = null, tint = c.textDim)
    }
}

/** A row no build can write (USB AUDIO: [EditorSetting.readOnly]): the value stays on the left; the right side is a still well that says so, with nothing to tap and no list behind it. */
@Composable
private fun ReadOnlyWell(s: EditorSetting, detail: String?) {
    val c = pal
    val well = RoundedCornerShape(Radii.M)
    Box(Modifier.fillMaxSize().clip(well).background(c.track).testTag("dac_readonly_${s.id}"), contentAlignment = Alignment.Center) {
        Text(detail ?: stringResource(R.string.dac_read_only), style = Type.small, color = c.textDim, maxLines = 1, softWrap = false)
    }
}

/** OFF | ON, or the 2-3 options: a pressed-in well with a raised orange pill on the chosen one (the filter type row's language). */
@Composable
private fun OptionWell(s: EditorSetting, value: Int?, live: Boolean, enabled: Boolean, onPick: (Int) -> Unit, onBlocked: () -> Unit) {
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
                        .pressStart(enabled && live) { if (i != value) haptics.segTap() }
                        .clickable(enabled = enabled) {
                            if (live) onPick(i)
                            else if (i != value) { haptics.reject(); onBlocked() }
                        }
                        .testTag("dac_option_${s.id}_$i"),
                    contentAlignment = Alignment.Center,
                ) {
                    val color = if (i == value) c.onAccent else c.text
                    val option = if (s.id == EditorSetting.UPSAMPLING && i == 1) stringResource(R.string.ds3_on_no_eq) else CoreText.translate(context, label)
                    // A label wider than its pill (CONNECTION on the Air Link) steps down before it is clipped.
                    BasicText(option, Modifier.padding(horizontal = 4.dp), style = Type.segment.copy(color = color), maxLines = 1,
                        autoSize = TextAutoSize.StepBased(minFontSize = Type.small.fontSize, maxFontSize = Type.segment.fontSize, stepSize = 0.5.sp))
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
    s: EditorSetting, value: Int?, min: Int, max: Int, centered: Boolean, live: Boolean, enabled: Boolean, canDrag: () -> Boolean,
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
            .semantics {
                contentDescription = description
                if (!enabled) disabled()
            }
            // a drag that starts at the screen edge (the volume slider reaches it) must not become the system back gesture (hardware 21.10.2026: start at x > 1200 of 1280)
            .then(if (enabled) Modifier.systemGestureExclusion().holdsPager(pagerLock) else Modifier)
            .pointerInput(enabled) {
                if (enabled) detectTapGestures(onTap = { if (!applies.value) blocked.value() })
            }
            .pointerInput(s.id, min, max, sign, enabled) {
                if (!enabled) return@pointerInput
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
                    // only the values the row has: MAX VOLUME moves 2 dB at a time on a DAC that plays only multiples of 2 dB
                    val next = (min + ((raw - min) / s.step).roundToInt() * s.step).coerceAtMost(max)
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
                        val w = sliderFill(h, cs.maxWidth, pos)
                        val pl = m.measure(Constraints.fixed(w, h))
                        layout(cs.maxWidth, h) { placeFill(pl) } // from the low end whatever the layout direction
                    }
                }
                .lift(shape, Lift.RAISED)
                .background(p.fill, shape),
        )
    }
}
