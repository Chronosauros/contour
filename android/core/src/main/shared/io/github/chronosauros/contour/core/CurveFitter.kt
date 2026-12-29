package io.github.chronosauros.contour.core

import kotlin.math.*
import io.github.chronosauros.contour.core.EqSimplify.BandLimit

/**
 * Levenberg-Marquardt over the reducible bands (ln f, gain, ln Q each), all work arrays allocated once. The Jacobian is numeric and per band (a band's parameters move only its own curve), parameters
 * are projected onto the DAC's limits after every step and a parameter that sits on a limit with the gradient pushing outward is held for that iteration.
 */
internal class CurveFitter(val caps: DeviceCapabilities, val dsp: DacDsp, val grid: Dsp.FreqGrid, val target: DoubleArray, fLo: Double, fHi: Double, maxK: Int, val limits: Map<String, BandLimit>,
                           /** On a DAC that filters in blocks: the bands the fit does not move (the pass filters). */
                           fixedBands: List<Band> = emptyList()) {
    private val n = grid.size
    private val lnFLo = ln(fLo)
    private val lnFHi = ln(fHi)

    /**
     * A band's curve is what adds up: its dB on the grid, or on a DAC that filters in blocks ([BlockFilter]) its linear gain per
     * bin, which multiplies up and is then read on the grid.
     */
    private val filter = dsp.block?.let { BlockFilter(it, dsp.curveRateHz, grid) }
    private val m0 = filter?.bins ?: n
    private val fixedGains: DoubleArray? = filter?.let { f ->
        val all = DoubleArray(f.bins) { 1.0 }
        val one = DoubleArray(f.bins)
        for (b in fixedBands) {
            f.gains(b, dsp.shelfForm, one)
            for (i in all.indices) all[i] *= one[i]
        }
        all
    }
    private val product = DoubleArray(if (filter == null) 0 else m0)
    private val read = DoubleArray(if (filter == null) 0 else n)
    private var curves = Array(maxK) { DoubleArray(m0) }
    private var trial = Array(maxK) { DoubleArray(m0) }
    private val jac = Array(3 * maxK) { DoubleArray(n) }
    private val tmp = DoubleArray(m0)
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

    /** The length of the array [curveInto] takes. */
    val curveSize: Int get() = m0

    /** One band's curve into [out] (overwritten; dB on the grid, or a linear gain per bin); false when the band has no real response (a slope-form shelf whose radicand is negative, a non-finite value). */
    fun curveInto(type: FilterType, f: Double, gain: Double, q: Double, out: DoubleArray): Boolean {
        out.fill(0.0)
        if (!(f > 0.0) || !(q > 0.0) || !f.isFinite() || !q.isFinite() || !gain.isFinite()) return false
        if (type.isShelf && dsp.shelfForm == ShelfForm.SLOPE) {
            val a = 10.0.pow(gain / 40.0)
            val radicand = (a + 1.0 / a) * (1.0 / q - 1.0) + 2.0
            if (!(radicand >= 0.0) || !radicand.isFinite()) return false
        }
        try {
            val band = Band("", type, f, gain, q, true)
            if (filter == null) Dsp.addBandDb(band, dsp, grid, out) else filter.gains(band, dsp.shelfForm, out)
        } catch (e: IllegalArgumentException) {
            return false
        }
        for (v in out) if (!v.isFinite()) return false
        return true
    }

    /** The error of [k] bands on the grid into [out]: band [swap] taken from [with], else from [from], or from [other] where [changed]. */
    private fun errorInto(out: DoubleArray, k: Int, swap: Int, with: DoubleArray?, other: Array<DoubleArray>?) {
        val block = filter
        if (block == null) {
            for (i in 0 until n) {
                var s = -target[i]
                for (j in 0 until k) s += (if (j == swap) with!! else if (other != null && changed[j]) other[j] else curves[j])[i]
                out[i] = s
            }
            return
        }
        requireNotNull(fixedGains).copyInto(product)
        for (j in 0 until k) {
            val c = if (j == swap) with!! else if (other != null && changed[j]) other[j] else curves[j]
            for (i in 0 until m0) product[i] *= c[i]
        }
        block.read(product, read)
        for (i in 0 until n) out[i] = read[i] - target[i]
    }

    private fun curveOf(types: Array<FilterType>, p: DoubleArray, j: Int, out: DoubleArray): Boolean =
        curveInto(types[j], exp(p[3 * j]), p[3 * j + 1], exp(p[3 * j + 2]), out)

    /** On a DAC whose Q range of a PEAK depends on its frequency ([DeviceCapabilities.peakQLimit]): the Q of band [j] into the range at the frequency it has now. */
    private fun holdPeakQ(type: FilterType, p: DoubleArray, j: Int) {
        if (type != FilterType.PEAK || caps.peakQLimit == null) return
        val r = caps.qRange(type, exp(p[3 * j]))
        p[3 * j + 2] = p[3 * j + 2].coerceIn(ln(r.start), ln(r.endInclusive))
    }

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
        for (j in 0 until k) holdPeakQ(types[j], p, j)
        if (filter == null) {
            for (i in 0 until n) res[i] = -target[i]
            for (j in 0 until k) {
                if (!curveOf(types, p, j, curves[j])) return Double.POSITIVE_INFINITY
                val c = curves[j]
                for (i in 0 until n) res[i] += c[i]
            }
        } else {
            for (j in 0 until k) if (!curveOf(types, p, j, curves[j])) return Double.POSITIVE_INFINITY
            errorInto(res, k, -1, null, null)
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
                if (hi[a] <= lo[a]) { col.fill(0.0); continue }
                val x = p[a]
                val h = if (d == 1) 1e-4 else 1e-5
                val xs = if (x + h > hi[a]) x - h else x + h
                p[a] = xs
                val ok = curveOf(types, p, j, tmp)
                p[a] = x
                if (ok) {
                    val inv = 1.0 / (xs - x)
                    if (filter == null) {
                        val c = curves[j]
                        for (i in 0 until n) col[i] = (tmp[i] - c[i]) * inv
                    } else {
                        errorInto(col, k, j, tmp, null)
                        for (i in 0 until n) col[i] = (col[i] - res[i]) * inv
                    }
                } else {
                    col.fill(0.0)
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
                        if (d == 2) holdPeakQ(types[j], newP, j)
                        if (newP[a] != p[a]) any = true
                    }
                    changed[j] = any
                }
                var feasible = true
                for (j in 0 until k) if (changed[j] && !curveOf(types, newP, j, trial[j])) { feasible = false; break }
                var newCost = Double.POSITIVE_INFINITY
                if (feasible) {
                    errorInto(resTrial, k, -1, null, trial)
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
