package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.native.SettingRead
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

    private var coldHistory = emptyMap<Int, String>()
    private var inferredSlot: SlotRef? = null

    override fun useColdSlotHistory(fingerprints: Map<Int, String>) {
        if (config.snowskyExchange && latest == null) coldHistory = fingerprints
    }

    private fun identifyUser(read: FiioSnapshot, history: Map<Int, String>): SlotRef? {
        if (read.count != config.maxFilters || !history.keys.containsAll(config.userSlots)) return null
        // A missing or malformed bank could be a second match.
        return try {
            config.userSlots.filter { index ->
                val fields = history.getValue(index).split(':')
                require(fields.size == 5 && fields[0] == "fiio" && fields[1] == index.toString())
                require(fields[2].toInt() == config.maxFilters)
                val bands = fields[4].split('|').map { row ->
                    val r = row.split(',').map { it.toInt() }
                    require(r.size == 5)
                    FiioRegisters(r[0], r[1], r[2], r[3], r[4])
                }
                val stored = FiioSnapshot(config.productName, index, config.maxFilters, fields[3].toInt(), bands)
                codec.matches(stored, read.copy(activeSlot = index))
            }.singleOrNull()?.let { SlotRef(it, SlotKind.USER) }
        } catch (_: IllegalArgumentException) { null }
    }

    override suspend fun readDevice(beforeSetting: FiioSnapshot?): DacState {
        check(!departed) { "A new USB session is required" }
        val history = coldHistory
        coldHistory = emptyMap()
        val read = wire.read()
        val settings = wire.readSettings().mapNotNull { row -> row.value?.let { row.id to it } }.toMap()
        if (!config.snowskyExchange || read.slot !in 7..9) return state(read, settings)
        if (beforeSetting != null) {
            val current = read.raw.copy(activeSlot = beforeSetting.activeSlot)
            if (!codec.matches(beforeSetting, current)) return state(read, settings)
            if (beforeSetting.activeSlot in config.userSlots) return state(read.copy(raw = current), settings)
        } else {
            inferredSlot = identifyUser(read.raw, history)
        }
        // Keep 7..9 in the raw fingerprint so a hint cannot skip SELECT on an identical send.
        val observed = state(read, settings)
        return if (inferredSlot == null || observed.bands.isEmpty()) observed else observed.copy(activeSlot = inferredSlot)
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
        when (val result = wire.writeSetting(id, value)) {
            SettingWriteOutcome.Verified -> verifiedSetting(before, snapshot, id, value)
            is SettingWriteOutcome.Mismatch -> selected(state(FiioReadback(codec, snapshot), mapOf(id to result.read)))
            else -> selected(state(FiioReadback(codec, snapshot)))
        }
        return AppliedWrite(1, VerificationPolicy.READ_BACK_AND_COMPARE)
    }

    override val reset: ResetDriver? = if (readOnly || !FiioReset.inApp(config)) null else UsbReset()

    private inner class UsbReset : ReplugResetDriver {
        private var flow: FiioResetFlow? = null
        private var generation = 0L
        private var comparedCopy: FiioResetBackup? = null

        @GuardedWrite
        override suspend fun captureBackup(): ByteArray = captureBackup {}

        @GuardedWrite
        override suspend fun captureBackup(onUnconfirmed: (ByteArray) -> Unit): ByteArray {
            flow = null
            comparedCopy = null
            beforeSetting = null // Backup visits other USER slots.
            val approved = latest?.activeSlot?.index
            val before = wire.readResetImage(true, ++generation)
            val back = requireNotNull(before.activeSlot?.takeIf { it in config.userSlots })
            // Attempt the return even if a setting was unreadable. Never retry a selection.
            try {
                val actual = wire.selectSlot(back, explicitUserAction = true)
                if (actual != back) throw SlotMismatchException(actual, back)
            } catch (failure: Exception) {
                invalidate()
                if (back == approved && before.unreadSettings.isEmpty() && before.problems(config).isEmpty()) {
                    exactBytes(before)?.let(onUnconfirmed)
                }
                throw failure
            }
            require(before.unreadSettings.isEmpty() && back == approved)
            val bytes = exactBytes(before) ?: throw InexactBackupException()
            flow = FiioResetFlow(config).also { it.begin(before) }
            return bytes
        }

        private fun exactBytes(image: FiioResetBackup): ByteArray? {
            val text = image.toText()
            if (runCatching { FiioResetBackup.parse(text) }.getOrNull() != image) return null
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
            generation = previous.generation
            val changes = reset.compared(readAfterReplug(evidence))
            previous.flow = null
            flow = reset
            return changes
        }

        @GuardedWrite
        override suspend fun compareSaved(backup: ByteArray, evidence: ReplugEvidence): List<String> {
            require(!departed && flow == null && comparedCopy == null)
            val original = FiioResetBackup.parse(backup.decodeToString())
            require(backup.contentEquals(exactBytes(original)) && original.activeSlot in config.userSlots)
            require(original.unreadSettings.isEmpty() && original.problems(config).isEmpty())
            val settings = config.settings.filter { it.read is SettingRead.FiioGet }
            require(original.settings.keys == settings.map { it.id }.toSet())
            for (row in settings) {
                val value = original.settings.getValue(row.id)
                DacWrite.checkValue(row, value)
                if (row.maxRule != null) require(value <= row.maxFor(original.settings::get))
            }
            val changes = FiioReset.diff(config, original, readAfterReplug(evidence))
            comparedCopy = original
            return changes
        }

        private suspend fun readAfterReplug(evidence: ReplugEvidence): FiioResetBackup {
            with(evidence) {
                require(FiioReset.replugSeen(detachesAtSend, detachesNow, attachesAtSend, attachesNow, sawMissing))
            }
            invalidate()
            wire.pause(FiioReset.SETTLE_MS)
            val after = wire.captureForReset(true, ++generation)
            require(after.unreadSettings.isEmpty() && after.problems(config).isEmpty())
            return after
        }

        @GuardedWrite
        override suspend fun restore(backup: ByteArray): ResetRestoreResult {
            val original = comparedCopy ?: requireNotNull(flow).let {
                require(it.step == FiioResetFlow.Step.COMPARED)
                requireNotNull(it.backup)
            }
            require(backup.contentEquals(original.toText().encodeToByteArray()))
            invalidate()
            // USB AUDIO ends this connection. Leave it for the guarded setting path after slot selection.
            val last = config.settings.singleOrNull { it.writeEnabled && it.reconnectsAfterWrite }
                ?.let { row -> original.settings[row.id]?.let { RestoreSetting(row.id, row.label, it) } }
            val result = wire.restoreAfterReset(if (last == null) original else
                original.copy(settings = original.settings - last.id))
            flow?.restored()
            comparedCopy = null
            return ResetRestoreResult(result.lines, result.ok, last)
        }
    }
}
