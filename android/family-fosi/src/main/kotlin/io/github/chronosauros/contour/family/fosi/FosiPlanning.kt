package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Preamp
import io.github.chronosauros.contour.core.isPass
import kotlin.math.abs
import kotlin.math.roundToLong
import io.github.chronosauros.contour.family.fosi.FosiCodec.Snapshot
import io.github.chronosauros.contour.family.fosi.FosiCodec.RawBand
import io.github.chronosauros.contour.family.fosi.FosiCodec.TYPE_OFF
import io.github.chronosauros.contour.family.fosi.FosiCodec.bits
import io.github.chronosauros.contour.family.fosi.FosiCodec.BandRefusal
import io.github.chronosauros.contour.family.fosi.FosiCodec.headQueries
import io.github.chronosauros.contour.family.fosi.FosiCodec.settingQueries
import io.github.chronosauros.contour.family.fosi.FosiCodec.typeText

internal object FosiPlanning {
    /** The band a position holds when it is not used: off, Q [FosiModelSpec.unusedQ], the record's bandwidth, 0 dB, the frequency of the maker's flat set for that position. */
    fun unusedBand(model: FosiModelSpec, slot: Int, index: Int) =
        RawBand(slot, index, TYPE_OFF, bits(model.flatFrequenciesHz[index]), bits(model.unusedQ), bits(model.bandwidth), bits(0.0))

    /** All bands of a slot as a send writes them: the enabled bands sorted by frequency, then the unused ones at their positions. [bands] must have passed [issues]. */
    fun plan(model: FosiModelSpec, slot: Int, bands: List<Band>, rateHz: Int = FosiPlay.DEFAULT_RATE_HZ): List<RawBand> {
        require(slot in model.userSlots) { "Slot $slot is not one of ${model.userSlots.joinToString(", ")}" }
        val used = bands.filter { it.enabled }.sortedBy { it.freqHz }
        require(used.size <= model.bandCount) { "${used.size} bands; ${model.name} has ${model.bandCount}" }
        return List(model.bandCount) { i ->
            val b = used.getOrNull(i) ?: return@List unusedBand(model, slot, i)
            val code = model.typeCodes[b.type] ?: throw IllegalArgumentException("${b.type.name} is not a DS3 filter type Contour writes")
            val gain = if (b.type.isPass) 0.0 else b.gainDb
            // Refuse unrepresentable bands first. Only read-back rounding can then take a held value past a limit.
            FosiPlay.refusal(model, bands.indexOfFirst { it === b } + 1, b.type, b.freqHz, b.q, gain, rateHz)?.let { throw BandRefusal(listOf(it)) }
            val held = FosiPlay.held(model, b.type, b.freqHz, b.q, gain, rateHz) ?: throw BandRefusal(listOf("Band ${bands.indexOfFirst { it === b } + 1}: ${b.freqHz} Hz is not below half the sample rate"))
            val freqHz = held.freqHz.coerceIn(model.minFrequencyHz, model.maxFrequencyHz)
            val q = held.q.coerceIn(model.minQ, model.maxQ)
            RawBand(slot, i, code, bits(freqHz), bits(q), bits(held.bandwidth ?: model.bandwidth), bits(gain))
        }
    }

    /** The overall gain register for [preampDb] (the effective preamp of the profile): whole dB, rounded down. */
    fun gainRegister(preampDb: Double): Int = Preamp.floorTo(preampDb, 1.0).toInt()

    /** Why [bands] cannot be sent to [model] (empty = they can): the ranges of the record. The bands are not otherwise judged: the unit plays what it plays (the record's `peq.types` map decides which code a type is written as). */
    fun issues(model: FosiModelSpec, bands: List<Band>, rateHz: Int? = null): List<String> = buildList {
        checkBands(model, bands, rateHz) { add(it()) }
    }

    /** Stop at the first issue without building messages for library candidates. */
    fun canMatch(model: FosiModelSpec, bands: List<Band>, rateHz: Int): Boolean {
        checkBands(model, bands, rateHz) { return false }
        return true
    }

    private inline fun checkBands(model: FosiModelSpec, bands: List<Band>, rateHz: Int?, issue: (() -> String) -> Unit) {
        if (bands.size > model.bandCount) {
            issue { "${bands.size} bands; ${model.name} accepts ${model.bandCount}; no truncation" }
            return
        }
        bands.forEachIndexed { i, b ->
            if (!b.enabled) return@forEachIndexed
            val n = i + 1
            if (b.type !in model.types) { issue { "Band $n: type unsupported" }; return@forEachIndexed }
            val freqOk = b.freqHz.isFinite() && b.freqHz in model.minFrequencyHz..model.maxFrequencyHz
            val gainOk = b.type.isPass || (b.gainDb.isFinite() && b.gainDb in model.minGainDb..model.maxGainDb)
            val qOk = b.q.isFinite() && b.q in model.minQ..model.maxQ
            if (!freqOk) issue { "Band $n: freq ${num(b.freqHz)} Hz outside ${num(model.minFrequencyHz)}-${num(model.maxFrequencyHz)} Hz" }
            if (!gainOk) issue { "Band $n: gain ${num(b.gainDb)} dB outside ${num(model.minGainDb)}..${num(model.maxGainDb)} dB" }
            if (!qOk) issue { "Band $n: Q ${fixed(b.q, 2)} outside ${fixed(model.minQ, 2)}-${fixed(model.maxQ, 2)}" }
            // what the unit would have to hold for this band ([FosiPlay]): only when the band is inside the ranges above; [rateHz] null defers shelf corners and octave widths (the send looks at it with the rate the unit reports)
            if (freqOk && gainOk && qOk) FosiPlay.refusalReason(model, n, b.type, b.freqHz, b.q, if (b.type.isPass) 0.0 else b.gainDb, rateHz)?.let { issue(it) }
        }
    }

    private fun num(x: Double): String = if (x.isFinite() && x == kotlin.math.round(x) && abs(x) < 1e9) x.toLong().toString() else fixed(x, 1)

    /** The requests of a send, for its progress: the read before (head, bands, DAC page), per band a write and a read-back, the gain and its check, the select and the active slot, the switch, and the read after. */
    fun plannedRequests(model: FosiModelSpec): Int {
        val read = headQueries(model).size + 1 + model.bandCount + settingQueries(if (model.uac1) 1 else 0).size // the active slot is asked twice
        return read + 2 * model.bandCount + 2 + 3 + 3 + read
    }

    // ---- comparing ---------------------------------------------------------------------------------------------------------------------------

    /** What decides the sound of a band: the Q of a shelf and the gain of a pass filter do not play (the unit plays its own shelf Q, [FosiPlay]). */
    private fun key(b: RawBand, model: FosiModelSpec): List<Int> {
        val type = model.typeOf(b.nativeType)
        val width = when (type) {
            FilterType.BAND_PASS, FilterType.BAND_STOP -> b.bandwidthBits
            FilterType.LOW_SHELF, FilterType.HIGH_SHELF -> 0
            else -> b.qBits
        }
        val code = if (type == FilterType.PEAK) model.typeCodes.getValue(type) else b.nativeType
        return listOf(code, b.frequencyBits, width, if (type?.isPass == true) 0 else b.gainBits)
    }

    /** [a] and [b] play the same: the same audible bands (type, frequency, effective width and gain), in any order. */
    fun sameSound(model: FosiModelSpec, a: List<RawBand>, b: List<RawBand>): Boolean {
        val order = compareBy<List<Int>>({ it[0] }, { it[1] }, { it[2] }, { it[3] })
        return a.filter { !it.off }.map { key(it, model) }.sortedWith(order) == b.filter { !it.off }.map { key(it, model) }.sortedWith(order)
    }

    /** What the unit holds against what a send meant: empty = every band of [planned] (type, frequency, Q, bandwidth and gain as written), the overall gain, the name, the active slot and the EQ switch read back as written. */
    fun mismatches(planned: List<RawBand>, slot: Int, gainDb: Int, nameBytes: ByteArray, back: Snapshot, activated: Boolean = true): List<String> {
        val out = ArrayList<String>()
        val have = back.bands.associateBy { it.index }
        for (b in planned) {
            val r = have[b.index]
            if (r == null) { out += "band ${b.index} was not read"; continue }
            if (r != b) out += "band ${b.index} ${describe(back.model, b)} -> ${describe(back.model, r)}"
        }
        val info = back.slots[slot]
        if (back.slot != slot) out += "the unit was read for slot ${back.slot}, not $slot"
        if (info == null) out += "slot $slot gain and name were not read"
        else {
            if (info.gainDb != gainDb) out += "overall gain $gainDb dB -> ${info.gainDb} dB"
            if (!info.nameBytes.contentEquals(nameBytes)) out += "the name of slot $slot changed"
        }
        if (activated && back.active.slot != slot) out += "the active slot is ${back.active.slot}, not $slot"
        if (activated && !back.eqSwitch.on) out += "the EQ switch reads off"
        return out
    }

    fun describe(model: FosiModelSpec, b: RawBand): String =
        if (b.off) "off" else "${typeText(model, b.nativeType)} ${fixed(b.frequencyHz, 3)} Hz ${fixed(b.gainDb, 3)} dB Q ${fixed(b.q, 3)} bw ${fixed(b.bandwidth, 3)}"

    private fun bandImportIssue(n: Int, name: String, hz: Double, gain: Double, q: Double): String? = when {
        !hz.isFinite() || !gain.isFinite() || !q.isFinite() -> "Band $n: non-finite values"
        hz <= 0.0 || q <= 0.0 -> "Band $n: outside $name supported types/ranges"
        else -> null
    }

    private fun unsupportedType(b: RawBand) = "Band ${b.index + 1}: the DS3 holds filter type code ${b.nativeType}, which Contour does not write"

    /** Check the raw fields before rounding and the values the library will actually store after conversion. */
    fun importIssue(model: FosiModelSpec, b: RawBand, rateHz: Int): String? {
        if (b.off) return null
        val type = model.typeOf(b.nativeType) ?: return unsupportedType(b)
        val n = b.index + 1
        val octave = type == FilterType.BAND_PASS || type == FilterType.BAND_STOP
        if (octave) {
            FosiPlay.octaveIssue(b.frequencyHz, rateHz, b.bandwidth)?.let { return "Band $n: $it" }
        }
        if (!b.bandwidth.isFinite()) return "Band $n: non-finite values"
        bandImportIssue(n, model.name, b.frequencyHz, b.gainDb, b.q)?.let { return it }
        val band = requireNotNull(toBand(model, b, rateHz))
        if (octave && band.q <= 0.0) return "Band $n: cannot derive Q from ${b.bandwidth} octaves at ${b.frequencyHz} Hz"
        return bandImportIssue(n, model.name, band.freqHz, band.gainDb, band.q)
    }

    /**
     * [b] as the editor's band: the type Contour offers for its code, and the frequency, gain and Q the unit PLAYS for what it holds ([FosiPlay.wanted]: including the Q derived from a stored octave width), to 3 decimals; null for an off band. Check [importIssue] before importing. [rateHz] is the rate of the stream ([Snapshot.rateHz]).
     */
    fun toBand(model: FosiModelSpec, b: RawBand, rateHz: Int = FosiPlay.DEFAULT_RATE_HZ): Band? {
        if (b.off) return null
        val type = model.typeOf(b.nativeType) ?: throw IllegalArgumentException(unsupportedType(b))
        fun r3(x: Double) = (x * 1000.0).roundToLong() / 1000.0
        val gain = if (type.isPass) 0.0 else b.gainDb
        val played = FosiPlay.wanted(model, type, b.frequencyHz, b.q, gain, rateHz, b.bandwidth)
        return Band("dac${b.index}", type, r3(played.freqHz), if (type.isPass) 0.0 else r3(gain), r3(played.q))
    }
}
