package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.VerificationPolicy.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*

@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
annotation class GuardedWrite

enum class VerificationPolicy {
    READ_BACK_AND_COMPARE, RECONNECT_THEN_VERIFY, RAM_TEMPORARY_NO_READ_BACK, PLATFORM_UNVERIFIABLE,
}

enum class WriteRefusalCode {
    EPOCH_MISMATCH, UNIT_MISMATCH, SLOT_MISMATCH, FINGERPRINT_MISMATCH, SLOT_NOT_USER,
    READ_ONLY_TRANSPORT, PLATFORM_BLOCKED, RAM_AB_NOT_PROVEN, FRAME_FORBIDDEN,
    PERSISTENT_FRAME_IN_TEMP_RAM, UNVERIFIABLE_PLATFORM, TOKEN_USED, SETTING_NOT_WRITABLE,
}

class WriteRefusedException(val code: WriteRefusalCode, message: String) : RuntimeException(message)

sealed interface GuardedWriteOutcome {
    data object SkippedIdentical : GuardedWriteOutcome
    data class Completed(val applied: AppliedWrite, val verification: VerificationResult) : GuardedWriteOutcome
    data class AwaitingReturn(val applied: AppliedWrite, val departure: Departure.Planned) : GuardedWriteOutcome
}

/**
 * One guard per enumeration. The caller serializes the whole operation, including suspension and
 * verification. The physical adapter checks its handle on every transfer. An alternate USB ID
 * must be resolved at attach time, before the driver receives its wrapped link.
 */
@OptIn(GuardedWrite::class)
class WriteGuard(
    driver: FamilyDriver,
    device: BoundDevice,
    link: DeviceLink,
    private val epoch: Long,
    private val unit: UnitIdentity,
    private val route: TransportSpec,
    private val platform: String,
    private val usbId: UsbIdSpec? = route.usb?.takeIf { route.altIds.isEmpty() },
    val log: WireRingLog = WireRingLog(),
    private val savedReset: (() -> ByteArray?)? = null,
    private val registerDeparture: ((Departure.Planned) -> Unit)? = null,
    /** [unsavedRam] left by an earlier connection or an earlier run of the app: the DAC may have kept its power since. */
    carriedRam: String? = null,
    /**
     * Before the first frame after which the RAM must not be saved as it stands (B, or a muted send): the EQ it leaves, and what goes out
     * ([tempFingerprint] of B, or the plan's). The caller keeps them past this guard.
     */
    private val owing: (a: String, b: String) -> Unit = { _, _ -> },
    /** Before the first frame of an EQ that will be saved. */
    private val writing: () -> Unit = {},
) {
    private val record = device.record
    private val endpoint = (device as? EndpointBinding)?.onEndpoint(unit, route, usbId) ?: device
    private val gate = FrameGate(driver, endpoint, log)
    private var lastRead: DacState? = null
    /** Immutable metadata for the read bound to a backup gesture. */
    val lastReadTarget: ExpectedState? get() = lastRead?.let { ExpectedState(it.activeSlot?.index, it.fingerprint) }
    // A RAM read can match an unsaved curve. Never skip its subsequent explicit save.
    private var temporaryActive = carriedRam != null
    // The EQ the DAC had, while its RAM may hold something else (B, a way back that failed, or a muted send that did not verify).
    // A setting's or a name's save would store that too, so only reads and a whole verified EQ pass until the DAC is A again.
    var unsavedRam: String? = carriedRam
        private set
    // The bands of that A, known where this guard wrote B itself.
    private var unsavedBands: List<Band>? = null
    private val delegate: DeviceSession
    val hasReturnVerifier: Boolean get() = delegate is ReturnVerifier
    private var awaiting: WritePlan.Ready? = null
    val session: DeviceSession

    init {
        require(driver.id == record.family && unit.recordId == record.id)
        require(route in record.transports && route.kind in driver.transports)
        require(platform.isNotBlank() && platform == platform.trim().lowercase())
        require(record.timing.minWriteGapMs >= 0)
        val guarded = when (link) {
            is DeviceLink.UsbHid -> {
                require(route.kind == TransportKind.USB_HID)
                require(usbId != null && (usbId == route.usb || usbId in route.altIds))
                DeviceLink.UsbHid(GuardedReportLink(link.link, gate))
            }
            is DeviceLink.BtRfcomm -> {
                require(route.kind == TransportKind.BT_RFCOMM && usbId == null)
                DeviceLink.BtRfcomm(GuardedPacketLink(link.link, gate))
            }
            is DeviceLink.BleGatt -> throw UnsupportedOperationException("GATT has no guarded driver yet")
        }
        delegate = driver.openSession(endpoint, guarded)
        session = object : DeviceSession by delegate {
            override suspend fun readState(): DacState {
                lastRead = null
                return delegate.readState().also {
                    lastRead = it
                    if (it.fingerprint == unsavedRam) unsavedRam = null
                }
            }
        }
    }

    private val slotReader get() = delegate as? SlotReader
    val staged: Boolean get() = delegate is StagedReader
    val backgroundSlots: Set<Int> get() = slotReader?.backgroundSlots.orEmpty() - record.slots.stock - record.slots.bypass
    val switchesSlot: Boolean get() = slotReader?.switchesSlot == true
    fun remembered(slot: Int, fingerprint: String): DacState? = slotReader?.remembered(slot, fingerprint)
    fun matchesRemembered(profile: Profile, bank: DacState): Boolean =
        slotReader?.matchesRemembered(profile, bank) == true

    suspend fun readPlaying(): DacState {
        val reader = delegate as? StagedReader ?: return session.readState()
        lastRead = null
        return reader.readPlaying().also { lastRead = it }
    }

    /** No gate mode: a frame that is not a read is refused. */
    suspend fun readSettings(current: DacState, stop: () -> Boolean): DacState? {
        val reader = delegate as? StagedReader ?: refuse(FRAME_FORBIDDEN)
        if (lastRead !== current) refuse(FINGERPRINT_MISMATCH)
        val read = reader.readSettings(stop) ?: return null
        if (!read.sameEq(current)) refuse(FINGERPRINT_MISMATCH)
        lastRead = read
        return read
    }

    /**
     * Banks read without a gesture. [WireMode.BACKUP] refuses every frame except reads and USER selections, so this can
     * change what plays for a moment and nothing the DAC stores. The caller decides when that is acceptable.
     */
    suspend fun visitSlots(current: DacState, slots: List<Int>, stop: () -> Boolean, onRead: (DacState) -> Unit): DacState =
        selectionOnly(current) { reader ->
            if (slots.any { it !in backgroundSlots }) refuse(SLOT_NOT_USER)
            reader.visitSlots(slots, stop, onRead)
        }

    suspend fun returnToSlot(current: DacState, slot: Int): DacState = selectionOnly(current) { reader ->
        if (slot !in backgroundSlots) refuse(SLOT_NOT_USER)
        reader.returnToSlot(slot)
    }

    private suspend fun selectionOnly(current: DacState, visit: suspend (SlotReader) -> DacState): DacState {
        val reader = slotReader ?: refuse(FRAME_FORBIDDEN)
        if (lastRead !== current) refuse(FINGERPRINT_MISMATCH)
        if (temporaryActive || backup != null) refuse(TOKEN_USED)
        if (reader.switchesSlot) {
            requireWritableTransport()
            if (route.platformLimits[platform].orEmpty().any {
                    it in setOf("*", "read-only", "no-write", "select-slot", "no-select-slot")
                }) refuse(PLATFORM_BLOCKED)
        }
        // A failed visit can leave the DAC on another bank. A read by number cannot.
        if (reader.switchesSlot) lastRead = null
        val state = gate.during(WireMode.BACKUP) { visit(reader) }
        if (state.unit != unit) refuse(UNIT_MISMATCH)
        lastRead = state
        return state
    }

    val readbackEvidence get() = gate.evidence
    val unansweredReadback get() = gate.unansweredReadback

    /** Missing data is not a measured difference. The written row always needs
     * its own reply, even if this unit never answered it in ordinary reads. */
    fun confirmation(
        result: VerificationResult, previous: WriteGuard? = null, settingId: String? = null,
    ): VerificationResult =
        if (gate.evidence.silent(previous?.readbackEvidence?.answeredOptional.orEmpty(), settingId))
            VerificationResult.NotConfirmed("Missing readback reply", NotConfirmedKind.SILENT)
        else result

    fun requireCompletedReadback(previous: WriteGuard? = null) {
        if (gate.evidence.silent(previous?.readbackEvidence?.answeredOptional.orEmpty()))
            throw LinkTimeoutException("Missing readback reply")
    }

    fun requireWritableTransport() {
        if (route.readOnly || usbId?.readOnly == true || lastRead?.readOnly == true) refuse(READ_ONLY_TRANSPORT)
    }
    private fun authorize(
        token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity,
        transport: TransportSpec,
        platform: String,
        session: DeviceSession,
        slot: SlotRef?,
        fingerprint: String,
        operation: String,
        state: DacState,
        forSetting: Boolean = false,
    ) {
        if (token.epoch != currentEpoch || currentEpoch != epoch) refuse(EPOCH_MISMATCH)
        if (token.unit != currentUnit || currentUnit != unit || this.session !== session || state.unit != unit) {
            refuse(UNIT_MISMATCH)
        }
        requireWritableTransport()
        if (transport.readOnly || state.readOnly) refuse(READ_ONLY_TRANSPORT)
        if (transport != route) refuse(UNIT_MISMATCH)
        if (token.slot != slot?.index) refuse(SLOT_MISMATCH)
        if (slot == null && record.slots.user.isNotEmpty()) refuse(SLOT_MISMATCH)
        // A setting is bound to the active read. Only a slot operation targets bank contents.
        if (forSetting && lastRead != null && lastRead?.activeSlot != slot) refuse(SLOT_MISMATCH)
        val onPreset = forSetting && state === lastRead && record.slots.isStock(slot)
        // A declared factory bank can be made current. Selection changes no contents; every write below still needs USER.
        val selectsPreset = operation == "select-slot" && record.slots.isStock(slot) &&
            slot?.index in endpoint.selectableStockSlots
        if (!onPreset && !selectsPreset && slot != null && (slot.kind != SlotKind.USER || slot.index !in record.slots.user ||
                slot.index in record.slots.stock || slot.index in record.slots.bypass)
        ) refuse(SLOT_NOT_USER)
        if (fingerprint.isBlank() || token.approvedFingerprint != fingerprint) refuse(FINGERPRINT_MISMATCH)
        val blocked = route.platformLimits[platform].orEmpty()
        if (platform != this.platform || blocked.any {
                it == "*" || it == "read-only" || it == "no-write" || it == operation || it == "no-$operation"
            }
        ) refuse(PLATFORM_BLOCKED)
        token.consume()
    }

    suspend fun applyWrite(
        token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity,
        transport: TransportSpec,
        platform: String,
        plan: WritePlan.Ready,
        currentState: DacState,
        session: DeviceSession,
        /** Equal registers do not prove that the DAC plays them as it would after this write. */
        mustWrite: Boolean = false,
    ): GuardedWriteOutcome {
        authorize(token, currentEpoch, currentUnit, transport, platform, session, plan.slot,
            plan.fingerprint, "write", currentState)
        if (record.persistence.writeMode == WriteMode.SAVE_DISCONNECTS && plan.verification != RECONNECT_THEN_VERIFY) {
            refuse(UNVERIFIABLE_PLATFORM)
        }
        val expected = ExpectedState(plan.slot.index, plan.fingerprint)
        validatePolicy(plan.verification, plan.plannedDeparture, expected)
        // SendFlow reads the DAC again before it brings a plan that equals [currentState].
        if (!temporaryActive && !mustWrite && plan.fingerprint == currentState.fingerprint && currentState.activeSlot == plan.slot) {
            return GuardedWriteOutcome.SkippedIdentical
        }
        writing()
        // Cut off anywhere, such a send leaves the DAC muted or short of a band.
        if (record.takesPreampIn) {
            temporaryActive = true
            owe(currentState.fingerprint, plan.fingerprint, null)
        }
        val outcome = persistent(plan.plannedDeparture, { session.applyWrite(plan) }) { readBack ->
            if (readBack.activeSlot != plan.slot || readBack.fingerprint != plan.fingerprint) {
                VerificationResult.Mismatch("Slot or profile differs", readBack)
            } else session.verifyWrite(plan, readBack)
        }
        if (outcome is GuardedWriteOutcome.Completed && outcome.verification is VerificationResult.Verified) {
            temporaryActive = false
            unsavedRam = null
        }
        if (outcome is GuardedWriteOutcome.AwaitingReturn && delegate is ReturnVerifier) awaiting = plan
        return outcome
    }

    /**
     * Continue the original HOLD once, after the hub matched a unique, timely return.
     * Only a new enumeration of the same unit on the same permitted route may select
     * the user bank for verification. A plain read never opens the mutation gate.
     */
    suspend fun verifyAfterReturn(previous: WriteGuard, plan: WritePlan.Ready): VerificationResult {
        if (epoch <= previous.epoch) refuse(EPOCH_MISMATCH)
        if (unit != previous.unit || record != previous.record || route != previous.route ||
            usbId != previous.usbId) refuse(UNIT_MISMATCH)
        if (platform != previous.platform) refuse(PLATFORM_BLOCKED)
        requireWritableTransport()
        if (previous.awaiting !== plan) refuse(FINGERPRINT_MISMATCH)
        val verifier = previous.delegate as? ReturnVerifier ?: refuse(UNVERIFIABLE_PLATFORM)
        previous.awaiting = null
        lastRead = null
        val compared = gate.during(WireMode.PERSISTENT) { verifier.verifyAfterReturn(plan, delegate) }
        val result = confirmation(compared, previous)
        if (result is VerificationResult.Verified) {
            if (result.state.unit != unit || result.state.activeSlot != plan.slot || result.state.readOnly)
                return VerificationResult.NotConfirmed("Unexpected state after return")
            lastRead = result.state
        }
        return result
    }

    suspend fun writeTempRam(
        token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity,
        transport: TransportSpec,
        bands: List<Band>,
        session: DeviceSession,
        comparison: DacState? = null,
    ): TempResult {
        if (record.ab.ramWrite != RamWriteStatus.PROVEN || record.ab.mode != AbMode.RAM ||
            record.ab.evidence.isNullOrBlank()
        ) refuse(RAM_AB_NOT_PROVEN)
        val snapshot = bands.toList()
        val state = lastRead ?: refuse(SLOT_MISMATCH)
        val writer = if (comparison == null) null else {
            if (comparison !== state) refuse(FINGERPRINT_MISMATCH)
            delegate as? RamComparisonWriter ?: refuse(RAM_AB_NOT_PROVEN)
        }
        authorize(token, currentEpoch, currentUnit, transport, platform, session, state.activeSlot,
            tempFingerprint(snapshot), "temp-ram", state)
        discardPendingReset()
        temporaryActive = true
        owe(state.fingerprint, token.approvedFingerprint, state.bands)
        return gate.during(WireMode.TEMP_RAM) {
            writer?.writeComparison(snapshot) ?: session.writeTempRam(snapshot)
        }.also { if (snapshot == unsavedBands) unsavedRam = null }
    }

    /** The first A stays: what a later, unfinished step leaves on the DAC is no A to come back to. */
    private fun owe(a: String, b: String, bands: List<Band>?) {
        if (unsavedRam != null) return
        owing(a, b)
        unsavedRam = a
        unsavedBands = bands
    }

    private data class PendingSetting(val id: String, val value: Int, val leave: Departure.Planned)
    private var pendingSetting: PendingSetting? = null

    /** DeviceHub checks ambiguity and deadline. Only a declared USB return may supply this read. */
    suspend fun verifySettingAfterReturn(previous: WriteGuard): VerificationResult {
        val pending = previous.pendingSetting ?: refuse(FINGERPRINT_MISMATCH)
        if (epoch <= previous.epoch) refuse(EPOCH_MISMATCH)
        // A declared mode change can move to another bank (routeId) of the same transport.
        if (unit.recordId != previous.unit.recordId || unit.serial != previous.unit.serial ||
            record != previous.record || route != previous.route ||
            platform != previous.platform || usbId == null || pending.leave.returnsAs.none {
                it.recordId == record.id && unit.routeId in it.routeIds && (usbId.vid to usbId.pid) in it.usbIds
            }) refuse(UNIT_MISMATCH)
        previous.pendingSetting = null
        val read = session.readState()
        val compared = when {
            read.unit != unit -> VerificationResult.Mismatch("Setting or slot differs after reconnect", read)
            pending.leave.expected.slot != null && read.activeSlot == null ->
                VerificationResult.NotConfirmed("Slot unavailable")
            read.activeSlot?.index != pending.leave.expected.slot -> VerificationResult.Mismatch("Slot differs", read)
            else -> compareSetting(read, pending.id, pending.value)
        }
        return confirmation(compared, previous, pending.id)
    }

    private fun compareSetting(read: DacState, id: String, value: Int): VerificationResult =
        when (read.settings[id]) {
            null -> VerificationResult.NotConfirmed("Setting unavailable")
            value -> VerificationResult.Verified(read)
            else -> VerificationResult.Mismatch("Setting differs", read)
        }

    suspend fun writeSetting(
        token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity,
        transport: TransportSpec,
        platform: String,
        id: String,
        value: Int,
        currentState: DacState,
        session: DeviceSession,
        plannedDeparture: Departure.Planned? = null,
        quietAudioConfirmed: Boolean = false,
    ): GuardedWriteOutcome {
        val fingerprint = settingFingerprint(id, value)
        requireSavedRam()
        authorize(token, currentEpoch, currentUnit, transport, platform, session, currentState.activeSlot,
            fingerprint, id, currentState, forSetting = true)
        val setting = record.settings.singleOrNull { it.id == id } ?: refuse(SETTING_NOT_WRITABLE)
        if (!setting.storedWritable.value) refuse(SETTING_NOT_WRITABLE)
        if (setting.quietAudioRequired && !quietAudioConfirmed) refuse(PLATFORM_BLOCKED)
        val policy = if (setting.reconnectsAfterWrite) RECONNECT_THEN_VERIFY else READ_BACK_AND_COMPARE
        if (endpoint is EndpointBinding && plannedDeparture != delegate.settingDeparture(id, value))
            refuse(UNVERIFIABLE_PLATFORM)
        validatePolicy(policy, plannedDeparture, ExpectedState(token.slot, fingerprint))
        pendingSetting = null
        val result = persistent(plannedDeparture, { session.writeSetting(id, value) }, settingId = id) { readBack ->
            compareSetting(readBack, id, value)
        }
        if (result is GuardedWriteOutcome.AwaitingReturn) pendingSetting = PendingSetting(id, value, result.departure)
        return result
    }

    // Separate gestures bind the backup, destructive operation and restore to this enumeration.
    private var backup: ByteArray? = null
    private var cleared = false

    private fun discardPendingReset() {
        if (!cleared) backup = null
    }

    suspend fun captureBackup(
        token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity,
        onUnconfirmed: (ByteArray) -> Unit = {},
    ): ByteArray {
        // The backup is restored later: it must not take B for the person's EQ.
        requireSavedRam()
        val state = lastRead ?: refuse(SLOT_MISMATCH)
        authorize(token, currentEpoch, currentUnit, route, platform, session, state.activeSlot,
            backupFingerprint(state), "reset", state)
        val reset = delegate.reset ?: refuse(FRAME_FORBIDDEN)
        backup = null
        cleared = false
        // Backup accepts reads and explicitly classified USER selections only.
        val bytes = try {
            gate.during(WireMode.BACKUP) { reset.captureBackup(onUnconfirmed) }
        } catch (failure: Exception) {
            lastRead = null
            throw failure
        }
        backup = bytes.copyOf()
        return bytes
    }

    suspend fun factoryClear(token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity, onSent: () -> Unit = {}): List<String> {
        val state = lastRead ?: refuse(SLOT_MISMATCH)
        val bytes = backup ?: refuse(FINGERPRINT_MISMATCH)
        if (cleared) refuse(TOKEN_USED)
        authorize(token, currentEpoch, currentUnit, route, platform, session, state.activeSlot,
            resetFingerprint(bytes), "reset", state)
        val reset = delegate.reset ?: refuse(FRAME_FORBIDDEN)
        lastRead = null
        cleared = true
        return gate.during(WireMode.PERSISTENT, forReset = true) { reset.factoryClear(onSent) }
    }

    suspend fun compareResetAfterReturn(previous: WriteGuard, evidence: ReplugEvidence): List<String> {
        if (epoch <= previous.epoch) refuse(EPOCH_MISMATCH)
        if (unit != previous.unit || record != previous.record || route != previous.route ||
            platform != previous.platform || usbId != previous.usbId) refuse(UNIT_MISMATCH)
        if (route.readOnly || usbId?.readOnly == true) refuse(READ_ONLY_TRANSPORT)
        val saved = previous.backup ?: refuse(FINGERPRINT_MISMATCH)
        if (!previous.cleared || backup != null) refuse(TOKEN_USED)
        val before = previous.delegate.reset as? ReplugResetDriver ?: refuse(FRAME_FORBIDDEN)
        val after = delegate.reset as? ReplugResetDriver ?: refuse(FRAME_FORBIDDEN)
        lastRead = null
        val changes = gate.during(WireMode.BACKUP) { after.compareAfterReplug(before, evidence) }
        previous.backup = null
        backup = saved
        cleared = true
        return changes
    }

    /** Rebind only the store's exact image after a fresh physical return. This grants no reset ticket. */
    suspend fun compareSavedReset(previous: WriteGuard, evidence: ReplugEvidence, saved: ByteArray): List<String> {
        if (epoch <= previous.epoch) refuse(EPOCH_MISMATCH)
        if (unit != previous.unit || record != previous.record || route != previous.route ||
            platform != previous.platform) refuse(UNIT_MISMATCH)
        previous.requireWritableTransport()
        requireWritableTransport()
        if (previous.delegate.reset !is ReplugResetDriver) refuse(FRAME_FORBIDDEN)
        if (backup != null || lastRead != null) refuse(TOKEN_USED)
        val reset = delegate.reset as? ReplugResetDriver ?: refuse(FRAME_FORBIDDEN)
        val bytes = savedReset?.invoke()?.copyOf() ?: refuse(FINGERPRINT_MISMATCH)
        if (!bytes.contentEquals(saved)) refuse(FINGERPRINT_MISMATCH)
        val changes = gate.during(WireMode.BACKUP) { reset.compareSaved(bytes.copyOf(), evidence) }
        backup = bytes
        cleared = true
        return changes
    }

    suspend fun restore(token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity, saved: ByteArray): ResetRestoreResult {
        val state = lastRead ?: refuse(SLOT_MISMATCH)
        val bytes = backup ?: refuse(FINGERPRINT_MISMATCH)
        if (!cleared || !bytes.contentEquals(saved)) refuse(FINGERPRINT_MISMATCH)
        authorize(token, currentEpoch, currentUnit, route, platform, session, state.activeSlot,
            restoreFingerprint(bytes), "restore", state)
        val reset = delegate.reset ?: refuse(FRAME_FORBIDDEN)
        lastRead = null
        return gate.during(WireMode.PERSISTENT) { reset.restore(bytes.copyOf()) }
            .also { backup = null }
    }

    suspend fun renameSlot(token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity,
                           slot: SlotRef, name: String, current: DacState): VerificationResult {
        requireSavedRam()
        val writer = delegate as? SlotNameWriter ?: refuse(SETTING_NOT_WRITABLE)
        if (lastRead !== current) refuse(FINGERPRINT_MISMATCH)
        if (record.slots.namesMode != NamesMode.DEVICE || name.isBlank()) refuse(SETTING_NOT_WRITABLE)
        authorize(token, currentEpoch, currentUnit, route, platform, session, slot,
            nameFingerprint(slot, name), "rename-slot", current)
        lastRead = null
        discardPendingReset()
        val echoed = gate.during(WireMode.PERSISTENT) { writer.renameUserSlot(slot.index, name) }
        val back = session.readState()
        return if (back.unit == unit && back.activeSlot == current.activeSlot &&
            echoed == name && back.slotNames[slot.index] == name) VerificationResult.Verified(back)
        else VerificationResult.Mismatch("Slot name differs", back)
    }

    suspend fun selectSlot(
        token: ActionToken, currentEpoch: Long, currentUnit: UnitIdentity,
        transport: TransportSpec,
        platform: String,
        slot: SlotRef,
        currentState: DacState,
        session: DeviceSession,
    ): VerificationResult {
        requireSavedRam()
        authorize(token, currentEpoch, currentUnit, transport, platform, session, slot,
            slotFingerprint(slot), "select-slot", currentState)
        lastRead = null
        discardPendingReset()
        gate.during(WireMode.PERSISTENT) { session.selectSlot(slot) }
        val readBack = session.readState()
        return when {
            readBack.unit != unit -> VerificationResult.NotConfirmed("Unit changed")
            readBack.activeSlot != slot -> VerificationResult.Mismatch("Slot differs", readBack)
            else -> VerificationResult.Verified(readBack)
        }
    }
    private fun validatePolicy(policy: VerificationPolicy, departure: Departure.Planned?, expected: ExpectedState) {
        when (policy) {
            READ_BACK_AND_COMPARE -> if (departure != null) refuse(UNVERIFIABLE_PLATFORM)
            RECONNECT_THEN_VERIFY -> if (departure == null || registerDeparture == null ||
                departure.expected != expected || departure.withinMs <= 0 || departure.returnsAs.isEmpty() ||
                departure.returnsAs.any { it.recordId != record.id || it.routeIds.isEmpty() }
            ) refuse(UNVERIFIABLE_PLATFORM)
            RAM_TEMPORARY_NO_READ_BACK, PLATFORM_UNVERIFIABLE -> refuse(UNVERIFIABLE_PLATFORM)
        }
    }

    private suspend fun persistent(
        departure: Departure.Planned?,
        write: suspend () -> AppliedWrite,
        settingId: String? = null,
        compare: (DacState) -> VerificationResult,
    ): GuardedWriteOutcome {
        lastRead = null
        discardPendingReset()
        if (departure != null) checkNotNull(registerDeparture)(departure)
        val applied = gate.during(WireMode.PERSISTENT, forSetting = settingId != null, block = write)
        val policy = if (departure == null) READ_BACK_AND_COMPARE else RECONNECT_THEN_VERIFY
        if (applied.verification != policy || applied.plannedDeparture != departure) {
            return GuardedWriteOutcome.Completed(applied, VerificationResult.NotConfirmed("Driver changed policy"))
        }
        if (departure != null) return GuardedWriteOutcome.AwaitingReturn(applied, departure)
        val readBack = session.readState()
        val result = if (readBack.unit != unit) {
            VerificationResult.NotConfirmed("Unit changed")
        } else when (val compared = compare(readBack)) {
            is VerificationResult.Verified -> if (compared.state == readBack) compared
                else VerificationResult.NotConfirmed("Driver verified a different state")
            VerificationResult.UnverifiedTempRam -> VerificationResult.NotConfirmed("Persistent write requires comparison")
            else -> compared
        }
        return GuardedWriteOutcome.Completed(applied, confirmation(result, settingId = settingId))
    }
    private fun requireSavedRam() {
        if (unsavedRam != null) refuse(FINGERPRINT_MISMATCH)
    }
    private fun refuse(code: WriteRefusalCode): Nothing = throw WriteRefusedException(code, "Write refused: $code")

    companion object {
        /** Probe a candidate record without opening a session or granting any write access. */
        suspend fun probe(
            driver: FamilyDriver,
            device: BoundDevice,
            link: ReportLink,
            log: WireRingLog = WireRingLog(),
        ): ProbeResult? {
            require(device.record.family == driver.id && TransportKind.USB_HID in driver.transports)
            return driver.probe(GuardedReportLink(link, FrameGate(driver, device, log)))
        }

        fun backupFingerprint(state: DacState) = "backup:${state.fingerprint}"
        fun resetFingerprint(backup: ByteArray) = "reset:${backup.toHexString()}"
        fun restoreFingerprint(backup: ByteArray) = "restore:${backup.toHexString()}"
        fun settingFingerprint(id: String, value: Int): String = "setting:$id:$value"
        fun nameFingerprint(slot: SlotRef, name: String) = "name:${slot.index}:$name"
        fun slotFingerprint(slot: SlotRef): String = "slot:${slot.index}"

        /** Bind the exact ordered values, independently of platform floating point formatting. */
        fun tempFingerprint(bands: List<Band>): String = bands.joinToString(prefix = "ram:", separator = "|") {
            "${it.id.length}:${it.id}:${it.type}:${it.freqHz.toBits()}:${it.gainDb.toBits()}:${it.q.toBits()}:${it.enabled}"
        }
    }
}
