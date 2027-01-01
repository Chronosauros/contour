package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.core.Profile

interface BoundDevice {
    val record: DeviceRecord
    /** Additional watch requested by a driver feature, independent of channel and transport checks. */
    val requiresTesterWatch: Boolean get() = false
    /** Factory banks that an explicit slot selection may make current. Never an EQ, name or RAM target. */
    val selectableStockSlots: Set<Int> get() = emptySet()
    /** The vendor app that sets UAC 2.0, when this USB identity takes no EQ because of its UAC mode. */
    val uac2Control: String? get() = null
    /** A/B's B writes a LOW or HIGH PASS as a PEAK at 0 dB. Without it an EQ with a pass filter has no A/B. */
    val abFlattensPass: Boolean get() = false
}

/** Resolve the concrete enumeration before classifying a frame or opening a session. */
interface EndpointBinding : BoundDevice {
    fun onEndpoint(unit: UnitIdentity, route: TransportSpec, usbId: UsbIdSpec?): BoundDevice
}

/** A backup may need a USER selection before each read. No other mutation is authorized. */
interface BackupSlotSelector {
    fun isUserSelection(frame: WireFrame): Boolean
}

enum class SlotKind { USER, STOCK, BYPASS }
data class SlotRef(val index: Int, val kind: SlotKind)

/** A known factory selection can be the context of a device setting, never an EQ target. */
fun SlotSpec.isStock(slot: SlotRef?): Boolean = slot != null && slot.kind == SlotKind.STOCK &&
    slot.index in stock && slot.index !in user && slot.index !in bypass

/** Optional editor curve when the playing filters differ from the raw bank representation. */
data class PlaybackEq(val bands: List<Band>, val preampDb: Double)

/** 1.9 editor association only. Never use for write authorization, verification or ON DAC. */
data class LegacyProfileLink(val slot: Int, val comparison: String)

data class DacState(
    val unit: UnitIdentity,
    val activeSlot: SlotRef?,
    val bands: List<Band>,
    val preampDb: Double?,
    val settings: Map<String, Int> = emptyMap(),
    val fingerprint: String,
    val readOnly: Boolean = false,
    val slotNames: Map<Int, String> = emptyMap(),
    /** Used only to migrate a local label. Never a token, profile match or verification key. */
    val localNameKey: String? = null,
    val importIssues: List<String> = emptyList(),
    val notices: List<String> = emptyList(),
    /** Display-only status by setting ID. A reply can have a note without a numeric value. */
    val settingNotes: Map<String, String> = emptyMap(),
    /** For display and import only. Never a source of write authority or verification. */
    val playback: PlaybackEq? = null,
    val legacyProfileLink: LegacyProfileLink? = null,
    /** Original observation when a driver can infer a USER number or normalize Q after SAVE. */
    val slotReadback: ExpectedState? = null,
    /** [settings] is empty because they are still to be read, not because the DAC did not answer. */
    val settingsUnread: Boolean = false,
    /** False when the registers rule out a profile match even if the displayed curves agree. */
    val canMatchProfile: Boolean = true,
) {
    val slotInferred get() = slotReadback != null && slotReadback.slot != activeSlot?.index

    /** The same bank with the same EQ. Settings that arrive later do not make it another read. */
    fun sameEq(other: DacState): Boolean =
        copy(settings = other.settings, settingNotes = other.settingNotes, settingsUnread = other.settingsUnread) == other
}

const val FIRMWARE_NOTE = "firmware"

/** Only an answered version query can supply this display value. */
fun firmwareNote(version: String?): Map<String, String> =
    if (version.isNullOrBlank() || version.any { it.code !in 0x20..0x7e }) emptyMap()
    else mapOf(FIRMWARE_NOTE to version)

sealed interface WritePlan {
    /** Fingerprint of the quantized target. Preserve the source profile and raw readback. */
    data class Ready(
        val slot: SlotRef,
        val fingerprint: String,
        val verification: VerificationPolicy,
        val plannedDeparture: Departure.Planned? = null,
        val summary: String = "",
    ) : WritePlan

    data class Rejected(val issues: List<String>) : WritePlan
}

data class AppliedWrite(
    val framesSent: Int,
    val verification: VerificationPolicy,
    val plannedDeparture: Departure.Planned? = null,
)

open class SlotMismatchException(val actual: Int, val expected: Int, message: String = "Slot differs") :
    IllegalArgumentException(message)

enum class NotConfirmedKind { UNKNOWN, TIMEOUT, PERMISSION, SILENT }

sealed interface VerificationResult {
    data class Verified(val state: DacState) : VerificationResult
    data class Mismatch(val reason: String, val readBack: DacState) : VerificationResult
    data class NotConfirmed(
        val reason: String,
        val kind: NotConfirmedKind = NotConfirmedKind.UNKNOWN,
        val waitedSeconds: Int? = null,
    ) : VerificationResult
    data object UnverifiedTempRam : VerificationResult
}

/** [readBack]: the DAC was asked for every band that left and answered with it. */
data class TempResult(val framesSent: Int, val readBack: Boolean = false)
data class ProbeResult(val family: FamilyId, val summary: String, val frames: List<LogEntry>)

data class RestoreSetting(val id: String, val label: String, val value: Int)
data class ResetRestoreResult(
    val lines: List<String>, val ok: Boolean, val finalSetting: RestoreSetting? = null,
)
class InexactBackupException : IllegalStateException("Reset backup did not round-trip")

interface ResetDriver {
    @GuardedWrite suspend fun captureBackup(): ByteArray

    /** On a failed return only, pass out a complete image for separate storage, then
     * rethrow the failure (including cancellation). Only a normal return can arm reset. */
    @GuardedWrite
    suspend fun captureBackup(onUnconfirmed: (ByteArray) -> Unit): ByteArray = captureBackup()
    @GuardedWrite suspend fun factoryClear(onSent: () -> Unit): List<String>
    @GuardedWrite suspend fun restore(backup: ByteArray): ResetRestoreResult
}

interface FamilyDriver {
    val id: FamilyId
    val transports: Set<TransportKind>
    fun bind(record: DeviceRecord): BoundDevice
    fun bind(record: DeviceRecord, enabledFeatures: Set<String>): BoundDevice = bind(record)
    fun classifyFrame(device: BoundDevice, frame: WireFrame): FrameClass
    /** Bytes containing user text. The guard zeroes them only in the diagnostic copy. */
    fun privateBytes(frame: WireFrame): IntRange? = null
    suspend fun probe(link: ReportLink): ProbeResult?
    fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession
}

/** Freeze the active rows before device-specific padding, counting and preamp calculation.
 * Non-finite input is invalid even in a row that would otherwise be omitted. */
fun Profile.forDeviceWrite(): Profile? {
    if (preampDb?.isFinite() == false) return null
    val active = bands.filter {
        if (!it.freqHz.isFinite() || !it.gainDb.isFinite() || !it.q.isFinite()) return null
        it.enabled
    }
    return copy(bands = active)
}

/** A/B changes only active gains from the last read. A full RAM curve is a separate operation. */
interface RamComparisonWriter {
    @GuardedWrite suspend fun writeComparison(target: List<Band>): TempResult
}

/** The B of RAM A/B: every gain of [this] at 0 dB. A pass filter has no gain that would flatten it, so it becomes a PEAK. */
fun List<Band>.flattened(): List<Band> = map {
    if (it.enabled) it.copy(type = if (it.type.isPass) FilterType.PEAK else it.type, gainDb = 0.0) else it
}

interface SlotNameWriter {
    @GuardedWrite suspend fun renameUserSlot(slot: Int, name: String): String
}

fun DeviceSession.matchesRegisters(profile: Profile, slot: SlotRef, current: DacState): Boolean {
    val plan = planWrite(profile, slot, current)
    return plan is WritePlan.Ready && plan.slot == slot && plan.fingerprint == current.fingerprint
}

interface DeviceSession {
    /** Optional history for the opening read only. Never substitutes for destination selection. */
    fun useColdSlotHistory(fingerprints: Map<Int, String>) {}
    suspend fun readState(): DacState
    fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan
    /** Display only. Some devices can play the profile with a different register encoding. */
    fun matchesPlayback(profile: Profile, slot: SlotRef, current: DacState): Boolean =
        matchesRegisters(profile, slot, current)
    @GuardedWrite suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite
    fun verifyWrite(plan: WritePlan.Ready, readBack: DacState): VerificationResult
    @GuardedWrite suspend fun writeTempRam(bands: List<Band>): TempResult
    @GuardedWrite suspend fun selectSlot(slot: SlotRef): DacState
    fun settingDeparture(id: String, value: Int): Departure.Planned? = null
    @GuardedWrite suspend fun writeSetting(id: String, value: Int): AppliedWrite
    val reset: ResetDriver?
    fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad>
}

/** A read in two parts. The EQ that plays and the slot names come first, so nobody waits for the settings. */
interface StagedReader {
    /** Everything but the settings. The result says [DacState.settingsUnread]. */
    suspend fun readPlaying(): DacState

    /** The last read with its settings. Null when [stop] ended it: nothing changed, ask again later.
     * [stop] is asked between complete exchanges only. */
    suspend fun readSettings(stop: () -> Boolean): DacState?
}

/** Banks a driver can read next to the one that plays. Reads and USER selections only, never an EQ, name or setting. */
interface SlotReader {
    val backgroundSlots: Set<Int>
    /** The DAC plays the bank while it is read, so the person hears it. */
    val switchesSlot: Boolean

    /**
     * Reads [slots] one after another and ends on the bank that played before, also when [stop] ends it early.
     * [stop] is asked between complete exchanges only. A bank that cannot be decoded is skipped. [onRead] gets
     * each bank in the same form as [remembered]. The result is the state that plays now: the last read itself,
     * or the same EQ with a USER number that this visit established. Throws if the DAC is not back on its bank.
     */
    @GuardedWrite
    suspend fun visitSlots(slots: List<Int>, stop: () -> Boolean, onRead: (DacState) -> Unit): DacState

    /** Back to the bank an interrupted visit left, then the EQ that plays there. */
    @GuardedWrite suspend fun returnToSlot(slot: Int): DacState

    /** A stored [fingerprint] as a curve to show. Never a source of write authority or verification. */
    fun remembered(slot: Int, fingerprint: String): DacState?

    /** Display only, like [DeviceSession.matchesPlayback], for a [remembered] bank. */
    fun matchesRemembered(profile: Profile, bank: DacState): Boolean
}

/** Optional continuation for a write whose readback first needs a guarded RAM selection.
 * Only the returned session can transmit mutations. The old session holds the frozen plan. */
interface ReturnVerifier {
    @GuardedWrite
    suspend fun verifyAfterReturn(plan: WritePlan.Ready, returned: DeviceSession): VerificationResult
}

/** Bus observations from the platform, relative to the instant the reset was sent. */
data class ReplugEvidence(
    val detachesAtSend: Int, val detachesNow: Int,
    val attachesAtSend: Int, val attachesNow: Int, val sawMissing: Boolean,
)

/** A reset which requires a physical unplug before any comparison or restore. */
interface ReplugResetDriver : ResetDriver {
    /** Compare a confirmed capture from app storage. Never issue another reset ticket. */
    @GuardedWrite
    suspend fun compareSaved(backup: ByteArray, evidence: ReplugEvidence): List<String>

    @GuardedWrite
    suspend fun compareAfterReplug(previous: ReplugResetDriver, evidence: ReplugEvidence): List<String>
}
