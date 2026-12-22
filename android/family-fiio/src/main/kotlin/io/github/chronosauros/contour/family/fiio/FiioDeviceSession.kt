package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*

/** Only the normalized register comparison and session-local plan are shared.
 * Each transport does its own selection, mutation and correlated readback. */
internal abstract class FiioDeviceSession(
    protected val device: FiioBoundDevice,
    protected val config: FiioConfig,
    protected val unit: UnitIdentity,
    protected val readOnly: Boolean,
) : DeviceSession {
    protected val codec = FiioCodec(config)
    private data class Plan(val ready: WritePlan.Ready, val source: Profile, val expected: FiioSnapshot)
    private var planned: Plan? = null
    private var applied: Plan? = null
    private var pending: DacState? = null
    protected var beforeSetting: FiioSnapshot? = null
    private var failure: String? = null
    protected var latest: DacState? = null
        private set
    protected var raw: FiioSnapshot? = null
        private set

    protected abstract suspend fun readDevice(beforeSetting: FiioSnapshot? = null): DacState
    protected abstract suspend fun send(profile: Profile, slot: Int): FiioWriteResult
    protected abstract val mutations: Int
    protected open fun departure(expected: ExpectedState): Departure.Planned? = null

    protected fun invalidate() {
        latest = null
        raw = null
        planned = null
        pending = null
        beforeSetting = null
        applied = null
        failure = null
    }

    private fun fingerprint(s: FiioSnapshot) = "fiio:${s.activeSlot}:${s.count}:${s.preampTenths}:" +
        s.bands.sortedBy { it.index }.joinToString("|") {
            "${it.index},${it.frequencyHz},${it.gainTenths},${it.qHundredths},${it.typeCode}"
        }

    protected fun state(read: FiioReadback, settings: Map<String, Int> = emptyMap()): DacState {
        val s = read.raw
        raw = s
        val slot = when (s.activeSlot) {
            in config.userSlots -> SlotRef(s.activeSlot, SlotKind.USER)
            config.bypassSlot -> SlotRef(s.activeSlot, SlotKind.BYPASS)
            in config.stockSlots -> SlotRef(s.activeSlot, SlotKind.STOCK)
            else -> null // e.g. a stale SnowSky 7..9 is never a USER selection
        }
        val eq = try { codec.importExact(s) } catch (_: IllegalArgumentException) { null }
        val firmware = config.info.singleOrNull { it.id == "fw" || it.id == "fw2" }?.let { info ->
            settings[info.id]?.let(info.format)?.removePrefix("FW ")
        }
        val legacy = slot?.takeIf { it.kind == SlotKind.USER }?.let {
            LegacyProfileLink(it.index, "${s.preampTenths}|" + s.bands.sortedBy { b -> b.index }.joinToString(";") { b ->
                "${b.frequencyHz},${b.gainTenths},${b.qHundredths},${b.typeCode}"
            })
        }
        val stamp = fingerprint(s)
        return DacState(unit, slot, eq?.bands.orEmpty(), eq?.preampDb, settings, stamp, readOnly,
            read.names, slotReadback = if (config.snowskyExchange) ExpectedState(slot?.index, stamp) else null,
            settingNotes = firmwareNote(firmware), legacyProfileLink = legacy,
            localNameKey = if (legacy != null && device.record.slots.namesMode == NamesMode.APP)
                "v1:${legacy.comparison}" else null)
    }

    protected fun selected(state: DacState): DacState {
        pending = state
        return state
    }

    protected fun verifiedSetting(before: DacState, snapshot: FiioSnapshot, id: String, value: Int) {
        raw = snapshot
        if (config.snowskyExchange && before.activeSlot?.kind == SlotKind.USER) beforeSetting = snapshot
        // Changing the scale can rescale VOLUME. Only the next full read can supply it.
        val settings = if (id == "volume-steps") before.settings - "volume" else before.settings
        pending = before.copy(settings = settings + (id to value))
    }

    final override suspend fun readState(): DacState {
        // Consume the transport's own verified read once, including SnowSky's
        // immediately-after-SAVE slot. A second query there could be stale.
        val back = pending
        pending = null
        val previous = beforeSetting
        if (back == null) invalidate()
        return (back ?: readDevice(previous)).also { latest = it }
    }

    final override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
        planned = null
        if (readOnly || current !== latest || current.unit != unit || current.readOnly ||
            slot.kind != SlotKind.USER || slot.index !in config.userSlots)
            return WritePlan.Rejected(listOf("Read the connected DAC and choose a writable USER slot"))
        val source = profile.forDeviceWrite() ?: return WritePlan.Rejected(listOf("Non-finite EQ values"))
        val expected = try {
            codec.planOnExplicitSend(codec.padToDeviceCount(source.bands),
                source.effectivePreampDb(config.shelfForm), slot.index, true).expected
        } catch (e: IllegalArgumentException) {
            return WritePlan.Rejected(listOf(e.message ?: "Invalid FiiO profile"))
        }
        val fingerprint = fingerprint(expected)
        val leave = departure(ExpectedState(slot.index, fingerprint))
        val verification = if (leave != null) VerificationPolicy.RECONNECT_THEN_VERIFY else VerificationPolicy.READ_BACK_AND_COMPARE
        val ready = WritePlan.Ready(slot, fingerprint, verification, leave)
        planned = Plan(ready, source, expected)
        return ready
    }

    final override fun matchesPlayback(profile: Profile, slot: SlotRef, current: DacState): Boolean {
        if (planWrite(profile, slot, current) !is WritePlan.Ready || current.activeSlot != slot) return false
        val actual = requireNotNull(raw)
        return codec.matches(requireNotNull(planned).expected,
            if (current.slotInferred) actual.copy(activeSlot = slot.index) else actual)
    }

    @GuardedWrite
    final override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
        val request = requireNotNull(planned?.takeIf { it.ready === plan })
        invalidate()
        val start = mutations
        val result = send(request.source, plan.slot.index)
        require(result.pending == (plan.plannedDeparture != null))
        if (result.pending) require(result.expected == request.expected)
        else {
            val read = requireNotNull(result.readback)
            val actual = state(read)
            // Canonicalize only after matching every raw register with the model's Q slack.
            val same = result.verified && codec.matches(request.expected, read.raw)
            failure = result.reason ?: if (!same) "Register mismatch" else null
            pending = if (same) actual.copy(fingerprint = plan.fingerprint) else actual
        }
        applied = request
        return AppliedWrite(mutations - start, plan.verification, plan.plannedDeparture)
    }

    final override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState): VerificationResult {
        val request = applied
        if (request?.ready !== plan || readBack !== latest || plan.plannedDeparture != null)
            return VerificationResult.NotConfirmed("Unexpected FiiO readback")
        return if (failure == null && readBack.activeSlot == plan.slot && readBack.fingerprint == plan.fingerprint &&
            codec.matches(request.expected, requireNotNull(raw))) VerificationResult.Verified(readBack)
        else VerificationResult.Mismatch(failure ?: "Register mismatch", readBack)
    }

    protected fun expectedAfterReturn(plan: WritePlan.Ready): FiioSnapshot? =
        applied?.takeIf { it.ready === plan && plan.plannedDeparture != null }?.expected

    override fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad> {
        val acoustic = device.record.peq.acoustic
        if (streamHz <= 0 || acoustic.dspExecution.value == DspExecution.UNKNOWN) return emptyList()
        val request = (planned ?: applied)?.takeIf { it.ready === plan } ?: return emptyList()
        val form = acoustic.shelfForm?.value ?: return emptyList()
        val rate = acoustic.designRateHz?.value ?: streamHz.toDouble()
        return codec.importExact(request.expected).bands.map { Dsp.biquad(it, form, rate) }
    }

    @GuardedWrite
    final override suspend fun writeTempRam(bands: List<Band>): TempResult =
        throw WriteRefusedException(WriteRefusalCode.RAM_AB_NOT_PROVEN, "No temporary RAM writes on FiiO")
}
