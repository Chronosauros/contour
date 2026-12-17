package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.device.*

internal class FiioUsbDeviceSession(device: FiioBoundDevice, link: ReportLink) :
    FiioDeviceSession(device, device.config, device.unit, device.readOnly), ReturnVerifier, SlotNameWriter {
    @GuardedWrite
    override suspend fun renameUserSlot(slot: Int, name: String): String {
        require(!readOnly && latest != null && slot in config.userSlots && config.userSlotNames)
        invalidate()
        return wire.renameSlot(slot, name, explicitUserAction = true)
    }

    private val wire = FiioSuspendSession(config, link)
    private var departed = false
    override val mutations get() = wire.mutations

    override suspend fun readDevice(): DacState {
        check(!departed) { "A new USB session is required" }
        val read = wire.read()
        val settings = wire.readSettings().mapNotNull { row -> row.value?.let { row.id to it } }.toMap()
        return state(read, settings)
    }

    override suspend fun send(profile: Profile, slot: Int): FiioWriteResult {
        val result = wire.write(profile, true, slot)
        departed = result.pending
        return result
    }

    private fun plannedReturn(expected: ExpectedState, ids: List<UsbIdSpec>) = Departure.Planned(
        setOf(RouteMatcher(device.record.id, setOf(unit.routeId), ids.map { it.vid to it.pid }.toSet())),
        device.record.timing.returnWithinMs, expected,
    )

    override fun departure(expected: ExpectedState) =
        if (config.disconnectOnSave) plannedReturn(expected, listOf(device.usbId)) else null

    @GuardedWrite
    override suspend fun verifyAfterReturn(plan: WritePlan.Ready, returned: DeviceSession): VerificationResult {
        val expected = expectedAfterReturn(plan) ?: return VerificationResult.NotConfirmed("No pending SAVE")
        require(returned is FiioUsbDeviceSession && returned !== this && returned.unit == unit)
        invalidate()
        val read = returned.readState()
        return if (read.activeSlot == plan.slot && codec.matches(expected, requireNotNull(returned.raw)))
            VerificationResult.Verified(read) else VerificationResult.Mismatch("Registers differ after SAVE", read)
    }

    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState {
        require(!readOnly && latest != null && slot.kind == SlotKind.USER && slot.index in config.userSlots)
        invalidate()
        val back = wire.readSlot(slot.index, true)
        if (back.slot != slot.index) throw SlotMismatchException(back.slot, slot.index)
        return selected(state(back))
    }

    override fun settingDeparture(id: String, value: Int): Departure.Planned? {
        val s = config.settings.singleOrNull { it.id == id } ?: return null
        if (!s.reconnectsAfterWrite) return null
        require(device.settingAllowed(requireNotNull(s.writeCommand), DacWrite.payload(s, value)))
        val ids = if (id == "uac") listOfNotNull(device.usb.usb) + device.usb.altIds else listOf(device.usbId)
        val slot = requireNotNull(latest?.activeSlot)
        return plannedReturn(ExpectedState(slot.index, WriteGuard.settingFingerprint(id, value)), ids)
    }

    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite {
        val before = requireNotNull(latest)
        val s = requireNotNull(config.settings.singleOrNull { it.id == id })
        require(device.settingAllowed(requireNotNull(s.writeCommand), DacWrite.payload(s, value)))
        if (s.maxRule != null) require(value <= s.maxFor { before.settings[it] })
        val leave = settingDeparture(id, value)
        val snapshot = requireNotNull(raw)
        invalidate()
        if (leave != null) {
            departed = true
            wire.sendSettingThenLeave(id, value)
            return AppliedWrite(1, VerificationPolicy.RECONNECT_THEN_VERIFY, leave)
        }
        val back = when (val result = wire.writeSetting(id, value)) {
            SettingWriteOutcome.Verified -> value
            is SettingWriteOutcome.Mismatch -> result.read
            else -> null
        }
        val values = if (back == null) emptyMap() else mapOf(id to back)
        selected(state(FiioReadback(codec, snapshot), values))
        return AppliedWrite(1, VerificationPolicy.READ_BACK_AND_COMPARE)
    }

    override val reset: ResetDriver? = if (readOnly || !FiioReset.inApp(config)) null else UsbReset()

    private inner class UsbReset : ReplugResetDriver {
        private var flow: FiioResetFlow? = null
        private var generation = 0L

        @GuardedWrite
        override suspend fun captureBackup(): ByteArray {
            flow = null
            val before = wire.captureForReset(true, ++generation)
            require(before.unreadSettings.isEmpty() && before.activeSlot == latest?.activeSlot?.index)
            flow = FiioResetFlow(config).also { it.begin(before) }
            val text = before.toText()
            if (runCatching { FiioResetBackup.parse(text) }.getOrNull() != before) throw InexactBackupException()
            return text.encodeToByteArray()
        }

        @GuardedWrite
        override suspend fun factoryClear(onSent: () -> Unit): List<String> {
            val reset = requireNotNull(flow)
            val ticket = reset.confirm(true)
            invalidate()
            departed = true
            wire.factoryReset(ticket)
            reset.sent()
            onSent()
            return emptyList()
        }

        @GuardedWrite
        override suspend fun compareAfterReplug(previous: ReplugResetDriver, evidence: ReplugEvidence): List<String> {
            require(!departed && previous is UsbReset && previous !== this && flow == null)
            val reset = requireNotNull(previous.flow)
            require(reset.step == FiioResetFlow.Step.SENT)
            with(evidence) {
                require(FiioReset.replugSeen(detachesAtSend, detachesNow, attachesAtSend, attachesNow, sawMissing))
            }
            invalidate()
            wire.pause(FiioReset.SETTLE_MS)
            generation = previous.generation + 1
            val after = wire.captureForReset(true, generation)
            require(after.unreadSettings.isEmpty() && after.problems(config).isEmpty())
            val changes = reset.compared(after)
            previous.flow = null
            flow = reset
            return changes
        }

        @GuardedWrite
        override suspend fun restore(backup: ByteArray): ResetRestoreResult {
            val reset = requireNotNull(flow)
            require(reset.step == FiioResetFlow.Step.COMPARED)
            val original = requireNotNull(reset.backup)
            require(backup.contentEquals(original.toText().encodeToByteArray()))
            invalidate()
            val result = wire.restoreAfterReset(original)
            reset.restored()
            return ResetRestoreResult(result.lines, result.ok)
        }
    }
}
