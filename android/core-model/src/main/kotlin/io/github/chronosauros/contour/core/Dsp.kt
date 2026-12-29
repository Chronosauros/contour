package io.github.chronosauros.contour.core

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How a DAC builds a LOW or HIGH SHELF from the band's Q (record `peq.shelfForm`). Both are the RBJ Audio EQ Cookbook shelf and coincide only at S = 1 <-> Q = 0.7071; at Q 2-3 the Q form peaks 3-4 dB higher.
 *  - [SLOPE]: the shelf slope S = Q, `alpha = sin(w0)/2 * sqrt((A + 1/A)*(1/S - 1) + 2)`. The DACs that play the biquad coefficients Contour computes (`WalkPlay.scaledCoefficients`, the Moondrop gen 1 bytes) play this form by construction.
 *  - [Q]: `alpha = sin(w0) / (2*Q)`, Q = register / `shelfQScale`. The DACs that build the shelf themselves from the registers play this form (measured on the KA15, the JA11, the K13 R2R and others).
 * Only what is drawn and what AUTO computes follows the form; band registers and coefficient bytes never do.
 */
enum class ShelfForm { SLOPE, Q }

/**
 * How one DAC plays a band, for everything that evaluates its response (graph, AUTO preamp, the fits): the shelf it builds ([ShelfForm]), [curveRateHz], the rate its filters are computed at while a phone plays
 * (record `peqModel.acoustic.curveRateHz`, measured; [Dsp.FS] where the record has none), and [block] for a DAC that filters in blocks ([BlockTransform]; null = ordinary biquads).
 * A profile shown without a DAC keeps [Dsp.FS]. Coefficient bytes never follow it.
 */
data class DacDsp(val shelfForm: ShelfForm, val curveRateHz: Double = Dsp.FS, val block: BlockTransform? = null)

/**
 * Display DSP: RBJ Audio EQ Cookbook biquads (Q for peaks, pass and stop filters, the shelf in the [ShelfForm] the DAC plays: slope S = band Q, or the Q form)
 * evaluated with the user's own values at the rate the DAC computes its filters at ([DacDsp.curveRateHz], [FS] unless measured otherwise), i.e. the intended curve.
 *
 * Cheap enough for every drag frame: a [FreqGrid] computes cos(w) and cos(2w) once per rate, so one band
 * costs a handful of multiplications per point and no trigonometry per point.
 */
object Dsp {
    const val FS: Double = 96_000.0
    const val FMIN: Double = 20.0
    const val FMAX: Double = 20_000.0
    const val DISPLAY_POINTS: Int = 512

    /** The highest frequency evaluated below [FS]: under Nyquist, so a band or a point above it cannot fold back down. At [FS] and above nothing is held. */
    internal fun topHz(rateHz: Double): Double = if (rateHz < FS) 0.49 * rateHz else Double.POSITIVE_INFINITY

    /** Log-spaced frequencies with their cos(w), cos(2w) per rate. */
    class FreqGrid(val freqs: DoubleArray) {
        val size: Int get() = freqs.size

        internal class Table(val rateHz: Double, val cosW: DoubleArray, val cos2W: DoubleArray)

        /** A grid meets one or two rates. The list is replaced whole, so the UI thread and the DAC thread can both ask (a lost update only computes a table again). */
        @kotlin.concurrent.Volatile private var tables: List<Table> = emptyList()

        internal fun at(rateHz: Double): Table {
            val known = tables
            for (i in known.indices) if (known[i].rateHz == rateHz) return known[i]
            val top = topHz(rateHz)
            val table = Table(rateHz,
                DoubleArray(freqs.size) { cos(2.0 * kotlin.math.PI * minOf(freqs[it], top) / rateHz) },
                DoubleArray(freqs.size) { cos(4.0 * kotlin.math.PI * minOf(freqs[it], top) / rateHz) })
            tables = known + table
            return table
        }

        @kotlin.concurrent.Volatile private var blocks: List<BlockWeights> = emptyList()

        internal fun blockWeights(rateHz: Double, transform: BlockTransform): BlockWeights {
            val known = blocks
            for (i in known.indices) if (known[i].rateHz == rateHz && known[i].size == transform.size) return known[i]
            return BlockWeights.of(freqs, rateHz, transform.size).also { blocks = known + it }
        }
    }

    fun logFreqs(n: Int, fMin: Double = FMIN, fMax: Double = FMAX): DoubleArray {
        require(n >= 2)
        val span = ln(fMax / fMin)
        return DoubleArray(n) { fMin * exp(span * it / (n - 1)) }
    }

    /** The 20 Hz - 20 kHz grid used for drawing. */
    val DISPLAY_GRID: FreqGrid by lazy { FreqGrid(logFreqs(DISPLAY_POINTS)) }

    /** Normalised biquad: b0, b1, b2, a1, a2 with a0 = 1. */
    data class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double)

    /** [form] is how the DAC builds a shelf (see [ShelfForm]); peaks and pass filters are the same in both forms. Required, so every call site says which DAC it speaks for. */
    fun biquad(band: Band, form: ShelfForm, fs: Double = FS): Biquad {
        val w0 = 2.0 * kotlin.math.PI * band.freqHz / fs
        val c = cos(w0)
        val s = sin(w0)
        val alpha = s / (2.0 * band.q) // peaks, pass filters and, in the Q form, shelves
        val a = 10.0.pow(band.gainDb / 40.0)
        val shelfAlpha = if (!band.type.isShelf) 0.0 else when (form) {
            ShelfForm.SLOPE -> {
                val radicand = (a + 1.0 / a) * (1.0 / band.q - 1.0) + 2.0
                require(radicand.isFinite() && radicand >= 0.0) { "Shelf gain/Q has no real response" }
                (s / 2.0) * sqrt(radicand)
            }
            // The Q form has a real response for every positive finite Q; a Q that is not (zero, negative, NaN) ends in the finite check below.
            ShelfForm.Q -> alpha
        }
        val b0: Double
        val b1: Double
        val b2: Double
        val a0: Double
        val a1: Double
        val a2: Double
        when (band.type) {
            FilterType.PEAK -> {
                b0 = 1 + alpha * a; b1 = -2 * c; b2 = 1 - alpha * a
                a0 = 1 + alpha / a; a1 = -2 * c; a2 = 1 - alpha / a
            }
            FilterType.LOW_SHELF -> {
                val k = 2 * sqrt(a) * shelfAlpha
                b0 = a * ((a + 1) - (a - 1) * c + k); b1 = 2 * a * ((a - 1) - (a + 1) * c)
                b2 = a * ((a + 1) - (a - 1) * c - k); a0 = (a + 1) + (a - 1) * c + k
                a1 = -2 * ((a - 1) + (a + 1) * c); a2 = (a + 1) + (a - 1) * c - k
            }
            FilterType.HIGH_SHELF -> {
                val k = 2 * sqrt(a) * shelfAlpha
                b0 = a * ((a + 1) + (a - 1) * c + k); b1 = -2 * a * ((a - 1) + (a + 1) * c)
                b2 = a * ((a + 1) + (a - 1) * c - k); a0 = (a + 1) - (a - 1) * c + k
                a1 = 2 * ((a - 1) - (a + 1) * c); a2 = (a + 1) - (a - 1) * c - k
            }
            FilterType.LOW_PASS -> {
                b0 = (1 - c) / 2; b1 = 1 - c; b2 = (1 - c) / 2
                a0 = 1 + alpha; a1 = -2 * c; a2 = 1 - alpha
            }
            FilterType.HIGH_PASS -> {
                b0 = (1 + c) / 2; b1 = -(1 + c); b2 = (1 + c) / 2
                a0 = 1 + alpha; a1 = -2 * c; a2 = 1 - alpha
            }
            // RBJ BPF, constant 0 dB peak gain: the response is exactly 0 dB at f0, whatever Q.
            FilterType.BAND_PASS -> {
                b0 = alpha; b1 = 0.0; b2 = -alpha
                a0 = 1 + alpha; a1 = -2 * c; a2 = 1 - alpha
            }
            FilterType.NOTCH, FilterType.BAND_STOP -> {
                b0 = 1.0; b1 = -2 * c; b2 = 1.0
                a0 = 1 + alpha; a1 = -2 * c; a2 = 1 - alpha
            }
            // RBJ APF: magnitude 1 at every frequency, only the phase turns (around f0, sharper with Q).
            FilterType.ALL_PASS -> {
                b0 = 1 - alpha; b1 = -2 * c; b2 = 1 + alpha
                a0 = 1 + alpha; a1 = -2 * c; a2 = 1 - alpha
            }
        }
        val result = Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        require(result.b0.isFinite() && result.b1.isFinite() && result.b2.isFinite() && result.a1.isFinite() && result.a2.isFinite()) {
            "Band has no finite response"
        }
        return result
    }

    /** [band] as a DAC computing at [rateHz] can place it: a frequency above [topHz] sits at it. */
    internal fun placed(band: Band, rateHz: Double): Band {
        val top = topHz(rateHz)
        return if (band.freqHz.isFinite() && band.freqHz > top) band.copy(freqHz = top) else band
    }

    /**
     * Adds one band's response in dB to [out] (same size as [grid]): the band ALONE. On a DAC that filters in blocks the curves of
     * single bands do not add up to the EQ's; [responseDb] gives that.
     */
    fun addBandDb(band: Band, dsp: DacDsp, grid: FreqGrid, out: DoubleArray) {
        val rate = dsp.curveRateHz
        if (dsp.block != null) {
            val filter = BlockFilter(dsp.block, rate, grid)
            val gains = DoubleArray(filter.bins)
            val own = DoubleArray(grid.size)
            filter.gains(band, dsp.shelfForm, gains)
            filter.read(gains, own)
            for (i in out.indices) out[i] += own[i]
            return
        }
        val played = placed(band, rate)
        val q = biquad(played, dsp.shelfForm, rate)
        val at = grid.at(rate)
        if (band.type == FilterType.NOTCH || band.type == FilterType.BAND_STOP) {
            // Factor out the unit delay before squaring. Near the zero, the expanded polynomial below loses
            // the entire numerator to cancellation. AUTO samples the exact zero too, so floor it at -300 dB.
            val centre = cos(2.0 * kotlin.math.PI * played.freqHz / rate)
            val alpha = (1.0 - q.a2) / (2.0 * q.b0)
            for (i in out.indices) {
                val c = at.cosW[i]
                val num = (c - centre) * (c - centre)
                val den = num + alpha * alpha * (1.0 - c * c)
                out[i] += 10.0 * log10((num / den).coerceAtLeast(1e-30))
            }
            return
        }
        val nk = q.b0 * q.b0 + q.b1 * q.b1 + q.b2 * q.b2
        val n1 = 2 * (q.b0 * q.b1 + q.b1 * q.b2)
        val n2 = 2 * q.b0 * q.b2
        val dk = 1 + q.a1 * q.a1 + q.a2 * q.a2
        val d1 = 2 * (q.a1 + q.a1 * q.a2)
        val d2 = 2 * q.a2
        val cw = at.cosW
        val c2w = at.cos2W
        for (i in out.indices) {
            val num = nk + n1 * cw[i] + n2 * c2w[i]
            val den = dk + d1 * cw[i] + d2 * c2w[i]
            out[i] += 10.0 * log10(num / den)
        }
    }

    /** Total response in dB of the enabled bands over [grid], written into [out] (allocation-free). */
    fun responseDb(bands: List<Band>, dsp: DacDsp, grid: FreqGrid, out: DoubleArray) {
        require(out.size == grid.size)
        out.fill(0.0)
        val block = dsp.block
        if (block != null) BlockFilter(block, dsp.curveRateHz, grid).response(bands, dsp.shelfForm, out)
        else for (b in bands) if (b.enabled) addBandDb(b, dsp, grid, out)
        require(out.all { it.isFinite() }) { "Profile has no finite response" }
    }

    fun responseDb(bands: List<Band>, dsp: DacDsp, grid: FreqGrid = DISPLAY_GRID): DoubleArray =
        DoubleArray(grid.size).also { responseDb(bands, dsp, grid, it) }

    /** One band's own curve in dB (disabled bands included - the editor may still show them). */
    fun bandDb(band: Band, dsp: DacDsp, grid: FreqGrid = DISPLAY_GRID): DoubleArray =
        DoubleArray(grid.size).also { addBandDb(band, dsp, grid, it) }
}

/** Auto preamp: whole dB, never positive. */
object Preamp {
    /**
     * The lowest preamp Contour offers on any DAC, whatever its register takes (owner 11.11.2026: "nikt realnie nie potrzebuje -128 dB of preamp").
     * The Moondrop Dawn Pro 2's PRE-GAIN register runs -128..0 dB; the WalkPlay DACs already stop at -30. It limits what the editor, the
     * slider, the DAC page and a send take; a read keeps what the DAC holds, so a lower value set by another tool loads and blocks the send.
     */
    const val FLOOR_DB = -30.0

    /**
     * Rounds [x] dB DOWN (toward quieter, never louder) to a multiple of [step]; the 1e-6 guard keeps a value that is
     * already on the grid (-3.2 stays -3.2). Every rounding of a stored or sent preamp goes through here.
     */
    fun floorTo(x: Double, step: Double = 0.1): Double {
        // Far outside any device range there is no grid to land on, and scaling a huge finite value could overflow to
        // Infinity: return it unchanged (the planner refuses it as before). Non-finite input is returned as is.
        if (!x.isFinite() || kotlin.math.abs(x) >= 1e9) return x
        return if (step == 0.1) kotlin.math.floor(x * 10 + 1e-6) / 10.0 else kotlin.math.floor(x / step + 1e-6) * step
    }

    private const val SCAN_POINTS = 1024
    private val SCAN_GRID: Dsp.FreqGrid by lazy { Dsp.FreqGrid(Dsp.logFreqs(SCAN_POINTS)) }

    /** Keep the extra precision local to AUTO. Changing the fitter's evaluation can change its chosen bands. */
    private fun peakDb(active: List<Band>, dsp: DacDsp, grid: Dsp.FreqGrid): Double {
        val out = DoubleArray(grid.size)
        if (dsp.block != null) {
            Dsp.responseDb(active, dsp, grid, out)
            return out.max()
        }
        val cosW = grid.at(dsp.curveRateHz).cosW
        for (band in active) {
            if (band.type != FilterType.PEAK || band.freqHz >= 100.0 || band.q <= 1.0) {
                Dsp.addBandDb(band, dsp, grid, out)
                continue
            }
            // Narrow bass peaks lose precision when the squared magnitude is expanded near DC.
            // Remove the unit delay first. A PEAK has b1 = a1 and b0 + b2 = 1 + a2, so the real parts agree.
            val q = Dsp.biquad(Dsp.placed(band, dsp.curveRateHz), dsp.shelfForm, dsp.curveRateHz)
            val b = q.b0 - q.b2
            val a = 1.0 - q.a2
            for (i in out.indices) {
                val c = cosW[i]
                val real = q.a1 + (1.0 + q.a2) * c
                val sin2 = 1.0 - c * c
                out[i] += 10.0 * log10((real * real + b * b * sin2) / (real * real + a * a * sin2))
            }
        }
        require(out.all { it.isFinite() }) { "Profile has no finite response" }
        return out.max()
    }

    /**
     * Max of the total response over 1 024 log points plus every enabled band's centre frequency;
     * `-ceil(max - tolerance)` whole dB when max > 0, else 0. The Protocol Micro stores whole dB only, and
     * rounding up leaves a little extra headroom (owner's preference). The response is the one the DAC plays ([dsp]); the answer cache is keyed by the bands and [dsp].
     */
    fun auto(bands: List<Band>, dsp: DacDsp): Int {
        val active = bands.filter { it.enabled }
        if (active.isEmpty()) return 0
        answers.firstOrNull { it.dsp == dsp && it.bands == active }?.let { return it.db }
        val centres = Dsp.FreqGrid(DoubleArray(active.size) { active[it].freqHz })
        val max = maxOf(peakDb(active, dsp, SCAN_GRID), peakDb(active, dsp, centres))
        require(max.isFinite()) { "AUTO preamp needs a finite response" }
        // The DS3 offers Q 0.71 but plays 0.7071. At +30 dB the rounded Q adds a 0.00027 dB ripple.
        val tolerance = if (dsp.shelfForm == ShelfForm.Q && active.any {
            it.type.isShelf && it.q == 0.71 && it.gainDb > 0.0 && it.gainDb % 1.0 == 0.0
        }) 0.0005 else 1e-6
        val db = if (max > 0) -kotlin.math.ceil(max - tolerance).toInt() else 0
        answers = (listOf(Answer(active, dsp, db)) + answers).take(KEPT)
        return db
    }

    /**
     * The last few questions and their answers. One step of an edit asks for the same bands many times - the preamp row, the send checks, the match against what
     * the DAC holds, once more per USER slot - and each answer is a scan of 1 024 points per band. Only answers are kept: an EQ with no finite response throws
     * every time. The list is replaced whole, so the UI thread and the DAC thread can both ask (a lost update only costs one scan).
     */
    private class Answer(val bands: List<Band>, val dsp: DacDsp, val db: Int)
    private const val KEPT = 4
    @kotlin.concurrent.Volatile private var answers: List<Answer> = emptyList()
}
