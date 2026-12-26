package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.VerificationPolicy.READ_BACK_AND_COMPARE

/** The guarded API owns one current read, one frozen plan and its single-use readback. */
internal class MoondropDeviceSession(
    private val device: MoondropBoundDevice,
    private val link: ReportLink,
) : DeviceSession {
    private class Plan(
        val ready: WritePlan.Ready,
        val source: List<Band>,
        val writes: List<MoondropCodec.BandWrite>,
        val gain: Double,
    )

    private var latest: DacState? = null
    private var miniRead: FreeDspMiniCodec.Read? = null
    private var planned: Plan? = null
    private var applied: Plan? = null
    private var pendingRead: DacState? = null
    private var failure: String? = null
    private val mini = device.freedspMini
    private val session = MoondropSuspendSession(device, link,
        checkBank = { require(it == latest?.activeSlot?.index) { "Active bank changed before write" } },
        checkMiniPlan = { writes ->
            val approved = requireNotNull(applied)
            require(target(writes, approved.gain) == approved.ready.fingerprint) { "Mini fill bands changed before write" }
        },
    )

    // Bind all 20 coefficient bytes and the registers. Only Mini compares the reserved byte and
    // slot tag too. Dawn's physical bank is checked separately, since the wire always carries 7.
    private val compareEnd = if (mini) 36 else 34
    private fun fingerprint(raw: Int?, rows: List<String>) = "moondrop:$raw:" + rows.joinToString(":")
    private fun target(writes: List<MoondropCodec.BandWrite>, gain: Double) =
        fingerprint(Q30Biquad.jsRound(gain * 256).toInt(), writes.map {
            MoondropCodec.bandPayload(it, device.writableIndex).toHexString(7, compareEnd)
        })

    private fun canWriteReports(): Boolean =
        listOf(ReportKind.INPUT, ReportKind.OUTPUT).all {
            link.capabilities.payloadSize(device.reportId, it) == device.reportBytes - 1
        }

    private fun slot(index: Int) = SlotRef(index, if (device.isWritable(index)) SlotKind.USER else SlotKind.STOCK)

    private fun state(read: MoondropCodec.Snapshot): DacState {
        val settings = buildMap {
            put("eq-index", read.activeIndex)
            put("global-gain", FreeDspMiniCodec.tenths(read.globalGain.db))
            read.preGain?.let { put("pre-gain", FreeDspMiniCodec.tenths(it.db)) }
        }
        val bands = read.bands.map { b ->
            Band("dac${b.index}", b.type ?: FilterType.PEAK, b.frequencyHz.toDouble(), b.gainDb,
                MoondropCodec.intendedQ(device, b.type, b.q), enabled = b.nativeType != 0)
        }
        val rows = read.registers.filter { it.kind == MoondropCodec.Kind.BAND }.map { row ->
            row.bytes.subList(7, compareEnd).joinToString("") { it.hexByte() }
        }
        return DacState(device.unit, slot(read.activeIndex), bands, read.preGain?.db, settings,
            fingerprint(read.preGain?.rawQ8, rows), device.writesBlocked || !read.peqMode || !canWriteReports(),
            notices = if (read.peqMode) emptyList() else listOf(
                "The DAC is on EQ index ${read.activeIndex}, one of its own presets. Switch the DAC to its PEQ mode " +
                    "(EQ index ${device.writableIndexes.sorted().joinToString(" or ")}): HOLD TO SEND writes the EQ the DAC is on."))
    }

    private fun state(read: FreeDspMiniCodec.Read): DacState {
        miniRead = read
        val settings = buildMap {
            read.slot?.let { put("eq-index", it) }
            read.preGain?.let { put("pre-gain", FreeDspMiniCodec.tenths(it.db)) }
        }
        val bands = read.bands.mapNotNull { b ->
            b?.type?.let { Band("dac${b.index}", it, b.frequencyHz.toDouble(), b.gainDb, b.q) }
        }
        val rows = read.bands.map { it?.wire?.toByteArray()?.toHexString() ?: "?" }
        val unsafe = read.preGain == null || read.bands.any { it?.slot != 7 || it.type !in device.types }
        return DacState(device.unit, read.slot?.let(::slot), bands, read.preGain?.db, settings,
            fingerprint(read.preGain?.rawQ8, rows), device.writesBlocked || unsafe || !canWriteReports(),
            notices = listOf(if (device.writesBlocked) FreeDspMiniCodec.READ_ONLY_TEXT
                else "Contour writes to Custom EQ (slot 7) only"),
            settingNotes = firmwareNote(read.firmware?.text))
    }

    override suspend fun readState(): DacState {
        latest = null
        planned = null
        // Both dialects already read after SAVE. Give that exact read to WriteGuard once.
        val back = pendingRead
        pendingRead = null
        if (back != null) return back.also { latest = it }
        applied = null
        miniRead = null
        return (if (mini) state(session.readMini()) else state(session.read(withPreGain = true)))
            .also { latest = it }
    }

    override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
        planned = null
        if (latest !== current || current.readOnly || slot != current.activeSlot || slot.kind != SlotKind.USER ||
            !device.isWritable(slot.index)) return WritePlan.Rejected(listOf("Read the active user bank first"))
        val active = profile.forDeviceWrite() ?: return WritePlan.Rejected(listOf("Non-finite EQ values"))
        return try {
            val out = if (mini) FreeDspMiniCodec.outgoing(active.bands) else TurnedShelves(active.bands, 0.0)
            val source = out.bands
            val preGain = active.effectivePreampDb(device.dsp)
            if (mini) FreeDspMiniCodec.issues(device, out, preGain).takeIf { it.isNotEmpty() }?.let { return WritePlan.Rejected(it) }
            val gain = preGain + out.levelDb
            require(gain in Preamp.FLOOR_DB..device.preGainMaxDb) { "Pre-gain outside app range" }
            val writes = if (mini) {
                FreeDspMiniCodec.plan(device, source, requireNotNull(miniRead).bands)
            } else {
                val result = MoondropCodec.planFor(device, source, gain)
                if (result.issues.isNotEmpty()) return WritePlan.Rejected(result.issues)
                result.bands
            }
            val ready = WritePlan.Ready(slot, target(writes, gain), READ_BACK_AND_COMPARE)
            planned = Plan(ready, source, writes, gain)
            ready
        } catch (e: IllegalArgumentException) {
            WritePlan.Rejected(listOf(e.message ?: "Invalid EQ"))
        }
    }

    @GuardedWrite
    override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
        val intent = requireNotNull(planned?.takeIf { it.ready === plan }) { "Stale or foreign plan" }
        require(canWriteReports())
        planned = null
        applied = intent
        val count = session.framesSent
        try {
            if (mini) {
                val result = session.writeMini(intent.source, explicitHold = true, preGainDb = intent.gain)
                failure = result.reason
                pendingRead = state(result.readback)
            } else {
                val result = session.write(intent.writes, intent.gain, explicitHold = true)
                failure = result.reason
                pendingRead = state(result.readback)
            }
        } finally {
            latest = null
        }
        return AppliedWrite(session.framesSent - count, READ_BACK_AND_COMPARE)
    }

    override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState): VerificationResult = when {
        applied?.ready !== plan || latest !== readBack -> VerificationResult.NotConfirmed("Unexpected readback")
        failure != null || readBack.readOnly || readBack.activeSlot != plan.slot ||
            readBack.fingerprint != plan.fingerprint -> VerificationResult.Mismatch(failure ?: "Bank or EQ differs", readBack)
        else -> VerificationResult.Verified(readBack)
    }

    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite {
        require(!mini && id == "pre-gain" && value in -300..0)
        val current = requireNotNull(latest)
        require(!current.readOnly && current.activeSlot?.kind == SlotKind.USER && canWriteReports())
        planned = null
        applied = null
        try {
            val result = session.writeGain(MoondropCodec.GainRegister.PRE, value / 10.0, explicitHold = true, persist = false)
            // WriteGuard compares the exposed tenths. Also require exact Q8.8 and unchanged bank/bands.
            check(result.verified) { result.reason ?: "Pre-gain not confirmed" }
            pendingRead = state(result.readback)
        } finally {
            latest = null
        }
        return AppliedWrite(1, READ_BACK_AND_COMPARE)
    }

    override fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad> {
        val intent = requireNotNull(listOfNotNull(planned, applied).firstOrNull { it.ready === plan })
        // Mini has no measured playback model. Do not present its wire design as acoustic evidence.
        if (mini) return emptyList()
        val rate = requireNotNull(device.record.peq.acoustic.designRateHz).value
        return intent.writes.map {
            val type = MoondropCodec.TYPES.getValue(it.nativeType)
            val band = Band("dac${it.index}", type, it.frequencyHz.toDouble(), it.gainQ8 / 256.0,
                MoondropCodec.intendedQ(device, type, it.qQ8 / 256.0))
            Dsp.biquad(band, device.shelfForm, rate)
        }
    }

    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState = throw UnsupportedOperationException("Read-only EQ index")

    @GuardedWrite
    override suspend fun writeTempRam(bands: List<Band>): TempResult = throw UnsupportedOperationException("No RAM A/B")

    override val reset: ResetDriver? = null
}
