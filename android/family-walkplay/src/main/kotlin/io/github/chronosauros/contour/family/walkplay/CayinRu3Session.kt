package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.VerificationPolicy.READ_BACK_AND_COMPARE

/**
 * One enumeration of a Cayin RU3. The order of a send: ten bands, apply, read the ten bands and the mode back, and only when all
 * ten are byte for byte as sent, the save. The guard paces the writes and reads once more after it.
 */
internal class CayinRu3Session(private val device: CayinRu3BoundDevice, private val link: ReportLink) : DeviceSession {
    private val record = device.record
    private val custom = SlotRef(CayinRu3.CUSTOM_PEQ, SlotKind.USER)
    private var latest: DacState? = null
    private var pending: Pair<WritePlan.Ready, List<ByteArray>>? = null
    /** The plan that was applied, and why it was not saved. */
    private var applied: Pair<WritePlan.Ready, String?>? = null

    /** A read may get no reply, so it is asked again. */
    private suspend fun ask(data: ByteArray, accepts: (ByteArray) -> Boolean): ByteArray {
        var attempt = 1
        while (true) {
            try {
                return link.request(CayinRu3.REPORT_ID, CayinRu3.pad(data), REQUEST_MS, accepts)
            } catch (e: LinkTimeoutException) {
                if (attempt++ == CayinRu3.READ_ATTEMPTS) throw e
            }
        }
    }

    private suspend fun send(data: ByteArray) = link.send(CayinRu3.REPORT_ID, ReportKind.OUTPUT, CayinRu3.pad(data))

    private suspend fun readMode() = CayinRu3.mode(ask(CayinRu3.modeRead(), CayinRu3::isMode))

    private suspend fun readBands() = List(CayinRu3.BANDS) { i ->
        CayinRu3.body(ask(CayinRu3.bandRead(i)) { CayinRu3.isBand(it, i) })
    }

    override suspend fun readState(): DacState {
        latest = null
        pending = null
        val firmware = CayinRu3.version(ask(CayinRu3.versionRead(), CayinRu3::isVersion))
        val mode = readMode()
        val bodies = readBands()
        val onCustom = mode == CayinRu3.CUSTOM_PEQ
        val readable = bodies.all(CayinRu3::readable)
        val slot = when (mode) {
            CayinRu3.CUSTOM_PEQ -> custom
            in record.slots.stock -> SlotRef(mode, SlotKind.STOCK)
            in record.slots.bypass -> SlotRef(mode, SlotKind.BYPASS)
            else -> null
        }
        // The bank of Custom PEQ is not what plays in any other mode.
        val bands = if (!onCustom || !readable) emptyList() else bodies.mapIndexed { i, body ->
            val raw = CayinRu3.raw(body)
            Band("ru3-$i", CayinRu3.TYPES.getValue(raw.type), raw.hz.toDouble(), raw.gainDb, raw.q)
        }
        val notices = buildList {
            if (!onCustom) add(CayinRu3.CUSTOM_PEQ_OFF)
            if (firmware != CayinRu3.FIRMWARE) add(CayinRu3.otherFirmware(firmware))
            if (onCustom && !readable) add(CayinRu3.UNREADABLE)
        }
        return DacState(device.unit, slot, bands, null, fingerprint = CayinRu3.fingerprint(mode, bodies),
            readOnly = !device.qualified || notices.isNotEmpty(), notices = notices,
            settingNotes = firmwareNote(firmware)).also { latest = it }
    }

    override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
        pending = null
        if (current !== latest || current.readOnly || slot != custom)
            return WritePlan.Rejected(listOf("A fresh read and writable Custom PEQ are required"))
        val active = profile.forDeviceWrite() ?: return WritePlan.Rejected(listOf("Non-finite EQ values"))
        val issues = CayinRu3.issues(device, active.bands)
        if (issues.isNotEmpty()) return WritePlan.Rejected(issues)
        val bodies = CayinRu3.compile(active.bands)
        val ready = WritePlan.Ready(slot, CayinRu3.fingerprint(slot.index, bodies), READ_BACK_AND_COMPARE)
        pending = ready to bodies
        return ready
    }

    @GuardedWrite
    override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
        val (ready, bodies) = requireNotNull(pending?.takeIf { it.first === plan }) { "No pending RU3 plan" }
        latest = null
        pending = null
        applied = null
        for (body in bodies) send(CayinRu3.writeFrame(body))
        send(CayinRu3.applyAll())
        // Writes are not acknowledged and one can be lost. Save only what the DAC holds as planned.
        val mode = readMode()
        val back = readBands()
        val problem = when {
            mode != CayinRu3.CUSTOM_PEQ -> "Custom PEQ was turned off; nothing was saved"
            back.indices.any { !back[it].contentEquals(bodies[it]) } -> "A band differs on read-back; nothing was saved"
            else -> null
        }
        if (problem == null) {
            send(CayinRu3.save())
            link.pause(record.timing.afterSaveMs)
        }
        applied = ready to problem
        return AppliedWrite(bodies.size + if (problem == null) 2 else 1, READ_BACK_AND_COMPARE)
    }

    override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState): VerificationResult {
        val done = applied
        if (done == null || done.first !== plan || latest !== readBack) return VerificationResult.NotConfirmed("Unexpected readback")
        val problem = done.second
        return when {
            problem != null -> VerificationResult.Mismatch(problem, readBack)
            readBack.activeSlot != plan.slot || readBack.fingerprint != plan.fingerprint -> VerificationResult.Mismatch("EQ differs", readBack)
            else -> VerificationResult.Verified(readBack)
        }
    }

    // Nothing was measured: it is not known whether the DSP uses the words or the fields.
    override fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad> = emptyList()

    override val reset: ResetDriver? = null
    @GuardedWrite
    override suspend fun writeTempRam(bands: List<Band>): TempResult = throw UnsupportedOperationException("RU3 has no A/B")
    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState = throw UnsupportedOperationException("RU3 modes are set in Cayin Control")
    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite = throw UnsupportedOperationException("RU3 settings")

    private companion object { const val REQUEST_MS = 200 }
}
