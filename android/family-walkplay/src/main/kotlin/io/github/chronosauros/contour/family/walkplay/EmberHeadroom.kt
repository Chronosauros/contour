package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*

import kotlin.math.ceil
import kotlin.math.floor

/**
 * AUTO on the AFUL EMBER-01. Its preamp register sits BEHIND the filters, so a cut there protects nothing (dac-lab run 2026-12-04-aful-ember-01-18-mac-clip); what the output may reach is set inside the DSP.
 * The DAC itself lowers its input by [DAC_DB] as soon as one gain register rises above 1 dB (+1.0 no, +1.1 yes; a shelf counts with its register, half of what it plays). What the bands make together does not switch it on: two
 * and three +1 dB peaks on one frequency, two +2 dB shelves and the resonance of a pass filter did not, a +6 dB peak under a -6 dB one did (runs -17, -19, -22, 2026-12-05-aful-ember-01-23-mac-auto-app and -32-mac-auto-final).
 * Three +1 dB peaks written over a +2 dB one kept the 5 dB that were on (run -19), so without a register above 1 the DAC may be 5 dB quieter than AUTO says, never louder. Boosts up to +5 dB have their room once one band is
 * above +1, and AUTO adds only what is missing, in one of two ways, the quieter loss first:
 *
 *  - a boosted shelf goes out as the opposite shelf with the opposite gain at the same frequency and Q. A low shelf of +G is exactly a high shelf of -G and +G on everything, so the shape is the same and the EQ plays G lower,
 *    with no band spent;
 *  - a [guard] band goes out first: a low shelf of -c at 20 kHz, a cut of c on everything up to about 15 kHz (measured for c = 4: 0.06 dB less at 14 kHz, 0.2 at 16, 0.6 at 18, half of it at 20 kHz). It takes one of the ten bands.
 *    Not a high shelf at the bottom of the range: at 20, 10 and 5 Hz the DAC now and then played garbage after a write under a loud tone, whatever the slot, and this one never did (run 2026-12-04-aful-ember-01-22-mac-auto:
 *    auto-stability.txt, auto-usual.txt, auto-turned.txt; 0 wrong of 84 writes with the turned shelves and the 20 kHz guard).
 *
 * A preamp set by hand ([send]) means the same level as on the other DACs of the family, the register's dB below the EQ as the DAC plays it. Where it is at least as deep as what AUTO takes off, the same bands go out and the
 * register holds the rest, so the boosts are protected as they are by such a preamp on every other DAC (a profile from AutoEQ or squig.link carries one); a shallower one goes out as it is, in the register, and protects nothing.
 *
 * Everything is decided on the values the registers hold, so a read decides the same: [originals] gives back the EQ the person set, not the shelf turned round and not the cut band.
 */
object EmberHeadroom {
    /** What the DAC takes off by itself once one gain register is above [TRIGGER_DB]. */
    const val DAC_DB = 5
    /** The register the DAC reacts to: +1.0 dB did not switch the 5 dB on, +1.1 did. Between the two nothing was measured, so nothing is counted on below 1.1. */
    const val TRIGGER_DB = 1.1
    const val GUARD_HZ = 20000.0
    const val GUARD_Q = 0.71
    /** With no free band and no shelf to turn round, an excess of up to this much goes out as it is: it touches only a recording at full scale on that very frequency. */
    const val SPILL_DB = 1.0

    /** The deepest cut band, and with the DAC's own 5 dB the most AUTO can take off ("Contour supports down to"). */
    const val GUARD_MAX_DB = 12
    const val FLOOR_DB = -(DAC_DB + GUARD_MAX_DB)
    /** A shelf that cuts the larger side of the range reads as a boosted one turned round ([originals]). */
    private const val TURNED_SPLIT_HZ = 1000.0

    /** What AUTO sends: the bands in slot order and the level, in dB (0 or less), the EQ plays below the DAC's own headroom of the plain EQ. [excessDb] above [SPILL_DB] = it does not fit. */
    class Sent(val bands: List<Band>, val levelDb: Double, val excessDb: Double)

    /** What goes out for a profile: the bands in slot order, the preamp register, whole dB, and the preamp the EQ then plays at, a part of a dB below the one asked for where a turned shelf takes off that part. */
    class Out(val bands: List<Band>, val register: Int, val levelDb: Double)

    fun guard(cutDb: Double) = Band("guard", FilterType.LOW_SHELF, GUARD_HZ, -cutDb, GUARD_Q)

    internal val GRID by lazy { Dsp.FreqGrid(Dsp.logFreqs(512)) }

    internal fun peak(bands: List<Band>, dsp: DacDsp): Double {
        if (bands.isEmpty()) return 0.0
        val centres = Dsp.FreqGrid(DoubleArray(bands.size) { bands[it].freqHz })
        return maxOf(Dsp.responseDb(bands, dsp, GRID).max(), Dsp.responseDb(bands, dsp, centres).max())
    }

    /** The headroom the DAC keeps by itself for [bands]: one boosted register switches it on, in which a shelf holds half of what it plays; the boost of a pass filter's Q does not (LP 5000 Hz Q 3: 0.0 dB, run -32). */
    private fun own(bands: List<Band>, caps: WalkPlayLimits): Double =
        if (bands.any { !it.type.isPass && it.gainDb * caps.gainScale(it.type) > TRIGGER_DB }) DAC_DB.toDouble() else 0.0

    /** How far the loudest frequency of a full-scale recording lies above what the output can play (0 or less: it fits). */
    private fun excess(bands: List<Band>, caps: WalkPlayLimits): Double = peak(bands, caps.dsp) - own(bands, caps)

    /** The shelf that plays [b]'s shape, [b]'s gain lower. The gain is the one the register holds, so the two registers are exactly opposite. */
    internal fun turned(b: Band, held: Band) = b.copy(type = if (b.type == FilterType.LOW_SHELF) FilterType.HIGH_SHELF else FilterType.LOW_SHELF, gainDb = -held.gainDb)

    /** [b] with the values its registers hold, the ones a read gives back (a type the DAC does not have, refused by the planner, stays as it is: the PREAMP row still has a number). */
    internal fun held(b: Band, caps: WalkPlayLimits): Band = if (b.type !in caps.types) b else WalkPlayWire.bandWrite(0, b, caps).registers().let { r ->
        b.copy(freqHz = r.freq.toDouble(), gainDb = WalkPlayWire.intendedGain(r.gain256, b.type, caps), q = if (r.q256 == 0) b.q else WalkPlayWire.intendedQ(r.q256, b.type, caps))
    }

    internal const val EPS = 1e-6
    /** The two largest boosted shelves (the bass and the treble one) are tried alone and together: every try is a scan of the response, and the editor asks on every step of a drag. */
    private const val MAX_TURNED = 2

    /** The last few answers, as in [Preamp.auto]: one step of an edit asks for the same bands many times. The list is replaced whole, so two threads can ask. */
    private class Answer(val bands: List<Band>, val caps: WalkPlayLimits, val sent: Sent)
    @kotlin.concurrent.Volatile private var answers: List<Answer> = emptyList()

    fun auto(enabled: List<Band>, caps: WalkPlayLimits): Sent {
        answers.firstOrNull { it.bands == enabled && it.caps == caps }?.let { return it.sent }
        return compute(enabled, caps).also { answers = (listOf(Answer(enabled, caps, it)) + answers).take(4) }
    }

    private fun compute(enabled: List<Band>, caps: WalkPlayLimits): Sent {
        require(enabled.all { it.freqHz.isFinite() && it.gainDb.isFinite() && it.q.isFinite() }) { "Profile has no finite response" }
        val held = enabled.map { held(it, caps) }
        val plain = excess(held, caps)
        if (plain <= EPS) return Sent(enabled, 0.0, 0.0)
        val ownPlain = own(held, caps)
        val fits = ArrayList<Sent>()
        val spills = arrayListOf(Sent(enabled, 0.0, plain))
        // a combination of boosted shelves turned round: the EQ plays the sum of their gains lower
        for (set in turnSets(held)) {
            val bands = enabled.mapIndexed { i, b -> if (i in set) turned(b, held[i]) else b }
            val heldBands = held.mapIndexed { i, b -> if (i in set) turned(b, b) else b }
            val over = excess(heldBands, caps)
            (if (over <= EPS) fits else spills) += Sent(bands, ownPlain - own(heldBands, caps) - set.sumOf { held[it].gainDb }, maxOf(0.0, over))
        }
        // the guard band, whole dB
        if (enabled.size < caps.bands) {
            var cut = ceil(plain - EPS)
            while (cut <= GUARD_MAX_DB) {
                val heldBands = listOf(guard(cut)) + held
                if (excess(heldBands, caps) <= EPS) { fits += Sent(listOf(guard(cut)) + enabled, ownPlain - own(heldBands, caps) - cut, 0.0); break }
                cut += 1.0
            }
        }
        // the loudest of them; none fits: the loudest with a small rest (the plain EQ first), else the plain one, which is refused
        return fits.maxByOrNull { it.levelDb } ?: spills.filter { it.excessDb <= SPILL_DB }.maxByOrNull { it.levelDb } ?: spills.first()
    }

    /** The boosted shelves to turn round, each choice of them: the two largest alone and together. */
    internal fun turnSets(held: List<Band>): List<Set<Int>> {
        val shelves = held.indices.filter { held[it].type.isShelf && held[it].gainDb > 0 }.sortedByDescending { held[it].gainDb }.take(MAX_TURNED)
        return (1 until (1 shl shelves.size)).map { mask -> shelves.filterIndexed { k, _ -> mask and (1 shl k) != 0 }.toSet() }
    }

    /** Why AUTO cannot send [enabled] (null when it can): more than one cut band takes off, or no band is left for it. */
    fun refusal(enabled: List<Band>, caps: WalkPlayLimits): String? = auto(enabled, caps).let {
        if (it.excessDb <= SPILL_DB) null
        else if (enabled.size < caps.bands) SendBlocked.auto(Preamp.auto(enabled, caps.dsp), FLOOR_DB)
        else SendBlocked.autoNoBand(caps.bands)
    }

    /** What goes out for [enabled] with the preamp [preampDb] (null = AUTO, which has passed [refusal]). */
    fun send(enabled: List<Band>, preampDb: Double?, caps: WalkPlayLimits): Out {
        if (preampDb == null) return auto(enabled, caps).let { Out(it.bands, 0, it.levelDb) }
        val set = floor(preampDb + EPS).toInt()
        // no real response: the band itself is refused later, with its own reason
        val a = runCatching { auto(enabled, caps) }.getOrNull()
        if (a == null || a.excessDb > SPILL_DB || set > a.levelDb + EPS) return Out(enabled, set, set.toDouble())
        val register = floor(set - a.levelDb + EPS).toInt()
        return Out(a.bands, register, register + a.levelDb)
    }

    /** [held] with each shelf, and each pair of shelves, that reads as a boost turned round put back, the pairs first. */
    internal fun turnedBack(held: List<Band>): List<List<Band>> {
        val out = ArrayList<List<Band>>()
        val cuts = held.indices.filter { i -> held[i].let { it.type.isShelf && it.gainDb < 0 && (if (it.type == FilterType.HIGH_SHELF) it.freqHz < TURNED_SPLIT_HZ else it.freqHz > TURNED_SPLIT_HZ) } }
        fun back(vararg set: Int) { out += held.mapIndexed { i, b -> if (i in set) turned(b, b) else b } }
        for (i in cuts) for (j in cuts) if (j > i) back(i, j)
        for (i in cuts) back(i)
        return out
    }

    /**
     * The EQs a person may have set so that the DAC now holds [held] and the preamp register [register], the likelier first: without the cut band, with the turned shelves turned back, and as it is. The caller keeps the first
     * one whose send gives exactly what was read ([DeviceProtocol.importExact]). Preamp null = AUTO. A high shelf cut at 105 Hz and a low shelf boost there are the same curve at two levels, so which one was set is told by
     * the side of the range it cuts: a cut of the larger side is a boost turned round (an EQ with such a cut of its own comes back as that boost, and sounds and sends the same).
     */
    fun originals(held: List<Band>, register: Int, caps: WalkPlayLimits): List<Pair<List<Band>, Double?>> {
        val out = ArrayList<List<Band>>()
        val g = held.first()
        if (held.size > 1 && (1..GUARD_MAX_DB).any { held(guard(it.toDouble()), caps).copy(id = g.id) == g }) out += held.drop(1)
        out += turnedBack(held)
        out += held
        // by hand: the number the person set is the register and what the bands take off, on the whole-dB grid
        return out.mapNotNull { b -> runCatching { b to if (register == 0) null else ceil(register + auto(b, caps).levelDb - EPS) }.getOrNull() }
    }
}
