package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/**
 * A DAC whose preamp register stands behind its filters and which lowers its input by itself once one gain register is above a trigger (record `acoustic.ownCut`): the CrinEar Protocol Max
 * (dac-lab run 2026-12-24-crinear-protocol-max: the register makes no room in front of the filters, they clip at full scale, and a low shelf cut at 23 500 Hz is flat to 20 kHz) and the Tanchjim Space II (run
 * 2026-12-24-tanchjim-space-ii: the same 5 dB from the same register, the same clipping, the same flat cut band).
 * The filters clip at full scale whatever the register holds, so AUTO's number alone would protect nothing, and the DAC's own cut would play every boosted EQ lower than the row says.
 *
 * The person's preamp p stays what the DAC plays. The room in front of the filters is the DAC's own cut, then a cut band in the first slot (a free slot, or that of a 0 dB band), or else a boosted shelf turned round
 * ([EmberHeadroom]); the register gives that level back: register = p + own cut + what the cut band takes off. A plan and a read hold the played number; [lift] is the difference, read off the registers, so both ways agree.
 * The Max plays a register up to +5, so p can be 0 under a boost. The Space II plays none above 0 ([WalkPlayModelSpec.registerMax]): with its own cut on, the loudest it can play is -5, and that is then the preamp sent and shown.
 */
object OwnCutHeadroom {
    /** A low shelf cut here is a level cut: flat within 0.01 dB up to 20 kHz at 48 kHz, and at the measured level. */
    const val CUT_HZ = 23500.0
    const val CUT_Q = 0.71

    fun cutBand(db: Int) = Band("cut", FilterType.LOW_SHELF, CUT_HZ, -db.toDouble(), CUT_Q)

    /**
     * The bands in slot order, the preamp the DAC plays with them, and how far the loudest frequency of a full-scale recording lies above what the filters take (0: it fits).
     * [from]: for each slot the index of its band among the bands asked for, -1 for the cut band.
     * [levelDb]: the preamp the EQ asked for then plays at, up to 0.5 dB off the whole dB where a turned shelf's gain has a fraction.
     */
    class Sent(val bands: List<Band>, val preampDb: Int, val excessDb: Double, val from: List<Int>, val levelDb: Double = preampDb.toDouble())

    private fun rows(bands: List<Band>, caps: WalkPlayLimits) = bands.map { Wire.bandWrite(0, it, caps).registers() }

    /** The cut the DAC makes by itself for these registers. */
    private fun own(rows: List<Wire.Registers>, model: WalkPlayModelSpec): Int =
        requireNotNull(model.ownCut).let { cut -> if (rows.any { it.gain256 > cut.aboveDb * 256 }) cut.db else 0 }

    /** The cut band's dB when the first slot holds one (its frequency, Q and type, a whole-dB gain of 0 or less), else null. */
    private fun cut(rows: List<Wire.Registers>, model: WalkPlayModelSpec): Int? {
        val r = rows.firstOrNull() ?: return null
        val mark = Wire.bandWrite(0, cutBand(1), model.caps).registers()
        val same = r.index == 0 && r.typeCode == mark.typeCode && r.freq == mark.freq && r.q256 == mark.q256
        // One dB occupies 128 register units on the TP35 Pro and 256 on the other models.
        val step = -mark.gain256
        return if (same && step > 0 && r.gain256 <= 0 && r.gain256 % step == 0) -r.gain256 / step else null
    }

    /** The register over the preamp the DAC plays with [rows]. */
    fun lift(rows: List<Wire.Registers>, model: WalkPlayModelSpec): Int = own(rows, model) + (cut(rows, model) ?: 0)

    /** What goes out for [enabled] with the preamp [asked], whole dB, or the highest the DAC can play with these bands. */
    fun send(enabled: List<Band>, asked: Int, model: WalkPlayModelSpec): Sent {
        val caps = model.caps
        val eps = EmberHeadroom.EPS
        val held = enabled.map { EmberHeadroom.held(it, caps) }
        val all = enabled.indices.toList()
        val p = min(asked, model.registerMax - own(rows(held, caps), model))
        // What lies above -p is the person's own choice and clips at the output on any DAC.
        val over = min(EmberHeadroom.peak(held, caps.dsp), -p.toDouble()) - own(rows(held, caps), model)
        if (over <= eps) return Sent(enabled, p, 0.0, all)
        // A 0 dB peak or shelf does nothing, so with all slots taken the last one gives its place up (FROM DAC gives ten enabled bands).
        val idle = if (enabled.size != caps.bands) null else held.indices.lastOrNull { !held[it].type.isPass && held[it].gainDb == 0.0 }
        if (enabled.size < caps.bands || idle != null) {
            val kept = all.filter { it != idle }
            return Sent(listOf(cutBand(ceil(over - eps).toInt())) + kept.map { enabled[it] }, p, 0.0, listOf(-1) + kept)
        }
        // All bands in use: a boosted shelf turned round plays the same shape its gain lower; the register gives that back, to the nearest whole dB.
        var best: Sent? = null
        var bestError = Double.POSITIVE_INFINITY
        for (set in EmberHeadroom.turnSets(held)) {
            val bands = enabled.mapIndexed { i, b -> if (i in set) EmberHeadroom.turned(b, held[i]) else b }
            val turned = held.mapIndexed { i, b -> if (i in set) EmberHeadroom.turned(b, b) else b }
            val lower = set.sumOf { held[it].gainDb }
            val own = own(rows(turned, caps), model)
            val exact = p + own + lower
            val register = floor(exact + 0.5).toInt()
            val fits = register <= model.registerMax && min(EmberHeadroom.peak(turned, caps.dsp), -(p + lower)) - own <= eps
            if (fits && abs(register - exact) < bestError - eps) {
                best = Sent(bands, register - own, 0.0, all, register - own - lower)
                bestError = abs(register - exact)
            }
        }
        return best ?: Sent(enabled, p, over, all)
    }

    /** The preamp the row shows for [enabled]: what the DAC plays, for the one set by hand or null = AUTO. */
    fun shownDb(enabled: List<Band>, preampDb: Double?, model: WalkPlayModelSpec): Double =
        send(enabled, (preampDb?.let { floor(it + EmberHeadroom.EPS).toInt() } ?: Preamp.auto(enabled, model.caps.dsp)).coerceIn(model.preampMin, model.preampMaxDb), model).levelDb

    /** With no slot to give and no shelf that fits, an excess of up to this much goes out as it is; more is refused under AUTO. */
    fun refuses(sent: Sent): Boolean = sent.excessDb > EmberHeadroom.SPILL_DB + EmberHeadroom.EPS

    /** Why AUTO cannot send [enabled], null when it can. */
    fun refusal(enabled: List<Band>, model: WalkPlayModelSpec): String? {
        val p = Preamp.auto(enabled, model.caps.dsp).coerceIn(model.preampMin, model.preampMaxDb)
        return if (refuses(send(enabled, p, model))) SendBlocked.autoNoBand(model.caps.bands) else null
    }

    /**
     * The EQ a person set, from what the DAC holds ([bands] decoded from [rows], and the preamp it plays): without the cut band, and with turned shelves turned back when a send of that gives exactly the held registers.
     * Anything else is as held, a turned shelf on the unusual side too (a low shelf boost above 1 kHz, a high shelf one below it): the same sound, with the shelf's gain out of the preamp.
     */
    fun originals(bands: List<Band>, rows: List<Wire.Registers>, preampDb: Int, model: WalkPlayModelSpec): Pair<List<Band>, Int> {
        if (cut(rows, model) != null) return bands.drop(1) to preampDb
        if (bands.size == model.caps.bands && bands.all { it.enabled }) for (back in EmberHeadroom.turnedBack(bands)) {
            val lower = back.indices.sumOf { if (back[it] == bands[it]) 0.0 else back[it].gainDb }
            // the send rounded to the nearest dB, so the person's number is one of the two around the difference
            for (p in listOf(floor(preampDb - lower), ceil(preampDb - lower)).map { it.toInt() }.distinct()) {
                if (p !in model.preampMin..model.preampMaxDb) continue
                val plan = WalkPlayPlanner(model).plan(back, p.toDouble()) as? WalkPlayPlan.Ready ?: continue
                if (plan.preampDb == preampDb && plan.bands.map { it.registers() } == rows) return back to p
            }
        }
        return bands to preampDb
    }
}
