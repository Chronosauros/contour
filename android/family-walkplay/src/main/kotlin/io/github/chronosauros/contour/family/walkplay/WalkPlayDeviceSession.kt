package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.VerificationPolicy.READ_BACK_AND_COMPARE
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire

internal class WalkPlayDeviceSession(private val device: WalkPlayBoundDevice, link: ReportLink) : DeviceSession, RamComparisonWriter {
    private val session = WalkPlaySuspendSession(device, link)
    private val record = device.record
    private val model = device.model
    private val slot = record.slots.user.singleOrNull()?.let { SlotRef(it, SlotKind.USER) }
    private data class Plan(val target: WritePlan.Ready, val eq: WalkPlayPlan.Ready, val tag: Int)
    private var latest: DacState? = null
    private var raw: WalkPlaySnapshot? = null
    private var planned: Plan? = null
    private var applied: Plan? = null
    private var failure: String? = null
    private var pending: DacState? = null

    // The slot byte is an opaque echo tag, independent of the logical Custom bank.
    // On TRN several legacy register values decode to the same displayed level. Only
    // skip the write if the register also matches the headroom of the current plan.
    private fun fingerprint(tag: Int, gain: Int, rows: List<Wire.Registers>, rawTrim: Int? = null): String {
        val register = if (model.protocol == WalkPlayVariant.TRN) rawTrim ?: (gain + model.lift(rows)) else gain
        return "walkplay:$tag:$register:" + rows.joinToString("|") { "${it.index},${it.freq},${it.gain256},${it.q256},${it.typeCode}" }
    }

    private fun band(r: Wire.Registers, enabled: Boolean = true): Band {
        val type = Wire.filterType(r.typeCode)
        return Band("dac${r.index}", type, r.freq.toDouble(), Wire.intendedGain(r.gain256, type, model.caps),
            Wire.intendedQ(r.q256, type, model.caps), enabled)
    }

    private fun state(read: WalkPlaySnapshot, settings: Map<String, Int> = emptyMap()): DacState {
        raw = read
        val rows = read.bands.map { it.registers }
        // Keep the plan's fingerprint for an exact read. Only a read can have this suffix.
        // Include the actual values so a second, different incomplete bank also invalidates a cached read.
        val extra = when {
            model.id != TP35_PRO && model.protocol != WalkPlayVariant.OCTAVE -> ""
            read.preampDb in model.preampMin..model.preampMaxDb && read.registerMismatches(model, read.preampDb, rows).isEmpty() -> ""
            model.id == TP35_PRO -> ":03=${read.rawTrim}"
            else -> ":03=${read.outputTrim}:" + read.bands.joinToString("|") { "${it.offsetDb},${it.slotByte}" }
        }
        val held = read.bands.map { band(it.registers, it.enabled) }
        // the Max: the EQ the person set, not the bands its headroom is made of; the fingerprint stays on the registers
        val (bands, preamp) = if (model.ownCut == null) held to read.preampDb
            else OwnCutHeadroom.originals(held, rows, read.preampDb, model)
        // The mute of a send that did not finish is no preamp of anyone's EQ.
        val muted = if (model.protocol == WalkPlayVariant.OCTAVE) read.outputTrim == Octave.MUTE
            else model.muteRegister < model.preampMin * model.preampScale &&
                (read.rawTrim ?: read.preampDb) <= model.muteRegister / model.preampScale
        return DacState(device.unit, slot, bands,
            if (model.protocol == WalkPlayVariant.OCTAVE) read.playedDb else preamp.toDouble(), settings,
            fingerprint(read.slot, read.preampDb, rows, read.rawTrim) + extra,
            model.readOnly, canMatchProfile = extra.isEmpty(), settingNotes = firmwareNote(read.firmware),
            importIssues = if (muted) listOf("The DAC is still muted by a send that did not finish") else emptyList(),
            // 1.9 used the echo tag in the preference key, not the logical Custom slot.
            legacyProfileLink = if (extra.isNotEmpty()) null else LegacyProfileLink(read.slot,
                read.bands.joinToString(";") { it.registers.toString() } + "|${read.preampDb}"))
    }

    private fun invalidate() {
        latest = null
        planned = null
        applied = null
        pending = null
    }

    override suspend fun readState(): DacState {
        // Use the family's own post-write comparison once. Never repeat a control read
        // using the display-only "louder channel" rule after a stereo SET.
        val back = pending
        pending = null
        planned = null
        latest = null
        if (back != null) return back.also { latest = it }
        applied = null
        val read = session.read()
        val rows = WalkPlaySettingsCodec.of(model).filter { row ->
            (model.protocol == WalkPlayVariant.TRN && row.writeCommand == null) || record.settings.any { it.id == row.recordId }
        }
        val settings = session.readSettings(rows).mapNotNull { r ->
            r.value?.let { rows.single { row -> row.id == r.id }.recordId to it }
        }.toMap()
        return state(read, settings).also { latest = it }
    }

    private val WalkPlayRow.recordId get() = if (quietWrite) "ember-filter" else id

    override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
        planned = null
        if (current !== latest || current.readOnly || slot != this.slot || current.activeSlot != slot)
            return WritePlan.Rejected(listOf("Read the active user bank first"))
        val active = profile.forDeviceWrite() ?: return WritePlan.Rejected(listOf("Non-finite EQ values"))
        val before = requireNotNull(raw)
        if (model.id == TP35_PRO && before.slot != 0)
            return WritePlan.Rejected(listOf("Your TP35 Pro isn't on Custom EQ, so nothing was sent. Switch it to Custom EQ, then connect again."))
        val eq = session.plan(active)
        if (eq is WalkPlayPlan.Rejected) return WritePlan.Rejected(eq.issues)
        require(eq is WalkPlayPlan.Ready)
        // The added-device allow-list would reject this frame after the bands had already left.
        if (model.added && eq.preampDb > 0)
            return WritePlan.Rejected(listOf("The added-device commit does not allow positive preamp"))
        if (model.protocol == WalkPlayVariant.EPZ_TP65 && eq.preampDb != before.preampDb)
            return WritePlan.Rejected(listOf("TP65 preamp is read only"))
        val target = WritePlan.Ready(slot, fingerprint(model.destination(before.slot), eq.preampDb, eq.bands.map { it.registers() }),
            READ_BACK_AND_COMPARE)
        planned = Plan(target, eq, before.slot)
        return target
    }

    @GuardedWrite
    override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
        val request = requireNotNull(planned?.takeIf { it.target === plan })
        invalidate()
        val start = session.mutations
        val result = session.writePlan(request.eq, true, expectedSlot = request.tag)
        applied = request
        failure = result.reason
        pending = state(requireNotNull(result.readback))
        return AppliedWrite(session.mutations - start, READ_BACK_AND_COMPARE)
    }

    override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState) = when {
        applied?.target !== plan || latest !== readBack -> VerificationResult.NotConfirmed("Unexpected readback")
        failure != null || readBack.activeSlot != plan.slot || readBack.fingerprint != plan.fingerprint ->
            VerificationResult.Mismatch(failure ?: "EQ or tag differs", readBack)
        else -> VerificationResult.Verified(readBack)
    }

    @GuardedWrite
    override suspend fun writeComparison(target: List<Band>): TempResult {
        fun blocked(): Nothing = throw WriteRefusedException(WriteRefusalCode.RAM_AB_NOT_PROVEN, "Invalid RAM comparison")
        val read = raw ?: blocked()
        val a = read.bands.map { band(it.registers, it.enabled) }
        val flattensPass = device.abFlattensPass
        if (latest?.bands != a || !flattensPass && a.any { it.type.isPass }) blocked()
        val bypass = target != a
        if (bypass && target != a.flattened()) blocked()
        val indices = read.bands.indices.filter {
            read.bands[it].enabled && (read.bands[it].registers.gain256 != 0 || a[it].type.isPass)
        }
        if (indices.isEmpty()) blocked()
        // A DAC that plays its registers plays every type as read. The Micro's high shelf is emulated, so it reads only these two.
        val restorable = if (model.protocol == WalkPlayVariant.KEYX) model.caps.types.map(Wire::typeCode)
            else listOf(Wire.TYPE_PK, Wire.TYPE_LSQ)

        // A is already in physical filters. An emulated high shelf reads back as a low shelf.
        if (WalkPlayPlanner(model).microBandIssues(indices.map { a[it] }).isNotEmpty()) blocked()
        val restore = indices.map { i ->
            val row = read.bands[i]
            if (row.registers.typeCode !in restorable) blocked()
            if (a[i].exceedsShelfCeiling(model.caps.shelfForm)) blocked()
            val write = Wire.bandWrite(i, a[i], model.caps)
            if (write.registers() != row.registers || row.slotByte != read.slot) blocked()
            write
        }
        val flat = restore.map {
            if (!a[it.index].type.isPass) it.copy(gainDb = 0.0)
            else Wire.bandWrite(it.index, listOf(a[it.index]).flattened().single(), model.caps)
        }
        // Without the latch each band plays as it lands: boosts leave first and come back last, so the curve
        // between two frames stays under the louder of A and B (but for a resonant filter's own dip or peak).
        fun boost(write: Wire.BandWrite) = !a[write.index].type.isPass && a[write.index].gainDb > 0
        val toB = if (model.ramLatch) flat else flat.sortedByDescending(::boost)
        val toA = if (model.ramLatch) restore else restore.sortedBy(::boost)
        // writeTemporary encodes the entire outgoing sequence before TX. Check the inverse first.
        runCatching { Wire.temporaryBandSequence(if (bypass) toA else toB, read.slot, model.ramLatch) }
            .getOrElse { blocked() }
        val start = session.mutations
        val lost = sendRam(if (bypass) toB else toA)
        if (lost.isNotEmpty()) {
            // Half of B is no comparison: leave the DAC on A as far as it takes it.
            if (bypass) try { sendRam(toA) } catch (_: LinkTimeoutException) { }
            throw WriteRefusedException(WriteRefusalCode.FINGERPRINT_MISMATCH, "A/B: band ${lost.joinToString()} did not read back")
        }
        // The KEYX alone is asked for its bands (WalkPlaySuspendSession.writeTemporary).
        return TempResult(session.mutations - start, readBack = model.protocol == WalkPlayVariant.KEYX)
    }

    @GuardedWrite
    override suspend fun writeTempRam(bands: List<Band>): TempResult {
        // The entire in-memory curve replaces the previous one, including flat spares.
        // Emulated high shelves fold their offset into the preamp in a persistent plan.
        // Validate the bands against a neutral register here. RAM never sends that register.
        val eq = WalkPlayPlanner(model).plan(bands, -WalkPlayPlanner.highShelfGainSum(bands))
        require(eq is WalkPlayPlan.Ready) { "Invalid temporary EQ" }
        val start = session.mutations
        val lost = sendRam(eq.bands)
        if (lost.isNotEmpty())
            throw WriteRefusedException(WriteRefusalCode.FINGERPRINT_MISMATCH, "Temporary EQ: band ${lost.joinToString()} did not read back")
        return TempResult(session.mutations - start)
    }

    /** The bands the DAC did not take (only a DAC that is asked, see [WalkPlaySuspendSession.writeTemporary]). */
    private suspend fun sendRam(writes: List<Wire.BandWrite>): List<Int> {
        require(model.ram && record.ab.ramWrite == RamWriteStatus.PROVEN && record.ab.mode == AbMode.RAM)
        require(latest?.activeSlot == slot && slot != null && !model.readOnly)
        planned = null
        applied = null
        return session.writeTemporary(writes, requireNotNull(raw).slot, true)
    }

    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite {
        require(record.settings.single { it.id == id }.storedWritable.value)
        val current = requireNotNull(latest)
        require(!current.readOnly && current.activeSlot == slot && slot != null)
        val row = WalkPlaySettingsCodec.of(model).single { it.recordId == id }
        invalidate()
        val start = session.mutations
        val outcome = session.writeSetting(row.id, value, true, save = row.id == WalkPlaySettingsCodec.MIC)
        val settings = current.settings - id
        pending = current.copy(settings = outcome.readback?.let { settings + (id to it) } ?: settings)
        return AppliedWrite(session.mutations - start, READ_BACK_AND_COMPARE)
    }

    override fun asPlayed(plan: WritePlan.Ready, streamHz: Int): List<Dsp.Biquad> {
        val acoustic = record.peq.acoustic
        if (acoustic.dspExecution.value == DspExecution.UNKNOWN) return emptyList()
        val intent = requireNotNull(listOfNotNull(planned, applied).singleOrNull { it.target === plan })
        val rate = acoustic.designRateHz?.value ?: streamHz.toDouble()
        require(rate > 0)
        return intent.eq.bands.map { w ->
            val played = if (acoustic.dspExecution.value == DspExecution.COEFFICIENTS)
                Band("dac${w.index}", Wire.filterType(w.typeCode), w.freq, w.gainDb, w.q)
            else band(w.registers())
            Dsp.biquad(played, requireNotNull(acoustic.shelfForm).value, rate)
        }
    }

    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState = throw UnsupportedOperationException("Opaque slot byte")

    override val reset: ResetDriver? = if (!model.canReset || model.readOnly) null else object : ResetDriver {
        private var flow: WalkPlayResetFlow? = null
        private var sequence = 0L

        @GuardedWrite
        override suspend fun captureBackup(): ByteArray {
            flow = null
            val backup = session.captureForReset(true, ++sequence)
            require(backup.unreadSettings.isEmpty()) { "Incomplete settings backup" }
            flow = WalkPlayResetFlow(model).also { it.begin(backup) }
            val text = backup.toText()
            if (runCatching { WalkPlayResetBackup.parse(text) }.getOrNull() != backup) throw InexactBackupException()
            return text.encodeToByteArray()
        }

        @GuardedWrite
        override suspend fun factoryClear(onSent: () -> Unit): List<String> {
            val current = requireNotNull(flow)
            invalidate()
            val start = session.mutations
            val sent = try {
                session.factoryReset(current.confirm(ownerConsent = true))
            } finally {
                // A disconnect may cancel a pause after only part of the reset sequence.
                if (session.mutations > start) onSent()
            }
            current.sent()
            check(sent.note == null) { sent.note.orEmpty() }
            val after = session.captureForReset(true, ++sequence)
            val changes = current.compared(after)
            val pure = WalkPlayResetCodec.pureBands().map { Wire.parseBand(it).registers }
            check(after.preampDb == 0 && after.bands.take(8) == pure) { "Factory EQ not confirmed" }
            return changes
        }

        @GuardedWrite
        override suspend fun restore(backup: ByteArray): ResetRestoreResult {
            val current = requireNotNull(flow)
            val original = requireNotNull(current.backup)
            require(current.step == WalkPlayResetFlow.Step.COMPARED && backup.contentEquals(original.toText().encodeToByteArray()))
            invalidate()
            val result = session.restoreAfterReset(original)
            current.restored()
            return ResetRestoreResult(result.lines, result.ok)
        }
    }
}
