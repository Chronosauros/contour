package io.github.chronosauros.contour.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.bt.BtClient
import io.github.chronosauros.contour.bt.BtDac
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.coreTexts
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.DacImport
import io.github.chronosauros.contour.core.DeviceFit
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.native.VolumeTrim
import io.github.chronosauros.contour.core.native.WriteRefused
import io.github.chronosauros.contour.model.VolumeTrims
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.WalkPlay
import io.github.chronosauros.contour.core.native.DacSetting
import io.github.chronosauros.contour.core.native.FamilyDevices
import io.github.chronosauros.contour.core.native.FamilySettings
import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.KtMicroSaveWait
import io.github.chronosauros.contour.core.native.FiioAirLink
import io.github.chronosauros.contour.core.native.FiioCodec
import io.github.chronosauros.contour.core.native.FiioConfig
import io.github.chronosauros.contour.core.native.FiioMelodyExchange
import io.github.chronosauros.contour.core.native.FiioRegisters
import io.github.chronosauros.contour.core.native.FiioReset
import io.github.chronosauros.contour.core.native.FiioResetBackup
import io.github.chronosauros.contour.core.native.FiioResetFlow
import io.github.chronosauros.contour.core.native.FiioResetSent
import io.github.chronosauros.contour.core.native.FiioSnapshot
import io.github.chronosauros.contour.core.native.MoondropCodec
import io.github.chronosauros.contour.core.native.NativeState
import io.github.chronosauros.contour.core.native.ProbePlan
import io.github.chronosauros.contour.core.native.SettingKind
import io.github.chronosauros.contour.core.native.SettingReading
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.core.native.WalkPlayProfile
import io.github.chronosauros.contour.core.native.WalkPlayReset
import io.github.chronosauros.contour.core.native.WalkPlayResetBackup
import io.github.chronosauros.contour.core.native.WalkPlayResetFlow
import io.github.chronosauros.contour.core.native.WalkPlayResetSent
import io.github.chronosauros.contour.core.native.WalkPlaySettings
import java.io.File
import kotlinx.serialization.json.Json
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class Link { NO_DAC, NEEDS_PERMISSION, CONNECTED }

/**
 * Outcome of one send from the app (HOLD TO SEND). [reason] is what the person reads, [log] the technical text for the USB log; [notConfirmed]: the write ended at SAVE and could not be proven
 * in time (the DAC may hold the EQ, it was not read back), which the button treats differently from a failure. [simplified]: a verified send of the profile's EQ SIMPLIFIED version ([DeviceFit], more bands than the DAC has).
 */
data class SendOutcome(val verified: Boolean, val reason: UiText?, val log: String? = null, val notConfirmed: Boolean = false, val simplified: Boolean = false)

/** A refusal with a resource sentence for the screen and [log] for the USB log. */
internal fun refused(@StringRes id: Int, log: String, vararg args: Any) = SendOutcome(false, UiText.Res(id, args.toList()), log)

/**
 * The factory reset of the DAC SETTINGS page (SnowSky Melody, Tiny A, FiiO KA15) as the sheet shows it, step by step ([DeviceController.confirmFactoryReset]). Only a button of
 * the confirmation sheet moves it from [Confirm] on; nothing is sent before the copy of the DAC has been saved.
 */
sealed interface ResetUi {
    /** The steps of a reset in progress (the sheet words each; [REPLUG] is the one the owner has to act in, and the sheet words its second line from it). */
    enum class Step { COPY, SEND, REPLUG, WAIT, READ }
    data object Idle : ResetUi
    /** The confirmation sheet is open: nothing has been read or sent. */
    data object Confirm : ResetUi
    /** [step] is the step in progress. */
    data class Running(val step: Step) : ResetUi
    /** The reset was sent and the DAC was read again: [changes] are what differs from the saved copy (empty = nothing, the reset may not have run); [sentNote] says what is unknown about the frame. */
    data class Result(val changes: List<String>, val sentNote: String?, val backupFile: String) : ResetUi
    data object Restoring : ResetUi
    /** The saved copy was written back, one line per slot and setting; [ok] = every one read back as saved. */
    data class Restored(val lines: List<String>, val ok: Boolean) : ResetUi
    /** Stopped. [sent] = the reset frame had gone out; [canRestore] = a copy is kept and can be written back; [backupFile] = its name. */
    data class Failed(val reason: UiText, val sent: Boolean, val canRestore: Boolean, val backupFile: String?) : ResetUi
}

/**
 * The DAC as the UI sees it: link state, the last read (for matching), busy flag. Reads on connect and on
 * resume (read-only); writes only through [send] / the service screen's buttons, i.e. only on an
 * explicit user action. All I/O runs on DacClient's single USB thread.
 */
class DeviceController(private val context: Context, private val scope: CoroutineScope) {
    private val manager = context.getSystemService(UsbManager::class.java)
    private val quietMusic = QuietMusic(context)
    /** MAX VOLUME per DAC (the Protocol Micro's DAC page): every send and every read of that DAC goes through [client] with it. */
    val volumeTrims = VolumeTrims(context)
    /**
     * The RETRO NANO over Bluetooth (every build since 1.9.9; [BtDac.offered] is false in every build whose manifest does not request BLUETOOTH_CONNECT, and then nothing here touches Bluetooth). USB has priority:
     * [findDac] looks at the bus first, and [refresh] closes the Bluetooth channel whenever the DAC in use is not the Bluetooth one.
     */
    private val bluetooth = BtDac(context, scope, onPresence = { refresh(read = true) }, onLost = { scope.launch { refresh(read = false) } })
    val client = DacClient(manager, { d -> sessionGuard(d) }, { d -> UsbAudioKeepAlive.start(context, d) }, { t -> volumeTrims.of(t) },
        bluetooth = if (bluetooth.offered) BtClient(bluetooth) { d -> sessionGuard(d) } else null)
    /** Set by the activity: asks for BLUETOOTH_CONNECT (the system's Nearby devices dialog, or the app's settings page once it was refused for good); [refresh] runs when it is answered. */
    var onBluetoothPermission: (() -> Unit)? = null
    /** ON_START / ON_STOP of the activity: the Bluetooth control channel is held only while Contour is on screen. */
    fun bluetoothForeground(on: Boolean) = bluetooth.setForeground(on)
    /** The DAC in use is the Bluetooth one: no USB prompt, no unplug advice. */
    var viaBluetooth by mutableStateOf(false)
        private set
    /** The RETRO NANO is there over Bluetooth and refuses control ([BtDac.refused]): TAP TO CONNECT with the line that says to switch it off for a minute. */
    var bluetoothRefused by mutableStateOf(false)
        private set
    /**
     * The library profile the DAC holds now, or null (set by the app: the Sender knows the library). MAX VOLUME sends it again under the new value: its own preamp, AUTO or
     * MANUAL, so a profile whose register sat at the -30 dB floor keeps its own number, which a read can no longer tell ([io.github.chronosauros.contour.core.ProtocolMicro.importExact]).
     */
    var onDacProfile: () -> Profile? = { null }

    /**
     * Review hook only (`--es simulate <dac>`, [DacSimulation]): the DAC the app behaves as if it were attached; null = the real bus. While it is set [findDac] never looks at the USB
     * host, every operation runs on the simulated DAC's own connection ([DacHandle.simulated]) and the phone's slot records are kept apart ([recordScope]). Never set in a release build.
     */
    private var simulated: DacHandle? = null
    /** The DAC in use is the simulated one of a review build (nothing touches USB). */
    val isSimulated: Boolean get() = simulated != null
    private val recordScope: String get() = (if (simulated != null) "sim:" else "") +
        (if (protocol.fosi?.uac1 == true) "uac1:" else "")

    /** The system's USB permission for a USB DAC; a simulated one has none to ask for. */
    private fun permitted(d: DacHandle): Boolean = d.usb?.let { manager.hasPermission(it) } ?: if (d.bluetooth != null) bluetooth.permitted() else true

    /**
     * Review hook only (`--es simulate <dac>`, MainActivity): connects the simulated DAC [name] ([DacSimulation.open]; null or an unknown name = back to the real bus) as if it had just
     * been plugged in: nothing read, written or switched on the DAC before carries over, then it is read like any attached DAC. Its registers, slots and settings stay in memory for the
     * process, so a read after a send shows what the send wrote.
     */
    fun simulate(name: String?) {
        val next = name?.let(DacSimulation::open)
        if (name != null && next == null) return UsbLog.line("simulate: no simulated DAC \"$name\"")
        connectSimulated(next)
    }

    /**
     * Review hook only: the added DAC [target] (ADD TO CONTOUR on a simulated unknown device) is connected as a simulated unit of its template's protocol, marked TEST like the real one,
     * with a send and its read-back on the simulated port ([DacSimulation.openAdded]).
     */
    fun simulateAdded(target: DeviceTarget) {
        val next = DacSimulation.openAdded(target) ?: return UsbLog.line("simulate: no simulated unit for ${target.caps.name}")
        connectSimulated(next)
    }

    private fun connectSimulated(next: DacHandle?) {
        // the same DAC again (MainActivity applies its extras more than once on a cold start): nothing to reconnect
        if (next?.key == simulated?.key) return
        simulated = next
        UsbLog.line(if (next != null) "simulate: ${next.target.caps.name} (no USB)" else "simulate: off")
        dismissInterruptedSend()
        connectionEpoch++
        snapshot = null
        lastWrite = null
        error = null
        abBypassed = false
        abReference = null
        selectedSlot = null
        openPending = true
        lastProtocol = null
        dropDacWork()
        refresh(read = true)
        rereadSoon()
    }

    /** The DAC found on the bus (MICRO when none). MAX for the Protocol Max, KA15 for the FiiO KA15. */
    var protocol by mutableStateOf(DeviceTarget.MICRO)
        private set
    /** The last DAC model seen; a different one resets every device-specific state (see [refresh]). */
    private var lastProtocol: DeviceTarget? = null

    var link by mutableStateOf(Link.NO_DAC)
        private set
    var busy by mutableStateOf(false)
        private set
    /** True until the first read of a connection has opened the DAC's content in the editor ([onConnectRead]); a failed read keeps it. */
    private var openPending = true
    /** Set by the editor: told once per connection, right after the first read ([DacEditor.connectRead]). */
    var onConnectRead: ((DacSnapshot) -> Unit)? = null

    // ---- DAC transfers the user can see: the button says SAVING TO DAC (not for the background scan alone) -----------------
    // A transfer is a send (its frames are counted by [Sender]), the follower ([switchToSlot]), the connect read or a rename. The
    // button fills on a time ramp to about 85 % over the expected time (the last measured duration of that kind on this DAC in
    // this session, else a default), to 100 % when the transfer ends, and keeps the state for [SETTLE_MS] after it.

    private enum class Kind(val defaultMs: Long) { SWITCH(800), SLOT_READ(1700), CONNECT_READ(1200), RENAME(800) }
    private val measured = HashMap<Kind, Long>()
    private fun expected(k: Kind) = measured[k] ?: k.defaultMs
    private var transfers = 0
    private var settleJob: Job? = null
    // Include the whole settings queue, even between writes or while fitting. Leave TAP TO CONNECT available on a reconnect.
    private val settingsPending: Boolean get() = writeJob != null && link == Link.CONNECTED
    private var transferRunning by mutableStateOf(false)
    private var transferVisible by mutableStateOf(false)
    /** A transfer is running. */
    var transferActive: Boolean
        get() = transferRunning || settingsPending
        private set(value) { transferRunning = value }
    /** A transfer is running or ended less than [SETTLE_MS] ago: HOLD TO SEND says SAVING TO DAC. */
    var transferring: Boolean
        get() = transferVisible || settingsPending
        private set(value) { transferVisible = value }
    /** When the time ramp of the running transfers reaches its mark ([SystemClock.elapsedRealtime]); chained transfers extend it. */
    var transferEndMs by mutableStateOf(0L)
        private set
    /** The first read of a connection runs (about 1 s, once per plug-in): a slot tap waits for it, so the slot row ignores taps. */
    var connecting by mutableStateOf(false)
        private set
    /** A slot rename runs: slot taps and a second rename are refused. */
    var renaming by mutableStateOf(false)
        private set

    private fun beginTransfer(k: Kind) {
        settleJob?.cancel()
        transferEndMs = if (transfers == 0) SystemClock.elapsedRealtime() + expected(k) else transferEndMs + expected(k)
        transfers++
        transferActive = true
        transferring = true
    }
    private fun extendTransfer(k: Kind) { transferEndMs += expected(k) }
    private fun endTransfer(k: Kind, ms: Long?) {
        ms?.let { measured[k] = it }
        if (transfers > 0) transfers--
        if (transfers > 0) return
        transferActive = false
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(SETTLE_MS)
            if (transfers == 0) transferring = false
        }
    }
    /** The DAC went away or changed: nothing of the old session carries over. */
    private fun dropDacWork() {
        cancelFactoryReset()
        endScan()
        followJob?.cancel()
        following = false
        pendingTaps.clear()
        dacSlot = null
        fosiRecords = emptyMap()
        settleJob?.cancel()
        transfers = 0
        transferActive = false
        transferring = false
        connecting = false
        renaming = false
        measured.clear()
        returnIndex = null
        dropSettings()
    }
    // ---- DAC Settings page --------------------------------------------------------------------------------------------------
    // The page is generated from the settings list of the DAC's [DeviceTarget] (FiiO, WalkPlay or a 1.6 family; empty = no page). A row is written only where [DacSetting.writeEnabled]
    // says so: proven on hardware, or a review build ([io.github.chronosauros.contour.core.Proven]); a release shows no unproven WalkPlay row, so it has no page for a WalkPlay DAC.

    /** Review hook only (`--es dac tinya|melody|ka15`): the target whose list the page shows while no attached DAC has a list; nothing touches USB. */
    var dacPreview by mutableStateOf<DeviceTarget?>(null)
    /** A DAC with a settings list is attached (or plugged in and waiting for permission): the page shows that DAC, never the preview. */
    // The FiiO Air Link has no rows: its page (the title and the risk notice of its testers) was there while its record was unverified ([DeviceTarget.fiioTesterWrite]); since 1.9.6-test7 it is verified and has no page.
    private val attachedHasSettings: Boolean get() = link != Link.NO_DAC && (protocol.isTest || protocol.fiioTesterWrite || pageRows(protocol).isNotEmpty())
    /** The DAC page shows an added (TEST) DAC: no settings rows, its own page ([io.github.chronosauros.contour.ui.dac.TestDacPage]). */
    val dacIsTest: Boolean get() = dacTarget?.takeIf { !dacIsPreview }?.isTest == true
    /** The DAC whose settings the page shows: the one attached (when it has a list), else the preview (also over an attached DAC without a list). Null = no DAC Settings page. */
    val dacTarget: DeviceTarget? get() = if (attachedHasSettings) protocol else dacPreview?.takeIf { it.settings.isNotEmpty() }
    /** The page shows a preview, not a DAC. */
    val dacIsPreview: Boolean get() = !attachedHasSettings && dacTarget != null
    /** The rows of the page: an attached DAC's [pageRows], a preview's own settings. */
    val dacSettings: List<DacSetting> get() = dacTarget?.let { if (dacIsPreview && it.fosi == null) it.settings else pageRows(it) }.orEmpty()
    /** The rows of [t]'s DAC page: MAX VOLUME first where the DAC takes it ([VolumeTrim]; the Protocol Micro, which had no page before), then its own settings. */
    private fun pageRows(t: DeviceTarget): List<DacSetting> {
        if (t.isTest) return emptyList()
        if (t.fosi != null) {
            val mode = readValues[FamilySettings.USB_MODE]?.value
            return t.settings.filter { row ->
                when (row.id) {
                    FamilySettings.GAME -> t.fosi?.uac1 == true && mode == 1
                    FamilySettings.UPSAMPLING -> t.fosi?.uac1 == false && mode != 1
                    else -> true
                }
            }
        }
        return VolumeTrim.rows(t) + t.settings
    }
    /** The last settings read of this connection, by setting id; [settingValues] is what the page shows. */
    private var readValues by mutableStateOf<Map<String, SettingReading>>(emptyMap())
    /** The last settings read of this connection, by setting id, and MAX VOLUME's row: the cut this DAC is sent with ([volumeTrims]), which no read asks the DAC for. */
    val settingValues: Map<String, SettingReading> get() =
        if (link != Link.NO_DAC && protocol.takesVolumeTrim) readValues + (VolumeTrim.ID to SettingReading(VolumeTrim.ID, volumeTrims.of(protocol), null)) else readValues
    /** A settings pass of this connection has finished (answered or not): a readable setting without a value then says NO REPLY. */
    var settingsRead by mutableStateOf(false)
        private set
    var settingsReading by mutableStateOf(false)
        private set
    /** Completed settings reads, including failures and unchanged results. */
    var settingsPasses by mutableIntStateOf(0)
        private set
    /** Counts the first reads of connections; the page reads its settings after each one. */
    var connectReads by mutableIntStateOf(0)
        private set
    private var settingsJob: Job? = null

    /**
     * Reads every readable setting of the connected DAC (read-only). It waits for the connect read, the background slot scan and any
     * other DAC work to finish, and holds the DAC ([busy]) while it reads. The slot the app knows is not touched.
     */
    fun readSettings() {
        if (!resetReplugged) return
        // The Dawn Pro 2 and the Allegro Mini fill their rows from the connect read ([publishFamilySettings]); there is no separate settings pass for them. The Echo-A is a WalkPlay DAC: it has one.
        if (link != Link.CONNECTED || (protocol.isFamily && protocol.echo == null) || protocol.settings.none { it.read != null }) return
        if (settingsJob?.isActive == true) return
        val epoch = connectionEpoch
        settingsJob = scope.launch {
            settingsReading = true
            try {
                var waits = 0
                while ((busy || scanning || following || connecting || openPending) && waits++ < 400) delay(25)
                if (epoch != connectionEpoch || busy || scanning || following || openPending) return@launch
                val d = findDac() ?: return@launch
                if (!permitted(d)) return@launch
                busy = true
                try {
                    val r = client.readSettings(d)
                    if (epoch == connectionEpoch) { readValues = r.associateBy { it.id }; unsureSettings.clear(); settingsRead = true }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    UsbLog.line("settings failed: ${e.message}")
                    if (epoch == connectionEpoch) { readValues = emptyMap(); unsureSettings.clear(); settingsRead = true }
                } finally {
                    busy = false
                }
            } finally {
                settingsReading = false
                // Counted also when the pass returns early (busy, no DAC, no permission): a VOLUME STEPS hold waits for it.
                if (epoch == connectionEpoch) settingsPasses++
            }
        }
    }
    private var writeJob by mutableStateOf<Job?>(null)

    /** A setting write the person asked for that has not run yet: the value, the connection it was asked on, and who is told. */
    private class QueuedSetting(val value: Int, val epoch: Long, val confirmed: Boolean, val onDone: (SettingWriteOutcome?) -> Unit, val onDropped: () -> Unit)

    /**
     * Setting writes waiting for the one in progress, by setting id, oldest first. A tap made while a write ran used to be refused without a word,
     * so the control sprang back and the DAC ended on an earlier choice (owner 16.11.2026, SPACE II; the DAC itself answered writes 100 ms apart, every
     * one VERIFIED). A newer value for a row replaces the one waiting for it, which is never sent and never answered: only the last choice counts.
     */
    private val settingQueue = LinkedHashMap<String, QueuedSetting>()

    /**
     * Rows whose last write got no reply: the SET may have landed while [settingValues] still holds the value from before, so a tap on that value is sent, not
     * taken as already there ([drainSettings]). Emptied by a full read of the settings and when the settings are dropped.
     */
    private val unsureSettings = HashSet<String>()

    /**
     * Sets one setting of the connected DAC and reads it back (the UI send path). Only a setting with [DacSetting.writeEnabled] (proven, or a review build) goes out, and never
     * the preview: otherwise [onDone] gets null at once. Writes run one at a time in the order asked ([settingQueue]); each waits for the connect read, the background slot scan,
     * the follower and any other DAC work and holds the DAC ([busy]) while it writes, so it never runs beside an EQ write or the slot scan. [onDone] gets the outcome (null = not
     * run); a value replaced by a newer one for the same row before its turn gets no answer at all. [onDropped]: the write was never run, because the DAC went away or an
     * earlier write got no reply (as the follower, Contour does not keep asking a silent DAC). A verified value, or the value the DAC read instead, replaces the one in
     * [settingValues]. A verified VOLUME STEPS re-reads the settings (the volume may rescale and the slider top moves).
     */
    fun writeSetting(id: String, value: Int, confirmed: Boolean = false, onDropped: () -> Unit = {}, onDone: (SettingWriteOutcome?) -> Unit) {
        if (verifyingSave || !resetReplugged) return onDone(null)
        val s = pageRows(protocol).firstOrNull { it.id == id }
        if (protocol.fosi != null && s?.reconnectsAfterWrite == true && !confirmed) return onDone(null)
        if (s == null || !s.writeEnabled || dacIsPreview || link != Link.CONNECTED) return onDone(null)
        settingQueue.remove(id)
        settingQueue[id] = QueuedSetting(value, connectionEpoch, confirmed, onDone, onDropped)
        if (writeJob?.isActive != true) {
            val job = scope.launch(start = CoroutineStart.LAZY) { drainSettings() }
            writeJob = job
            job.invokeOnCompletion { if (writeJob === job) writeJob = null }
            job.start()
        }
    }

    /**
     * Runs [settingQueue] to the end, one write after another, [SETTING_QUEUE_GAP_MS] apart; a write that got no reply or could not run drops what waits (silently: its
     * own answer already says why). A write whose connection is gone by its turn, or that waits when the job is cancelled (the DAC went away), is answered null, as a
     * refused write always was ("busy").
     */
    private suspend fun drainSettings() {
        // when the last write that went out ended (uptime ms); 0 = none yet in this run
        var lastWriteEnd = 0L
        try {
            while (true) {
                if (settingQueue.isEmpty()) break
                // Taps used to reach the DAC a finger's time apart; the queue would send them back to back. Several DACs want room between writes (the K13 R2R 300 ms
                // between EQ writes, the RETRO NANO 150 ms, the KA15 went silent after rapid traffic), so queued writes keep at least this gap. The gap comes
                // BEFORE the next write is taken from the queue: a newer tap on the same row made meanwhile still replaces it (only the last choice is sent), and a
                // cancel during the gap finds it still queued and answers it (review 18.11.2026).
                if (lastWriteEnd > 0L) {
                    val wait = SETTING_QUEUE_GAP_MS - (SystemClock.uptimeMillis() - lastWriteEnd)
                    if (wait > 0L) delay(wait)
                }
                val id = settingQueue.keys.firstOrNull() ?: break
                val q = settingQueue.remove(id) ?: break
                if (q.epoch != connectionEpoch) { q.onDone(null); continue }
                // The row was set back to what the DAC holds before its turn came (a drag let go on the old value): nothing to send. Not after a write of
                // this row got no reply: the DAC may hold the other value then ([unsureSettings]).
                if (id !in unsureSettings && settingValues[id]?.value == q.value) { q.onDone(SettingWriteOutcome.Verified); continue }
                var outcome: SettingWriteOutcome? = null
                try {
                    outcome = runSettingWrite(id, q.value, q.epoch, q.confirmed)
                } finally {
                    lastWriteEnd = SystemClock.uptimeMillis()
                    when (outcome) {
                        SettingWriteOutcome.NoReply -> {
                            unsureSettings += id
                            val other = protocol.fosi?.switchesOff(id, q.value)
                            if (other != null) unsureSettings += other
                            // These rows come from the family snapshot. The SET may have landed, including the other half of a DS3 switch.
                            if (q.epoch == connectionEpoch && protocol.isFamily && protocol.echo == null) {
                                readValues = readValues - id
                                if (other != null) readValues = readValues - other
                                if (id == FamilySettings.EQ_SWITCH || id == FamilySettings.UPSAMPLING || id == FamilySettings.PRESET ||
                                    id == FamilySettings.PRE_GAIN || id == FamilySettings.USB_MODE || id == FamilySettings.GAME) snapshot = null
                            }
                        }
                        null -> Unit
                        else -> unsureSettings -= id
                    }
                    if (id == "volume-steps" && outcome != SettingWriteOutcome.Verified) {
                        settingQueue.remove("volume")?.onDropped?.invoke()
                    }
                    q.onDone(outcome)
                }
                if (outcome == null || outcome == SettingWriteOutcome.NoReply) {
                    if (settingQueue.isNotEmpty()) UsbLog.line("settings write: ${settingQueue.size} waiting write(s) dropped after ${if (outcome == null) "a write that could not run" else "no reply"}")
                    dropQueuedSettings(answer = false)
                    break
                }
            }
        } finally {
            dropQueuedSettings(answer = true) // cancelled (the DAC went away): what waits was never sent
        }
    }

    /** Empties [settingQueue]: [answer] true tells each caller null (not run, "busy"), false only reverts its control ([QueuedSetting.onDropped]). */
    private fun dropQueuedSettings(answer: Boolean) {
        val left = settingQueue.values.toList()
        settingQueue.clear()
        left.forEach { if (answer) it.onDone(null) else it.onDropped() }
    }

    /** One setting write of [drainSettings]: null when it could not run (the DAC stayed busy, went away or has no permission). */
    private suspend fun runSettingWrite(id: String, value: Int, epoch: Long, confirmed: Boolean): SettingWriteOutcome? {
        if (id == VolumeTrim.ID) return runTrimWrite(value, epoch)
        val s = protocol.settings.firstOrNull { it.id == id } ?: return null
        // WalkPlay (Micro, TRN, Echo-A, Max, SPACE II) goes through its own session below; the Dawn Pro 2 and the Allegro Mini write by setting id: each id has its own frame and its
        // own read-back, and an id with none is refused there.
        val walkplay = protocol.walkplayProfile != null
        val fosiReconnect = protocol.fosi != null && s.reconnectsAfterWrite
        if (protocol.isFamily && !walkplay && !fosiReconnect) return writeFamilySetting(id, value, epoch, confirmed)
        var waits = 0
        while ((busy || scanning || following || connecting || openPending) && waits++ < 400) delay(25)
        // Not while A/B is on B: the DAC then plays the flat B from RAM, and a setting write that ends with a flash save could store it.
        if (epoch != connectionEpoch || busy || verifyingSave || !resetReplugged || scanning || following || connecting || openPending || abBypassed) return null
        val d = findDac() ?: return null
        if (!permitted(d)) return null
        var outcome: SettingWriteOutcome? = null
        busy = true
        try {
            if (!walkplay && s.reconnectsAfterWrite) {
                // The write makes the DAC leave the bus (JA11 mic): the SET goes out and the session ends with it; the value counts after a read once the DAC is back.
                settingLeaving = true
                val before = dacDetaches
                client.writeSettingThenLeave(d, id, value)
                busy = false
                if (fosiReconnect && id == FamilySettings.USB_MODE && d === simulated) {
                    dacDetaches++
                    client.onDacAttached()
                    connectSimulated(requireNotNull(d.reattach).invoke())
                }
                return awaitSettingAfterReturn(id, value, fosiReconnect, before)
            }
            suspend fun write() = if (walkplay) client.writeWalkPlaySetting(d, id, value) else client.writeSetting(d, id, value)
            outcome = if (s.quietWrite && !reviewSkipQuiet) quietMusic.during(d.usb) { write() } ?: SettingWriteOutcome.NotQuiet else write()
            if (epoch == connectionEpoch) when (val o = outcome) {
                SettingWriteOutcome.Verified -> readValues = readValues + (id to SettingReading(id, value, null))
                is SettingWriteOutcome.Mismatch -> readValues = readValues + (id to SettingReading(id, o.read, null))
                else -> Unit
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            UsbLog.line("settings write failed: ${e.message}")
            outcome = SettingWriteOutcome.NoReply
        } finally {
            busy = false
            settingLeaving = false
        }
        if (outcome == SettingWriteOutcome.Verified && id == "volume-steps") readSettings()
        return outcome
    }
    /**
     * MAX VOLUME (the Protocol Micro's DAC page, owner 25.11.2026): the EQ the DAC holds goes out again under [value] through the ordinary send ([sendWith]: every band, the
     * preamp frame, commit, read-back), so the DAC keeps the new level in flash; [volumeTrims] takes [value] only when that write read back VERIFIED, so the row never shows a
     * level the DAC does not play. What goes out is the library profile ON DAC ([onDacProfile]), else what the DAC read as with the old level taken out ([DacSnapshot.importExact]);
     * a DAC that holds an EQ Contour cannot open exactly is not written (the page asks [trimNeedsSend] first and says so). Null (not run) while A/B is on B, the DAC is busy or gone,
     * or there is nothing to send again.
     */
    private suspend fun runTrimWrite(value: Int, epoch: Long): SettingWriteOutcome? {
        var waits = 0
        while ((busy || scanning || following || connecting || openPending) && waits++ < 400) delay(25)
        if (epoch != connectionEpoch || busy || verifyingSave || scanning || following || connecting || openPending || abBypassed || link != Link.CONNECTED) return null
        val target = protocol
        if (!target.takesVolumeTrim) return null
        val (profile, held) = trimResend() ?: run {
            UsbLog.line("max volume: not sent, the DAC holds an EQ Contour cannot open exactly (or was not read)")
            return null
        }
        val before = volumeTrims.of(target)
        UsbLog.line("max volume: $before -> $value dB, sending ${if (held) "\"${profile.name}\"" else "what the DAC holds"} again under it")
        val slot = if (slotPicker) destinationSlot() else null
        // the DAC may hold the SIMPLIFIED version of that profile: the same one (the record, else a new fit) goes out again under the new level
        val fitted = fitFor(profile, slot)
        if (fitted.refused != null) {
            UsbLog.line("max volume: not sent, ${fitted.refused}")
            return null
        }
        val out = sendWith("max volume") { d -> client.writeProfile(d, fitted.profile, slot, null, trimDb = value) }
        if (out.verified) {
            volumeTrims.set(target, value)
            // The new preamp register may now be shared by several profiles at the floor. Keep the verified profile's link current.
            if (held) snapshot?.let { setLink(it.slot, profile.id, fingerprint(it)) }
            return SettingWriteOutcome.Verified
        }
        // Not proven: what the DAC holds is read under the level the row still shows.
        if (epoch == connectionEpoch) snapshot = snapshot?.copy(trimDb = before)
        return SettingWriteOutcome.NoReply
    }

    /** What MAX VOLUME sends again, and whether it is a library profile: the one ON DAC ([onDacProfile]), else what the DAC read as with the level taken out; null = nothing it can send. */
    private fun trimResend(): Pair<Profile, Boolean>? {
        val s = snapshot ?: return null
        onDacProfile()?.takeIf { holdsProfile(s, it) }?.let { return it to true }
        val eq = (s.importExact() as? DacImport.Ready)?.eq ?: return null
        val read = Profile(id = "max-volume", name = "MAX VOLUME", bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)
        // A read that loads with a band Contour would refuse to send (another tool's write) has nothing MAX VOLUME may send: refused here, before any frame, as HOLD TO SEND refuses it
        return read.takeIf { protocol.walkplay?.plan(it) is io.github.chronosauros.contour.core.DevicePlan.Ready }?.let { it to false }
    }

    /** The DAC was read and holds an EQ Contour cannot open exactly: MAX VOLUME has nothing to send again until a profile is sent (the page says so instead of writing). */
    fun trimNeedsSend(): Boolean = protocol.takesVolumeTrim && snapshot != null && trimResend() == null

    /** A setting write that makes the DAC leave the bus is waiting for it to come back ([DacSetting.reconnectsAfterWrite]); the detach that ends the connection is expected, not a reason to drop the write. */
    @Volatile private var settingLeaving = false

    /**
     * After the SET of a [DacSetting.reconnectsAfterWrite] row: waits for the DAC to leave and come back (it was seen leaving, or [SAVE_NO_DETACH_MS] passed without it leaving, the same rule as a pending SAVE), then reads
     * the settings and compares the row with [value]: Verified, Mismatch (the value read), or NoReply when the DAC did not come back or answer within [VERIFY_TIMEOUT_MS]. The DAC is free ([busy] false) while it waits, so the
     * controller's own reconnect and read go on; the read here waits for them and holds the DAC for its one settings read. The rows read then replace [settingValues].
     */
    private suspend fun awaitSettingAfterReturn(id: String, value: Int, fosi: Boolean, detachesBefore: Int): SettingWriteOutcome {
        var askedPermission = false
        val started = SystemClock.elapsedRealtime()
        UsbLog.line("settings write: waiting for the DAC to come back (up to ${VERIFY_TIMEOUT_MS / 1000} s)")
        try {
            while (true) {
                delay(VERIFY_POLL_MS)
                val waited = SystemClock.elapsedRealtime() - started
                if (waited >= VERIFY_TIMEOUT_MS) return SettingWriteOutcome.NoReply
                val ready = dacDetaches > detachesBefore || waited >= SAVE_NO_DETACH_MS
                val d = findDac() ?: continue
                if (fosi) {
                    // A stale handle can still answer during the reboot. Require the exact returned identity and then 9C.
                    val expectedUac1 = id == FamilySettings.GAME || value == 1
                    if (d.target.fosi?.uac1 != expectedUac1) continue
                    if (d.target != protocol) refresh(read = true)
                    if (link == Link.NEEDS_PERMISSION && !askedPermission) {
                        askedPermission = true
                        requestPermission()
                    }
                }
                if (!ready || link != Link.CONNECTED || busy || scanning || following || connecting || openPending) continue
                if (!permitted(d)) continue
                busy = true
                try {
                    val r = if (fosi) {
                        val epoch = connectionEpoch
                        val back = client.readDevice(d)
                        if (epoch != connectionEpoch || d.target != protocol) continue
                        val state = back.familyState as? FamilyState.Fosi ?: continue
                        snapshot = recordFosiRead(back)
                        state.readings()
                    } else client.readSettings(d)
                    val read = r.firstOrNull { it.id == id }?.value ?: continue
                    readValues = r.associateBy { it.id }; unsureSettings.clear()
                    settingsRead = true
                    UsbLog.line("settings write: read after the return: $id = $read (wrote $value)")
                    return if (read == value) SettingWriteOutcome.Verified else SettingWriteOutcome.Mismatch(read)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    UsbLog.line("settings write: read after the return failed: ${e.message}")
                } finally {
                    busy = false
                }
            }
        } finally {
            settingLeaving = false
        }
    }

    /**
     * One setting of a 1.6 family, by id: the Allegro Mini EQ switch (register 0x24) and Global Gain (0x3B, steps 1-15), the Dawn Pro 2 Global Gain (0x03) and Pre Gain
     * (0x23, tenths of a dB), the DUSK-SP preset (the option index is the preset index; the cable is switched and read back in the same session). Only a row with [DacSetting.writeEnabled] gets here ([writeSetting]); an id that has no frame for this DAC is refused (null). An Allegro
     * write ends at SAVE: the DAC leaves the bus and the value counts only after it is back and a read agrees. A Dawn gain is read back in the same session.
     */
    private suspend fun writeFamilySetting(id: String, value: Int, epoch: Long, confirmed: Boolean): SettingWriteOutcome? {
        val allegro = protocol.ktMicro != null
        val dawn = protocol.moondrop != null && protocol.moondrop?.freedspMini != true // the FreeDSP Mini has no gain write: its rows are read only
        val gen1 = protocol.gen1 != null
        val fosi = protocol.fosi != null
        val op: (suspend (DacHandle) -> WriteResult)? = when {
            gen1 && id == FamilySettings.PRESET -> { d -> client.selectGen1Preset(d, value) }
            // USB mode and game use the reconnect path above.
            fosi && id in setOf(FamilySettings.EQ_SWITCH, FamilySettings.FILTER, FamilySettings.LIGHT, FamilySettings.GAIN, FamilySettings.VOLUME, FamilySettings.UPSAMPLING) -> { d -> client.writeFosiSetting(d, id, value, confirmed) }
            allegro && id == FamilySettings.EQ_SWITCH -> { d -> client.writeEqSwitch(d, value == 1) }
            allegro && id == FamilySettings.GLOBAL_GAIN && protocol.ktMicro?.globalGainUserSteps != null -> { d -> client.writeAllegroGlobalGain(d, value) }
            dawn && id == FamilySettings.GLOBAL_GAIN -> { d -> client.writeDawnGain(d, MoondropCodec.GainRegister.GLOBAL, value / 10.0) }
            dawn && id == FamilySettings.PRE_GAIN -> { d -> client.writeDawnGain(d, MoondropCodec.GainRegister.PRE, value / 10.0) }
            else -> null
        }
        if (op == null) return null
        var outcome: SettingWriteOutcome? = null
        var waits = 0
        while ((busy || scanning || following || connecting || openPending) && waits++ < 400) delay(25)
        if (epoch != connectionEpoch || busy || verifyingSave || scanning || following || connecting || openPending) return null
        val d = findDac() ?: return null
        if (!permitted(d)) return null
        busy = true
        var written: WriteResult? = null
        try {
            written = op(d)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            UsbLog.line("settings write failed: ${e.message}")
            outcome = SettingWriteOutcome.NoReply
        } finally {
            busy = false
        }
        // What the read after the write says for this setting (null = the read does not carry it).
        fun readOf(s: DacSnapshot?): Int? = s?.familyState?.readings()?.firstOrNull { it.id == id }?.value
        written?.pending?.let { save ->
            val v = awaitSave(save)
            val read = readOf(v.readBack)
            outcome = when {
                v.verified -> SettingWriteOutcome.Verified
                read != null -> SettingWriteOutcome.Mismatch(read)
                else -> SettingWriteOutcome.NoReply
            }
            if (v.verified) readValues = readValues + (id to SettingReading(id, value, null))
            UsbLog.line("settings write: ${v.log ?: "VERIFIED"}")
        } ?: written?.let { w ->
            val read = readOf(w.readBack)
            outcome = when {
                w.verified -> SettingWriteOutcome.Verified
                read != null -> SettingWriteOutcome.Mismatch(read)
                else -> SettingWriteOutcome.NoReply
            }
            // Even a mismatch can mean the active EQ changed. Show the actual read, including both halves of a DS3 switch.
            if (epoch == connectionEpoch) w.readBack?.let { snapshot = recordFosiRead(it); publishFamilySettings() }
            UsbLog.line("settings write: ${if (w.verified) "VERIFIED" else w.mismatches.firstOrNull() ?: "NOT VERIFIED"}")
        }
        return outcome
    }
    /** Review hook only (`--es quietskip on|off`): a quiet settings write goes out with no noise and no mute, for measuring what the write does by itself. Never set in a release build. */
    var reviewSkipQuiet = false

    /** The phone has no alarm volume to set ([QuietMusic.alarmVolumeFixed]): a refusal of a quiet write does not ask for it. */
    val alarmVolumeFixed: Boolean get() = quietMusic.alarmVolumeFixed()

    /**
     * The quiet write's sound alone (review builds only, started by `--es quiettest <seconds>`): media muted and the noise on the attached USB DAC for [seconds], with nothing written to the
     * DAC, so `dumpsys media.audio_flinger` can show where the noise goes and at what stream volume. One line in the USB log when it ends or is refused.
     */
    fun quietTest(seconds: Int, level: Float?) {
        val usb = manager?.deviceList?.values?.firstOrNull()
        if (usb == null) { UsbLog.line("quiet test: no USB device"); return }
        scope.launch {
            val done = quietMusic.during(usb, level?.coerceAtMost(-80f)) { delay(seconds.coerceIn(1, 60) * 1000L); true }
            UsbLog.line(if (done == true) "quiet test: noise ran ${seconds.coerceIn(1, 60)} s, nothing written" else "quiet test: refused")
        }
    }

    private var writeTestJob: Job? = null
    /** The last write self-test of this connection as one line (the page shows it in its footer); null = none yet. */
    var writeTestLine by mutableStateOf<String?>(null)
        private set

    /**
     * The write self-test (review builds only, started by `--es writetest <id> [--ei to <v>]`; see [NativeSession.writeTest]): the one write path of this
     * build that is not the UI, run by hand on a DAC that is attached. Reads the setting, writes a target value, reads it back, writes the original
     * back and reads it back; every TX and RX and the result line go to the USB log and to `<external files>/probe/writetest-<id>.txt`. Like the
     * probe it waits for work in progress and holds the DAC ([busy]). A refusal (a setting that is not in the model's list, USB AUDIO) is one line.
     */
    fun writeTest(id: String, to: Int?) {
        val safe = ProbePlan.safeLabel(id)
        val file = runCatching { java.io.File(context.getExternalFilesDir(null), "probe").also { it.mkdirs() }.resolve("writetest-$safe.txt") }.getOrNull()
        val sink: (String) -> Unit = { line -> UsbLog.line(line); runCatching { file?.appendText(line + '\u000A') } }
        if (writeTestJob?.isActive == true) return sink("WRITETEST $safe busy: a self-test is already running")
        writeTestJob = scope.launch {
            val d = findDac()
            if (d == null) return@launch sink("WRITETEST $safe no DAC attached")
            if (!permitted(d)) return@launch sink("WRITETEST $safe no USB permission for the DAC")
            var waits = 0
            while ((busy || scanning || following || connecting || openPending) && waits++ < 400) delay(25)
            if (busy || verifyingSave || !resetReplugged || scanning || following || connecting || openPending) return@launch sink("WRITETEST $safe busy: Contour is still working on the DAC")
            busy = true
            var done = false
            try {
                val r = client.writeTest(d, id, to, sink)
                writeTestLine = r.line().uppercase()
                done = true
            } catch (e: IllegalArgumentException) {
                sink("WRITETEST $safe refused: ${e.message}")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                sink("WRITETEST $safe failed ${e.message}")
            } finally {
                busy = false
            }
            if (done) readSettings() // the page shows what the DAC says now
        }
    }
    private var probeJob: Job? = null

    /**
     * The DAC probe (review builds only, started by `--es probe <label>`; see [DacClient.probe]): one pass on the attached DAC, reads only.
     * It does not read the DAC for the app, scan slots or change the link; it waits for work in progress, holds the DAC ([busy]) while it
     * runs and writes its lines to the USB log and to `<external files>/probe/<label>.txt`. No DAC or no permission is one line and nothing else.
     */
    fun probe(label: String) {
        val safe = ProbePlan.safeLabel(label)
        val file = runCatching { java.io.File(context.getExternalFilesDir(null), "probe").also { it.mkdirs() }.resolve("$safe.txt") }.getOrNull()
        val sink: (String) -> Unit = { line -> UsbLog.line(line); runCatching { file?.appendText(line + '\u000A') } }
        if (simulated != null) return sink("PROBE $safe skipped: a simulated DAC has no USB to read")
        if (probeJob?.isActive == true) return sink("PROBE $safe busy: a probe is already running")
        probeJob = scope.launch {
            val d = findDac()
            if (d == null) return@launch sink("PROBE $safe no DAC attached")
            if (!permitted(d)) return@launch sink("PROBE $safe no USB permission for the DAC")
            var waits = 0
            while ((busy || scanning || following || connecting || openPending) && waits++ < 400) delay(25)
            if (busy || scanning || following || connecting || openPending) return@launch sink("PROBE $safe busy: Contour is still working on the DAC")
            busy = true
            try {
                client.probe(d, safe, sink)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                sink("PROBE $safe failed ${e.message}")
            } finally {
                busy = false
            }
        }
    }
    private fun dropSettings() {
        settingsJob?.cancel()
        if (pending == null && !settingLeaving) writeJob?.cancel() // an Allegro write, or a JA11 mic write, waits for its DAC to come back: the detach that ends the connection is expected
        writeTestLine = null
        readValues = emptyMap(); unsureSettings.clear()
        settingsRead = false
        settingsReading = false
    }

    /** A supported DAC is plugged in and one tap connects it: NO DAC is shown only when nothing connectable is attached (owner, 14.10.2026). */
    val tapToConnect: Boolean get() = link == Link.NEEDS_PERMISSION
    var snapshot by mutableStateOf<DacSnapshot?>(null)
        private set
    var lastWrite by mutableStateOf<WriteResult?>(null)
        private set
    var error by mutableStateOf<UiText?>(null)
        private set

    /**
     * A send that ended before the DAC confirmed it (unplugged mid-send, a timeout, a lost session): the DAC may hold a partial EQ. Unlike [error] it is shown whatever the link is (the DAC is gone
     * when it happens) and it stays until a send is verified, the user dismisses it ([dismissInterruptedSend]) or another DAC model replaces the DAC. The fresh read after the DAC is back does
     * not clear it: it changes the text ([interruptedReadAgain]) so the user compares what the DAC now holds with what was meant to be sent.
     */
    var interruptedSend by mutableStateOf<UiText?>(null)
        private set
    /** The DAC has been read again since the interrupted send. */
    var interruptedReadAgain by mutableStateOf(false)
        private set
    fun dismissInterruptedSend() { interruptedSend = null; interruptedReadAgain = false }
    private fun markInterrupted(reason: UiText, log: String) {
        interruptedSend = reason
        interruptedReadAgain = false
        UsbLog.line("send interrupted: $log")
    }

    /** snapshot remains the A reference during B; it must not be replaced by a bypass read. */
    var abBypassed by mutableStateOf(false)
        private set
    private var abReference: DacSnapshot? = null
    /** Read-only outside: a screen or the sender captures it when a gesture starts and refuses the send if the DAC changed since. */
    @Volatile internal var connectionEpoch = 0L
        private set

    /** The slot tapped in Tune. Only user slots can be send destinations. */
    var selectedSlot by mutableStateOf<Int?>(null)
        private set
    val slotNames: Boolean get() = protocol.fosi != null || protocol.fiio?.userSlotNames == true
    val slotPicker: Boolean get() = !protocol.usbWritesOff && (protocol.fosi != null || protocol.fiio?.let { it.userSlotNames || it.userSlotPicker } == true)
    val pickerSlots: List<Int> get() = protocol.fosi?.pickerSlots(isSimulated) ?: protocol.fiio?.userSlots?.sorted().orEmpty()
    fun canRenameSlot(slot: Int): Boolean = protocol.fiio?.let { it.userSlotNames && slot in it.userSlots } == true

    /** Read, write and persistence of this DAC were confirmed on real hardware (FiioConfig.hardwareVerified). */
    val hardwareVerified: Boolean get() = protocol.fiio?.hardwareVerified == true
    /** The pill follows the tap, including a read-only DS3 preset. */
    val chosenSlot: Int? get() = if (!slotPicker) null else selectedSlot ?: playingSlot
    fun destinationSlot(): Int? {
        protocol.fosi?.let { model -> return chosenSlot?.takeIf { it in model.userSlots } }
        return if (!slotPicker) protocol.destinationSlot else chosenSlot ?: protocol.destinationSlot
    }
    /** The chosen slot is the one playing: only then does the read state say what that slot holds (ON DAC). */
    val destinationActive: Boolean get() = !slotPicker || (chosenSlot != null && snapshot?.slot == chosenSlot)

    /**
     * What each USER slot held when Contour last read or wrote it, kept on the phone per DAC model: its registers and,
     * where the DAC stores no names (K13 R2R: FiiO's own app has none there, 14.10.2026), the name of the profile the last
     * verified HOLD TO SEND put there. A later read of that slot with other registers replaces the record and drops the
     * name (the FiiO app or the DAC's buttons changed the slot). Only the slot playing can be read without switching, so
     * the other slots are as last seen.
     */
    data class SlotRecord(val name: String?, val raw: FiioSnapshot)
    var slotRecords by mutableStateOf<Map<Int, SlotRecord>>(emptyMap())
        private set
    // A DS3 tap always reads the slot. Only the name and its register comparison survive a disconnect.
    private var fosiRecords by mutableStateOf<Map<Int, FamilyState.Fosi>>(emptyMap())
    private val recordPrefs = context.getSharedPreferences("slot_records", Context.MODE_PRIVATE)
    private fun recordKey(slot: Int) = "$recordScope${protocol.caps.name}:$slot"
    private fun encode(r: FiioSnapshot) = "${r.preampTenths}|" + r.bands.sortedBy { it.index }
        .joinToString(";") { "${it.frequencyHz},${it.gainTenths},${it.qHundredths},${it.typeCode}" }
    private fun decode(f: FiioConfig, slot: Int, text: String): FiioSnapshot? = runCatching {
        val (preamp, bands) = text.split('|', limit = 2)
        val regs = bands.split(';').mapIndexed { i, b -> b.split(',').map(String::toInt).let { FiioRegisters(i, it[0], it[1], it[2], it[3]) } }
        FiioSnapshot(f.productName, slot, regs.size, preamp.toInt(), regs)
    }.getOrNull()
    private fun loadRecords() {
        val f = protocol.fiio
        slotRecords = if (f == null || !slotPicker) emptyMap() else f.userSlots.mapNotNull { slot ->
            recordPrefs.getString(recordKey(slot), null)?.let { v ->
                decode(f, slot, v.substringAfter('\n'))?.let { slot to SlotRecord(v.substringBefore('\n').ifEmpty { null }, it) }
            }
        }.toMap()
    }
    /** The latest FiiO read, slot tap or send read-back. Only a verified send supplies [sentName]. */
    private fun recordSlot(sentName: String? = null, from: DacSnapshot? = snapshot) {
        val state = from?.nativeState as? NativeState.Fiio ?: return
        val f = protocol.fiio ?: return
        if (!slotPicker || state.slot !in f.userSlots) return
        val old = slotRecords[state.slot]
        val same = old != null && runCatching { state.codec.matches(old.raw, state.raw) }.getOrDefault(false)
        val name = if (slotNames) null else sentName ?: old?.name?.takeIf { same }
        recordPrefs.edit().putString(recordKey(state.slot), "${name.orEmpty()}\n${encode(state.raw)}").apply()
        loadRecords()
    }
    /** A switch or write was not confirmed: the next tap reads the slot. */
    private fun dropRecord(slot: Int) = dropRecord(recordKey(slot))
    private fun dropRecord(key: String) {
        recordPrefs.edit().remove(key).apply()
        loadRecords()
    }
    /** The read state with USER [slot] as the slot playing and its record as the registers (the DAC was switched to it, nothing read). */
    private fun stateFromRecord(slot: Int): DacSnapshot? {
        val s = snapshot ?: return null
        val state = s.nativeState as? NativeState.Fiio ?: return null
        val r = slotRecords[slot] ?: return null
        return s.copy(slot = slot, nativeState = state.copy(raw = r.raw.copy(activeSlot = slot)))
    }
    /** The chosen DS3 user slot can share its curve with other slots or library profiles. */
    val fosiUserSlotName: String? get() = if (protocol.fosi == null) null else destinationSlot()?.let(::slotName)

    /** DS3 picker labels, FiiO stored names or the profile Contour last sent on the K13 R2R. */
    fun slotName(slot: Int): String? {
        val s = snapshot
        protocol.fosi?.let { model ->
            return (s?.familyState as? FamilyState.Fosi)?.slotName(slot) ?: model.slotName(slot)
        }
        return if (slotNames) (s?.nativeState as? NativeState.Fiio)?.names?.get(slot)?.takeIf { it.isNotBlank() }
            else slotRecords[slot]?.name
    }
    val playingSlot: Int? get() = snapshot?.slot?.takeIf { s ->
        protocol.fosi?.let { s in it.pickerSlots(isSimulated) } ?: (protocol.fiio?.userSlots?.contains(s) == true)
    }
    /** Does USER [slot] hold [profile]? Its last read or written registers decide; without a record, its name. */
    fun holds(slot: Int, profile: Profile): Boolean = holdsPlain(slot, simplifiedOf(slot, profile) ?: profile)
    private fun holdsPlain(slot: Int, profile: Profile): Boolean {
        (snapshot?.familyState as? FamilyState.Fosi)?.let { current ->
            if (slot == current.slot) return current.matches(profile)
            return fosiRecords[slot]?.holds(profile) == true
        }
        val f = protocol.fiio ?: return false
        if (!slotPicker || slot !in f.userSlots) return false
        slotRecords[slot]?.let { r ->
            // The EQ page asks this for every USER slot on each step of a drag (ten on the K13 R2R). The registers a profile compiles to are the same for
            // every slot but for the slot number in them ([FiioCodec.planOnExplicitSend]), so the profile is compiled once and the number put in per slot:
            // a full send plan per slot per step was the largest cost of a drag on these DACs.
            val k = compiledForHolds?.takeIf { it.profile === profile && it.config === f } ?: FiioCodec(f).let { c ->
                CompiledForHolds(profile, f, c, runCatching {
                    c.planOnExplicitSend(profile.copy(bands = c.padToDeviceCount(profile.bands), preampDb = profile.effectivePreampDb(f.shelfForm)), f.userSlots.min(), true).expected
                }.getOrNull())
            }.also { compiledForHolds = it }
            val expected = k.expected ?: return false
            return runCatching { k.codec.matches(expected.copy(activeSlot = slot), r.raw) }.getOrDefault(false)
        }
        val name = slotName(slot) ?: return false
        return if (slotNames) FiioCodec.nameFitsSlot(profile.name) && name == FiioCodec.slotName(profile.name, f.nameLength) else name == profile.name
    }
    /** What [holds] compiled last: for this profile object on this DAC model, the registers of a send to the first USER slot (null = the profile does not compile). */
    private class CompiledForHolds(val profile: Profile, val config: FiioConfig, val codec: FiioCodec, val expected: FiioSnapshot?)
    private var compiledForHolds: CompiledForHolds? = null

    /**
     * Per DAC model and slot: the library profile last opened from, or verified-sent to, that slot, with the slot's registers
     * ([SlotContent.fingerprint]) at that moment. The link is used only while the slot still reads the same (the FiiO app or the
     * DAC's buttons may have changed it) and the profile still exists. Without a slot picker the slot is the DAC's own.
     */
    private fun linkKey(slot: Int) = "link:$recordScope${protocol.caps.name}:$slot"
    fun linkOf(slot: Int): Pair<String, String>? = recordPrefs.getString(linkKey(slot), null)
        ?.split('\n', limit = 2)?.takeIf { it.size == 2 }?.let { it[0] to it[1] }
    fun setLink(slot: Int, profileId: String, fingerprint: String) { recordPrefs.edit().putString(linkKey(slot), "$profileId\n$fingerprint").apply() }
    fun dropLink(slot: Int) { recordPrefs.edit().remove(linkKey(slot)).apply() }

    // ---- EQ simplified: which original the DAC holds in its simplified version ------------------------------------------------------------------------------------------
    /**
     * Per DAC model and slot: the content key ([DeviceFit.contentKey]) of the profile whose SIMPLIFIED version was last verified-sent there, and that version (JSON). The DAC then holds a
     * profile with fewer bands than the library one: ON DAC, MAX VOLUME and the next send use this record instead of fitting again. One record per DAC model and slot, replaced by the next
     * verified send and removed by one that is not simplified. [simplifiedRecords] counts the changes (the ON DAC caches follow it).
     */
    var simplifiedRecords by mutableIntStateOf(0)
        private set
    private fun simplifiedKey(slot: Int) = "simplified:$recordScope${protocol.caps.name}:$slot"
    /**
     * The slot a record is kept under. A DAC with a slot picker has one record per USER slot: the slot of the read [s], else the one a send goes to. Every other DAC has ONE record: what
     * its read calls a slot is a preset or bank number that moves under a send (the DUSK-SP is on preset 1 before a send and on its Custom EQ, preset 0, after it), so it cannot name the record - and the record has to be
     * written before the send's read-back is published, when only the destination is known ([send]).
     */
    private fun simplifiedSlot(s: DacSnapshot?): Int =
        if (!slotPicker) 0 else (s?.nativeState as? NativeState.Fiio)?.slot ?: s?.slot ?: destinationSlot() ?: 0

    /** The simplified version of [p] stored under [slot], or null when the record is not of this content ([DeviceFit.contentKey]). */
    @Synchronized
    private fun simplifiedOf(slot: Int, p: Profile): Profile? {
        val key = simplifiedKey(if (slotPicker) slot else 0)
        val v = recordPrefs.getString(key, null) ?: return null
        if (v.substringBefore('\n') != DeviceFit.contentKey(p)) return null
        // the same object while the record is the same: the FiiO slot check ([holds]) compiles a profile once per object
        simplifiedDecoded[key]?.takeIf { it.first == v }?.let { return it.second }
        val decoded = runCatching { Json.decodeFromString(Profile.serializer(), v.substringAfter('\n')) }.getOrNull() ?: return null
        simplifiedDecoded[key] = v to decoded
        return decoded
    }
    private val simplifiedDecoded = HashMap<String, Pair<String, Profile>>()

    /** The DAC read as [s] holds [p]: its registers are [p]'s, or those of the simplified version of [p] sent earlier. */
    fun holdsProfile(s: DacSnapshot, p: Profile): Boolean =
        s.matches(p) || simplifiedOf(simplifiedSlot(s), p)?.let { s.matches(it) } == true

    /**
     * What the DAC read as [s] plays instead of [p] (EQ simplified): the stored simplified version, when [s] holds that version and not [p] as it is; null otherwise. [p] is the profile as the ON DAC check
     * matched it (the saved version in the library, the working copy on Tune). [DeviceFit.simplification] says whether it differs from [p] at all (a send of the enabled bands only leaves a record too).
     */
    fun simplifiedHeld(s: DacSnapshot, p: Profile): Profile? {
        val v = simplifiedOf(simplifiedSlot(s), p) ?: return null
        return v.takeIf { !s.matches(p) && s.matches(it) }
    }

    /** [simplifiedHeld] for USER [slot] of a DAC with a slot picker, from the slot's record ([holds]). */
    fun simplifiedInSlot(slot: Int, p: Profile): Profile? {
        val v = simplifiedOf(slot, p) ?: return null
        return v.takeIf { !holdsPlain(slot, p) && holdsPlain(slot, it) }
    }

    /** What a send of [p] writes, and why not when [refused]. */
    private class Fitted(val profile: Profile, val out: DeviceFit.Out?, val reusedSimplification: Boolean, val refused: String? = null) {
        val simplified: Boolean get() = out is DeviceFit.Out.Simplified || reusedSimplification
        val changed: Boolean get() = out !is DeviceFit.Out.AsIs
    }

    /**
     * The profile to write for [p] to [slot] (null: the DAC's own): the stored simplified version when the DAC's planner refuses [p] and the record is of this content (the same
     * version again, no new fit), else [DeviceFit.forSend]. Runs the fit on a worker thread.
     */
    private suspend fun fitFor(p: Profile, slot: Int?): Fitted = withContext(Dispatchers.Default) {
        val target = protocol
        val stored = simplifiedOf(slot ?: simplifiedSlot(null), p)?.let { p.copy(bands = it.bands) }
        if (stored != null && target.issues(p).isNotEmpty() && target.issues(stored).isEmpty()) {
            // Removing disabled bands leaves the enabled sound unchanged.
            return@withContext Fitted(stored, null, DeviceFit.contentKey(stored) != DeviceFit.contentKey(p))
        }
        val t0 = SystemClock.elapsedRealtime()
        when (val out = DeviceFit.forSend(target, p)) {
            is DeviceFit.Out.Refused -> Fitted(p, out, false, out.issues.joinToString("; "))
            is DeviceFit.Out.Simplified -> {
                UsbLog.line("EQ simplified ${out.from} -> ${out.to} bands for ${target.caps.name}: max ${"%.2f".format(java.util.Locale.ROOT, out.maxErrorDb)} dB, rms ${"%.2f".format(java.util.Locale.ROOT, out.rmsErrorDb)} dB, ${SystemClock.elapsedRealtime() - t0} ms")
                Fitted(out.profile, out, false)
            }
            else -> Fitted(out.profile, out, false)
        }
    }

    /**
     * The record of a send of [original] as [fitted] is written BEFORE the write: the read-back of a verified send is published to the screens as soon as it is read (the DUSK-SP's preset change opens
     * what the cable plays in the editor), and they look the record up then. A send that does not verify puts [prior] back ([endSimplified]). Returns the key and the value it replaced.
     */
    private fun beginSimplified(original: Profile, fitted: Fitted): Pair<String, String?> {
        val key = simplifiedKey(simplifiedSlot(null))
        val prior = recordPrefs.getString(key, null)
        if (fitted.changed) {
            recordPrefs.edit().putString(key, DeviceFit.contentKey(original) + "\n" + Json.encodeToString(Profile.serializer(), fitted.profile)).apply()
            simplifiedRecords++
        }
        return key to prior
    }

    /** After the write ([DeviceFit.recordAfterSend]): the record stays after a verified send and after one that is not confirmed yet (SAVE sent, the DAC read back later); it is put back only when nothing landed. */
    private fun endSimplified(original: Profile, fitted: Fitted, begun: Pair<String, String?>, outcome: SendOutcome?) {
        val (key, prior) = begun
        val verified = outcome?.verified == true
        val action = DeviceFit.recordAfterSend(fitted.changed, verified, outcome?.notConfirmed == true)
        if (verified && fitted.reusedSimplification) UsbLog.line("EQ simplified (reused) ${original.bands.count { it.enabled }} -> ${fitted.profile.bands.size} bands for ${protocol.caps.name}")
        when (action) {
            DeviceFit.RecordAfter.KEEP, DeviceFit.RecordAfter.NONE -> return
            DeviceFit.RecordAfter.FORGET -> recordPrefs.edit().remove(key).apply()
            DeviceFit.RecordAfter.RESTORE -> recordPrefs.edit().also { if (prior != null) it.putString(key, prior) else it.remove(key) }.apply()
        }
        simplifiedRecords++
    }

    /**
     * What a DAC slot holds, as the editor opens it ([DacEditor]): [slot] (null for a stock preset or a SnowSky slot not known yet),
     * its registers as a [fingerprint], the slot's [name] and [label], [holds] = the profile compiles to exactly these registers,
     * [sameName] = the profile is named like the slot, [unknownUser] = a SnowSky USER slot whose number the read did not give.
     */
    class SlotContent(val slot: Int?, val fingerprint: String, val name: String?, val label: String?,
        val holds: (Profile) -> Boolean, val sameName: (Profile) -> Boolean, val unknownUser: Boolean = false)

    private fun fingerprint(s: DacSnapshot): String = s.familyState?.describe() ?: (s.nativeState as? NativeState.Fiio)?.let { encode(it.raw) }
        ?: (s.bands.joinToString(";") { it.registers.toString() } + "|" + s.preampDb)
    /** The registers [raw] equal what [profile] compiles to; the slot number is left out (a stock preset or an unknown SnowSky slot has none to compile for). */
    private fun rawHolds(c: FiioCodec, raw: FiioSnapshot, profile: Profile, slot: Int?): Boolean =
        rawHoldsPlain(c, raw, (if (slot != null) simplifiedOf(slot, profile) else null) ?: profile)
    private fun rawHoldsPlain(c: FiioCodec, raw: FiioSnapshot, profile: Profile): Boolean = runCatching {
        val ref = c.config.userSlots.min()
        c.matches(c.planOnExplicitSend(profile.copy(bands = c.padToDeviceCount(profile.bands), preampDb = profile.effectivePreampDb(c.config.shelfForm)), ref, true).expected, raw.copy(activeSlot = ref))
    }.getOrDefault(false)
    private fun sameName(f: FiioConfig, name: String?): (Profile) -> Boolean = { p ->
        name != null && (if (f.userSlotNames) FiioCodec.nameFitsSlot(p.name) && FiioCodec.slotName(p.name, f.nameLength) == name else p.name == name)
    }
    private fun nameOf(slot: Int, names: Map<Int, String>): String? =
        if (slotNames) names[slot]?.takeIf { it.isNotBlank() } else slotRecords[slot]?.name

    /** The content of the slot [s] was read from (the DAC's own slot where there are no slots). */
    fun contentOf(s: DacSnapshot): SlotContent? {
        (s.familyState as? FamilyState.Fosi)?.let { return fosiContent(it) }
        // Other 1.6 families have no slots to link: what the DAC holds opens in the editor only when it is Contour's own bank (the Dawn on another EQ index and the Echo-A are only shown).
        s.familyState?.let { fs -> return if (!fs.importable) null else SlotContent(null, fs.describe(), null, null, { p -> fs.holds(p) || simplifiedOf(simplifiedSlot(s), p)?.let { fs.holds(it) } == true }, { false }) }
        val state = s.nativeState as? NativeState.Fiio
            ?: return SlotContent(s.slot, fingerprint(s), null, null, { p -> holdsProfile(s, p) }, { false })
        val f = protocol.fiio ?: return null
        val slot = state.slot.takeIf { it in f.userSlots }
        val name = slot?.let { nameOf(it, state.names) }
        return SlotContent(slot, fingerprint(s), name, slot?.let { f.slotLabels[it] }, { p -> rawHolds(state.codec, state.raw, p, slot) }, sameName(f, name),
            unknownUser = slot == null && FiioMelodyExchange.appliesTo(f) && state.slot in 7..9)
    }
    private fun fosiContent(state: FamilyState.Fosi): SlotContent? {
        if (!state.importable) return null
        val slot = state.slot
        val name = state.slotName(slot)
        return SlotContent(slot, state.fingerprint, name, state.model.slotName(slot),
            { p -> state.holds(p) || simplifiedOf(slot, p)?.let(state::holds) == true }, { it.name == name })
    }

    /** The content of USER [slot] as Contour last read or wrote it (null without a record). */
    fun contentOfRecord(slot: Int): SlotContent? {
        // Presets always open the read curve, even if a library copy has since been edited.
        protocol.fosi?.let { return fosiRecords[slot]?.takeIf { it.onUserSlot }?.let(::fosiContent) }
        val f = protocol.fiio ?: return null
        val r = slotRecords[slot] ?: return null
        val c = FiioCodec(f)
        val name = slotName(slot)
        return SlotContent(slot, encode(r.raw), name, f.slotLabels[slot], { p -> rawHolds(c, r.raw, p, slot) }, sameName(f, name))
    }
    /**
     * A SnowSky read right after plug-in does not say which USER slot plays (it reports 7..9). When exactly one slot's record holds
     * the registers just read, that slot plays: the read state takes its number. Returns it, or null.
     */
    private fun identifyPlayingSlot(): Int? {
        val s = snapshot ?: return null
        val state = s.nativeState as? NativeState.Fiio ?: return null
        val f = protocol.fiio ?: return null
        if (!FiioMelodyExchange.appliesTo(f) || state.slot !in 7..9) return null
        val ref = f.userSlots.min()
        val slot = slotRecords.filter { (_, r) ->
            runCatching { state.codec.matches(r.raw.copy(activeSlot = ref), state.raw.copy(activeSlot = ref)) }.getOrDefault(false)
        }.keys.singleOrNull() ?: return null
        snapshot = s.copy(slot = slot, nativeState = state.copy(raw = state.raw.copy(activeSlot = slot)))
        return slot
    }

    /** An unresolved SnowSky USER number (7..9) is not a writable slot. Compare the registers on a common USER number
     * as in [identifyPlayingSlot], and leave the slot out of the watch report. The live snapshot stays unchanged. */
    private fun watchSnapshot(s: DacSnapshot): DacSnapshot {
        val state = s.nativeState as? NativeState.Fiio ?: return s
        val f = state.codec.config
        if (state.slot !in 7..9 || state.slot in f.userSlots || !FiioMelodyExchange.appliesTo(f)) return s
        return s.copy(slot = -1, nativeState = state.copy(raw = state.raw.copy(activeSlot = f.userSlots.min())))
    }

    /** Long press on a named user slot. Show what the DAC read back, including a mismatch. */
    fun renameSlot(slot: Int, name: String) {
        if (!canRenameSlot(slot)) return
        launchOp("rename", R.string.error_rename_failed, keepSnapshot = true) { d ->
            val t0 = SystemClock.elapsedRealtime()
            renaming = true
            beginTransfer(Kind.RENAME)
            try {
                if (d.target.fiio == null) return@launchOp
                val read = client.renameSlot(d, slot, name)
                val s = snapshot; val state = s?.nativeState as? NativeState.Fiio
                if (s != null && state != null) snapshot = s.copy(nativeState = state.copy(names = state.names + (slot to read)))
                if (read != name) throw IOException("name reads back as $read")
            } finally {
                renaming = false
                endTransfer(Kind.RENAME, SystemClock.elapsedRealtime() - t0)
            }
        }
    }

    /** KA15 operations: throws once the attachment the operation started on is gone (detach, other DAC). */
    private fun sessionGuard(d: DacHandle): () -> Unit {
        val epoch = connectionEpoch
        val id = d.usb?.deviceId
        return {
            // a simulated DAC is never unplugged: only a new connection ends its session
            if (epoch != connectionEpoch || (id != null && manager.deviceList.values.none { it.deviceId == id }) || !permitted(d))
                throw IOException("DAC SESSION CHANGED; reconnect and retry")
        }
    }

    /** Why [profile] cannot be sent to the DAC now; empty = HOLD TO SEND may write. */
    fun sendIssues(profile: Profile): List<String> {
        // [DeviceFit.block]: the band count is no reason while the profile can be simplified; what the planners say about the simplified profile is checked when it is sent
        val block = DeviceFit.block(protocol, profile)
        val issues = block.issues
        if (issues.isNotEmpty() || !protocol.native) return issues
        // The 1.6 families: the profile fits their catalog; HOLD TO SEND also needs a successful read (and a read-only Echo-A never sends).
        if (protocol.isFamily) return FamilyDevices.stateIssues(protocol, snapshot?.familyState)
        val state = snapshot?.nativeState as? NativeState.Fiio ?: return listOf("Read the DAC first")
        if (block.simplifies) return emptyList() // the codec plans the simplified profile at the send
        return runCatching {
            state.codec.planOnExplicitSend(profile.copy(bands = state.codec.padToDeviceCount(profile.bands), preampDb = profile.effectivePreampDb(state.codec.config.shelfForm)), destinationSlot()!!, true)
        }.exceptionOrNull()?.let { listOf(it.message ?: "Unrepresentable EQ") }.orEmpty()
    }

    private var loggedBlock: String? = null
    /** The full issue list that blocks HOLD TO SEND, once per distinct block, in the USB log (logcat tag [UsbLog.TAG]). An empty list re-arms it. */
    fun logSendBlock(issues: List<String>) {
        val text = issues.joinToString(" | ").takeIf { it.isNotEmpty() }
        if (text == loggedBlock) return
        loggedBlock = text
        if (text != null) UsbLog.line("SEND BLOCKED (${issues.size}): $text")
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (simulated != null) return // review builds: a simulated DAC is on, the real bus is left alone
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    UsbLog.line("permission ${if (granted) "granted" else "denied"}")
                    refresh(read = granted)
                    if (granted) rereadSoon()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    // The app may be open while the system dialog is dismissed or handled elsewhere: TAP TO CONNECT.
                    if (!isDac(intent)) return
                    dacAttaches++
                    client.onDacAttached()
                    UsbLog.line("attached (broadcast)")
                    refresh(read = true)
                    rereadSoon()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    AirLinkFallback.clear(usbDevice(intent)) // a FiiO Air Link that was left to the report path is a record again at its next attach
                    if (!isDac(intent)) return
                    dacDetaches++
                    UsbLog.line("detached")
                    usbDevice(intent)?.let { TestWatch.onDetached(context, it.vendorId, it.productId, it.productName) }
                    watchPermissionAsked = false
                    pending?.detached = true
                    connectionEpoch++
                    cancelFactoryReset()
                    abBypassed = false
                    abReference = null
                    snapshot = null
                    // A KA15 can report a detach right after the connect read while it stays plugged in, with no attach after it
                    // (Pixel, 14.10.2026): read again when the DAC is still there; a real unplug finds none and reads nothing.
                    refresh(read = true)
                }
            }
        }
    }

    // ---- the DAC comes back: a fresh read, asked again when it did not take -------------------------------------------------------------------------
    // Plugging the DAC in already reads it ([refresh]), but that read is dropped while the controller is busy or the background scan runs, and it fails when another Contour (the
    // stable app) wins the HID interface at the same moment (runs 2026-10-22-snowsky-melody-01-phone, 2026-10-23-snowsky-tiny-a-02-phone: nobody asked again). So after an attach
    // (or the USB permission) the read is repeated, a few times, while the DAC is there and still not read; the first success ends it.

    private var rereadJob: Job? = null
    private fun rereadSoon() {
        rereadJob?.cancel()
        rereadJob = scope.launch {
            val epoch = connectionEpoch
            repeat(REREAD_ATTEMPTS) { n ->
                delay(if (n == 0) REREAD_FIRST_MS else REREAD_GAP_MS)
                val d = findDac() ?: return@launch // gone again: the next attach asks again
                if (!permitted(d) || abBypassed) return@launch // the permission result asks
                var waited = 0
                while ((busy || scanning) && waited < REREAD_BUSY_MAX_MS) { delay(200); waited += 200 }
                if (snapshot != null) { if (interruptedSend != null) interruptedReadAgain = true; return@launch }
                UsbLog.line("read again (attempt ${n + 1} of $REREAD_ATTEMPTS)")
                refresh(read = true)
                delay(REREAD_ANSWER_MS)
                if (snapshot != null) { if (interruptedSend != null) interruptedReadAgain = true; return@launch }
            }
        }
    }

    private fun usbDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)

    private fun isDac(intent: Intent): Boolean = usbDevice(intent)?.let { DeviceIdentity.target(it) } != null

    fun start() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        bluetooth.start()
    }

    fun stop() {
        runCatching { context.unregisterReceiver(receiver) }
        bluetooth.stop()
        client.shutdown()
    }

    /** The identity TestWatch keeps [target] under, or null when it is not under test; a known DAC under test gets its record here too (first read, or its first send when the review hook armed it late). */
    private fun watchedId(target: DeviceTarget, usb: UsbDevice?): TestWatch.Id? = TestWatch.idOf(target, usb)?.also { who ->
        if (!target.isTest) TestWatch.onSeen(context, who) { usb?.let { reportPayloadOf(it) } }
    }

    /** The report of a known DAC under test, as REPORT THIS DAC would make it from its USB identity (no chip check, no write test); null when it cannot be made. */
    private fun reportPayloadOf(usb: UsbDevice): String? =
        runCatching { UnknownDac.of(usb, includeSupported = true)?.let { DeviceReport.payloadJson(it, DeviceReport.Env.current(), null, null) } }.getOrNull()

    /** The USB permission was asked for the replug test since the last detach ([refresh]). */
    private var watchPermissionAsked = false

    private fun findDac(): DacHandle? = simulated ?: manager.deviceList.values.firstNotNullOfOrNull { DacHandle.of(it) } ?: bluetooth.handle()

    /** Recomputes the link; when connected and [read], reads the DAC (read-only). */
    fun refresh(read: Boolean) {
        if (simulated == null) AirLinkFallback.prune(manager.deviceList.values) // an Air Link left to the report path that is no longer on the bus (a detach this controller did not hear) is a record again
        val d = findDac()
        val found = d?.target
        if (d?.bluetooth == null) bluetooth.closeNow("the DAC in use is not the Bluetooth one") // USB first: a USB DAC that appears ends the Bluetooth channel
        if (found != null && lastProtocol != null && (found != lastProtocol || (d.bluetooth != null) != viaBluetooth)) {
            // Another DAC model (Micro <-> Max <-> KA15): nothing read, written or switched on the old one carries over.
            UsbLog.line("DAC changed: ${lastProtocol?.caps?.name} -> ${found.caps.name}")
            dismissInterruptedSend()
            connectionEpoch++
            snapshot = null
            lastWrite = null
            error = null
            abBypassed = false
            abReference = null
            selectedSlot = null
            openPending = true
            dropDacWork()
        }
        if (found != null) { lastProtocol = found; viaBluetooth = d.bluetooth != null }
        bluetoothRefused = d?.bluetooth != null && bluetooth.refused
        protocol = found ?: DeviceTarget.MICRO
        loadRecords()
        link = when {
            d == null -> Link.NO_DAC
            !permitted(d) -> Link.NEEDS_PERMISSION
            else -> Link.CONNECTED
        }
        // STOP WAITING closes the sheet's wait only. A later replug must meet the same test as the one in the sheet.
        if (!resetReplugged) {
            if (d == null) replugSawMissing = true
            if (link == Link.CONNECTED && replugSeen()) {
                resetReplugged = true
                error = null
            }
        }
        // The replug test of a DAC under test (TestWatch): a DAC that is not in the USB attach filter (an added one) comes back without the permission, and TAP TO CONNECT sits under the sheet. While the test waits for this
        // DAC the system dialog is asked for here, once per attach ([watchPermissionAsked] is cleared at the detach), so the read and the verdict follow the "allow".
        if (link == Link.NEEDS_PERMISSION && !watchPermissionAsked && d != null && TestWatch.idOf(d.target, d.usb)?.let { TestWatch.awaitsReplug(it) } == true) {
            watchPermissionAsked = true
            UsbLog.line("replug watch: the DAC is back without USB permission, asking for it")
            requestPermission()
        }
        if (link != Link.CONNECTED) {
            connectionEpoch++
            snapshot = null
            abBypassed = false
            abReference = null
            selectedSlot = null
            openPending = true
            dropDacWork()
        }
        if (read && link == Link.CONNECTED && !abBypassed) read()
    }

    /**
     * Tap on NO DAC / the status pill: looks for the DAC again (it may have been plugged in without an attach
     * event reaching the app), then asks for USB permission or reads it. Returns false when there is none.
     */
    fun connect(): Boolean {
        bluetooth.retry() // a Bluetooth channel that failed is tried again by the tap
        refresh(read = true)
        if (link == Link.NEEDS_PERMISSION) requestPermission()
        return link != Link.NO_DAC
    }

    /** The system permission dialog (TAP TO CONNECT). */
    fun requestPermission() {
        val d = findDac() ?: return refresh(false)
        val usbDevice = d.usb
        if (d.bluetooth != null) {
            if (bluetooth.hasPermission()) return refresh(true)
            onBluetoothPermission?.invoke()
            return
        }
        if (usbDevice == null || manager.hasPermission(usbDevice)) return refresh(true)
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        manager.requestPermission(usbDevice, PendingIntent.getBroadcast(context, 0, intent, flags))
    }

    /**
     * Reads what plays now (read-only). The first read of a connection also opens the DAC's content in the editor
     * ([onConnectRead]), identifies a SnowSky slot by its records, and starts the background [startScan].
     */
    fun read() {
        if (abBypassed) return
        val first = openPending
        launchOp("read", R.string.error_read_failed) { d ->
            val t0 = SystemClock.elapsedRealtime()
            if (first) {
                connecting = true
                beginTransfer(Kind.CONNECT_READ)
            }
            try {
                snapshot = try { recordFosiRead(client.readDevice(d)) } catch (e: Exception) {
                    // The FiiO Air Link only: its first read of a connection failed (descriptor rejected, or no answer: an older firmware may have no PEQ). No error; it is not a record until it is detached.
                    if (e is CancellationException || !FiioAirLink.fallsBackToReport(d.target, first) || !leaveAirLinkToReport(d, e)) throw e
                    return@launchOp
                }
                publishFamilySettings()
                resolvePending()
                recordSlot()
                if (first) {
                    openPending = false
                    // The slot playing becomes the chosen one; unknown or not a USER slot = none chosen until a tap.
                    if (identifyPlayingSlot() != null) recordSlot()
                    selectedSlot = playingSlot
                    snapshot?.let { s ->
                        onConnectRead?.invoke(s)
                        // a DAC under test: a known one gets its record at its first read (the report of its USB identity), then the read is compared after an unplug the app saw
                        watchedId(d.target, d.usb)?.let { who -> TestWatch.onConnectRead(context, who, watchSnapshot(s)) }
                    }
                    startScan(d)
                    connectReads++
                }
                dacSlot = playingSlot
            } finally {
                if (first) {
                    connecting = false
                    endTransfer(Kind.CONNECT_READ, SystemClock.elapsedRealtime() - t0)
                }
            }
        }
    }

    /**
     * The FiiO Air Link's first read failed: nothing is shown as an error, the unit is remembered as "not a record" until it is detached ([AirLinkFallback], [DeviceIdentity]), the link goes back to NO DAC and the
     * unknown-device card and report take it ([UnknownDacs] lists the bus again on the change). False for a simulated unit (no USB device): the error shows as for any DAC.
     */
    private fun leaveAirLinkToReport(d: DacHandle, e: Exception): Boolean {
        val usb = d.usb ?: return false
        UsbLog.line("FiiO Air Link: the first read failed (${e.message}); not a record until it is detached, the unknown-device card takes it")
        AirLinkFallback.add(usb)
        error = null
        refresh(read = false)
        return true
    }

    // ---- background scan on connect (SnowSky Melody, Tiny A, K13 R2R) ------------------------------------------------
    // Only the slot playing can be read, so after the connect read the DAC hops through the other USER slots (the same read a
    // tap on an unseen slot does), stores what each holds in [slotRecords] and ends on the slot it started on. Nothing shows in
    // the UI; a tap or HOLD TO SEND stops it after the slot in progress ([switchToSlot], [send]). The KA15 too: the 03.10 HID silence after a preset
    // switch did not come back in a dozen switches on the Pixel (14.10.2026).

    /** The background scan is running: the DAC may be on another slot, so HOLD TO SEND does not say SAFE TO UNPLUG yet. */
    var scanning by mutableStateOf(false)
        private set
    private var scanStop = false
    private var scanJob: Job? = null
    /** Counts scans, so one that was cancelled never resets the flags of the next. */
    private var scanId = 0
    /** The USER slots read in this scan (the slot playing at the start counts as read). */
    private val scanned = HashSet<Int>()
    /** Told with each slot the scan read (the editor runs its lookup on it). */
    var onScanRead: ((DacSnapshot) -> Unit)? = null

    private fun endScan() {
        scanId++
        scanJob?.cancel()
        scanning = false
    }

    private fun startScan(d: DacHandle) {
        val f = protocol.fiio ?: return
        if (!slotPicker) return
        val state = snapshot?.nativeState as? NativeState.Fiio ?: return
        // A stock preset or Close EQ cannot be switched back to: no scan.
        if (state.slot !in f.userSlots && !(FiioMelodyExchange.appliesTo(f) && state.slot in 7..9)) return
        val epoch = connectionEpoch
        val id = ++scanId
        val connectRaw = state.raw
        val start = playingSlot // null = a SnowSky USER slot whose number the read did not give
        // Over Bluetooth (the RETRO NANO, GAIA) a slot is read by its number without selecting it (run 2026-12-11-snowsky-retro-nano-bt-snoop: `04 03 02 <slot> <band>`): the DAC stays on its slot,
        // so there is nothing to switch back and the connect makes no slot switch at all.
        val switches = d.bluetooth == null
        scanned.clear()
        start?.let { scanned += it }
        scanStop = false
        scanning = true
        scanJob = scope.launch {
            var lastRead: Int? = null
            try {
                UsbLog.line("scan: start")
                while (!scanStop && epoch == connectionEpoch) {
                    val next = f.userSlots.sorted().firstOrNull { it !in scanned } ?: break
                    val t0 = SystemClock.elapsedRealtime()
                    val s = try { client.readSlot(d, next) } catch (e: Exception) {
                        // A slot whose reply cannot be decoded (a type code the family does not know): it stays unread, shown as the app shows an unread slot, and the scan goes on with the next one and
                        // still ends on the slot the DAC was on. A USB error or a cancelled scan still ends it.
                        if (e is IOException || e is CancellationException || epoch != connectionEpoch) throw e
                        UsbLog.line("scan: slot $next not readable: ${e.message}")
                        lastRead = next; if (switches) dacSlot = next; scanned += next; dropRecord(next)
                        continue
                    }
                    if (epoch != connectionEpoch) break
                    lastRead = next
                    if (switches) dacSlot = next
                    scanned += next
                    recordSlot(from = s)
                    UsbLog.line("scan: slot $next read ${SystemClock.elapsedRealtime() - t0} ms")
                    onScanRead?.invoke(s)
                }
                if (!scanStop && epoch == connectionEpoch) finishScan(d, f, connectRaw, start, lastRead)
            } catch (e: Exception) {
                UsbLog.line("scan: aborted: ${e.message}")
                // The DAC may be on another slot than it started on: one try to put it back.
                val back = start
                if (switches && !scanStop && epoch == connectionEpoch && back != null && lastRead != null && lastRead != back) {
                    withContext(NonCancellable) { runCatching { client.selectSlot(d, back) } }
                }
                if (e is CancellationException) throw e
            } finally {
                if (id == scanId) scanning = false
            }
        }
    }

    /** The scan has read every slot: select the slot the DAC played at the start, and mark it as playing. */
    private suspend fun finishScan(d: DacHandle, f: FiioConfig, connectRaw: FiioSnapshot, start: Int?, lastRead: Int?) {
        val slots = f.userSlots.sorted()
        val end = start ?: run {
            // SnowSky, number unknown: the scanned slot whose registers equal the connect read (the first one: they sound the same).
            val ref = slots.first()
            val c = FiioCodec(f)
            val match = slots.firstOrNull { slot ->
                slotRecords[slot]?.let { r -> runCatching { c.matches(r.raw.copy(activeSlot = ref), connectRaw.copy(activeSlot = ref)) }.getOrDefault(false) } == true
            }
            if (match == null) UsbLog.line("scan: playing slot not identified")
            match ?: ref
        }
        if (d.bluetooth == null && lastRead != null && lastRead != end) {
            val confirmed = client.selectSlot(d, end)
            if (confirmed != end) UsbLog.line("scan: switch back to $end answered $confirmed")
        }
        dacSlot = end
        if (scanStop) return
        UsbLog.line("scan: end on $end")
        if (snapshot?.slot != end) stateFromRecord(end)?.let { snapshot = it }
        selectedSlot = end
    }

    // ---- the follower: the DAC follows the slot the user tapped ---------------------------------------------------------
    // A tap never waits for the DAC: it sets [selectedSlot] and the editor opens the slot's record at once ([DacEditor.tapSlot]).
    // One follower per connection then brings the DAC to the last tapped slot, one switch (or one read) after another; taps made
    // during a switch coalesce, the follower reads [selectedSlot] again when it is done. It holds the DAC as [launchOp] does.

    /** The follower works (or waits for the DAC to be free): the button says SAVING TO DAC. */
    var following by mutableStateOf(false)
        private set
    private var followJob: Job? = null
    /** The slot the DAC is known to be on, or null when unknown. */
    private var dacSlot: Int? = null

    /** A second tap can reopen an active DS3 preset only if we actually have its bands. */
    private fun alreadyPlaying(slot: Int): Boolean = dacSlot == slot && snapshot != null &&
        (protocol.fosi == null || (snapshot?.familyState as? FamilyState.Fosi)?.snapshot?.slot == slot)
    /** Taps the follower has not looked at yet, with the editor's hand-off for a read. */
    private val pendingTaps = ArrayList<Pair<Int, (DacSnapshot) -> Unit>>()
    private var extendedForNext = false

    /**
     * A tap on a slot changes [selectedSlot] now and tells the follower. A FiiO slot Contour has a record
     * of is only switched to (one query confirms; an unconfirmed switch drops the record and reads the slot once); a slot with no
     * record is read in full. [onRead] gets the read or rebuilt snapshot if the slot is still the one tapped last. The background
     * scan stops after the slot in progress. HOLD TO SEND is blocked while the follower runs ([busy]).
     */
    fun switchToSlot(slot: Int, onRead: (DacSnapshot) -> Unit) {
        if (!resetReplugged) return
        if (!slotPicker || slot !in pickerSlots || abBypassed || (protocol.fosi != null && protocol.readOnly)) return
        selectedSlot = slot
        // The DAC already plays it and nothing runs: no DAC traffic, and no SAVING TO DAC flash.
        if (!following && !scanning && !busy && alreadyPlaying(slot)) {
            if (snapshot?.slot != slot) stateFromRecord(slot)?.let { snapshot = it }
            snapshot?.takeIf { it.slot == slot }?.let(onRead)
            return
        }
        pendingTaps += slot to onRead
        if (scanning && !scanStop) {
            scanStop = true
            UsbLog.line("scan: stopped for a tap")
        }
        if (following) {
            // The running switch takes the new slot when it is done; the fill gets the time of one more switch (once).
            if (!extendedForNext) {
                extendedForNext = true
                extendTransfer(Kind.SWITCH)
            }
            return
        }
        following = true
        extendedForNext = false
        beginTransfer(if (slotRecords[slot] != null) Kind.SWITCH else Kind.SLOT_READ)
        followJob = scope.launch { follow() }
    }

    private suspend fun follow() {
        val epoch = connectionEpoch
        var held = false
        try {
            // Wait for whatever holds the DAC: the scan finishing its slot, a read or a rename.
            var waits = 0
            while ((busy || scanning) && waits++ < 400) { if (scanning) scanJob?.join() else delay(25) }
            if (epoch != connectionEpoch || busy) return
            val d = findDac() ?: run { link = Link.NO_DAC; snapshot = null; return }
            if (!permitted(d)) { link = Link.NEEDS_PERMISSION; snapshot = null; return }
            busy = true
            held = true
            while (epoch == connectionEpoch) {
                val target = selectedSlot ?: break
                val taps = pendingTaps.toList()
                pendingTaps.clear()
                extendedForNext = false
                taps.dropLast(1).forEach { UsbLog.line("follow: skipped ${it.first}") }
                val onRead = taps.lastOrNull { it.first == target }?.second
                if (alreadyPlaying(target)) {
                    if (snapshot?.slot != target) stateFromRecord(target)?.let { snapshot = it }
                    snapshot?.takeIf { it.slot == target }?.let { onRead?.invoke(it) }
                    break
                }
                UsbLog.line("follow: slot $target")
                val t0 = SystemClock.elapsedRealtime()
                val kind = serve(d, target, onRead, epoch)
                val ms = SystemClock.elapsedRealtime() - t0
                measured[kind] = ms
                UsbLog.line("follow: done $target in $ms ms")
            }
        } catch (e: Exception) {
            UsbLog.line("follow failed: ${e.message}")
            if (e is CancellationException) throw e
            // Not retried: the KA15 once went silent after preset switches. Stop here, as an operation that failed does.
            if (epoch == connectionEpoch) {
                snapshot = null
                dacSlot = null
                if (protocol.fosi != null) selectedSlot = null
                error = UiText.res(R.string.error_switch_failed, FailureText.of(e))
            }
        } finally {
            if (held) busy = false
            following = false
            pendingTaps.clear()
            endTransfer(Kind.SWITCH, null)
        }
    }

    /** Known FiiO slots can switch without a full read. A DS3 tap selects and reads the slot, including a preset. */
    private suspend fun serve(d: DacHandle, target: Int, onRead: ((DacSnapshot) -> Unit)?, epoch: Long): Kind {
        fun checkBluetoothSlot(confirmed: Int) {
            if (confirmed != target) throw IOException("asked for slot $target, the DAC reports slot $confirmed")
        }
        val known = slotRecords[target] != null && snapshot?.nativeState is NativeState.Fiio
        if (known) {
            val confirmed = try { client.selectSlot(d, target) } catch (e: Exception) {
                if (epoch != connectionEpoch) throw e
                UsbLog.line("switch to slot $target not confirmed: ${e.message}")
                null
            }
            if (epoch != connectionEpoch) throw IOException("DAC SESSION CHANGED; reconnect and retry")
            if (d.bluetooth != null && confirmed != null) checkBluetoothSlot(confirmed)
            if (confirmed == target) {
                stateFromRecord(target)?.let { current ->
                    snapshot = current
                    dacSlot = target
                    if (selectedSlot == target) onRead?.invoke(current)
                    return Kind.SWITCH
                }
            }
            dropRecord(target)
            dacSlot = null
        }
        val s = client.readSlot(d, target)
        // over USB a slot read switches the DAC to the slot; over Bluetooth it does not, so the tap's switch is made here
        if (d.bluetooth != null) checkBluetoothSlot(client.selectSlot(d, target))
        if (epoch != connectionEpoch) throw IOException("DAC SESSION CHANGED; reconnect and retry")
        val current = recordFosiRead(s)
        snapshot = current
        if (d.bluetooth != null) error = null
        if (d.target.fosi != null) {
            publishFamilySettings()
            error = null
        }
        recordSlot()
        dacSlot = target
        // The editor gets the read only while this is still the slot the user wants; otherwise it is only recorded.
        if (selectedSlot == target) onRead?.invoke(current)
        return Kind.SLOT_READ
    }

    /** Writes [profile] (plan, commit, read back, compare). The result's read-back becomes the snapshot. [onProgress] (0..1) is called on the USB thread. */
    suspend fun send(profile: Profile, onProgress: ((Float) -> Unit)? = null): SendOutcome {
        if (!resetReplugged) return refused(R.string.reset_step_replug, "RESET: REPLUG REQUIRED")
        if (verifyingSave) return refused(R.string.reason_dac_busy, "DAC BUSY")
        // The follower finishes its switch first; the background scan stops after the slot it is reading. The send selects its target itself.
        if (following) followJob?.join()
        if (scanning) {
            scanStop = true
            UsbLog.line("scan: stopped for a send")
            scanJob?.join()
        }
        val fosiEpoch = connectionEpoch.takeIf { protocol.fosi != null }
        if (fosiEpoch != null && (destinationSlot() == null || !destinationActive))
            return refused(R.string.hold_choose_slot, "CHOOSE A SLOT")
        // A refusal (KA15 limits, Micro/Max Q30 or AUTO) happens here, before anything is written or any state is dropped.
        sendIssues(profile).takeIf { it.isNotEmpty() }?.let { return SendOutcome(false, coreTexts(it), it.joinToString("; ")) }
        val slot = if (slotPicker) destinationSlot() else null
        // EQ simplified: a profile with more bands than the DAC has (or a shelf it lacks) is sent as its closest version; the library profile stays as it is
        val fitted = fitFor(profile, slot)
        fitted.refused?.let { why ->
            // the simplified profile's own refusal has no row the editor shows: the general text, the reasons in the log
            return SendOutcome(false, UiText.Res(R.string.core_label_invalid_eq_edit_band), "EQ simplified refused: $why")
        }
        // The fit can suspend. Do not send to another connection or a newly selected slot on return.
        if (fosiEpoch != null && (fosiEpoch != connectionEpoch || slot != destinationSlot() || !destinationActive))
            return refused(R.string.hold_choose_slot, "CHOOSE A SLOT")
        val toSend = fitted.profile
        if (toSend !== profile) sendIssues(toSend).takeIf { it.isNotEmpty() }?.let { return SendOutcome(false, coreTexts(it), it.joinToString("; ")) }
        val begun = beginSimplified(profile, fitted)
        var sent: SendOutcome? = null
        try { sent = sendWith("send", profile.name, slot) { d -> client.writeProfile(d, toSend, slot, onProgress) } } finally { endSimplified(profile, fitted, begun, sent) }
        return sent!!
            .let { if (it.verified && fitted.simplified) it.copy(simplified = true) else it }
            .also {
                // The send selected its slot: verified = the DAC is on it; otherwise where it stopped is unknown (the next tap switches).
                if (slot != null) dacSlot = if (it.verified) slot else null
                if (!it.verified && slot != null && protocol.fosi != null) fosiRecords = fosiRecords - slot
                if (it.verified) {
                    if (slot != null) recordSlot(profile.name)
                    // The slot now holds this profile: the next tap on it opens it again (with any later edits).
                    snapshot?.let { s -> contentOf(s) }?.let { c -> c.slot?.let { sent -> setLink(sent, profile.id, c.fingerprint) } }
                }
            }
    }

    /** Toggle against the actual A registers, not the editor's rounded or emulated band values. */
    suspend fun switchAb(bypass: Boolean): SendOutcome {
        if (!protocol.supportsAb) return refused(R.string.ab_unavailable, "A/B unavailable on ${protocol.caps.name}", protocol.caps.name)
        if (bypass == abBypassed) return SendOutcome(true, null)
        val reference = (if (bypass) snapshot else abReference) ?: return forgetAb(UiText.res(R.string.reason_dac_state_unknown), "DAC STATE UNKNOWN")
        val d = findDac() ?: run {
            abBypassed = false; abReference = null; snapshot = null; link = Link.NO_DAC
            return refused(R.string.reason_no_dac, "NO DAC")
        }
        if (!permitted(d)) { link = Link.NEEDS_PERMISSION; return forgetAb(UiText.res(R.string.reason_no_permission), "NO PERMISSION") }
        if (busy) return forgetAb(UiText.res(R.string.reason_dac_busy), "DAC BUSY")
        if (bypass) {
            // B is entered only when A can be put back: the restoring sequence is encoded (and so checked) first.
            val restore = reference.bands.map { it.registers }.filter { it.gain256 != 0 }.map { r ->
                WalkPlay.BandWrite(r.index, r.freq.toDouble(), r.gain256 / 256.0, r.q256 / 256.0, r.typeCode, rateHz = protocol.caps.coefficientRateHz)
            }
            if (runCatching { WalkPlay.temporaryBandSequence(restore, reference.slot) }.isFailure) {
                return refused(R.string.ab_blocked, "A/B blocked: a band on the DAC does not fit its filter format, so A could not be restored. Nothing was changed.")
            }
        }
        val epoch = connectionEpoch
        val bands = reference.bands.map { it.registers }.filter { it.gain256 != 0 }.map { r ->
            WalkPlay.BandWrite(r.index, r.freq.toDouble(), if (bypass) 0.0 else r.gain256 / 256.0, r.q256 / 256.0, r.typeCode, rateHz = protocol.caps.coefficientRateHz)
        }
        busy = true
        return try {
            client.writeTemporaryBands(d, bands, reference.slot)
            if (epoch != connectionEpoch) return refused(R.string.reason_dac_detached, "DAC DETACHED")
            abBypassed = bypass
            abReference = if (bypass) reference else null
            error = null
            UsbLog.line("A/B: ${if (bypass) "B - EQ OFF, PREAMP KEPT" else "A restored"}")
            SendOutcome(true, null)
        } catch (e: Exception) {
            UsbLog.line("A/B failed: ${e.message}")
            if (epoch != connectionEpoch) refused(R.string.reason_dac_detached, "DAC DETACHED")
            else forgetAb(FailureText.of(e), e.message ?: e.javaClass.simpleName)
        } finally {
            busy = false
        }
    }

    private fun forgetAb(reason: UiText, log: String): SendOutcome {
        abBypassed = false
        abReference = null
        snapshot = null // partial switch: UI returns to A, but the DAC state is unknown, not ON DAC
        error = reason
        return SendOutcome(false, reason, log)
    }

    private suspend fun sendWith(what: String, sentName: String? = null, slot: Int? = null, op: suspend (DacHandle) -> WriteResult): SendOutcome {
        if (!resetReplugged) return refused(R.string.reset_step_replug, "RESET: REPLUG REQUIRED")
        if (verifyingSave) return refused(R.string.reason_dac_busy, "DAC BUSY")
        val d = findDac() ?: run { link = Link.NO_DAC; snapshot = null; return refused(R.string.reason_no_dac, "NO DAC") }
        if (!permitted(d)) {
            link = Link.NEEDS_PERMISSION
            snapshot = null
            return refused(R.string.reason_no_permission, "NO PERMISSION")
        }
        if (busy) return refused(R.string.reason_dac_busy, "DAC BUSY")
        busy = true
        var held = true
        TestWatch.sending = true
        val epoch = connectionEpoch
        val started = protocol
        // A detach can change the record namespace before the write returns. A pre-write refusal leaves both records intact.
        val fiioKey = if (slot != null && started.fiio != null) recordKey(slot) else null
        fun unverified(outcome: SendOutcome): SendOutcome {
            if (fiioKey != null) dropRecord(fiioKey)
            if (!outcome.notConfirmed && outcome.reason != null) markInterrupted(outcome.reason, outcome.log.orEmpty())
            watchedId(d.target, d.usb)?.let { TestWatch.onSendUnverified(context, it) }
            return outcome
        }
        return try {
            val r = op(d)
            // Allegro Mini: the write ended at SAVE and the DAC leaves the bus. The DAC is released for the read after it is back, and the send
            // is not done until that read has been compared with what was written ([awaitSave]); a detach is expected here, not an error.
            r.pending?.let { save ->
                held = false
                busy = false
                lastWrite = r
                snapshot = null
                error = null
                val outcome = finishSave(r, save)
                return if (outcome.verified) outcome else unverified(outcome)
            }
            // Experimental device, or the DAC model changed under the write: never keep a result for the wrong DAC.
            if ((started.experimental || protocol != started) && epoch != connectionEpoch) {
                return unverified(refused(R.string.reason_dac_detached, "DAC DETACHED"))
            }
            lastWrite = r
            r.previousIndex?.let { returnIndex = it }
            val back = requireNotNull(r.readBack)
            // Protocol Max, KA15 and the 1.6 families fail closed: a mismatching read-back is not ON DAC. The Micro keeps the 1.2.2 behaviour.
            val readBack = recordFosiRead(back, if (r.verified) sentName else null)
            snapshot = if (back.target.experimental && !r.verified) null else readBack
            publishFamilySettings()
            // A verified write can still carry a note (KA15: the slot name did not read back).
            error = if (r.verified) FailureText.note(r.mismatches.firstOrNull()) else null
            if (!r.verified) return unverified(SendOutcome(false, FailureText.readBack(r.mismatches.firstOrNull()), "READ-BACK MISMATCH: ${r.mismatches.firstOrNull().orEmpty()}"))
            dismissInterruptedSend()
            // an added DAC (TEST): its first verified send is what the next plug-in is compared with
            watchedId(d.target, d.usb)?.let { who -> TestWatch.onVerifiedSend(context, who, d.key, back) }
            SendOutcome(true, null)
        } catch (e: WriteRefused) {
            // the FreeDSP Mini's session refused before it sent a frame with OP 0x01: the DAC holds what it held, so what is known of it stays and the send is not "interrupted"
            UsbLog.line("$what refused: ${e.message}")
            // a FiiO DAC on another slot than asked for (NativeSession: nothing was written): the reason, with both slot numbers, stays on the EQ page as the line under the editor
            if (d.target.fiio != null) error = FailureText.of(e)
            SendOutcome(false, FailureText.of(e), e.message)
        } catch (e: Exception) {
            UsbLog.line("$what failed: ${e.message}")
            snapshot = null // a partial write or failed read cannot establish what the DAC holds
            val shown = FailureText.of(e)
            val raw = e.message ?: e.javaClass.simpleName
            error = if (Proven.channel == BuildChannel.PERF) e.message?.let { UiText.Plain(it) } else shown
            unverified(SendOutcome(false, shown, raw))
        } finally {
            TestWatch.sending = false
            if (held) busy = false
        }
    }

    // ---- a write that ends at SAVE (Allegro Mini) ---------------------------------------------------------------------------
    // SAVE makes the DAC drop off the USB bus and come back. Until a read after that has been compared with what was written the write is
    // NOT verified: [verifyingSave] is true, HOLD TO SEND says SAVING TO DAC (TAP TO CONNECT when the system needs a tap to let the DAC in again).
    // The wait polls: once the DAC has been seen leaving (or [SAVE_NO_DETACH_MS] passed without it leaving) a read is tried every second.

    private class PendingVerify(val save: PendingSave) {
        val startedMs = SystemClock.elapsedRealtime()
        val result = CompletableDeferred<Verdict>()
        @Volatile var detached = false
        /** [PendingSave.afterReturn] has run. */
        @Volatile var afterDone = false
        /** A read may count as the proof: the DAC was seen leaving the bus, or it never left within the time a re-enumeration takes. */
        fun ready(): Boolean = detached || SystemClock.elapsedRealtime() - startedMs >= SAVE_NO_DETACH_MS
    }
    /** [reason] (what the person reads, with [log] for the USB log) is null when verified; [readBack] is null when the DAC did not come back in time; [notConfirmed] = that wait ran out. */
    private class Verdict(val reason: UiText?, val log: String?, val mismatches: List<String>, val readBack: DacSnapshot?, val notConfirmed: Boolean = false) { val verified: Boolean get() = reason == null }
    private var pending: PendingVerify? = null
    /** Reads that failed since the controller started: [awaitSave] counts the ones after a SAVE (a DAC that is back on USB but does not answer). */
    @Volatile private var readFailures = 0
    /** A write ended at SAVE and has not been proven by a read yet. */
    var verifyingSave by mutableStateOf(false)
        private set

    /** The first read after the DAC is back settles the write that is waiting. */
    private fun resolvePending() {
        val p = pending ?: return
        val s = snapshot ?: return
        // the read after the DAC is back: a KT Micro family state (Allegro Mini, JM12) or a FiiO native state (JA11, which also leaves the bus on SAVE)
        if (p.result.isCompleted || !p.ready() || (s.familyState !is FamilyState.Allegro && s.familyState !is FamilyState.Dusk && s.nativeState == null)) return
        // A read before the step after the return (the DUSK-SP's RAM select of the Custom EQ) proves nothing: the attach read after the USB permission found the cable on preset 1
        // and failed the send (Nothing, 11.11.2026). The wait in [awaitSave] runs the step and then reads.
        if (p.save.afterReturn != null && !p.afterDone) return
        val mismatches = p.save.verify(s)
        UsbLog.line("save: read back after ${if (p.detached) "reconnect" else "no reconnect"}: ${if (mismatches.isEmpty()) "VERIFIED" else mismatches.joinToString("; ")}")
        p.result.complete(
            if (mismatches.isEmpty()) Verdict(null, null, mismatches, s)
            else Verdict(FailureText.readBack(mismatches.first()), "READ-BACK MISMATCH: ${mismatches.first()}", mismatches, s),
        )
    }

    private suspend fun awaitSave(save: PendingSave): Verdict {
        val p = PendingVerify(save)
        pending = p
        verifyingSave = true
        UsbLog.line("save: waiting for the DAC to come back (up to ${VERIFY_TIMEOUT_MS / 1000} s)")
        try {
            // The 45 s do not run while the system's USB permission dialog is open (link NEEDS_PERMISSION): the app cannot read the DAC until the person answers it, and a late OK used to
            // find the wait over - the app then read the DAC itself, the registers equalled what was sent, and the button still said FAILED (Allegro Mini, Nothing Phone and Pixel, 24-25.10.2026,
            // where the system asks again after every SAVE). A dialog nobody answers still ends it, after VERIFY_PERMISSION_MAX_MS. The DAC's absence from the bus counts as before.
            var counted = 0L
            var askedFor = 0L
            val failuresAtStart = readFailures
            var last = SystemClock.elapsedRealtime()
            while (!p.result.isCompleted) {
                delay(VERIFY_POLL_MS)
                val now = SystemClock.elapsedRealtime()
                if (link == Link.NEEDS_PERMISSION) askedFor += now - last else counted += now - last
                last = now
                if (p.result.isCompleted) break
                if (counted >= VERIFY_TIMEOUT_MS || askedFor >= VERIFY_PERMISSION_MAX_MS) {
                    return if (counted >= VERIFY_TIMEOUT_MS) {
                        Verdict(UiText.res(R.string.reason_not_confirmed_timeout, VERIFY_TIMEOUT_MS / 1000),
                            "NOT CONFIRMED: the DAC did not come back within ${VERIFY_TIMEOUT_MS / 1000} s; unplug it, plug it back in, then tap to read it", emptyList(), null, notConfirmed = true)
                    } else {
                        Verdict(UiText.res(R.string.reason_not_confirmed_permission, VERIFY_PERMISSION_MAX_MS / 1000),
                            "NOT CONFIRMED: the DAC was not let in: the USB permission was not given within ${VERIFY_PERMISSION_MAX_MS / 1000} s; unplug it, plug it back in, then tap to read it", emptyList(), null, notConfirmed = true)
                    }
                }
                // The DAC is back on USB (the link is up) but keeps not answering its reads: a few tries over a few seconds, then it has to be unplugged and plugged in again (JCally JM12, 10.11.2026:
                // twice it came back and answered nothing until a replug). Never reported as saved, never an endless loop.
                KtMicroSaveWait.silentVerdict(readFailures - failuresAtStart)?.let { text ->
                    UsbLog.line("save: the DAC is back on USB but did not answer ${readFailures - failuresAtStart} reads")
                    // the sentence of KtMicroSaveWait is a constant of :core; the screen word is the resource reason_not_confirmed_silent (same English)
                    return Verdict(UiText.res(R.string.reason_not_confirmed_silent), "NOT CONFIRMED: $text", emptyList(), null, notConfirmed = true)
                }
                if (p.ready() && link == Link.CONNECTED && !busy && !scanning) {
                    // the DUSK-SP restarts onto preset 1 after the commit: its Custom EQ is selected (RAM) once, with the cable back, before the read that proves the write
                    val after = p.save.afterReturn
                    if (after != null && !p.afterDone) {
                        val d = findDac()
                        if (d != null && permitted(d)) {
                            busy = true
                            try { after(d); p.afterDone = true } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                readFailures++
                                UsbLog.line("save: select after the return failed: ${e.message}")
                            } finally { busy = false }
                        }
                    }
                    if (after == null || p.afterDone) read()
                }
            }
            return p.result.await()
        } finally {
            if (pending === p) pending = null
            verifyingSave = false
        }
    }

    private suspend fun finishSave(written: WriteResult, save: PendingSave): SendOutcome {
        val v = awaitSave(save)
        val back = v.readBack
        lastWrite = written.copy(verified = v.verified, mismatches = v.mismatches, readBack = back, pending = null)
        // Fail closed like every non-WalkPlay target: a write that is not proven leaves no read to call ON DAC.
        snapshot = if (v.verified) back else null
        // an added KT DAC (TEST): the proof came from the read after it was back, and that connection is the one the next plug-in is compared against
        if (v.verified && back != null) {
            dismissInterruptedSend()
            findDac()?.let { d -> watchedId(protocol, d.usb)?.let { who -> TestWatch.onVerifiedSend(context, who, d.key, back) } }
        }
        publishFamilySettings()
        error = v.reason
        return if (v.verified) SendOutcome(true, null) else SendOutcome(false, v.reason, v.log, v.notConfirmed)
    }

    /**
     * Check the actual DS3 read before restoring any picker metadata. A settings read on a preset can carry
     * Custom1's bands. Every user gain is fresh, but only the slot in the band reply has fresh band registers.
     * The record is gain|raw bands followed by a newline and the profile name. The stream rate only affects import.
     */
    private fun recordFosiRead(back: DacSnapshot, sentName: String? = null): DacSnapshot {
        val state = back.familyState as? FamilyState.Fosi ?: return back
        if (state.model != protocol.fosi) return back
        val read = state.snapshot
        val names = mutableMapOf<Int, String>()
        for (slot in state.model.userSlots) {
            val key = recordKey(slot)
            val gain = read.slots.getValue(slot).gainDb
            val bands = if (slot == read.slot) read.bands.joinToString(";") {
                "${it.index},${it.nativeType},${it.frequencyBits},${it.qBits},${it.bandwidthBits},${it.gainBits}"
            } else null
            if (sentName != null && slot == state.slot && bands != null) {
                recordPrefs.edit().putString(key, "$gain|$bands\n$sentName").apply()
                names[slot] = sentName
                continue
            }
            val old = recordPrefs.getString(key, null) ?: continue
            val content = old.substringBefore('\n')
            if (content.substringBefore('|').toIntOrNull() != gain || (bands != null && content.substringAfter('|') != bands)) {
                recordPrefs.edit().remove(key).apply()
            } else old.substringAfter('\n', "").takeIf(String::isNotBlank)?.let { names[slot] = it }
        }
        val previous = (snapshot?.familyState as? FamilyState.Fosi)?.snapshot
        val current = state.copy(snapshot = if (previous == null) read else read.withPickerInfo(previous), sentNames = names)
        // A gain-only change also invalidates the instant preview of that slot on the next tap.
        val retained = fosiRecords.filter { (slot, old) ->
            slot != read.slot && old.snapshot.slotInfo?.gainDb == read.slots[slot]?.gainDb
        }
        fosiRecords = if (current.onUserSlot && current.slot == read.slot) retained + (current.slot to current) else retained
        return back.copy(familyState = current)
    }

    /** The DAC Settings rows of the Dawn Pro 2 and the Allegro Mini are what the last read says ([FamilyState.readings]); the Echo-A's come from the WalkPlay settings pass ([readSettings]). */
    private fun publishFamilySettings() {
        val state = snapshot?.familyState ?: return
        if (state is FamilyState.EchoA) return
        if (state is FamilyState.Fosi && !following) {
            selectedSlot = playingSlot
            dacSlot = playingSlot
        }
        readValues = state.readings().associateBy { it.id }; unsureSettings.clear()
        settingsRead = true
    }

    // ---- Dawn Pro 2: back to the EQ index the DAC was on --------------------------------------------------------------------------

    /** The EQ index the Dawn Pro 2 was on before Contour's send switched it to Contour's bank (null = no send switched it, or it went back). */
    var returnIndex by mutableStateOf<Int?>(null)
        private set

    /** One explicit action: the DAC goes back to [returnIndex] (saved there), is read again and shows the index it is on. */
    fun returnToPreviousIndex() {
        val index = returnIndex ?: return
        if (protocol.moondrop == null) return
        val epoch = connectionEpoch
        launchOp("switch", R.string.error_switch_failed) { d ->
            val t0 = SystemClock.elapsedRealtime()
            beginTransfer(Kind.SWITCH)
            try {
                val confirmed = client.returnToIndex(d, index)
                if (confirmed != index) throw IOException("the DAC reports EQ index $confirmed, not $index")
                returnIndex = null
                snapshot = client.readDevice(d)
                publishFamilySettings()
            } catch (e: Exception) {
                if (epoch == connectionEpoch) readValues = readValues - FamilySettings.EQ_INDEX - FamilySettings.PRE_GAIN
                throw e
            } finally {
                endTransfer(Kind.SWITCH, SystemClock.elapsedRealtime() - t0)
            }
        }
    }

    // ---- service screen (the v0.1 debug buttons; only the owner presses them) ----------------------------

    fun serviceTestWrite() = launchOp("test write", R.string.error_test_write_failed) { d -> showWrite(client.sendTestBand1(d)) }
    fun serviceRestoreFlat() {
        if (protocol.native) return // Micro and Max only; the KA15 resets through a flat profile and HOLD TO SEND
        launchOp("restore flat", R.string.error_restore_flat_failed) { d -> showWrite(client.restoreFlat(d)) }
    }

    private fun showWrite(r: WriteResult) {
        lastWrite = r
        val back = requireNotNull(r.readBack) { "The service write has no read-back" }
        if (back.target.experimental && !r.verified) {
            snapshot = null
            throw java.io.IOException("READ-BACK MISMATCH: ${r.mismatches.firstOrNull().orEmpty()}")
        }
        snapshot = back
    }

    private fun launchOp(what: String, @StringRes failed: Int, keepSnapshot: Boolean = false, op: suspend (DacHandle) -> Unit) {
        if (!resetReplugged) return
        val d = findDac() ?: run { link = Link.NO_DAC; snapshot = null; return }
        if (!permitted(d)) { link = Link.NEEDS_PERMISSION; snapshot = null; return }
        if (busy || scanning) return // the background scan owns the DAC until it ends or a send stops it
        busy = true
        val epoch = connectionEpoch
        val started = protocol
        scope.launch {
            try {
                op(d)
                if ((started.experimental || protocol != started) && epoch != connectionEpoch) { snapshot = null; return@launch }
                error = null
            } catch (e: Exception) {
                UsbLog.line("$what failed: ${e.message}")
                if (what == "read") readFailures++
                if (!keepSnapshot || epoch != connectionEpoch) snapshot = null
                error = UiText.Res(failed, listOf(FailureText.of(e)))
            } finally {
                busy = false
            }
        }
    }

    // ---- factory reset (SnowSky Melody, Tiny A, FiiO KA15) -------------------------------------------------------------------------------------
    // The one place the app can send FiiO command 0x21 or the WalkPlay reset sequence, and only through [FiioResetFlow] / [WalkPlayResetFlow]: a complete copy of the DAC is read and kept on the phone first, the owner's
    // button on the confirmation sheet issues the one-frame ticket, the DAC is read again after the reset and what changed is shown, and one more button writes the
    // copy back. It runs on its own job ([resetJob]) because the DAC may leave the bus and come back, which ends the connection other work belongs to ([dropDacWork]).
    // The row stays dimmed until the model is in [FiioReset.VERIFIED] / [WalkPlayReset.VERIFIED] or the build is a review build (Proven): the frames are from the vendors' web tools,
    // not a capture, and what they erase is unknown. An open but unproven reset keeps the "not verified" wording.

    /** The reset sheet's state; [ResetUi.Idle] = no sheet. */
    var resetUi by mutableStateOf<ResetUi>(ResetUi.Idle)
        private set
    private var resetConfirmation: DacHandle? = null
    private var resetJob: Job? = null
    /** USB detach and attach broadcasts of a DAC seen so far: the FiiO reset waits for a real unplug and plug-in by comparing them with the values taken when the frame went out. */
    @Volatile private var dacDetaches = 0
    @Volatile private var dacAttaches = 0
    private var replugMarkDetaches = 0
    private var replugMarkAttaches = 0
    private var replugSawMissing = false
    /** False only from a sent FiiO reset until its replug, even if the sheet has been dismissed. */
    private var resetReplugged = true
    private fun replugSeen() = FiioReset.replugSeen(replugMarkDetaches, dacDetaches, replugMarkAttaches, dacAttaches, replugSawMissing)
    /** [awaitReplug] is waiting; cleared by [stopWaitingForReplug]. */
    @Volatile private var replugWaitOpen = false
    private var resetFlow: FiioResetFlow? = null
    private var walkPlayResetFlow: WalkPlayResetFlow? = null
    private var resetFile: File? = null
    /** The DAC the reset runs on: while it is off the bus [protocol] falls back to the Micro, so the flow keeps its own. */
    private var resetTarget: DeviceTarget? = null
    private val resetRunning: Boolean get() = resetJob?.isActive == true

    /** The DAC SETTINGS page shows a FACTORY RESET row: the DAC (or the preview) is a Melody, Tiny A, KA15, or a WalkPlay Micro, Echo-A or TRN. */
    val resetOffered: Boolean get() = dacTarget?.let { FiioReset.inApp(it.fiio) || it.walkplayProfile?.let(WalkPlayReset::offered) == true } == true
    /** The row works: the reset passed on hardware ([FiioReset.VERIFIED], [WalkPlayReset.VERIFIED]) or this is a review build, and this is a DAC, not the preview. */
    val resetEnabled: Boolean get() = !dacIsPreview && dacTarget?.let { FiioReset.enabledInApp(it.fiio) || it.walkplayProfile?.let(WalkPlayReset::enabled) == true } == true
    /** The reset passed on hardware: an open reset that is not proven says so on its row. */
    val resetProven: Boolean get() = dacTarget?.let { FiioReset.proven(it.fiio) || it.walkplayProfile?.let(WalkPlayReset::proven) == true } == true
    /** The sheet is about a WalkPlay DAC's reset (its own wording: the sequence is the WalkPlay web tool's). */
    val resetIsWalkPlay: Boolean get() = (resetTarget ?: dacTarget)?.walkplayProfile != null

    /** The row was tapped: the confirmation sheet opens (nothing is read or sent yet). */
    fun askFactoryReset() {
        if (!resetEnabled || !resetReplugged || link != Link.CONNECTED || resetUi != ResetUi.Idle || resetRunning) return
        resetConfirmation = findDac()?.takeIf { it.target == protocol } ?: return
        resetUi = ResetUi.Confirm
    }
    fun cancelFactoryReset() {
        resetConfirmation = null
        if (resetUi == ResetUi.Confirm) resetUi = ResetUi.Idle
    }

    /** The connection the sheet was opened for must survive both the wait for the DAC and the backup. */
    private fun confirmedResetDac(): DacHandle {
        val d = resetConfirmation ?: throw AppFailure(UiText.res(R.string.reset_failure_no_dac), "NO DAC. Nothing was sent.")
        if (!permitted(d)) throw AppFailure(UiText.res(R.string.reset_failure_no_permission), "NO PERMISSION. Nothing was sent.")
        return d
    }
    /** The sheet is closed after a result; the saved copy stays on the phone. */
    fun dismissFactoryReset() {
        if (resetRunning) return
        resetUi = ResetUi.Idle
        resetConfirmation = null
        resetFlow = null
        walkPlayResetFlow = null
        resetFile = null
        resetTarget = null
    }

    private fun resetValueText(s: DacSetting?, v: Int): String = when {
        s == null -> v.toString()
        s.kind == SettingKind.TOGGLE || s.kind == SettingKind.CHOICE -> s.options.getOrNull(v) ?: v.toString()
        s.scale > 1 -> "${v / s.scale.toDouble()}${if (s.unit.isEmpty()) "" else " " + s.unit}"
        else -> "$v${if (s.unit.isEmpty()) "" else " " + s.unit}"
    }

    /** The follower and the scan are stopped and nothing else holds the DAC; false = Contour is still working on it. */
    private suspend fun takeDacForReset(): Boolean {
        if (following) followJob?.join()
        if (scanning) {
            scanStop = true
            UsbLog.line("scan: stopped for a reset")
            scanJob?.join()
        }
        var waits = 0
        while ((busy || scanning || following || connecting) && waits++ < 400) delay(25)
        return !(busy || scanning || following || connecting)
    }

    /** The DAC on the bus with the system's permission, polled; after the reset it may take a while, and the system may ask for a tap again. Null = it did not come back. */
    private suspend fun awaitDacBack(timeoutMs: Long): DacHandle? {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        var asked = false
        while (SystemClock.elapsedRealtime() < end) {
            val d = findDac()
            if (d != null) {
                if (permitted(d)) return d
                if (!asked) { asked = true; requestPermission() }
            }
            delay(500)
        }
        return null
    }

    /**
     * After a FiiO reset frame: waits for the owner to unplug the DAC and plug it back in, and for the DAC to be on the bus again with the system's permission. A real unplug is a detach
     * broadcast since the frame ([replugMarkDetaches]) together with an attach broadcast or the DAC seen missing from the bus; a detach alone (a KA15 can report one while it stays
     * plugged in) does not count. The 0x21 does not restart the DAC's controller, a replug does (KA15 on the Pixel, 22.10.2026: after a reset the 4th flash save hung it).
     * There is no time limit: the wait lasts while the reset sheet is open (the owner replugged after 4 min in the Melody phone run of 25.10.2026, which a 3 min limit had already ended);
     * [stopWaitingForReplug] ends it. Null = the owner stopped waiting, or the DAC did not come back on the bus after the replug.
     */
    private suspend fun awaitReplug(): DacHandle? {
        // Review builds: a simulated DAC is "unplugged and plugged back in" by itself after a moment, so the reset runs to its result.
        if (simulated != null) {
            replugWaitOpen = true
            try { delay(SIM_REPLUG_MS) } finally { replugWaitOpen = false }
            resetReplugged = true
            UsbLog.line("reset: the simulated DAC was unplugged and plugged back in")
            return findDac()
        }
        replugWaitOpen = true
        try {
            while (replugWaitOpen) {
                if (findDac() == null) replugSawMissing = true
                if (replugSeen()) {
                    val d = awaitDacBack(RESET_BACK_MS)
                    if (d != null) { resetReplugged = true; UsbLog.line("reset: the DAC was unplugged and plugged back in"); return d }
                    return null
                }
                delay(250)
            }
            UsbLog.line("reset: stopped waiting for the unplug and plug-in")
            return null
        } finally { replugWaitOpen = false }
    }

    /** The owner leaves the wait for the unplug and plug-in: the reset ends as it did when the wait ran out ([ResetUi.Failed], the saved copy can still be written back). */
    fun stopWaitingForReplug() { replugWaitOpen = false }

    /** The copy as a file on the phone (app storage), checked by reading it back exactly; anything else is a failure before the reset. */
    private fun saveResetBackup(config: FiioConfig, backup: FiioResetBackup): File {
        val text = backup.toText()
        if (runCatching { FiioResetBackup.parse(text).toText() == text }.getOrDefault(false).not())
            throw AppFailure(UiText.res(R.string.reset_failure_copy_inexact_names), "The copy of the DAC cannot be written down exactly (a slot name with a space or an odd character).")
        return writeResetCopy(config.productName, backup.takenAtMs, text)
    }

    /** The WalkPlay copy as a file on the phone, checked by reading it back exactly. */
    private fun saveWalkPlayResetBackup(profile: WalkPlayProfile, backup: WalkPlayResetBackup): File {
        val text = backup.toText()
        if (runCatching { WalkPlayResetBackup.parse(text).toText() == text }.getOrDefault(false).not())
            throw AppFailure(UiText.res(R.string.reset_failure_copy_inexact), "The copy of the DAC cannot be written down exactly.")
        return writeResetCopy(profile.name, backup.takenAtMs, text)
    }

    private fun writeResetCopy(name: String, takenAtMs: Long, text: String): File {
        val dir = File(context.filesDir, "reset-backups").also { it.mkdirs() }
        val file = File(dir, "${name.lowercase().filter { it.isLetterOrDigit() }}-$takenAtMs.txt")
        file.writeText(text)
        if (file.readText() != text) throw AppFailure(UiText.res(R.string.reset_failure_copy_unsaved), "The copy of the DAC could not be saved on the phone.")
        return file
    }

    /**
     * The confirmation sheet's button. Reads the DAC (every USER slot with its name, every readable setting) and keeps that copy as a file; only then does the flow hand out the
     * ticket and the one reset frame go out. Then it waits for the DAC to come back, reads it again and shows what changed ([ResetUi.Result]); the copy is written back only by
     * [restoreAfterFactoryReset]. A failure before the frame says so and sends nothing.
     */
    fun confirmFactoryReset() {
        protocol.walkplayProfile?.let { return confirmWalkPlayReset(it) }
        val config = protocol.fiio
        if (resetUi != ResetUi.Confirm || config == null || !FiioReset.enabledInApp(config) || dacIsPreview || link != Link.CONNECTED || resetRunning) return
        resetUi = ResetUi.Running(ResetUi.Step.COPY)
        val flow = FiioResetFlow(config)
        val target = protocol
        resetFlow = flow
        walkPlayResetFlow = null
        resetFile = null
        resetTarget = target
        resetJob = scope.launch {
            var held = false
            fun sentOut() = flow.step.ordinal >= FiioResetFlow.Step.SENT.ordinal
            try {
                if (!takeDacForReset()) throw AppFailure(UiText.res(R.string.reset_failure_busy_nothing_sent), "Contour is still working on the DAC. Nothing was sent.")
                val d = confirmedResetDac()
                busy = true
                held = true
                val taken = client.captureForReset(d, System.currentTimeMillis())
                confirmedResetDac()
                resetFile = saveResetBackup(config, taken)
                flow.begin(taken)
                resetUi = ResetUi.Running(ResetUi.Step.SEND)
                val ticket = flow.confirm(true)
                replugSawMissing = false
                replugMarkDetaches = dacDetaches
                replugMarkAttaches = dacAttaches
                val sent: FiioResetSent = client.factoryReset(d, ticket)
                flow.sent()
                resetReplugged = false
                snapshot = null
                selectedSlot = null
                openPending = true
                dropDacWork()
                UsbLog.line("reset: frame sent${sent.note?.let { ", $it" }.orEmpty()}")
                // None of the FiiO resets is proven, and the controller state after 0x21 is the one difference from a normal session: the DAC is read and written again only after a replug.
                resetUi = ResetUi.Running(ResetUi.Step.REPLUG)
                awaitReplug() ?: throw AppFailure(UiText.res(R.string.reset_failure_not_replugged), "The DAC was not unplugged and plugged back in.")
                resetUi = ResetUi.Running(ResetUi.Step.WAIT)
                delay(FiioReset.SETTLE_MS)
                var after: FiioResetBackup? = null
                var lastError: String? = null
                for (attempt in 0 until 3) {
                    if (after != null) break
                    val back = awaitDacBack(if (attempt == 0) RESET_BACK_MS else RESET_BACK_MS / 2) ?: continue
                    resetUi = ResetUi.Running(ResetUi.Step.READ)
                    try {
                        after = client.captureForReset(back, System.currentTimeMillis())
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        lastError = e.message
                        UsbLog.line("reset: read after the reset failed: ${e.message}")
                        delay(2000)
                    }
                }
                val read = after ?: throw AppFailure(UiText.res(R.string.reset_failure_read_after), "The DAC could not be read after the reset (${lastError ?: "it did not come back"}).")
                val changes = flow.compared(read, { id -> target.settings.firstOrNull { s -> s.id == id }?.label ?: id },
                    { id, v -> resetValueText(target.settings.firstOrNull { s -> s.id == id }, v) })
                UsbLog.line("reset: ${changes.size} change(s) against the copy")
                resetUi = ResetUi.Result(changes, sent.note, requireNotNull(resetFile).name)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                UsbLog.line("reset failed: ${e.message}")
                val sent = sentOut()
                if (!resetReplugged) error = UiText.res(R.string.reset_step_replug)
                resetUi = ResetUi.Failed(FailureText.of(e), sent, sent && flow.backup != null, resetFile?.name)
            } finally {
                if (held) busy = false
            }
            if (sentOut() && resetReplugged) reloadAfterReset() // no read of a DAC that was not unplugged and plugged back in
        }
    }

    /**
     * The WalkPlay counterpart of [confirmFactoryReset] (Protocol Micro, Echo-A, TRN): the same steps, [WalkPlayResetFlow] and the session's own sequence. The copy is every band, the
     * preamp, the slot byte and every setting the DAC answers; the DAC may restart after the sequence ([WalkPlayReset.SETTLE_MS]).
     */
    private fun confirmWalkPlayReset(profile: WalkPlayProfile) {
        if (resetUi != ResetUi.Confirm || !WalkPlayReset.enabled(profile) || dacIsPreview || link != Link.CONNECTED || resetRunning) return
        resetUi = ResetUi.Running(ResetUi.Step.COPY)
        val flow = WalkPlayResetFlow(profile)
        val target = protocol
        walkPlayResetFlow = flow
        resetFlow = null
        resetFile = null
        resetTarget = target
        resetJob = scope.launch {
            var held = false
            fun sentOut() = flow.step.ordinal >= WalkPlayResetFlow.Step.SENT.ordinal
            try {
                if (!takeDacForReset()) throw AppFailure(UiText.res(R.string.reset_failure_busy_nothing_sent), "Contour is still working on the DAC. Nothing was sent.")
                val d = confirmedResetDac()
                busy = true
                held = true
                val taken = client.captureWalkPlayForReset(d, System.currentTimeMillis())
                confirmedResetDac()
                resetFile = saveWalkPlayResetBackup(profile, taken)
                flow.begin(taken)
                resetUi = ResetUi.Running(ResetUi.Step.SEND)
                val ticket = flow.confirm(true)
                val sent: WalkPlayResetSent = client.walkPlayFactoryReset(d, ticket)
                flow.sent()
                UsbLog.line("reset: ${sent.steps} frame(s) sent${sent.note?.let { ", $it" }.orEmpty()}")
                resetUi = ResetUi.Running(ResetUi.Step.WAIT)
                delay(WalkPlayReset.SETTLE_MS)
                var after: WalkPlayResetBackup? = null
                var lastError: String? = null
                for (attempt in 0 until 3) {
                    if (after != null) break
                    val back = awaitDacBack(if (attempt == 0) RESET_BACK_MS else RESET_BACK_MS / 2) ?: continue
                    resetUi = ResetUi.Running(ResetUi.Step.READ)
                    try {
                        after = client.captureWalkPlayForReset(back, System.currentTimeMillis())
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        lastError = e.message
                        UsbLog.line("reset: read after the reset failed: ${e.message}")
                        delay(2000)
                    }
                }
                val read = after ?: throw AppFailure(UiText.res(R.string.reset_failure_read_after), "The DAC could not be read after the reset (${lastError ?: "it did not come back"}).")
                val rows = WalkPlaySettings.of(profile)
                val changes = flow.compared(read, { id -> rows.firstOrNull { s -> s.id == id }?.label ?: id },
                    { id, v -> resetValueText(rows.firstOrNull { s -> s.id == id }, v) })
                UsbLog.line("reset: ${changes.size} change(s) against the copy")
                resetUi = ResetUi.Result(changes, sent.note, requireNotNull(resetFile).name)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                UsbLog.line("reset failed: ${e.message}")
                val sent = sentOut()
                resetUi = ResetUi.Failed(FailureText.of(e), sent, sent && flow.backup != null, resetFile?.name)
            } finally {
                if (held) busy = false
            }
            if (sentOut()) reloadAfterReset()
        }
    }

    /** The WalkPlay counterpart of [restoreAfterFactoryReset]: the copy goes back through the session's ordinary write; the gain mode and the balance are read only for the app, so they are listed, not written. */
    private fun restoreWalkPlayAfterReset(flow: WalkPlayResetFlow) {
        val backup = flow.backup
        val profile = resetTarget?.walkplayProfile
        val state = resetUi
        val allowed = state is ResetUi.Result || (state is ResetUi.Failed && state.canRestore)
        if (backup == null || profile == null || !allowed || !WalkPlayReset.enabled(profile) || resetRunning) return
        val file = resetFile?.name
        resetUi = ResetUi.Restoring
        resetJob = scope.launch {
            var held = false
            try {
                val d = awaitDacBack(RESET_BACK_MS) ?: throw AppFailure(UiText.res(R.string.reset_failure_not_connected_kept), "The DAC is not connected; the copy is kept.")
                if (!takeDacForReset()) throw AppFailure(UiText.res(R.string.reset_failure_busy_kept), "Contour is still working on the DAC; the copy is kept.")
                busy = true
                held = true
                val r = client.restoreWalkPlayAfterReset(d, backup)
                if (flow.step == WalkPlayResetFlow.Step.COMPARED) flow.restored()
                UsbLog.line("reset: restore ${if (r.ok) "OK" else "NOT FULLY READ BACK"}")
                resetUi = ResetUi.Restored(r.lines, r.ok)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                UsbLog.line("restore failed: ${e.message}")
                resetUi = ResetUi.Failed(FailureText.of(e), true, true, file)
            } finally {
                if (held) busy = false
            }
            reloadAfterReset()
        }
    }

    /** The DAC holds something else now (reset or restore): the next read opens its content in the editor again, scans the slots and re-reads the settings. */
    private fun reloadAfterReset() {
        if (!resetReplugged || link != Link.CONNECTED) return
        openPending = true
        read()
        readSettings()
    }

    /** The one action after a reset: writes the saved copy back (slot names, slot EQs, settings, the slot the DAC was on), each read back as saved. */
    fun restoreAfterFactoryReset() {
        walkPlayResetFlow?.let { return restoreWalkPlayAfterReset(it) }
        val flow = resetFlow
        val backup = flow?.backup
        val config = resetTarget?.fiio
        val state = resetUi
        val allowed = state is ResetUi.Result || (state is ResetUi.Failed && state.canRestore)
        if (flow == null || backup == null || config == null || !allowed || !FiioReset.enabledInApp(config) || resetRunning) return
        val file = resetFile?.name
        resetUi = ResetUi.Restoring
        resetJob = scope.launch {
            var held = false
            try {
                // A reset whose replug did not happen (the wait ran out) gets it now: the saved copy is not written to a controller that 0x21 left running.
                if (!resetReplugged) {
                    resetUi = ResetUi.Running(ResetUi.Step.REPLUG)
                    awaitReplug() ?: throw AppFailure(UiText.res(R.string.reset_failure_not_replugged_kept), "The DAC was not unplugged and plugged back in; the copy is kept.")
                    resetUi = ResetUi.Restoring
                }
                val d = awaitDacBack(RESET_BACK_MS) ?: throw AppFailure(UiText.res(R.string.reset_failure_not_connected_kept), "The DAC is not connected; the copy is kept.")
                if (!takeDacForReset()) throw AppFailure(UiText.res(R.string.reset_failure_busy_kept), "Contour is still working on the DAC; the copy is kept.")
                busy = true
                held = true
                val r = client.restoreAfterReset(d, backup)
                if (flow.step == FiioResetFlow.Step.COMPARED) flow.restored()
                UsbLog.line("reset: restore ${if (r.ok) "OK" else "NOT FULLY READ BACK"}")
                resetUi = ResetUi.Restored(r.lines, r.ok)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                UsbLog.line("restore failed: ${e.message}")
                resetUi = ResetUi.Failed(FailureText.of(e), true, true, file)
            } finally {
                if (held) busy = false
            }
            reloadAfterReset()
        }
    }

    companion object {
        /** How long the DAC has after a reset to come back on the bus (the next two tries get half of it each). */
        private const val RESET_BACK_MS = 60_000L
        /** How long SAVING TO DAC stays after a transfer ends, so the fill is seen to reach the end. */
        private const val SETTLE_MS = 250L
        /** A simulated DAC (`--es simulate`) takes this long to be "plugged back in" after a FiiO reset. */
        private const val SIM_REPLUG_MS = 2_500L
        /** An Allegro write ended at SAVE: how long the DAC has to come back and be read, how often a read is tried, and when a read counts as proof although the DAC was never seen leaving. */
        private const val VERIFY_TIMEOUT_MS = 45_000L
        /** How long the system's USB permission dialog after SAVE may stay open before the wait gives up (it does not count against [VERIFY_TIMEOUT_MS]). */
        private const val VERIFY_PERMISSION_MAX_MS = 180_000L
        private const val VERIFY_POLL_MS = 1_000L
        private const val SAVE_NO_DETACH_MS = 8_000L
        /** The least time between two queued settings writes ([drainSettings]): the K13 R2R's 300 ms between writes, the most any supported DAC asks for. */
        private const val SETTING_QUEUE_GAP_MS = 300L
        /** The read asked again after the DAC comes back: the first try, the gap between tries, how many, how long a busy controller is waited for, how long a read has to answer. */
        private const val REREAD_FIRST_MS = 800L
        private const val REREAD_GAP_MS = 2_500L
        private const val REREAD_ATTEMPTS = 4
        private const val REREAD_BUSY_MAX_MS = 15_000
        private const val REREAD_ANSWER_MS = 2_500L
        private const val ACTION_USB_PERMISSION = "io.github.chronosauros.contour.USB_PERMISSION"
    }
}
