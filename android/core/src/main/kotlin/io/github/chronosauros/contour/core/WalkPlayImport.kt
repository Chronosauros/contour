package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.walkplay.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import io.github.chronosauros.contour.family.walkplay.WalkPlayPlan as DevicePlan
import io.github.chronosauros.contour.session.DeviceEditorSpec

/** Reconstruct a rig backup and require a register-exact round trip before offering restore. */
fun WalkPlayModelSpec.importSnapshot(snapshot: WalkPlaySnapshot, editor: DeviceEditorSpec, asHeld: Boolean = false): DacImport =
    RegisterImport(this, editor).decode(snapshot, asHeld)

private class RegisterImport(private val model: WalkPlayModelSpec, private val editor: DeviceEditorSpec) {
    private val caps = model.caps
    private val planner = WalkPlayPlanner(model) { bands, db ->
        if (model.preampMaxDb == editor.preampMax.toInt()) editor.preampRefusal(bands, db)
        else {
            if (kotlin.math.floor(db + model.outgoing(bands, db).levelDb + 1e-6).toInt() in model.preampMin..model.preampMaxDb) null
            else "DAC preamp outside supported policy"
        }
    }

    private fun matches(plan: DevicePlan.Ready, regs: List<WalkPlay.Registers>, preampDb: Int) =
        plan.preampDb == preampDb && plan.bands.map { it.registers() } == regs

    fun decode(s: WalkPlaySnapshot, asHeld: Boolean) = if (model.experimental)
        strict(s.bands, s.preampDb, asHeld) else emulated(s.bands, s.preampDb)

    private fun emulated(bands: List<WalkPlay.DeviceBand>, preampDb: Int): DacImport {
        if (bands.size != caps.bands || bands.indices.any { bands[it].registers.index != it }) {
            return DacImport.Rejected(listOf("Expected all ${caps.bands} DAC slots in order"))
        }
        if (preampDb !in model.preampMin..model.preampMaxDb) {
            return DacImport.Rejected(listOf("DAC preamp $preampDb dB outside ${model.preampMin}..${model.preampMaxDb} dB"))
        }
        // Keep one factory-flat band editable when the entire DAC is flat.
        val native = setOf(WalkPlay.TYPE_PK, WalkPlay.TYPE_LSQ) + caps.types.filter { it.isPass }.map(WalkPlay::typeCode)
        val lastUsed = maxOf(0, bands.indexOfLast { it.registers != model.flat[it.registers.index].registers() })
        val reconstructed = ArrayList<Band>()
        for (slot in 0..lastUsed) {
            val deviceBand = bands[slot]
            val r = deviceBand.registers
            if (!deviceBand.enabled || r.typeCode !in native) {
                return DacImport.Rejected(listOf("DAC band ${slot + 1}: disabled or unsupported native type ${r.typeCode}; cannot import exactly"))
            }
            // A pass filter has no gain: a non-zero gain register is not something Contour wrote.
            if (deviceBand.type.isPass && r.gain256 != 0) {
                return DacImport.Rejected(listOf("DAC band ${slot + 1}: pass filter with a gain register; cannot import exactly"))
            }
            // Whole Hz and Q in 1/256 steps: exactly what the registers hold and CrinEar's tool shows.
            val frequency = r.freq.toDouble()
            val q = WalkPlay.intendedQ(r.q256, deviceBand.type, caps)
            reconstructed += Band("dac$slot", deviceBand.type, frequency, r.gain256 / 256.0, q)
        }
        val eq = ImportedEq(reconstructed, preampDb.toDouble())
        val candidate = planner.plan(eq.bands, eq.preampDb)
        if (candidate is DevicePlan.Rejected && candidate.issues.all { SendBlocked.isBandRefusal(it) }) {
            // The DAC already holds a band Contour would refuse to send (written by another tool): load what it holds,
            // with the refusal as a warning; the plan stays Rejected, so sending it back stays blocked.
            val writes = List(caps.bands) { slot -> if (slot < reconstructed.size) WalkPlay.bandWrite(slot, reconstructed[slot], caps) else model.flat[slot] }
            if (matches(DevicePlan.Ready(writes, preampDb), bands.map { it.registers }, preampDb)) {
                return DacImport.Ready(eq, candidate.issues.joinToString(" ") + " Sending it back stays blocked until you change the band.")
            }
        }
        if (candidate !is DevicePlan.Ready || !matches(candidate, bands.map { it.registers }, preampDb)) {
            val issue = if (candidate is DevicePlan.Rejected) candidate.issues.joinToString("; ")
                else "quantised registers differ on re-encode"
            return DacImport.Rejected(listOf("DAC state cannot be imported exactly: $issue"))
        }
        return DacImport.Ready(eq)
    }

    private fun strict(bands: List<WalkPlay.DeviceBand>, preampDb: Int, asHeld: Boolean): DacImport {
        if (bands.size != caps.bands || bands.indices.any { bands[it].registers.index != it })
            return DacImport.Rejected(listOf("Expected all ${caps.bands} DAC slots in order"))
        // TRN 0.5 and 0.6 can hold +1. Firmware 0.6 failed the initial write. Preserve the value
        // for FROM DAC only, never for a rig backup that must be directly restorable.
        val readOnlyPreamp = model.protocol == WalkPlayVariant.TRN && !asHeld && preampDb == 1
        // The Max plays what another tool or an older Contour left there, its own cut included, also below the range: it loads, a send of it is refused.
        if (!readOnlyPreamp && (model.ownCut == null || model.protocol == WalkPlayVariant.TRN && preampDb > 0) && preampDb !in model.preampMin..model.preampMaxDb) return DacImport.Rejected(listOf("DAC preamp outside supported policy"))
        val held = bands.filter { it.enabled }
        val skipped = bands.size - held.size
        if (held.isEmpty()) return DacImport.Rejected(listOf("DAC holds no enabled band"))
        // The registers as a send would leave them: the held bands in order, then the factory flat spares.
        val held10 = List(caps.bands) { i -> held.getOrNull(i)?.registers?.copy(index = i) ?: model.flat[i].registers() }
        // Keep one editable band when the whole DAC is factory flat.
        val last = maxOf(0, held.indices.indexOfLast { held10[it] != model.flat[it].registers() })
        // a template of added DACs reads every type of the family and refuses to send back what it does not offer; a record's DAC is read by what it offers
        val nativeCodes = (if (model.added) setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF, FilterType.LOW_PASS, FilterType.HIGH_PASS) else caps.types).map { WalkPlay.typeCode(it) }.toSet()
        val reconstructed = held.take(last + 1).mapIndexed { i, b ->
            val r = b.registers
            if (r.typeCode !in nativeCodes) return DacImport.Rejected(listOf("DAC band ${r.index + 1}: unsupported type"))
            Band("dac$i", b.type, r.freq.toDouble(), WalkPlay.intendedGain(r.gain256, b.type, caps), WalkPlay.intendedQ(r.q256, b.type, caps))
        }
        val eq = ImportedEq(reconstructed, preampDb.toDouble())
        val note = if (skipped == 0) "" else " $skipped disabled DAC slot${if (skipped == 1) "" else "s"} left out."
        if (model.ownCut != null && !asHeld) return ownCut(held, nativeCodes, preampDb, note)
        // the EMBER-01: the EQ the person set, not the bands its headroom is made of
        if (model.autoInsideEq && !asHeld) for ((b, pre) in EmberHeadroom.originals(reconstructed, preampDb, caps)) {
            val sent = planner.plan(b, pre)
            if (sent is DevicePlan.Ready && matches(sent, held10, preampDb)) return DacImport.Ready(ImportedEq(b, pre), note.trim().ifEmpty { null })
        }
        val candidate = planner.plan(eq.bands, eq.preampDb, asSet = model.autoInsideEq)
        // A boosted high shelf another tool wrote as such: Contour sends that curve as a low shelf, so its registers differ.
        val straight = model.outgoing(eq.bands, eq.preampDb).levelDb != 0.0
        if (candidate is DevicePlan.Ready) {
            val held = if (straight) candidate.copy(bands = List(caps.bands) { i -> if (i < reconstructed.size) WalkPlay.bandWrite(i, reconstructed[i], caps) else model.flat[i] }, preampDb = preampDb) else candidate
            return if (matches(held, held10, preampDb)) DacImport.Ready(eq, note.trim().ifEmpty { null })
                else DacImport.Rejected(listOf("DAC state cannot be re-encoded exactly"))
        }
        val refused = (candidate as DevicePlan.Rejected).issues
        val importOnly = if (readOnlyPreamp || straight) editor.preampRefusal(eq.bands, preampDb.toDouble()) else null
        if (refused.all { it == importOnly || SendBlocked.isBandRefusal(it) || it.endsWith(": outside ${caps.name} supported types/ranges") }) {
            val writes = List(caps.bands) { i -> if (i < reconstructed.size) WalkPlay.bandWrite(i, reconstructed[i], caps) else model.flat[i] }
            if (matches(DevicePlan.Ready(writes, preampDb), held10, preampDb)) {
                if (importOnly != null) return DacImport.Ready(eq, refused.joinToString(" ") + note)
                val fitsOnSend = model.protocol == WalkPlayVariant.TRN && DeviceFit.block(editor,
                    Profile("dac", caps.name, bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)
                ).let { it.simplifies && it.issues.isEmpty() }
                val action = if (fitsOnSend) "Out-of-range frequencies will be fitted when you send this EQ."
                    else "Sending it back stays blocked until you change the band."
                return DacImport.Ready(eq, refused.joinToString(" ") { if (it.endsWith(".")) it else "$it." } + " $action$note")
            }
        }
        return DacImport.Rejected(listOf("DAC state cannot be re-encoded exactly"))
    }

    /**
     * The Max: the EQ the person set ([OwnCutHeadroom.originals], the same rule as the app's read) with the preamp it plays. Registers another tool left need not come back the same: a send adds the headroom they
     * lack and sounds as they do.
     */
    private fun ownCut(held: List<WalkPlay.DeviceBand>, nativeCodes: Set<Int>, preampDb: Int, note: String): DacImport {
        held.firstOrNull { it.registers.typeCode !in nativeCodes }?.let { return DacImport.Rejected(listOf("DAC band ${it.registers.index + 1}: unsupported type")) }
        val decoded = held.map { b ->
            val r = b.registers
            Band("dac${r.index}", b.type, r.freq.toDouble(), WalkPlay.intendedGain(r.gain256, b.type, caps), WalkPlay.intendedQ(r.q256, b.type, caps))
        }
        val rows = held.map { it.registers }
        val (set, p) = OwnCutHeadroom.originals(decoded, rows, preampDb, model)
        // the trailing factory flat spares are not the person's; with shelves turned back all bands are in use
        val cut = decoded.size - set.size
        val used = if (set != decoded.drop(cut)) set.lastIndex else set.indices.indexOfLast { rows[it + cut] != model.flat[rows[it + cut].index].registers() }
        val eq = ImportedEq(set.take(maxOf(0, used) + 1), p.toDouble())
        val refused = (planner.plan(eq.bands, eq.preampDb) as? DevicePlan.Rejected)?.issues
        val fits = refused != null && model.protocol == WalkPlayVariant.TRN && DeviceFit.block(editor,
            Profile("dac", caps.name, bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)
        ).let { it.simplifies && it.issues.isEmpty() }
        val warning = if (refused == null) note.trim() else if (fits) "Out-of-range frequencies will be fitted when you send this EQ.$note" else refused.joinToString(" ") { if (it.endsWith(".")) it else "$it." } + " Sending it back stays blocked until you change it.$note"
        return DacImport.Ready(eq, warning.ifEmpty { null })
    }
}
