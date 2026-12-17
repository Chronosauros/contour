package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.VerificationPolicy.RECONNECT_THEN_VERIFY

/** One enumeration, one current read, one outstanding plan. SAVE invalidates the read. */
internal class KtDeviceSession(private val device: KtBoundDevice, link: ReportLink) : DeviceSession {
    private val policy = if (device.saveOnSend) RECONNECT_THEN_VERIFY else VerificationPolicy.READ_BACK_AND_COMPARE
    private val session = KtSuspendSession(device, link)
    private val record = device.record
    private val slot = record.slots.user.singleOrNull()?.let { SlotRef(it, SlotKind.USER) }
    private var departed = false
    private var latest: DacState? = null
    private var snapshot: KtSnapshot<KtBoundDevice>? = null
    private var pending: Pair<WritePlan.Ready, KtPlan<KtBoundDevice>>? = null

    private fun invalidate() {
        latest = null
        snapshot = null
        pending = null
    }

    private fun band(raw: KtRawBand): Band {
        val type = KtCodec.type(raw.nativeType)
        val scale = if (raw.nativeType == 0) 1.0 else device.shelfQScale
        return Band("kt-${raw.index}", type, device.intendedFrequency(raw.storedFrequencyHz),
            raw.gainTenths / 10.0, raw.qMilli / (1000.0 * scale))
    }

    // Same comparison as the register oracle, including flags and digital gain.
    private fun fingerprint(values: List<KtRegisterValue>): String =
        values.sortedBy { it.register }.joinToString("|") { reg ->
            val bytes = KtCodec.comparableValue(device, reg)
            reg.register.hexByte() + ":" + bytes.joinToString("") { it.hexByte() }
        }

    override suspend fun readState(): DacState {
        if (departed) throw LinkClosedException("KT SAVE requires a fresh session")
        invalidate()
        val read = session.read()
        val settings = buildMap {
            put("eq-switch", if (read.eqEnabled) 1 else 0)
            if (device.globalGainUserSteps != null) {
                session.readGlobalGain()?.let(KtCodec::globalGainStep)?.let { put("global-gain", it) }
            }
        }
        val state = DacState(device.unit, slot, read.bands.map(::band), null, settings,
            fingerprint(read.registers), !device.qualified || read.writeBlocker != null)
        snapshot = read
        latest = state
        return state
    }

    private fun departure(target: String) = if (!device.saveOnSend) null else Departure.Planned(
        setOf(RouteMatcher(record.id, setOf(device.unit.routeId), setOf(device.usb.vid to device.usb.pid))),
        record.timing.returnWithinMs, ExpectedState(slot?.index, target),
    )

    override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
        pending = null
        if (current !== latest || current.readOnly || slot != this.slot) {
            return WritePlan.Rejected(listOf("A fresh read and a writable KT user slot are required"))
        }
        val active = profile.forDeviceWrite() ?: return WritePlan.Rejected(listOf("Non-finite EQ values"))
        val plan = try {
            // The added template has no pregain register. Preserve the source and leave DAC gain untouched.
            val wire = if (device.added) active.copy(preampDb = 0.0) else active
            session.plan(wire, requireNotNull(snapshot), true.takeIf { device.sendTurnsEqOn })
        } catch (e: IllegalArgumentException) {
            return WritePlan.Rejected(listOf(e.message ?: "KT profile refused"))
        }
        val target = fingerprint(plan.expectedRegisters)
        val ready = WritePlan.Ready(slot, target, policy, departure(target))
        pending = ready to plan
        return ready
    }

    private fun resolve(plan: WritePlan.Ready): KtPlan<KtBoundDevice> {
        val (ready, compiled) = requireNotNull(pending) { "No pending KT plan" }
        require(plan === ready && plan.fingerprint == fingerprint(compiled.expectedRegisters))
        return compiled
    }

    @GuardedWrite
    override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
        val compiled = resolve(plan)
        invalidate()
        departed = device.saveOnSend
        session.sendFrames(compiled)
        return AppliedWrite(compiled.frames.size, policy, plan.plannedDeparture)
    }

    override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState): VerificationResult = when {
        readBack !== latest || readBack.unit != device.unit || plan.slot != slot ||
            plan.verification != policy || plan.plannedDeparture != departure(plan.fingerprint) ->
            VerificationResult.NotConfirmed("No matching KT read after return")
        readBack.activeSlot != plan.slot || readBack.fingerprint != plan.fingerprint ->
            VerificationResult.Mismatch("KT registers differ", readBack)
        else -> VerificationResult.Verified(readBack)
    }

    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite {
        require(latest?.readOnly == false && device.writable(id))
        val expected = departure(WriteGuard.settingFingerprint(id, value))
        val before = requireNotNull(snapshot)
        invalidate()
        when (id) {
            "eq-switch" -> {
                require(value in 0..1)
                if (!device.saveOnSend) {
                    val plan = KtCodec.compileSwitch(before, value == 1)
                    session.sendFrames(plan)
                    return AppliedWrite(plan.frames.size, policy, null)
                }
                session.writeSwitch(value == 1, explicitHold = true)
            }
            "global-gain" -> session.writeGlobalGain(value, explicitHold = true, save = true)
            else -> throw IllegalArgumentException("Unknown KT setting")
        }
        departed = device.saveOnSend
        return AppliedWrite(requireNotNull(session.lastPlan).frames.size, policy, expected)
    }

    override fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad> {
        require(streamHz > 0)
        val acoustic = record.peq.acoustic
        require(acoustic.dspExecution.value == DspExecution.REGISTERS &&
            acoustic.designRateHz?.origin != LimitOrigin.UNVERIFIED_TEMPLATE) { "KT playback rate unconfirmed" }
        val compiled = resolve(plan)
        if (!KtCodec.eqIsOn(device, compiled.expectedEqControl)) return emptyList()
        return compiled.expectedBands.map { raw ->
            val played = band(raw).copy(freqHz = raw.storedFrequencyHz * streamHz.toDouble() / device.designRateHz)
            Dsp.biquad(played, device.shelfForm, streamHz.toDouble())
        }
    }

    // No proven temporary RAM, no bank selector. CLEAR is bench-only via KtResetFlow.
    override val reset: ResetDriver? = null
    @GuardedWrite
    override suspend fun writeTempRam(bands: List<Band>): TempResult = throw UnsupportedOperationException("KT RAM")
    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState = throw UnsupportedOperationException("KT bank selection")
}
