package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.VerificationPolicy.*

/** Exact register words, including disabled bands, the original name bytes and the switch. */
private fun fingerprint(bands: List<FosiCodec.RawBand>, gain: Int, name: ByteArray, on: Boolean, rate: Int) =
    buildString {
        append("$gain:${name.toHexString()}:$on:$rate")
        for (band in bands) append('|').append(FosiCodec.bandWritePayload(band).copyOfRange(2, 21).toHexString())
    }

internal class FosiPlan(
    val ready: WritePlan.Ready,
    val bands: List<FosiCodec.RawBand>,
    val gain: Int,
) {
    fun matches(slot: Int, read: FosiCodec.Snapshot): Boolean =
        slot == ready.slot.index && ready.fingerprint ==
            fingerprint(bands, gain, read.slots.getValue(slot).nameBytes, true, read.rateHz)
}

/** The guard owns the action and final read. Keep early DS3 failures even if later reads look good. */
internal class FosiDeviceSession(private val device: FosiBoundDevice, link: ReportLink) : DeviceSession {
    private val session = FosiSuspendSession(device, link)
    private var latest: DacState? = null
    private var snapshot: FosiCodec.Snapshot? = null
    private var pending: FosiPlan? = null
    private var applied: Pair<WritePlan.Ready, String?>? = null
    private var departed = false

    private fun invalidate() {
        latest = null
        snapshot = null
        pending = null
    }

    private fun state(read: FosiCodec.Snapshot): DacState {
        val slot = read.active.slot
        require(slot == read.slot && slot in read.slots)
        val info = read.slots.getValue(slot)
        val settings = buildMap {
            for (row in device.record.settings) read.settingValue(row.id)?.let { put(row.id, it) }
        }
        val notes = buildMap {
            put(FIRMWARE_NOTE, read.firmware.text)
            for (row in device.record.settings) read.settingNote(row.id)?.let { put(row.id, it) }
        }
        val incompatible = read.settings.usbMode != (if (device.uac1) 1 else 0) ||
            read.layout != FosiCodec.Layout(device.slotsTotal, device.slotsPredefined) ||
            !read.firmware.atLeast(device.minFirmware)
        val importIssues = mutableListOf<String>()
        val bands = read.bands.mapNotNull { raw ->
            val issue = FosiCodec.importIssue(device, raw, read.rateHz)
            if (issue == null) FosiCodec.toBand(device, raw, read.rateHz)
            else {
                importIssues += issue
                null
            }
        }
        return DacState(device.unit, SlotRef(slot, if (read.onUserSlot) SlotKind.USER else SlotKind.STOCK),
            bands, info.gainDb.toDouble(), settings,
            fingerprint(read.bands, info.gainDb, info.nameBytes, read.eqSwitch.on, read.rateHz),
            device.writesBlocked || incompatible,
            // Android 1.9.12 recordFosiRead stored gain and the six register words per band.
            // This is label metadata only. The verification fingerprint above still includes rate.
            localNameKey = "v1:${info.gainDb}|" + read.bands.joinToString(";") {
                "${it.index},${it.nativeType},${it.frequencyBits},${it.qBits},${it.bandwidthBits},${it.gainBits}"
            },
            // The profile link used a different, rate-sensitive key in FamilyState.Fosi.
            legacyProfileLink = if (read.onUserSlot)
                LegacyProfileLink(slot, "${info.gainDb}|${read.rateHz}|${read.bands}") else null,
            importIssues = importIssues,
            settingNotes = notes,
            // Factory banks carry their names on the DAC. USER labels stay with the app.
            slotNames = device.selectableStockSlots.mapNotNull { index ->
                read.slots[index]?.name?.takeIf(String::isNotBlank)?.let { index to it }
            }.toMap(),
            // The curve of a playing factory bank, for the editor only.
            playback = if (!read.onUserSlot && importIssues.isEmpty())
                PlaybackEq(bands, info.gainDb.toDouble()) else null)
    }

    override suspend fun readState(): DacState {
        if (departed) throw LinkClosedException("DS3 mode change requires a fresh session")
        invalidate()
        val read = session.readPicker()
        val current = state(read)
        snapshot = read
        latest = current
        return current
    }

    override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
        pending = null
        val read = snapshot
        if (read == null || latest !== current || current.readOnly ||
            slot.kind != SlotKind.USER || slot.index !in device.userSlots
        ) return WritePlan.Rejected(listOf("A fresh DS3 read and user slot are required"))
        if (!device.eqWrites || !device.allowsSetting(FosiSettings.EQ_SWITCH) || read.settings.upsampling != 0)
            return WritePlan.Rejected(listOf("DS3 EQ unavailable or upsampling not confirmed off"))
        val active = profile.forDeviceWrite() ?: return WritePlan.Rejected(listOf("Non-finite EQ values"))
        val issues = FosiCodec.issues(device, active.bands, read.rateHz)
        if (issues.isNotEmpty()) return WritePlan.Rejected(issues)
        // Match the editor's tolerance for the single measured shelf Q (0.70, 0.707, 0.71, 0.72).
        if (active.bands.any { it.type.isShelf && kotlin.math.abs(it.q - device.shelfWantedQ) > 0.011 })
            return WritePlan.Rejected(listOf("DS3 shelves require Q ${device.shelfWantedQ}"))
        val db = active.effectivePreampDb(device.record.peq.acoustic.dsp(ShelfForm.Q))
        val gain = FosiCodec.gainRegister(db)
        if (!db.isFinite() || gain !in FosiCodec.gainFloor(device)..device.preampMaxDb)
            return WritePlan.Rejected(listOf("DS3 overall gain outside range"))
        val bands = FosiCodec.plan(device, slot.index, active.bands, read.rateHz)
        val name = read.slots.getValue(slot.index).nameBytes
        val ready = WritePlan.Ready(slot, fingerprint(bands, gain, name, true, read.rateHz), READ_BACK_AND_COMPARE)
        pending = FosiPlan(ready, bands, gain)
        return ready
    }

    override fun matchesPlayback(profile: Profile, slot: SlotRef, current: DacState): Boolean {
        val read = snapshot ?: return false
        // A factory bank is read only: compare the shown values, without planning a write.
        if (slot.kind == SlotKind.STOCK) {
            val shown = current.playback ?: return false
            val bands = profile.bands.filter { it.enabled }
            return current === latest && current.activeSlot == slot && read.eqSwitch.on &&
                read.settings.upsampling == 0 && profile.preampDb == shown.preampDb &&
                bands.size == shown.bands.size && bands.zip(shown.bands).all { (b, r) -> b.copy(id = r.id) == r }
        }
        if (current !== latest || current.activeSlot != slot || !read.eqSwitch.on ||
            read.writeBlocker != null || current.importIssues.isNotEmpty() ||
            profile.bands.count { it.enabled } != current.bands.size) return false
        val ready = planWrite(profile, slot, current) as? WritePlan.Ready ?: return false
        val plan = resolve(ready)
        if (plan.gain != read.slotInfo?.gainDb) return false
        // Both representations use this snapshot's stream rate. Imported corners and Q
        // keep three decimals and need not encode back to the original float words.
        val imported = current.bands.groupingBy { it.copy(id = "") }.eachCount()
        val wanted = profile.bands.filter { it.enabled }.groupingBy {
            it.copy(id = "", q = if (it.type.isShelf) device.shelfWantedQ else it.q,
                gainDb = if (it.type.isPass) 0.0 else it.gainDb)
        }.eachCount()
        return wanted == imported || FosiPlanning.sameSound(device, plan.bands, read.bands)
    }

    private fun resolve(plan: WritePlan.Ready) =
        requireNotNull(pending?.takeIf { it.ready === plan }) { "No matching DS3 plan" }

    @GuardedWrite
    override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
        val compiled = resolve(plan)
        invalidate()
        applied = null
        val start = session.mutations
        val outcome = session.apply(compiled)
        applied = plan to outcome.reason
        return AppliedWrite(session.mutations - start, READ_BACK_AND_COMPARE)
    }

    override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState): VerificationResult {
        val attempt = applied
        return when {
            attempt?.first !== plan || readBack !== latest || readBack.unit != device.unit ->
                VerificationResult.NotConfirmed("No matching DS3 write and readback")
            attempt.second != null -> VerificationResult.Mismatch(requireNotNull(attempt.second), readBack)
            readBack.activeSlot != plan.slot || readBack.fingerprint != plan.fingerprint ||
                readBack.readOnly || snapshot?.writeBlocker != null ->
                VerificationResult.Mismatch("DS3 slot, registers or playback state differ", readBack)
            else -> VerificationResult.Verified(readBack)
        }
    }

    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState {
        require(latest?.readOnly == false &&
            (slot.kind == SlotKind.USER && slot.index in device.userSlots ||
                slot.kind == SlotKind.STOCK && slot.index in device.selectableStockSlots))
        invalidate()
        return state(session.selectAndRead(slot.index, true))
    }

    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite {
        val current = requireNotNull(latest)
        require(!current.readOnly && device.allowsSetting(id))
        val row = device.record.settings.single { it.id == id }
        val start = session.mutations
        invalidate()
        if (row.reconnectsAfterWrite) {
            val departure = device.settingDeparture(id, value, requireNotNull(current.activeSlot).index)
            departed = true
            session.sendSettingThenLeave(id, value, true)
            return AppliedWrite(session.mutations - start, RECONNECT_THEN_VERIFY, departure)
        }
        // A single-row token never authorizes switching off the other row.
        val ok = if (device.switchesOff(id, value) != null) session.enableExclusive(id, false, true)
            else session.writeSetting(id, value, true) == value
        if (!ok) throw LinkClosedException("DS3 setting did not read back as requested")
        return AppliedWrite(session.mutations - start, READ_BACK_AND_COMPARE)
    }

    override fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad> {
        require(streamHz > 0 && device.record.peq.acoustic.dspExecution.value == DspExecution.REGISTERS)
        return resolve(plan).bands.filterNot { it.off }.map { raw ->
            val type = requireNotNull(device.typeOf(raw.nativeType))
            val sound = FosiPlay.wanted(device, type, raw.frequencyHz, raw.q, raw.gainDb, streamHz, raw.bandwidth)
            val band = Band("dac${raw.index}", type, sound.freqHz, raw.gainDb,
                if (type.isShelf) device.shelfNativeQ else sound.q)
            Dsp.biquad(band, ShelfForm.Q, streamHz.toDouble())
        }
    }

    override val reset: ResetDriver? = null
    @GuardedWrite
    override suspend fun writeTempRam(bands: List<Band>): TempResult = throw UnsupportedOperationException("DS3 RAM")
}
