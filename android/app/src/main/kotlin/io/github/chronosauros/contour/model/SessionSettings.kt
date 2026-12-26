package io.github.chronosauros.contour.model

import android.content.Context
import androidx.compose.runtime.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.native.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.usb.QuietMusic
import kotlinx.coroutines.*

private val usbStatus = EditorSetting(EditorSetting.USB_MODE, "USB MODE", EditorKind.CHOICE,
    readOnly = true, noteAsValue = true)
private val firmwareStatus = EditorSetting(FIRMWARE_NOTE, "FIRMWARE", EditorKind.CHOICE,
    readOnly = true, noteAsValue = true)

private val statusSettings = listOf(usbStatus, firmwareStatus)
private val EditorSetting.isUsbMode get() = id == EditorSetting.USB_MODE || id == "uac"

/** Only the current hub capabilities can enable an editor row. */
class SessionSettings internal constructor(private val d: AppSession, private val context: Context?) {
    var preview by mutableStateOf<String?>(null)
    private val statusRows get() = statusSettings.filter { values[it.id]?.note != null }
    private val attached get() = d.protocol.takeIf {
        d.record != null && (it.settings.isNotEmpty() || it.takesVolumeTrim || d.requiresWatch ||
            d.caps?.canReset == true || d.readOnly || statusRows.isNotEmpty())
    }
    val target get() = attached ?: preview?.let { d.model.editors.find(it) }
    val isPreview get() = attached == null && preview != null
    val alarmVolumeFixed get() = context?.let { QuietMusic(it).alarmVolumeFixed() } == true
    private fun enabled(row: EditorSetting) = if (row.id == EditorSetting.TRIM) d.caps?.canWrite == true
        else d.caps?.settings?.any { it.spec.id == row.key && it.writable } == true
    val rows get() = target?.let { t ->
        if (isPreview) t.settings else (listOfNotNull(t.takeIf { it.takesVolumeTrim }?.volumeRow()) + t.settings).filter {
            // Only a valid reply enables the original row. A descriptor, if available, goes last.
            if (it.isUsbMode) return@filter values[it.id]?.value?.let(it.options::getOrNull) != null
            // Review previews may include controls the connected record never queries.
            if (it.readOnly && t.record.settings.none { spec -> spec.id == it.key } && it.id !in values) return@filter false
            when (it.id) {
                "game" -> d.alternateBank && values["usb-mode"]?.value == 1
                "upsampling" -> !d.alternateBank && values["usb-mode"]?.value != 1
                else -> true
            }
        }.map { if (enabled(it)) it else it.copy(readOnly = true, writeEnabled = false) } + statusRows
    }.orEmpty()
    fun switchesOff(id: String, value: Int) = target?.switchesOff(id, value)
    fun confirmRestart(row: EditorSetting) = row.confirmRestart
    var values by mutableStateOf<Map<String, SettingReading>>(emptyMap(), neverEqualPolicy())
        private set
    var passes by mutableIntStateOf(0)
        private set
    /** The connected DAC has not been asked for its settings yet. They follow the EQ. */
    val unread get() = d.snapshot?.raw?.settingsUnread == true
    val reading get() = d.state.busy == BusyKind.READ || d.connecting || unread
    private var active by mutableIntStateOf(0)
    private class Pending(val job: Job, val drop: () -> Unit)
    private val waiting = mutableStateMapOf<String, Pending>()
    val pending get() = active != 0 || waiting.isNotEmpty()

    internal fun read(s: DacRead, usbMode: String? = d.app.usb?.usbMode,
                      diagnostic: (String) -> Unit = { android.util.Log.w("Contour", it) }) {
        // Keep the exact driver state for matching and writes. Overlay the descriptor only here.
        val notes = s.raw.settingNotes.toMutableMap()
        if (usbMode != null && s.raw.unit.routeId in setOf("usb-hid", "usb-hid-uac1")) {
            val control = s.target.settings.singleOrNull { it.isUsbMode }
            val reported = control?.let { row -> s.raw.settings[row.key]?.let(row.options::getOrNull) }
            if (reported == null) notes[EditorSetting.USB_MODE] = usbMode
            else if (reported != usbMode) diagnostic("USB mode mismatch: DAC $reported, descriptor $usbMode")
        }
        values = buildMap {
            for (row in s.target.settings) {
                val value = s.raw.settings[row.key]
                val note = notes[row.key]
                if (value != null || note != null) put(row.id, SettingReading(row.id, value, note))
            }
            // The page header: the rate and firmware the DAC answered. They are no rows of their own.
            for (part in s.target.info) s.raw.settings[part.id]?.let { put(part.id, SettingReading(part.id, it, null)) }
            for (row in statusSettings) {
                notes[row.id]?.let { put(row.id, SettingReading(row.id, null, it)) }
            }
            if (s.target.takesVolumeTrim) put(EditorSetting.TRIM, SettingReading(EditorSetting.TRIM, s.shownTrim, null))
        }
        passes++
    }
    internal fun clear() { values = emptyMap() }
    fun trimNeedsSend() = d.snapshot?.let { d.sender.trimSource(it) == null } != false

    fun writeSetting(id: String, value: Int, confirmed: Boolean = false, onDropped: () -> Unit = {},
                     onDone: (SettingWriteOutcome?) -> Unit) =
        writeSettingWithReason(id, value, confirmed, onDropped) { outcome, _ -> onDone(outcome) }

    /** Debounce only gestures still waiting on Main. Never cancel a dequeued write or quiet-audio guard. */
    internal fun writeSettingWithReason(id: String, value: Int, confirmed: Boolean, onDropped: () -> Unit,
                                        onDone: (SettingWriteOutcome?, UiText?) -> Unit) {
        val epoch = d.connectionEpoch
        val s = d.snapshot
        val row = rows.singleOrNull { it.id == id && it.writeEnabled && enabled(it) }
        val conflict = switchesOff(id, value)?.let { values[it]?.value == 1 } == true
        if (s == null || row == null || isPreview || d.sender.sendingId != null || d.sender.abBusy ||
            d.abBypassed || d.actions.active || d.reset.running || (!confirmed && (conflict || confirmRestart(row)))) {
            onDone(null, null)
            return
        }
        waiting.remove(id)?.let { it.job.cancel(); it.drop() }
        val job = d.scope.launch(start = CoroutineStart.LAZY) {
            delay(300)
            active++
            waiting.remove(id)
            try {
                if (epoch != d.connectionEpoch || s.raw.activeSlot != d.snapshot?.raw?.activeSlot)
                    return@launch onDone(null, null)
                val result = apply(row, value, epoch, s)
                d.present()
                when (result) {
                    Attempt.Dropped -> onDropped()
                    Attempt.NeedsProfile -> onDone(null, UiText.res(R.string.dac_max_volume_send_first, s.target.caps.name))
                    is Attempt.Done -> onDone(result.outcome, null)
                }
            } catch (_: CancellationException) {
                onDropped()
            } catch (_: SendRejected) {
                onDone(null, UiText.res(R.string.reset_stopped_nothing_sent))
            } catch (_: Exception) {
                onDone(SettingWriteOutcome.NoReply, null)
            } finally {
                active--
                d.present()
            }
        }
        waiting[id] = Pending(job, onDropped)
        job.start()
    }

    // quietWrite reserves null for a guard that did not run the action.
    private sealed interface Attempt {
        data object Dropped : Attempt
        data object NeedsProfile : Attempt
        data class Done(val outcome: SettingWriteOutcome) : Attempt
    }

    private suspend fun apply(row: EditorSetting, value: Int, epoch: Long, s: DacRead): Attempt {
        val id = row.key
        val verdict = if (id == EditorSetting.TRIM) {
            val p = d.sender.trimSource(s) ?: return Attempt.NeedsProfile
            d.sender.write(s, p, requireNotNull(s.slot), epoch, value)
        } else {
            val quiet = row.quietWrite || d.caps?.settings?.singleOrNull { it.spec.id == id }?.quietAudioRequired == true
            suspend fun send(): Attempt {
                val sent = d.hub.settings.write(id, value, expectedEpoch = epoch, explicitUserAction = true,
                    quietAudioConfirmed = quiet) ?: return Attempt.Dropped
                val verdict = sent.verdict(s.raw)
                // Some drivers return only the changed register. Read the other controls again,
                // especially the coupled volume scale, before allowing a subsequent slider write.
                // A missing display-only status (e.g. a stream rate) must not trigger extra I/O.
                if (verdict is VerificationResult.Verified && sent is SendResult.Completed &&
                    (id == "volume-steps" || s.raw.settings.keys.any {
                        it !in s.raw.settingNotes && it !in verdict.state.settings
                    })) {
                    ReadFlow(d.hub).read(epoch)
                }
                return outcome(verdict, id)
            }
            return if (quiet && !d.isSimulated) d.app.usb?.quietWrite { send() } ?: Attempt.Done(SettingWriteOutcome.NotQuiet)
                else send()
        }
        return outcome(verdict, id)
    }

    private fun outcome(v: VerificationResult, id: String) = Attempt.Done(when (v) {
        is VerificationResult.Verified -> SettingWriteOutcome.Verified
        is VerificationResult.Mismatch -> v.readBack.settings[id]?.let { SettingWriteOutcome.Mismatch(it) }
            ?: SettingWriteOutcome.NoReply
        VerificationResult.UnverifiedTempRam, is VerificationResult.NotConfirmed -> SettingWriteOutcome.NoReply
    })
}
