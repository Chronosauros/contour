package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.walkplay.exceedsShelfCeiling
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.roundToLong

/**
 * "EQ simplified": the closest curve on fewer bands. A profile may have more enabled bands than the DAC has (10 on an 8-band Hi-MAX); [simplify] computes the bands the DAC can take, a pure function
 * with no side effects, so the caller keeps the library profile as it is and sends the result.
 *
 * The target is the response in dB of all enabled input bands on a 128-point log grid, always 20 Hz - 20 kHz ([Dsp] in the DAC's [DacDsp], the formula the editor graph draws). Bands are removed one at a time, greedily:
 * each step tries to remove every reducible band and to merge every two neighbours of the same type, fits all the remaining reducible bands to the target (Levenberg-Marquardt on ln f, gain and ln Q,
 * projected onto the DAC's limits), and keeps the candidate with the least squared error. Pass filters are never touched. Deterministic: fixed candidate order, fixed iteration counts, ties go to the
 * lower candidate, no randomness.
 */
object EqSimplify {
    /** [bands] are the bands to send (enabled; pass filters unchanged). [curveError] measures the errors after rounding. */
    data class Result(val bands: List<Band>, val maxErrorDb: Double, val rmsErrorDb: Double, val fromBands: Int, val toBands: Int)

    /**
     * What a retry may take away from one band (by its id): the frequency range and the highest Q the fit may give it. [DeviceFit.forSend] sets it for a band the DAC's own checks refused ("cannot be represented safely") and fits again.
     */
    data class BandLimit(val fLo: Double = 0.0, val fHi: Double = Double.POSITIVE_INFINITY, val qHi: Double = Double.POSITIVE_INFINITY)

    private const val GRID_POINTS = 128
    private val errorFrequencies by lazy { Dsp.logFreqs(GRID_POINTS) + Dsp.DISPLAY_GRID.freqs }

    /**
     * RMS on the fit's 128-point grid. For the maximum also sample the graph grid and both curves' band
     * centres in the displayed range, where a narrow peak can fall between samples. Null for an invalid curve.
     */
    fun curveError(original: List<Band>, simplified: List<Band>, dsp: DacDsp): Pair<Double, Double>? {
        val centres = (original + simplified).filter { it.enabled && it.freqHz in Dsp.FMIN..Dsp.FMAX }.map { it.freqHz }
        val grid = Dsp.FreqGrid(errorFrequencies + centres)
        val a = DoubleArray(grid.size)
        val b = DoubleArray(grid.size)
        try {
            // A DAC that filters in blocks smooths the whole EQ, so its bands' curves cannot be added one by one.
            if (dsp.block != null) {
                Dsp.responseDb(original, dsp, grid, a)
                Dsp.responseDb(simplified, dsp, grid, b)
            } else {
                for (x in original) if (x.enabled) Dsp.addBandDb(x, dsp, grid, a)
                for (x in simplified) if (x.enabled) Dsp.addBandDb(x, dsp, grid, b)
            }
        } catch (e: IllegalArgumentException) {
            return null
        }
        var maxErr = 0.0
        var sum = 0.0
        for (i in 0 until grid.size) {
            val e = abs(b[i] - a[i])
            if (!e.isFinite()) return null
            if (e > maxErr) maxErr = e
            if (i < GRID_POINTS) sum += e * e
        }
        return maxErr to sqrt(sum / GRID_POINTS)
    }

    private const val SHORT_ITERS = 12
    private const val LONG_ITERS = 60
    private const val FINAL_ITERS = 80

    /** A fit stops when an accepted step gains less than this share of the error (the short runs only rank candidates, so they stop early). */
    private const val SHORT_TOL = 1e-3
    private const val LONG_TOL = 1e-7
    private const val FINAL_TOL = 1e-10

    /** A candidate whose squared error is below this cannot be beaten (the first such one wins): a band at 0 dB left out. */
    private const val EXACT = 1e-14
    private const val FINALISTS = 3
    private const val MERGE_Q_FACTOR = 0.8

    /** The Q a shelf that is fitted as a PEAK starts from. */
    private const val SWAP_Q = 0.5

    /**
     * The enabled [bands] on at most [maxBands] bands within [caps], or null when there is nothing to do (at most [maxBands] enabled, every type offered, every frequency inside the DAC's range) or it cannot be done (an enabled band with a type, gain or Q outside [caps], or the pass filters
     * alone fill [maxBands]); such a profile stays as it is and the ordinary checks speak for it. A shelf the DAC does not offer, on a DAC that offers PEAK, is fitted as a PEAK (the target is still the shelf), and a band whose frequency is outside what the DAC takes is moved into it, also when the band count already fits (gain and Q outside the limits stay a refusal). Disabled bands are not in the result. Band order follows the input; a merged band takes the place and id of the first of the two.
     */
    fun simplify(bands: List<Band>, maxBands: Int, caps: DeviceCapabilities, dsp: DacDsp = caps.dsp, limits: Map<String, BandLimit> = emptyMap(),
                 acceptsQ: (FilterType, Double, Double?) -> Boolean = caps::acceptsQ): Result? {
        val enabled = bands.withIndex().filter { it.value.enabled }
        // A sub-20 Hz corner can still shape audible bass. Keep the error grid at 20 Hz .. 20 kHz.
        val fLo = caps.freqMinHz
        val fHi = min(Dsp.FMAX, caps.freqMaxHz)
        if (!(fHi > fLo)) return null
        val adjusted = enabled.count { needsAdjusting(it.value, caps, fLo, fHi) }
        if (enabled.size <= maxBands && adjusted == 0) return null
        val passCount = enabled.count { it.value.type.isPass }
        if (passCount >= maxBands) return null
        if (enabled.any { !fits(it.value, caps, acceptsQ) || it.value.exceedsShelfCeiling(dsp.shelfForm) }) return null

        val grid = Dsp.FreqGrid(Dsp.logFreqs(GRID_POINTS, Dsp.FMIN, Dsp.FMAX))
        val n = grid.size
        val target = DoubleArray(n)
        val fixed = DoubleArray(n) // the pass filters' share
        val block = dsp.block
        try {
            if (block != null) Dsp.responseDb(enabled.map { it.value }, dsp, grid, target)
            else for ((_, b) in enabled) {
                Dsp.addBandDb(b, dsp, grid, target)
                if (b.type.isPass) Dsp.addBandDb(b, dsp, grid, fixed)
            }
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (!target.all { it.isFinite() }) return null
        val residual = DoubleArray(n) { target[it] - fixed[it] } // what the reducible bands have to add up to

        val reducible = enabled.filter { !it.value.type.isPass }
        // In blocks the fit reads the whole EQ at once, so it gets the whole target and the pass filters as bands.
        val fitter = if (block == null) CurveFitter(caps, dsp, grid, residual, fLo, fHi, reducible.size, limits)
            else CurveFitter(caps, dsp, grid, target, fLo, fHi, reducible.size, limits, enabled.map { it.value }.filter { it.type.isPass })
        val wanted = maxBands - passCount

        var state = Slots(
            Array(reducible.size) { if (isSwapped(reducible[it].value, caps)) FilterType.PEAK else reducible[it].value.type },
            IntArray(reducible.size) { reducible[it].index },
            Array(reducible.size) { reducible[it].value.id },
            DoubleArray(3 * reducible.size),
        )
        for ((j, r) in reducible.withIndex()) {
            val b = r.value
            if (isSwapped(b, caps)) {
                // a shelf the DAC cannot play becomes a PEAK on the shelf's side of its corner; the fit moves it from there
                val f = (if (b.type == FilterType.LOW_SHELF) b.freqHz / 2 else b.freqHz * 2).coerceIn(fLo, fHi)
                val qr = caps.qRange(FilterType.PEAK)
                state.p[3 * j] = ln(f)
                state.p[3 * j + 1] = b.gainDb.coerceIn(caps.gainRange(FilterType.PEAK).start, caps.gainRange(FilterType.PEAK).endInclusive)
                state.p[3 * j + 2] = ln(SWAP_Q.coerceIn(qr.start, qr.endInclusive))
            } else {
                state.p[3 * j] = ln(b.freqHz)
                state.p[3 * j + 1] = b.gainDb
                state.p[3 * j + 2] = ln(b.q)
            }
        }

        while (state.size > wanted) {
            val candidates = candidatesOf(state, fitter, grid, dsp)
            val costs = DoubleArray(candidates.size) { Double.POSITIVE_INFINITY }
            for (c in candidates.indices) {
                costs[c] = fitter.fit(candidates[c].types, candidates[c].ids, candidates[c].p, SHORT_ITERS, SHORT_TOL)
                if (costs[c] < EXACT) break
            }
            val order = candidates.indices.sortedWith(compareBy<Int> { costs[it] }.thenBy { it })
            var best = -1
            var bestCost = Double.POSITIVE_INFINITY
            for (c in order.take(if (costs[order[0]] < EXACT) 1 else FINALISTS)) {
                val cost = if (costs[c] < EXACT) costs[c] else fitter.fit(candidates[c].types, candidates[c].ids, candidates[c].p, LONG_ITERS, LONG_TOL)
                if (best < 0 || cost < bestCost) { best = c; bestCost = cost }
            }
            state = candidates[best]
        }
        fitter.fit(state.types, state.ids, state.p, FINAL_ITERS, FINAL_TOL)

        // Round: frequency 1 Hz, gain 0.1 dB, Q 0.01, kept inside the limits.
        val rounded = ArrayList<Pair<Int, Band>>(maxBands)
        for ((i, b) in enabled) if (b.type.isPass) rounded += i to b
        for (j in 0 until state.size) {
            val type = state.types[j]
            val gr = caps.gainRange(type)
            val lim = limits[state.ids[j]]
            val jLo = max(fLo, lim?.fLo ?: 0.0)
            val jHi = max(jLo, min(fHi, lim?.fHi ?: Double.POSITIVE_INFINITY))
            var f = roundInto(exp(state.p[3 * j]), 1.0, jLo, jHi)
            val qr = caps.qRange(type, f)
            val qHi = max(qr.start, min(qr.endInclusive, lim?.qHi ?: Double.POSITIVE_INFINITY))
            var g = roundInto(state.p[3 * j + 1], 10.0, gr.start, gr.endInclusive)
            var q = roundInto(exp(state.p[3 * j + 2]), 100.0, qr.start, qHi)
            val probe = DoubleArray(fitter.curveSize)
            if (!fitter.curveInto(type, f, g, q, probe)) { // a rounded shelf with no real response: keep the fitted values
                f = exp(state.p[3 * j]).coerceIn(fLo, fHi); g = state.p[3 * j + 1]; q = exp(state.p[3 * j + 2])
            }
            rounded += state.keys[j] to Band(state.ids[j], type, f, g, q, true)
        }
        val out = rounded.sortedBy { it.first }.map { it.second }

        if (out.any { it.exceedsShelfCeiling(dsp.shelfForm) }) return null
        val (maxErr, rms) = curveError(bands, out, dsp) ?: return null
        return Result(out, maxErr, rms, enabled.size, out.size)
    }

    /** A shelf the DAC does not offer on a DAC that offers PEAK: it is fitted as a PEAK. */
    private fun isSwapped(b: Band, caps: DeviceCapabilities): Boolean =
        b.type.isShelf && b.type !in caps.types && FilterType.PEAK in caps.types

    /** A band the send has to change although the count fits: a shelf the DAC lacks, or a frequency outside what the DAC takes (not a pass filter: those are never touched). */
    private fun needsAdjusting(b: Band, caps: DeviceCapabilities, fLo: Double, fHi: Double): Boolean =
        isSwapped(b, caps) || (!b.type.isPass && validFrequency(b.freqHz) && b.freqHz !in fLo..fHi)

    /** A reference band has to be below Nyquist at [Dsp.FS]; on a DAC that computes lower, [Dsp.addBandDb] holds a band above 0.49 x its rate there, so none can alias into the fit. */
    internal const val MAX_REFERENCE_HZ = 0.45 * Dsp.FS
    internal fun validFrequency(hz: Double): Boolean = hz > 0.0 && hz <= MAX_REFERENCE_HZ

    /** A non-pass band may be outside the DAC's range if the target response is still meaningful. */
    private fun fits(b: Band, caps: DeviceCapabilities, acceptsQ: (FilterType, Double, Double?) -> Boolean): Boolean {
        val swapped = isSwapped(b, caps)
        if (b.type !in caps.types && !swapped) return false
        if (!validFrequency(b.freqHz)) return false
        if (b.type.isPass && b.freqHz !in caps.freqMinHz..caps.freqMaxHz) return false
        if (!b.q.isFinite() || (!swapped && !acceptsQ(b.type, b.q, b.freqHz))) return false
        // the limits that count are those of the type the band is played as
        val played = if (swapped) FilterType.PEAK else b.type
        if (!played.isPass && (!b.gainDb.isFinite() || b.gainDb !in caps.gainRange(played))) return false
        return true
    }

    /**
     * [x] rounded to 1/[scale], moved to the nearest grid value inside [lo]..[hi] when the rounding left it outside (the bound itself when no grid value fits). A value that lands exactly ON a bound is moved one step
     * (1/[scale]) towards the middle: a DAC reads its registers back a hair off, and a value exactly on the limit then reads as outside it (the DUSK-SP: Q 0.20 of 0.20-10 read back as a blocked band).
     */
    private fun roundInto(x: Double, scale: Double, lo: Double, hi: Double): Double {
        val c = x.coerceIn(lo, hi)
        var r = (c * scale).roundToLong() / scale
        if (r < lo) r = ceil(lo * scale - 1e-9).let { up -> (up / scale).takeIf { it <= hi } ?: lo }
        else if (r > hi) r = floor(hi * scale + 1e-9).let { down -> (down / scale).takeIf { it >= lo } ?: hi }
        val step = 1.0 / scale
        if (r - lo < step * 1e-6 && lo + step <= hi - step * 1e-6) r = ((lo + step) * scale).roundToLong() / scale
        else if (hi - r < step * 1e-6 && hi - step >= lo + step * 1e-6) r = ((hi - step) * scale).roundToLong() / scale
        return r
    }

    /** The reducible bands of a state: [keys] are the input indices (the order of the result), [p] holds ln f, gain, ln Q per band. */
    private class Slots(val types: Array<FilterType>, val keys: IntArray, val ids: Array<String>, val p: DoubleArray) {
        val size: Int get() = types.size
    }

    /** Every way to lose one band: removing each, then merging each pair of same-type neighbours in frequency order; fixed order. */
    private fun candidatesOf(s: Slots, fitter: CurveFitter, grid: Dsp.FreqGrid, dsp: DacDsp): List<Slots> {
        val out = ArrayList<Slots>()
        for (j in 0 until s.size) out += without(s, j, null)
        for (type in FilterType.entries) {
            val idx = (0 until s.size).filter { s.types[it] == type }.sortedWith(compareBy<Int> { s.p[3 * it] }.thenBy { s.keys[it] })
            for (m in 0 until idx.size - 1) {
                val a = idx[m]
                val b = idx[m + 1]
                val ga = abs(s.p[3 * a + 1])
                val gb = abs(s.p[3 * b + 1])
                val w = ga + gb
                val lnF = if (w < 1e-9) (s.p[3 * a] + s.p[3 * b]) / 2 else (ga * s.p[3 * a] + gb * s.p[3 * b]) / w
                val f = exp(lnF)
                var gain = s.p[3 * a + 1] + s.p[3 * b + 1]
                try {
                    val point = Dsp.FreqGrid(doubleArrayOf(f))
                    val sum = DoubleArray(1)
                    for (k in intArrayOf(a, b)) Dsp.addBandDb(Band("", type, exp(s.p[3 * k]), s.p[3 * k + 1], exp(s.p[3 * k + 2]), true), dsp, point, sum)
                    if (sum[0].isFinite()) gain = sum[0]
                } catch (e: IllegalArgumentException) {
                    // the plain sum of the gains stays
                }
                val q = min(exp(s.p[3 * a + 2]), exp(s.p[3 * b + 2])) * MERGE_Q_FACTOR
                val merged = doubleArrayOf(lnF, gain, ln(q))
                out += without(s, b, Triple(a, merged, if (s.keys[a] <= s.keys[b]) s.ids[a] else s.ids[b]))
            }
        }
        return out
    }

    /** [s] without band [drop]; with [into] = (slot, params, id) the band in that slot is replaced by the merged one (key: the lower of the two). */
    private fun without(s: Slots, drop: Int, into: Triple<Int, DoubleArray, String>?): Slots {
        val k = s.size - 1
        val types = ArrayList<FilterType>(k)
        val keys = IntArray(k)
        val ids = ArrayList<String>(k)
        val p = DoubleArray(3 * k)
        var o = 0
        for (j in 0 until s.size) {
            if (j == drop) continue
            types += s.types[j]
            keys[o] = s.keys[j]
            ids += s.ids[j]
            if (into != null && j == into.first) {
                keys[o] = min(s.keys[j], s.keys[drop])
                ids[o] = into.third
                into.second.copyInto(p, 3 * o, 0, 3)
            } else {
                s.p.copyInto(p, 3 * o, 3 * j, 3 * j + 3)
            }
            o++
        }
        return Slots(types.toTypedArray(), keys, ids.toTypedArray(), p)
    }
}
