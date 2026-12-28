package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import kotlin.math.floor

class WalkPlayPlanner(
    private val model: WalkPlayModelSpec,
    private val refusal: (List<Band>, Double) -> String? = { bands, db ->
        if (floor(db + model.outgoing(bands, db).levelDb + 1e-6) in model.preampMin.toDouble()..model.preampMaxDb.toDouble()) null
        else "Preamp outside the range of ${model.name}"
    },
) {
    private val caps = model.caps
    private val autoInsideEq = model.autoInsideEq
    private val preampMin = model.preampMin

    private fun register(bands: List<Band>, db: Double?): Int {
        val value = held(if (db == null) model.autoRegister(bands) else floor(db + model.outgoing(bands, db).levelDb + 1e-6).toInt())
        return value.coerceIn(preampMin, model.preampMaxDb)
    }

    /** The next preamp down that the DAC can play ([WalkPlayModelSpec.preampStep]); [db] itself on a DAC that takes every whole dB. */
    private fun held(db: Int) = Preamp.floorTo(db.toDouble(), model.preampStep.toDouble()).toInt()

    private fun fmt(x: Double) = if (x == floor(x)) x.toLong().toString() else x.toString()

    internal fun microBandIssues(bands: List<Band>): MutableList<String> {
        val issues = ArrayList<String>()
        val count = bands.count { it.enabled }
        if (count > caps.bands) issues += "$count enabled bands; ${caps.name} has ${caps.bands}"
        bands.forEachIndexed { i, b ->
            if (!b.enabled) return@forEachIndexed
            val n = "Band ${i + 1}"
            if (b.type !in caps.types) issues += "$n: ${b.type} is not supported by ${caps.name}"
            if (!(b.freqHz >= caps.freqMinHz && b.freqHz <= caps.freqMaxHz)) {
                issues += "$n: ${fmt(b.freqHz)} Hz outside ${fmt(caps.freqMinHz)}-${fmt(caps.freqMaxHz)} Hz"
            }
            // A pass filter the device offers has no gain (0 goes out, see [WalkPlay.bandWrite]): its stored gain is not held to the range. One the device
            // does not offer is refused above, with its gain checked as before.
            val noGain = b.type.isPass && b.type in caps.types
            if (!noGain && !(b.gainDb >= caps.gainMinDb && b.gainDb <= caps.gainMaxDb)) {
                issues += "$n: ${fmt(b.gainDb)} dB outside ${fmt(caps.gainMinDb)}..${fmt(caps.gainMaxDb)} dB"
            }
            val qRange = caps.qRange(b.type)
            if (!(b.q >= qRange.start && b.q <= qRange.endInclusive)) {
                issues += "$n: Q ${fmt(b.q)} outside ${fmt(qRange.start)}-${fmt(qRange.endInclusive)}"
            }
        }
        return issues
    }

    private fun micro(bands: List<Band>, preampDb: Double?): WalkPlayPlan {
        val issues = microBandIssues(bands)
        val active = bands.filter { it.enabled }
        if (preampDb != null && !preampDb.isFinite()) issues += "Preamp $preampDb dB is not a number"
        if (preampDb != null && preampDb.isFinite()) refusal(active, preampDb)?.let { issues += it }
        if (issues.isNotEmpty()) return WalkPlayPlan.Rejected(issues)
        val dev = model.outgoing(active).bands
        val writes = List(caps.bands) { slot ->
            if (slot < dev.size) WalkPlay.bandWrite(slot, dev[slot], caps) else model.flat[slot]
        }
        // Slots follow the enabled bands in order; the editor numbers every band, enabled or not.
        val rows = bands.indices.filter { bands[it].enabled }
        writes.forEachIndexed { slot, write ->
            // The emulated LOW SHELF of a HIGH SHELF is what goes out, so that is what is checked (original and
            // quantised values); a band that does not fit is refused, never wrapped.
            when (val failure = runCatching { WalkPlay.bandWriteReport(write, 0) }.exceptionOrNull()) {
                null -> if (slot < active.size && active[slot].exceedsShelfCeiling(ShelfForm.SLOPE))
                    issues += SendBlocked.band(caps.name, rows[slot] + 1, active[slot].type)
                is Q30Biquad.Q30Overflow ->
                    issues += SendBlocked.band(caps.name, (rows.getOrNull(slot) ?: slot) + 1, active.getOrNull(slot)?.type ?: FilterType.PEAK)
                else -> issues += "Band ${slot + 1}: non-finite biquad coefficients; cannot send to ${caps.name}"
            }
        }
        if (issues.isNotEmpty()) return WalkPlayPlan.Rejected(issues)
        val deviceGain = if (preampDb == null) {
            val needed = runCatching { Preamp.auto(dev, DacDsp(ShelfForm.SLOPE, caps.curveRateHz)) }.getOrElse {
                return WalkPlayPlan.Rejected(listOf("AUTO preamp: no finite response; cannot send to ${caps.name}"))
            }
            // AUTO that needs more than the device takes is refused with the number, not sent as -30.
            if (needed < model.preampMin) return WalkPlayPlan.Rejected(listOf(SendBlocked.auto(needed, model.preampMin)))
            needed
        } else runCatching { register(active, preampDb) }.getOrElse {
            return WalkPlayPlan.Rejected(listOf("AUTO preamp: no finite response; cannot send to ${caps.name}"))
        }
        return WalkPlayPlan.Ready(writes, deviceGain)
    }

    fun plan(bands: List<Band>, preampDb: Double?, asSet: Boolean = false): WalkPlayPlan {
        if (model.id.startsWith("user-added:") && preampDb != null && preampDb > 0.0)
            return WalkPlayPlan.Rejected(listOf("Preamp outside the range of ${model.name}"))
        if (!model.experimental) return micro(bands, preampDb)
        val issues = ArrayList<String>()
        val active = bands.filter { it.enabled }
        if (active.size > caps.bands) issues += "${active.size} enabled bands; ${caps.name} has ${caps.bands}"
        bands.forEachIndexed { i, b ->
            // Even disabled input must be finite; nothing invalid can reach a write sequence.
            if (!b.freqHz.isFinite() || !b.gainDb.isFinite() || !b.q.isFinite()) issues += "Band ${i + 1}: non-finite values"
            if (b.enabled && (b.type !in caps.types || b.freqHz !in caps.freqMinHz..caps.freqMaxHz ||
                    b.gainDb !in caps.gainMinDb..caps.gainMaxDb || b.q !in caps.qRange(b.type)))
                issues += "Band ${i + 1}: outside ${caps.name} supported types/ranges"
        }
        if (preampDb != null) refusal(active, preampDb)?.let { issues += it }
        if (issues.isNotEmpty()) return WalkPlayPlan.Rejected(issues)
        return runCatching {
            // Native shelves have their own type codes. The record controls register scaling,
            // overflow wrapping and the optional fallback for undefined auxiliary coefficients.
            // The EMBER-01's headroom is made of bands: a shelf turned round, or a cut band in front ([EmberHeadroom]).
            if (autoInsideEq && preampDb == null) EmberHeadroom.refusal(active, caps)?.let { return@runCatching WalkPlayPlan.Rejected(listOf(it)) }
            val out = if (autoInsideEq && !asSet) EmberHeadroom.send(active, preampDb, caps) else null
            val turned = model.outgoing(active, preampDb)
            // The Max: the person's preamp is what it plays; the room in front of its filters is made of bands ([OwnCutHeadroom]).
            val own = if (model.ownCut != null && !asSet) OwnCutHeadroom.send(active, register(active, preampDb), model) else null
            // [register] would clamp it, and the DAC would play the boost with less room than the profile leaves.
            if (preampDb != null && turned.levelDb > 0 && floor(preampDb + turned.levelDb + 1e-6) > model.preampMaxDb)
                return@runCatching WalkPlayPlan.Rejected(listOf("Preamp outside the range of ${model.name}"))
            val sent = own?.bands ?: out?.bands ?: turned.bands
            val writes = List(caps.bands) { i -> if (i < sent.size) WalkPlay.bandWrite(i, sent[i], caps) else model.flat[i] }
            // Preflight every band. Coefficient-driven devices still reject Q30 overflow.
            val rows = bands.indices.filter { bands[it].enabled }
            val blocked = ArrayList<String>()
            writes.forEachIndexed { i, w ->
                val failure = runCatching { WalkPlay.bandWriteReport(w, 0) }.exceptionOrNull() ?: return@forEachIndexed
                // the Max's slots are not the bands' order: its cut band stands first
                val of = own?.from?.getOrNull(i) ?: i
                val row = (rows.getOrNull(of) ?: i) + 1
                val band = active.getOrNull(of)
                blocked += band?.let { steepShelf(row, it) }
                    ?: if (failure is Q30Biquad.Q30Overflow) SendBlocked.band(caps.name, row, band?.type ?: FilterType.PEAK) else throw failure
            }
            if (blocked.isNotEmpty()) return@runCatching WalkPlayPlan.Rejected(blocked)
            // AUTO that needs more than the device takes is refused with the number, not sent as -30.
            if (preampDb == null && !autoInsideEq) {
                val needed = held(model.autoRegister(active))
                if (needed < preampMin) return@runCatching WalkPlayPlan.Rejected(listOf(SendBlocked.auto(needed, preampMin)))
            }
            // A preamp by hand goes out as far as it can protect; AUTO promises that nothing clips inside.
            if (preampDb == null && own != null && OwnCutHeadroom.refuses(own)) return@runCatching WalkPlayPlan.Rejected(listOf(SendBlocked.autoNoBand(caps.bands)))
            val device = if (autoInsideEq && asSet) kotlin.math.floor(requireNotNull(preampDb) + 1e-6).toInt() else own?.preampDb ?: out?.register ?: register(active, preampDb)
            // The TP65's preamp write was never tried on a unit, so Contour sends none ([WalkPlay.tp65WriteSequence]): a send leaves the DAC's preamp as it is (0 dB on the
            // tested unit) and is refused when the profile asks for another one, AUTO's cut for a boost included.
            if (model.protocol == WalkPlayVariant.EPZ_TP65 && device != 0) return@runCatching WalkPlayPlan.Rejected(listOf(TP65_PREAMP_REFUSAL.replace("%d", fmt(device - turned.levelDb))))
            WalkPlayPlan.Ready(writes, device)
        }.getOrElse { WalkPlayPlan.Rejected(listOf("Invalid EQ: ${it.message}")) }
    }

    /**
     * The refusal of a shelf whose slope the coefficient formula cannot express at this gain, with the Q it takes there ([WalkPlayWire.shelfQCeiling]); null for every other band.
     * The bytes are made from the Q and from the register's rounding of it, so the highest Q named is one that passes both.
     */
    private fun steepShelf(row: Int, b: Band): String? {
        if (!b.type.isShelf) return null
        var top = WalkPlay.shelfQCeiling(b.gainDb) ?: return null
        fun finite(q: Double) = WalkPlay.shelfQDefined(b.gainDb, q) && WalkPlay.bandWrite(0, b.copy(q = q), caps).registers().let {
            WalkPlay.shelfQDefined(WalkPlay.intendedGain(it.gain256, b.type, caps), WalkPlay.intendedQ(it.q256, b.type, caps))
        }
        if (finite(b.q)) return null
        while (top > 0.01 && !finite(top)) top -= 0.01
        return "Band $row: shelf Q ${Decimal.fixed(b.q, 2)} outside ${Decimal.fixed(caps.qRange(b.type).start, 2)}-${Decimal.fixed(top, 2)}"
    }

    companion object {
        const val TP65_PREAMP_REFUSAL = "Contour does not write the EPZ TP65 preamp yet, so it stays at 0 dB; this EQ asks for %d dB. Reduce the boosts, or set the preamp to 0 dB (boosts may then clip)."

        fun deviceBands(bands: List<Band>): List<Band> = TurnedShelves.of(bands) { it.type == FilterType.HIGH_SHELF }.bands

        fun highShelfGainSum(bands: List<Band>): Double =
            bands.filter { it.enabled && it.type == FilterType.HIGH_SHELF }.sumOf { it.gainDb }
    }
}

fun Band.exceedsShelfCeiling(form: ShelfForm): Boolean =
    form == ShelfForm.SLOPE && type.isShelf && q > 1.0 && WalkPlay.shelfQCeiling(gainDb)?.let { q > it } == true
