package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.native.SettingRead
import io.github.chronosauros.contour.core.native.SettingReading
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.device.*

internal class FiioUsbDeviceSession(device: FiioBoundDevice, link: ReportLink) :
    FiioDeviceSession(device, device.config, device.unit, device.readOnly), ReturnVerifier, SlotNameWriter,
    StagedReader, SlotReader {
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
                val stored = snapshotOf(index, history.getValue(index)) ?: return null
                codec.matches(stored, read.copy(activeSlot = index))
            }.singleOrNull()?.let { SlotRef(it, SlotKind.USER) }
        } catch (_: IllegalArgumentException) { null }
    }

    override suspend fun readDevice(beforeSetting: FiioSnapshot?): DacState =
        readDevice(beforeSetting) { settingValues(wire.readSettings()) }

    // KA17 2.25 returned the opposite sign after a power cycle with the attenuation unchanged.
    // Only centre or a matching read after a verified write on this connection gives a known side.
    private var verifiedBalance: Int? = null

    private fun settingValues(rows: List<SettingReading>) = rows.mapNotNull { row ->
        val value = row.value ?: return@mapNotNull null
        if (row.id == "balance" && config.productName == "FIIO KA17" && value != verifiedBalance) {
            verifiedBalance = null
            if (value != 0) return@mapNotNull null
        }
        row.id to value
    }.toMap()

    override suspend fun readPlaying(): DacState = playing {
        val unread = config.settings.isNotEmpty() || config.info.isNotEmpty()
        readDevice(null) { emptyMap() }.copy(settingsUnread = unread)
    }

    override suspend fun readSettings(stop: () -> Boolean): DacState? {
        check(!departed && latest != null)
        return wire.readSettings(stop)?.let { withSettings(settingValues(it)) }
    }

    override val backgroundSlots get() = config.userSlots.takeIf {
        !readOnly && it.size > 1 && !device.requiresTesterWatch
    }.orEmpty()
    override val switchesSlot get() = true

    @GuardedWrite
    override suspend fun visitSlots(slots: List<Int>, stop: () -> Boolean, onRead: (DacState) -> Unit): DacState {
        check(!departed)
        val before = requireNotNull(latest)
        val playing = requireNotNull(raw)
        // SnowSky answers 7..9 on a USER bank after a cold plug. Its number is then one of the banks with the same EQ.
        val unnumbered = config.snowskyExchange && before.activeSlot == null && playing.activeSlot in 7..9
        var start = before.activeSlot?.index
        require(unnumbered || start in config.userSlots)
        var away = false
        for (slot in if (unnumbered) slots + (config.userSlots - slots.toSet()).sorted() else slots) {
            // Without a number there is nowhere to return to yet, so the search goes on, past [slots] if it must.
            if (start != null && (slot !in slots || stop())) break
            away = true
            val read = try {
                wire.visitSlot(slot) { start != null && stop() }
            } catch (_: VisitStopped) { break }
            catch (_: LinkTimeoutException) { break } // Return first. A DAC that stays silent fails there.
            catch (_: IllegalArgumentException) { continue }
            onRead(describe(read))
            if (start == null && codec.matches(read.raw, playing.copy(activeSlot = slot))) start = slot
        }
        if (!away) return before
        // No bank had the EQ of the first read: end on a bank whose number is known.
        val back = start ?: return returnToSlot(config.userSlots.min())
        wire.returnToSlot(back)
        if (!unnumbered) return before
        return played(state(FiioReadback(codec, playing.copy(activeSlot = back), before.slotNames), before.settings)
            .copy(settingNotes = before.settingNotes, settingsUnread = before.settingsUnread))
    }

    @GuardedWrite
    override suspend fun returnToSlot(slot: Int): DacState {
        check(!departed)
        val names = requireNotNull(latest).slotNames
        invalidate()
        val read = wire.visitSlot(slot) { false }
        return played(state(read.copy(names = names)).copy(settingsUnread = config.settings.isNotEmpty() || config.info.isNotEmpty()))
    }

    private suspend fun readDevice(beforeSetting: FiioSnapshot?, readSettings: suspend () -> Map<String, Int>): DacState {
        check(!departed) { "A new USB session is required" }
        if (device.withoutEq) throw FirmwareWithoutEqException("FiiO Air Link firmware 1.x has no EQ")
        val history = coldHistory
        coldHistory = emptyMap()
        val read = wire.read()
        val settings = readSettings()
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
            SettingWriteOutcome.Verified -> {
                if (id == "balance") verifiedBalance = value
                verifiedSetting(before, snapshot, id, value)
            }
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
