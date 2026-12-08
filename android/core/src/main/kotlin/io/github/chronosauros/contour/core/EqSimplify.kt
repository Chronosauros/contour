package io.github.chronosauros.contour.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * "EQ simplified": the closest curve on fewer bands. A profile may have more enabled bands than the DAC has (10 on an 8-band Hi-MAX); [simplify] computes the bands the DAC can take, a pure function
 * with no side effects, so the caller keeps the library profile as it is and sends the result.
 *
 * The target is the response in dB of all enabled input bands on a 128-point log grid, always 20 Hz - 20 kHz ([Dsp] in [ShelfForm] `form`, the formula the editor graph draws). Bands are removed one at a time, greedily:
 * each step tries to remove every reducible band and to merge every two neighbours of the same type, fits all the remaining reducible bands to the target (Levenberg-Marquardt on ln f, gain and ln Q,
 * projected onto the DAC's limits), and keeps the candidate with the least squared error. Pass filters are never touched. Deterministic: fixed candidate order, fixed iteration counts, ties go to the
 * lower candidate, no randomness.
 */
object EqSimplify {
    /** [bands] are the bands to send (enabled; pass filters unchanged); the errors are in dB, after rounding, on the target grid. */
    data class Result(val bands: List<Band>, val maxErrorDb: Double, val rmsErrorDb: Double, val fromBands: Int, val toBands: Int)

    /**
     * What a retry may take away from one band (by its id): the frequency range and the highest Q the fit may give it. [DeviceFit.forSend] sets it for a band the DAC's own checks refused ("cannot be represented safely") and fits again.
     */
    data class BandLimit(val fLo: Double = 0.0, val fHi: Double = Double.POSITIVE_INFINITY, val qHi: Double = Double.POSITIVE_INFINITY)

    private const val GRID_POINTS = 128

    /**
     * How far the enabled [bands] of [simplified] are from the enabled [original] bands, as [simplify] measures it: the largest and the root-mean-square difference in dB on the same 128-point grid
     * (20 Hz - 20 kHz, [form]). Null when a band has no response. The preview of a simplified send (Tune) shows this number, so it equals the one the send logged.
     */
    fun curveError(original: List<Band>, simplified: List<Band>, form: ShelfForm): Pair<Double, Double>? {
        val grid = Dsp.FreqGrid(Dsp.logFreqs(GRID_POINTS, Dsp.FMIN, Dsp.FMAX))
        val a = DoubleArray(grid.size)
        val b = DoubleArray(grid.size)
        try {
            for (x in original) if (x.enabled) Dsp.addBandDb(x, form, grid, a)
            for (x in simplified) if (x.enabled) Dsp.addBandDb(x, form, grid, b)
        } catch (e: IllegalArgumentException) {
            return null
        }
        var maxErr = 0.0
        var sum = 0.0
        for (i in 0 until grid.size) {
            val e = abs(b[i] - a[i])
            if (!e.isFinite()) return null
            if (e > maxErr) maxErr = e
            sum += e * e
        }
        return maxErr to sqrt(sum / grid.size)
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
    fun simplify(bands: List<Band>, maxBands: Int, caps: DeviceCapabilities, form: ShelfForm = caps.shelfForm, limits: Map<String, BandLimit> = emptyMap()): Result? {
        val enabled = bands.withIndex().filter { it.value.enabled }
        // the bands the result may have sit in the DAC's frequency range inside 20 Hz - 20 kHz; the target and the error are always on 20 Hz - 20 kHz (a bass the DAC cannot reach is still in the target)
        val fLo = max(Dsp.FMIN, caps.freqMinHz)
        val fHi = min(Dsp.FMAX, caps.freqMaxHz)
        if (!(fHi > fLo)) return null
        val adjusted = enabled.count { needsAdjusting(it.value, caps, fLo, fHi) }
        if (enabled.size <= maxBands && adjusted == 0) return null
        val passCount = enabled.count { it.value.type.isPass }
        if (passCount >= maxBands) return null
        if (enabled.any { !fits(it.value, caps) }) return null

        val grid = Dsp.FreqGrid(Dsp.logFreqs(GRID_POINTS, Dsp.FMIN, Dsp.FMAX))
        val n = grid.size
        val target = DoubleArray(n)
        val fixed = DoubleArray(n) // the pass filters' share
        try {
            for ((_, b) in enabled) {
                Dsp.addBandDb(b, form, grid, target)
                if (b.type.isPass) Dsp.addBandDb(b, form, grid, fixed)
            }
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (!target.all { it.isFinite() }) return null
        val residual = DoubleArray(n) { target[it] - fixed[it] } // what the reducible bands have to add up to

        val reducible = enabled.filter { !it.value.type.isPass }
        val fitter = Fitter(caps, form, grid, residual, fLo, fHi, reducible.size, limits)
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
            val candidates = candidatesOf(state, fitter, grid, form)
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
            val qr = caps.qRange(type)
            val lim = limits[state.ids[j]]
            val jLo = max(fLo, lim?.fLo ?: 0.0)
            val jHi = max(jLo, min(fHi, lim?.fHi ?: Double.POSITIVE_INFINITY))
            val qHi = max(qr.start, min(qr.endInclusive, lim?.qHi ?: Double.POSITIVE_INFINITY))
            var f = roundInto(exp(state.p[3 * j]), 1.0, jLo, jHi)
            var g = roundInto(state.p[3 * j + 1], 10.0, gr.start, gr.endInclusive)
            var q = roundInto(exp(state.p[3 * j + 2]), 100.0, qr.start, qHi)
            val probe = DoubleArray(n)
            if (!fitter.curveInto(type, f, g, q, probe)) { // a rounded shelf with no real response: keep the fitted values
                f = exp(state.p[3 * j]).coerceIn(fLo, fHi); g = state.p[3 * j + 1]; q = exp(state.p[3 * j + 2])
            }
            rounded += state.keys[j] to Band(state.ids[j], type, f, g, q, true)
        }
        val out = rounded.sortedBy { it.first }.map { it.second }

        val check = DoubleArray(n)
        try {
            for (b in out) Dsp.addBandDb(b, form, grid, check)
        } catch (e: IllegalArgumentException) {
            return null
        }
        var maxErr = 0.0
        var sum = 0.0
        for (i in 0 until n) {
            val e = abs(check[i] - target[i])
            if (e > maxErr) maxErr = e
            sum += e * e
        }
        return Result(out, maxErr, sqrt(sum / n), enabled.size, out.size)
    }

    /** A shelf the DAC does not offer on a DAC that offers PEAK: it is fitted as a PEAK. */
    private fun isSwapped(b: Band, caps: DeviceCapabilities): Boolean =
        b.type.isShelf && b.type !in caps.types && FilterType.PEAK in caps.types

    /** A band the send has to change although the count fits: a shelf the DAC lacks, or a frequency outside what the DAC takes (not a pass filter: those are never touched). */
    private fun needsAdjusting(b: Band, caps: DeviceCapabilities, fLo: Double, fHi: Double): Boolean =
        isSwapped(b, caps) || (!b.type.isPass && b.freqHz.isFinite() && b.freqHz > 0.0 && b.freqHz !in fLo..fHi)

    /** Whether [b] is something [simplify] can work with: its type is offered (or a shelf that becomes a PEAK), its gain and Q are within the limits, its frequency a finite positive number (a non-pass band may be outside the DAC's range: it is moved into it; a pass filter may not). */
    private fun fits(b: Band, caps: DeviceCapabilities): Boolean {
        val swapped = isSwapped(b, caps)
        if (b.type !in caps.types && !swapped) return false
        if (!b.freqHz.isFinite() || !(b.freqHz > 0.0)) return false
        if (b.type.isPass && b.freqHz !in caps.freqMinHz..caps.freqMaxHz) return false
        if (!b.q.isFinite() || (!swapped && b.q !in caps.qRange(b.type))) return false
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
        var r = Math.round(c * scale) / scale
        if (r < lo) r = ceil(lo * scale - 1e-9).let { up -> (up / scale).takeIf { it <= hi } ?: lo }
        else if (r > hi) r = floor(hi * scale + 1e-9).let { down -> (down / scale).takeIf { it >= lo } ?: hi }
        val step = 1.0 / scale
        if (r - lo < step * 1e-6 && lo + step <= hi - step * 1e-6) r = Math.round((lo + step) * scale) / scale
        else if (hi - r < step * 1e-6 && hi - step >= lo + step * 1e-6) r = Math.round((hi - step) * scale) / scale
        return r
    }

    /** The reducible bands of a state: [keys] are the input indices (the order of the result), [p] holds ln f, gain, ln Q per band. */
    private class Slots(val types: Array<FilterType>, val keys: IntArray, val ids: Array<String>, val p: DoubleArray) {
        val size: Int get() = types.size
    }

    /** Every way to lose one band: removing each, then merging each pair of same-type neighbours in frequency order; fixed order. */
    private fun candidatesOf(s: Slots, fitter: Fitter, grid: Dsp.FreqGrid, form: ShelfForm): List<Slots> {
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
                    for (k in intArrayOf(a, b)) Dsp.addBandDb(Band("", type, exp(s.p[3 * k]), s.p[3 * k + 1], exp(s.p[3 * k + 2]), true), form, point, sum)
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
                System.arraycopy(into.second, 0, p, 3 * o, 3)
            } else {
                System.arraycopy(s.p, 3 * j, p, 3 * o, 3)
            }
            o++
        }
        return Slots(types.toTypedArray(), keys, ids.toTypedArray(), p)
    }

    /**
     * Levenberg-Marquardt over the reducible bands (ln f, gain, ln Q each), all work arrays allocated once. The Jacobian is numeric and per band (a band's parameters move only its own curve), parameters
     * are projected onto the DAC's limits after every step and a parameter that sits on a limit with the gradient pushing outward is held for that iteration.
     */
    private class Fitter(val caps: DeviceCapabilities, val form: ShelfForm, val grid: Dsp.FreqGrid, val target: DoubleArray, fLo: Double, fHi: Double, maxK: Int, val limits: Map<String, BandLimit>) {
        private val n = grid.size
        private val lnFLo = ln(fLo)
        private val lnFHi = ln(fHi)
        private var curves = Array(maxK) { DoubleArray(n) }
        private var trial = Array(maxK) { DoubleArray(n) }
        private val jac = Array(3 * maxK) { DoubleArray(n) }
        private val tmp = DoubleArray(n)
        private var res = DoubleArray(n)
        private var resTrial = DoubleArray(n)
        private val jtj = Array(3 * maxK) { DoubleArray(3 * maxK) }
        private val mat = Array(3 * maxK) { DoubleArray(3 * maxK) }
        private val grad = DoubleArray(3 * maxK)
        private val rhs = DoubleArray(3 * maxK)
        private val tmpVec = DoubleArray(3 * maxK)
        private val step = DoubleArray(3 * maxK)
        private val newP = DoubleArray(3 * maxK)
        private val lo = DoubleArray(3 * maxK)
        private val hi = DoubleArray(3 * maxK)
        private val frozen = BooleanArray(3 * maxK)
        private val changed = BooleanArray(maxK)

        /** One band's curve in dB into [out] (overwritten); false when the band has no real response (a slope-form shelf whose radicand is negative, a non-finite value). */
        fun curveInto(type: FilterType, f: Double, gain: Double, q: Double, out: DoubleArray): Boolean {
            java.util.Arrays.fill(out, 0.0)
            if (!(f > 0.0) || !(q > 0.0) || !f.isFinite() || !q.isFinite() || !gain.isFinite()) return false
            if (type.isShelf && form == ShelfForm.SLOPE) {
                val a = 10.0.pow(gain / 40.0)
                val radicand = (a + 1.0 / a) * (1.0 / q - 1.0) + 2.0
                if (!(radicand >= 0.0) || !radicand.isFinite()) return false
            }
            try {
                Dsp.addBandDb(Band("", type, f, gain, q, true), form, grid, out)
            } catch (e: IllegalArgumentException) {
                return false
            }
            for (v in out) if (!v.isFinite()) return false
            return true
        }

        private fun curveOf(types: Array<FilterType>, p: DoubleArray, j: Int, out: DoubleArray): Boolean =
            curveInto(types[j], exp(p[3 * j]), p[3 * j + 1], exp(p[3 * j + 2]), out)

        /** Fits the bands (params [p], changed in place) to the target for at most [iters] iterations (fewer when a step gains less than [tol] of the error); returns the sum of squared errors (infinity when a start is not a real filter). */
        fun fit(types: Array<FilterType>, ids: Array<String>, p: DoubleArray, iters: Int, tol: Double): Double {
            val k = types.size
            val m = 3 * k
            for (j in 0 until k) {
                val lim = limits[ids[j]]
                lo[3 * j] = if (lim != null && lim.fLo > 0.0) max(lnFLo, ln(lim.fLo)) else lnFLo
                hi[3 * j] = max(lo[3 * j], if (lim != null && lim.fHi.isFinite()) min(lnFHi, ln(lim.fHi)) else lnFHi)
                val gr = caps.gainRange(types[j])
                lo[3 * j + 1] = gr.start; hi[3 * j + 1] = gr.endInclusive
                val qr = caps.qRange(types[j])
                lo[3 * j + 2] = ln(max(qr.start, 1e-3))
                hi[3 * j + 2] = max(lo[3 * j + 2], if (lim != null && lim.qHi.isFinite()) min(ln(qr.endInclusive), ln(lim.qHi)) else ln(qr.endInclusive))
            }
            for (a in 0 until m) p[a] = p[a].coerceIn(lo[a], hi[a])
            for (i in 0 until n) res[i] = -target[i]
            for (j in 0 until k) {
                if (!curveOf(types, p, j, curves[j])) return Double.POSITIVE_INFINITY
                val c = curves[j]
                for (i in 0 until n) res[i] += c[i]
            }
            var cost = dot(res, res)
            var lambda = 1e-3
            var it = 0
            while (it < iters && cost > 1e-16) {
                it++
                // numeric Jacobian, one band at a time
                for (j in 0 until k) for (d in 0..2) {
                    val a = 3 * j + d
                    val col = jac[a]
                    if (hi[a] <= lo[a]) { java.util.Arrays.fill(col, 0.0); continue }
                    val x = p[a]
                    val h = if (d == 1) 1e-4 else 1e-5
                    val xs = if (x + h > hi[a]) x - h else x + h
                    p[a] = xs
                    val ok = curveOf(types, p, j, tmp)
                    p[a] = x
                    if (ok) {
                        val inv = 1.0 / (xs - x)
                        val c = curves[j]
                        for (i in 0 until n) col[i] = (tmp[i] - c[i]) * inv
                    } else {
                        java.util.Arrays.fill(col, 0.0)
                    }
                }
                for (a in 0 until m) {
                    grad[a] = dot(jac[a], res)
                    for (b in 0..a) jtj[a][b] = dot(jac[a], jac[b])
                }
                for (a in 0 until m) {
                    frozen[a] = hi[a] <= lo[a] || (p[a] <= lo[a] + 1e-12 && grad[a] > 0.0) || (p[a] >= hi[a] - 1e-12 && grad[a] < 0.0)
                }
                var accepted = false
                var improvement = 0.0
                var attempts = 0
                while (attempts < 12) {
                    attempts++
                    for (a in 0 until m) {
                        for (b in 0..a) mat[a][b] = if (frozen[a] || frozen[b]) (if (a == b) 1.0 else 0.0) else jtj[a][b]
                        if (!frozen[a]) mat[a][a] += lambda * max(jtj[a][a], 1e-3)
                        rhs[a] = if (frozen[a]) 0.0 else -grad[a]
                    }
                    if (!solve(m)) { lambda *= 4.0; continue }
                    for (j in 0 until k) {
                        var any = false
                        for (d in 0..2) {
                            val a = 3 * j + d
                            newP[a] = (p[a] + step[a]).coerceIn(lo[a], hi[a])
                            if (newP[a] != p[a]) any = true
                        }
                        changed[j] = any
                    }
                    var feasible = true
                    for (j in 0 until k) if (changed[j] && !curveOf(types, newP, j, trial[j])) { feasible = false; break }
                    var newCost = Double.POSITIVE_INFINITY
                    if (feasible) {
                        for (i in 0 until n) {
                            var s = -target[i]
                            for (j in 0 until k) s += if (changed[j]) trial[j][i] else curves[j][i]
                            resTrial[i] = s
                        }
                        newCost = dot(resTrial, resTrial)
                    }
                    if (newCost < cost) {
                        for (j in 0 until k) if (changed[j]) { val t = curves[j]; curves[j] = trial[j]; trial[j] = t }
                        for (a in 0 until m) p[a] = newP[a]
                        val t = res; res = resTrial; resTrial = t
                        improvement = cost - newCost
                        cost = newCost
                        lambda = max(lambda / 3.0, 1e-9)
                        accepted = true
                        break
                    }
                    lambda *= 4.0
                }
                if (!accepted || improvement <= tol * cost + 1e-14) break
            }
            return cost
        }

        private fun dot(a: DoubleArray, b: DoubleArray): Double {
            var s = 0.0
            for (i in 0 until n) s += a[i] * b[i]
            return s
        }

        /** Solves mat (lower triangle, symmetric positive definite) * step = rhs by Cholesky; false when it is not positive definite. */
        private fun solve(m: Int): Boolean {
            for (i in 0 until m) {
                for (j in 0..i) {
                    var s = mat[i][j]
                    for (c in 0 until j) s -= mat[i][c] * mat[j][c]
                    if (i == j) {
                        if (!(s > 1e-300)) return false
                        mat[i][i] = sqrt(s)
                    } else {
                        mat[i][j] = s / mat[j][j]
                    }
                }
            }
            for (i in 0 until m) {
                var s = rhs[i]
                for (c in 0 until i) s -= mat[i][c] * tmpVec[c]
                tmpVec[i] = s / mat[i][i]
            }
            for (i in m - 1 downTo 0) {
                var s = tmpVec[i]
                for (c in i + 1 until m) s -= mat[c][i] * step[c]
                step[i] = s / mat[i][i]
            }
            return true
        }
    }
}
