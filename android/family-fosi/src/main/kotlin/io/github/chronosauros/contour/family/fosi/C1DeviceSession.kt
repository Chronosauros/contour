package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.VerificationPolicy.*

/** The guard owns the action and the final read. A problem found during a send stays, even if a later read looks good. */
internal class C1DeviceSession(private val device: C1BoundDevice, link: ReportLink) : DeviceSession {
    private class Plan(val ready: WritePlan.Ready, val mode: Int, val bands: List<C1Codec.RawBand>, val preamp: Int)

    private val session = C1SuspendSession(device, link)
    private var latest: DacState? = null
    private var snapshot: C1Codec.Snapshot? = null
    private var pending: Plan? = null
    private var applied: Pair<WritePlan.Ready, String?>? = null

    private fun invalidate() {
        latest = null
        snapshot = null
        pending = null
    }

    private fun state(read: C1Codec.Snapshot): DacState {
        val index = read.slot
        val kind = if (index != null && index < device.userModes) SlotKind.USER else SlotKind.STOCK
        val preamp = read.bandMode?.let { read.preamps[it] }
        val importIssues = read.bands.mapNotNull { C1Codec.importIssue(device, it) }
        val bands = read.bands.mapNotNull { C1Codec.toBand(device, it) }
        val settings = buildMap {
            for (row in device.record.settings) read.settingValue(row.id)?.let { put(row.id, it) }
        }
        val incompatible = device.firmwareRefusal(read.firmware)
        val notices = listOfNotNull(incompatible, if (index == null)
            "The DAC plays a library mode Contour does not read. Pick a mode to see and send an EQ" else null)
        fun print(effects: String) =
            C1Codec.fingerprint(read.mode, read.bands, preamp, read.fpsOn, read.modules.eq == 1, read.peq8On, effects, read.kept)
        val print = print(read.effects)
        return DacState(device.unit, index?.let { SlotRef(it, kind) }, bands, preamp?.let(C1Codec::shown), settings, print,
            device.writesBlocked || incompatible != null,
            // Contour keeps its own labels beside the names held by the unit and never renames a mode. An effect is not part
            // of the EQ: switching one keeps the label.
            localNameKey = "c1:${print("00")}",
            // A factory name says nothing: the record's label shows instead.
            slotNames = (0 until device.userModes).mapNotNull { m ->
                read.name(m)?.takeUnless(C1Codec::isFactoryName)?.let { m to it }
            }.toMap(),
            importIssues = importIssues,
            notices = notices,
            settingNotes = mapOf(FIRMWARE_NOTE to read.firmware.text),
            playback = if (kind == SlotKind.STOCK && index != null && preamp != null && importIssues.isEmpty())
                PlaybackEq(bands, C1Codec.shown(preamp)) else null)
    }

    override suspend fun readState(): DacState {
        invalidate()
        val read = session.read(checkBoot = true)
        val current = state(read)
        snapshot = read
        latest = current
        return current
    }

    override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
        pending = null
        val read = snapshot
        if (read == null || latest !== current || current.readOnly || slot.kind != SlotKind.USER || slot.index !in device.record.slots.user)
            return WritePlan.Rejected(listOfNotNull(read?.writeBlocker).ifEmpty { listOf("A fresh C1 read and a working mode are required") })
        val active = profile.forDeviceWrite() ?: return WritePlan.Rejected(listOf("Non-finite EQ values"))
        val issues = C1Codec.issues(device, active.bands)
        if (issues.isNotEmpty()) return WritePlan.Rejected(issues)
        val db = active.effectivePreampDb(device.record.peq.acoustic.dsp(ShelfForm.Q))
        val preamp = C1Codec.preampBits(device, db)
            ?: return WritePlan.Rejected(listOf("${device.name} Pre Gain outside range"))
        val bands = C1Codec.plan(device, slot.index, active.bands)
        // A send ends with the EQ alone: both effects off.
        val ready = WritePlan.Ready(slot,
            C1Codec.fingerprint(slot.index, bands, preamp, fps = true, eq = true, peq8 = false, effects = "00", kept = true),
            READ_BACK_AND_COMPARE)
        pending = Plan(ready, slot.index, bands, preamp)
        return ready
    }

    /** ON DAC: the same enabled bands and Pre Gain with the EQ switched on, in whatever order the unit holds them. */
    override fun matchesPlayback(profile: Profile, slot: SlotRef, current: DacState): Boolean {
        val read = snapshot ?: return false
        if (current !== latest || current.activeSlot != slot || !read.eqOn || read.peq8On || current.importIssues.isNotEmpty()) return false
        if (slot.kind == SlotKind.STOCK) {
            val shown = current.playback ?: return false
            val bands = profile.bands.filter { it.enabled }
            return profile.preampDb == shown.preampDb && bands.size == shown.bands.size &&
                bands.zip(shown.bands).all { (b, r) -> b.copy(id = r.id) == r }
        }
        if (planWrite(profile, slot, current) !is WritePlan.Ready) return false
        val plan = requireNotNull(pending)
        fun words(bands: List<C1Codec.RawBand>) = bands.filter { it.on }
            .groupingBy { listOf(it.type, it.frequencyBits, it.qBits, it.gainBits) }.eachCount()
        return plan.preamp == read.preamps[slot.index] && words(plan.bands) == words(read.bands)
    }

    private fun resolve(plan: WritePlan.Ready) = requireNotNull(pending?.takeIf { it.ready === plan }) { "No matching C1 plan" }

    @GuardedWrite
    override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
        val compiled = resolve(plan)
        invalidate()
        applied = null
        val start = session.mutations
        val outcome = session.apply(compiled.mode, compiled.bands, compiled.preamp)
        applied = plan to outcome.reason
        return AppliedWrite(session.mutations - start, READ_BACK_AND_COMPARE)
    }

    override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState): VerificationResult {
        val attempt = applied
        return when {
            attempt?.first !== plan || readBack !== latest || readBack.unit != device.unit ->
                VerificationResult.NotConfirmed("No matching C1 write and readback")
            attempt.second != null -> VerificationResult.Mismatch(requireNotNull(attempt.second), readBack)
            readBack.activeSlot != plan.slot || readBack.fingerprint != plan.fingerprint || readBack.readOnly ->
                VerificationResult.Mismatch("C1 mode, registers or switches differ", readBack)
            else -> VerificationResult.Verified(readBack)
        }
    }

    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState {
        require(latest?.readOnly == false && slot.kind == SlotKind.USER && slot.index in device.record.slots.user)
        invalidate()
        session.select(slot.index, true)
        return readState()
    }

    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite {
        val current = requireNotNull(latest)
        require(!current.readOnly && id in device.verifiedSettings)
        val start = session.mutations
        invalidate()
        if (session.writeSetting(id, value, true) != value) throw LinkClosedException("C1 setting did not read back as requested")
        return AppliedWrite(session.mutations - start, READ_BACK_AND_COMPARE)
    }

    override fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad> {
        require(streamHz > 0 && device.record.peq.acoustic.dspExecution.value == DspExecution.REGISTERS)
        return resolve(plan).bands.filter { it.on }.map { raw ->
            val type = requireNotNull(C1Codec.typeOf(raw.type))
            val w = C1Play.heard(type, raw.frequencyHz, raw.q, raw.gainDb)
            Dsp.biquad(Band("dac${raw.index}", type, w.freqHz, w.gainDb, w.q), ShelfForm.Q, streamHz.toDouble())
        }
    }

    override val reset: ResetDriver? = null
    @GuardedWrite
    override suspend fun writeTempRam(bands: List<Band>): TempResult = throw UnsupportedOperationException("C1 RAM")
}
