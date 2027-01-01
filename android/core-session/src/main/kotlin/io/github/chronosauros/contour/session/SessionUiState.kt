package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.device.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class BusyKind { READ, SEND, SETTING, SCAN, SELECT, RENAME, AB, RESET, PROBE, VERIFY }

enum class FailureCode {
    EPOCH_MISMATCH, UNIT_MISMATCH, SLOT_MISMATCH, FINGERPRINT_MISMATCH, SLOT_NOT_USER,
    READ_ONLY_TRANSPORT, PLATFORM_BLOCKED, RAM_AB_NOT_PROVEN, FRAME_FORBIDDEN,
    PERSISTENT_FRAME_IN_TEMP_RAM, UNVERIFIABLE_PLATFORM, TOKEN_USED, SETTING_NOT_WRITABLE,
    TIMEOUT, LINK_CLOSED, MISMATCH, NOT_CONFIRMED, AMBIGUOUS, PERMISSION_REQUIRED,
    INVALID_PROFILE, FIRMWARE_WITHOUT_EQ, CANCELLED, IO;

    companion object {
        fun from(code: WriteRefusalCode) = valueOf(code.name)
    }
}

data class SessionFailure(
    val code: FailureCode,
    val operation: BusyKind? = null,
    val actualSlot: Int? = null,
    val expectedSlot: Int? = null,
    val issues: List<String> = emptyList(),
) {
    companion object {
        fun from(error: Throwable, operation: BusyKind? = null): SessionFailure {
            val mismatch = (error as? SlotMismatchException) ?: (error.cause as? SlotMismatchException)
            if (mismatch != null)
                return SessionFailure(FailureCode.SLOT_MISMATCH, operation, mismatch.actual, mismatch.expected)
            return SessionFailure(codeOf(error), operation)
        }

        private fun codeOf(error: Throwable) = when (error) {
            is WriteRefusedException -> FailureCode.from(error.code)
            is TimeoutCancellationException, is LinkTimeoutException -> FailureCode.TIMEOUT
            is FirmwareWithoutEqException -> FailureCode.FIRMWARE_WITHOUT_EQ
            is LinkClosedException -> FailureCode.LINK_CLOSED
            is CancellationException -> FailureCode.CANCELLED
            else -> FailureCode.IO
        }
    }
}

data class EffectiveSetting(val spec: SettingSpec, val writable: Boolean) {
    val quietAudioRequired get() = spec.quietAudioRequired
}

data class EffectiveCapabilities(
    val canWrite: Boolean,
    val readOnly: Boolean,
    val requiresTesterWatch: Boolean,
    val slots: SlotSpec,
    val settings: List<EffectiveSetting>,
    val abMode: AbMode,
    val canReset: Boolean,
    val canSelect: Boolean,
    val bandCount: Int,
    val resetNeedsReplug: Boolean = false,
    val canRename: Boolean = false,
    val fixed48kStreamNote: Boolean = false,
    val resetPolicy: ResetPolicy = ResetPolicy(),
    val canRecoverReset: Boolean = false,
    /** Factory banks a slot selection may show. The write destinations stay [SlotSpec.user]. */
    val selectablePresets: Set<Int> = emptySet(),
    /** [BoundDevice.uac2Control] of the attached USB identity, while it is read only. */
    val uac2Control: String? = null,
    /** What else changes the sound on this DAC, always the whole list for the model; empty for a DAC without effects. */
    val effects: List<EffectState> = emptyList(),
) {
    companion object {
        internal fun of(c: Connection, state: DacState, channel: ReleaseChannel, platform: String,
                        resetFlow: ResetFlow, preampUnsure: Boolean): EffectiveCapabilities {
            val device = c.binding.device
            val record = device.record
            val route = c.candidate.route
            val limits = route.platformLimits[platform].orEmpty()
            fun blocked(op: String) = op in limits || "no-$op" in limits
            val ro = route.readOnly || c.candidate.usb?.readOnly == true || state.readOnly ||
                limits.any { it == "*" || it == "read-only" || it == "no-write" }
            val user = state.activeSlot?.let { it.kind == SlotKind.USER && it.index in record.slots.user } == true
            val write = !ro && user && !blocked("write") && Families.eqAvailable(device, state)
            val select = !ro && !blocked("select-slot") && Families.canSelect(device)
            val settingContext = user || record.slots.isStock(state.activeSlot) ||
                state.activeSlot == null && record.slots.user.isEmpty()
            val settings = record.settings.map {
                EffectiveSetting(it, !ro && settingContext && it.storedWritable.value && !blocked(it.id) &&
                    Families.settingAvailable(device, route, it.id))
            }
            val mode = when {
                !write -> AbMode.NONE
                record.ab.mode == AbMode.RAM && record.ab.ramWrite == RamWriteStatus.PROVEN &&
                    !record.ab.evidence.isNullOrBlank() && !blocked("temp-ram") && !preampUnsure &&
                    // Something B would change: a gain, or a pass filter on a DAC whose B replaces it.
                    state.bands.any { it.enabled && (it.gainDb != 0.0 || it.type.isPass && device.abFlattensPass) } &&
                    (device.abFlattensPass || state.bands.none { it.type.isPass }) -> AbMode.RAM
                select && Families.canVisit(c) && record.ab.mode == AbMode.SLOT_OPT_IN && record.slots.user.size >= 3 -> AbMode.SLOT_OPT_IN
                else -> AbMode.NONE
            }
            val watch = device.requiresTesterWatch ||
                (channel != ReleaseChannel.RELEASE && record.tested.hardwareProofs.isEmpty())
            val resetPolicy = Families.resetPolicy(device, channel)
            val reset = c.guard.session.reset.takeIf { resetPolicy.offered }
            return EffectiveCapabilities(write, ro, watch, record.slots, settings, mode,
                !ro && user && !blocked("reset") && !blocked("restore") && reset != null,
                select, Families.bandCount(device), reset is ReplugResetDriver,
                select && route.kind == TransportKind.USB_HID && record.slots.namesMode == NamesMode.DEVICE &&
                    state.localNameKey == null && !blocked("rename-slot"),
                fixed48kStreamNote = !ro && Families.assumes48kStream(record),
                resetPolicy = resetPolicy,
                canRecoverReset = reset is ReplugResetDriver && resetPolicy.enabled && !ro &&
                    !blocked("reset") && !blocked("restore") && select && resetFlow.hasSavedCopy(c),
                selectablePresets = if (select) device.selectableStockSlots else emptySet(),
                uac2Control = ((device as? EndpointBinding)?.onEndpoint(c.unit, route, c.candidate.usb) ?: device)
                    .uac2Control.takeIf { ro }, effects = Families.effects(device, state))
        }
    }
}

data class SessionUiState(
    val hub: HubState = HubState.Disconnected,
    val busy: BusyKind? = null,
    val ab: AbState = AbState.Idle,
    val reset: ResetState = ResetState.Idle,
    val testerWatch: TesterWatchState = TesterWatchState.Idle,
    val scan: SlotScanState = SlotScanState.Idle,
    /** USER banks as this host last read them on this DAC, by slot. To show at once, never to compare a write with. */
    val slotMemory: Map<Int, DacState> = emptyMap(),
    val capabilities: EffectiveCapabilities? = null,
    val verification: VerificationResult? = null,
    val failure: SessionFailure? = null,
    /** Counts fresh reads even when every register is unchanged. */
    val readRevision: Long = 0,
    val testerFrames: List<LogEntry> = emptyList(),
)

/** Only the runner lane publishes. A retired operation must never replace a new epoch's state. */
internal class SessionPresentation {
    private val mutable = MutableStateFlow(SessionUiState())
    val state = mutable.asStateFlow()
    var value: SessionUiState
        get() = mutable.value
        set(next) { mutable.value = next }

    fun verdict(result: VerificationResult, kind: BusyKind, expectedSlot: Int? = null) {
        val actual = (result as? VerificationResult.Mismatch)?.readBack?.activeSlot?.index
        if (actual != null && expectedSlot != null && actual != expectedSlot) {
            value = value.copy(verification = result,
                failure = SessionFailure(FailureCode.SLOT_MISMATCH, kind, actual, expectedSlot))
            return
        }
        val code = when (result) {
            is VerificationResult.Mismatch -> FailureCode.MISMATCH
            is VerificationResult.NotConfirmed -> FailureCode.NOT_CONFIRMED
            else -> null
        }
        value = value.copy(verification = result, failure = code?.let { SessionFailure(it, kind) })
    }

    suspend fun <T> during(kind: BusyKind, block: suspend () -> T): T {
        val start = value.hub
        // Do not carry success into a new write. A/B exit still needs the RAM warning.
        val writing = kind == BusyKind.SEND || kind == BusyKind.SETTING || kind == BusyKind.AB || kind == BusyKind.RESET
        value = value.copy(busy = kind, failure = null,
            verification = value.verification.takeUnless { writing && it is VerificationResult.Verified })
        try {
            return block()
        } catch (error: Exception) {
            if (value.hub === start || value.hub is HubState.Connected)
                value = value.copy(failure = SessionFailure.from(error, kind))
            throw error
        } finally {
            value = value.copy(busy = null)
        }
    }
}

internal fun refuse(code: WriteRefusalCode): Nothing = throw WriteRefusedException(code, code.name)
