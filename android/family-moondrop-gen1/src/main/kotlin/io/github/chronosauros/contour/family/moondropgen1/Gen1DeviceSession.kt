package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.VerificationPolicy.*

/** One USB enumeration. Only the returned session can verify the frozen write. */
internal class Gen1DeviceSession(
    private val device: Gen1BoundDevice,
    private val link: ReportLink,
) : DeviceSession, ReturnVerifier {
    private val session = Gen1SuspendSession(device, link)
    private val custom = SlotRef(device.customIndex, SlotKind.USER)
    private var latest: DacState? = null
    private var pending: Plan? = null
    private var departed = false
    private var verifiedReturn: Pair<WritePlan.Ready, VerificationResult>? = null

    private class Plan(val ready: WritePlan.Ready, val bands: List<Gen1Codec.BandWrite>)

    private fun invalidate() {
        if (departed) throw LinkClosedException("Gen1 commit requires a new enumeration")
        pending = null
        latest = null
        verifiedReturn = null
    }

    private fun state(read: Gen1Codec.Snapshot): DacState {
        val slot = when (read.activeIndex) {
            device.customIndex -> custom
            in device.record.slots.stock -> SlotRef(read.activeIndex, SlotKind.STOCK)
            else -> null
        }
        // Never present Custom metadata as the playing curve of a firmware preset.
        val unknownType = read.bands.any { it.type == null }
        val bands = if (!read.onCustom || unknownType) emptyList() else read.bands.map { raw ->
            Band("dac${raw.index}", requireNotNull(raw.type), raw.freqHz.toDouble(), raw.gainDb.toDouble(), raw.q)
        }
        val metadata = read.bands.joinToString("|") { "${it.index}:${it.freqHz}:${it.qRaw}:${it.nativeType}:${it.gainDb}" }
        return DacState(device.unit, slot, bands, null, mapOf("preset" to read.activeIndex),
            "gen1-read:$metadata", slot == null || unknownType || !device.writeOn || !link.capabilities.supportsGetInputReport,
            playback = device.playback(read, bands))
    }

    override suspend fun readState(): DacState {
        invalidate()
        return state(session.read()).also { latest = it }
    }

    override fun matchesPlayback(profile: Profile, slot: SlotRef, current: DacState): Boolean {
        if (latest !== current || current.activeSlot != slot) return false
        val active = profile.forDeviceWrite() ?: return false
        return when (slot.kind) {
            SlotKind.USER -> slot == custom && device.matchesCustom(active.bands, current.bands)
            SlotKind.STOCK -> device.presets[slot.index]?.let { matchesPreset(it, active.bands) } == true
            SlotKind.BYPASS -> false
        }
    }

    override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
        pending = null
        if (latest !== current || current.readOnly || slot != custom)
            return WritePlan.Rejected(listOf("A fresh read and writable Custom EQ are required"))
        val active = profile.forDeviceWrite() ?: return WritePlan.Rejected(listOf("Non-finite EQ values"))
        val issues = Gen1Codec.issues(device, active.bands)
        if (issues.isNotEmpty()) return WritePlan.Rejected(issues)
        val bands = Gen1Codec.plan(device, active.bands)
        // Different coefficients can round to identical labels. Bind all quantized
        // words to HOLD and never skip flash solely on the strength of the labels.
        val fingerprint = bands.joinToString("|", prefix = "gen1-write:") { b ->
            val m = b.meta
            "${b.index}:${m.freqHz}:${m.qRaw}:${m.type}:${m.gainDb}:" +
                b.coefficients.joinToString(":") { it.joinToString(",") }
        }
        val matcher = RouteMatcher(device.record.id, setOf(device.unit.routeId), setOf(device.usb.vid to device.usb.pid))
        val departure = Departure.Planned(setOf(matcher), device.record.timing.returnWithinMs,
            ExpectedState(slot.index, fingerprint))
        val ready = WritePlan.Ready(slot, fingerprint, RECONNECT_THEN_VERIFY, departure)
        pending = Plan(ready, bands)
        return ready
    }

    private fun resolve(plan: WritePlan.Ready) =
        requireNotNull(pending?.takeIf { it.ready === plan }) { "No matching Gen1 plan" }

    @GuardedWrite
    override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
        val compiled = resolve(plan)
        invalidate()
        departed = true
        session.apply(compiled.bands)
        return AppliedWrite(56, RECONNECT_THEN_VERIFY, plan.plannedDeparture)
    }

    @GuardedWrite
    override suspend fun verifyAfterReturn(plan: WritePlan.Ready, returned: DeviceSession): VerificationResult {
        require(departed && returned is Gen1DeviceSession && returned !== this && device.unit == returned.device.unit)
        returned.invalidate()
        val outcome = returned.session.verifyAfterReturn(requireNotNull(session.lastPlanned))
        val back = returned.state(requireNotNull(outcome.readback))
        returned.latest = back
        val result = when {
            !outcome.verified -> VerificationResult.Mismatch(requireNotNull(outcome.reason), back)
            back.readOnly -> VerificationResult.NotConfirmed("Read-only return")
            else -> VerificationResult.Verified(back)
        }
        returned.verifiedReturn = plan to result
        return result
    }

    override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState): VerificationResult =
        verifiedReturn?.takeIf { it.first === plan && readBack === latest }?.second
            ?: VerificationResult.NotConfirmed("Missing guarded Gen1 readback after restart")

    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState {
        require(slot == custom && latest?.readOnly == false)
        invalidate()
        session.select(slot.index, explicitUserAction = true)
        return state(session.read())
    }

    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite {
        require(id == "preset" && value in device.presetLabels && latest?.readOnly == false)
        require(device.record.settings.single { it.id == id }.storedWritable.value)
        invalidate()
        session.select(value, explicitUserAction = true)
        // WriteGuard reads the active index and compares it before reporting success.
        return AppliedWrite(1, READ_BACK_AND_COMPARE)
    }

    /** Model the Q22 words at a supported bank rate. This is not an acoustic measurement. */
    override fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad> {
        val rate = Gen1Codec.RATES.indexOfFirst { it.second == streamHz.toDouble() }
        require(rate >= 0)
        return resolve(plan).bands.map { b ->
            val c = b.coefficients[rate]
            fun normalized(i: Int) = c[i] / Gen1Codec.SCALE
            Dsp.Biquad(normalized(0), normalized(1), normalized(2), -normalized(3), -normalized(4))
        }
    }

    override val reset: ResetDriver? = null
    @GuardedWrite
    override suspend fun writeTempRam(bands: List<Band>): TempResult =
        throw UnsupportedOperationException("Gen1 has no proven temporary EQ write")
}
