package io.github.chronosauros.contour.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.serialization.Serializable

/**
 * A DAC that filters in blocks instead of sample by sample (record `peqModel.acoustic.blockTransform`): blocks of [size] samples,
 * a step of half a block, one Hann and one Hamming window. It holds ONE gain per bin, the magnitude of the whole EQ at k x rate / size, and a
 * tone between the bins plays their mix through the window. So low and narrow filters come out wider and weaker than their
 * biquads. The smoothing acts on the product of all bands, never band by band.
 */
@Serializable
data class BlockTransform(val size: Int, val window: String = "hann-hamming")

/** The bins of one [BlockTransform]: a filter as one linear magnitude per bin, and the response a tone hears between them. */
class BlockFilter(val transform: BlockTransform, val rateHz: Double, val grid: Dsp.FreqGrid) {
    /** Bins 0 (DC) to size / 2 (Nyquist): the length of a gain array. */
    val bins: Int = transform.size / 2 + 1
    private val table = BinTable.of(transform.size)
    private val weights = grid.blockWeights(rateHz, transform)

    init {
        require(transform.window == "hann-hamming" && transform.size >= 64 && transform.size and (transform.size - 1) == 0) {
            "Unknown block transform ${transform.size} ${transform.window}"
        }
    }

    /** The squared magnitude of [band] at every bin, multiplied into [power]. */
    private fun multiply(band: Band, form: ShelfForm, power: DoubleArray) {
        val q = Dsp.biquad(Dsp.placed(band, rateHz), form, rateHz)
        // With the unit delay removed the real and imaginary parts stay exact near DC, where the expanded polynomial cancels.
        val bs = q.b0 + q.b2
        val bd = q.b0 - q.b2
        val s = 1.0 + q.a2
        val d = 1.0 - q.a2
        for (k in 0 until bins) {
            val c = table.cos[k]
            val x = table.sin[k]
            val nr = bs * c + q.b1
            val ni = bd * x
            val dr = s * c + q.a1
            val di = d * x
            power[k] *= (nr * nr + ni * ni) / (dr * dr + di * di)
        }
    }

    /** One band alone: its linear magnitude per bin into [out] (overwritten). */
    fun gains(band: Band, form: ShelfForm, out: DoubleArray) {
        out.fill(1.0)
        multiply(band, form, out)
        for (k in 0 until bins) out[k] = sqrt(out[k])
    }

    /** What a tone at each grid point hears, in dB, from one linear gain per bin ([gains], or their product). [out] is overwritten. */
    fun read(gains: DoubleArray, out: DoubleArray) {
        val at = weights.bins
        val w = weights.weights
        for (i in out.indices) {
            var sum = 0.0
            val first = i * BlockWeights.SPAN
            for (j in first until first + BlockWeights.SPAN) sum += w[j] * gains[at[j]]
            out[i] = 20.0 * log10(if (sum > 1e-15) sum else 1e-15)
        }
    }

    /** The response of all [bands] that are on, in dB into [out]: their magnitudes multiplied bin by bin, then read. */
    internal fun response(bands: List<Band>, form: ShelfForm, out: DoubleArray) {
        val power = DoubleArray(bins) { 1.0 }
        for (i in bands.indices) if (bands[i].enabled) multiply(bands[i], form, power)
        for (k in 0 until bins) power[k] = sqrt(power[k])
        read(power, out)
    }

    private class BinTable(val size: Int, val cos: DoubleArray, val sin: DoubleArray) {
        companion object {
            /** Replaced whole, like the grid's tables: a lost update only computes one again. */
            @kotlin.concurrent.Volatile private var tables: List<BinTable> = emptyList()

            fun of(size: Int): BinTable = tables.firstOrNull { it.size == size } ?: BinTable(size,
                DoubleArray(size / 2 + 1) { cos(2.0 * PI * it / size) },
                DoubleArray(size / 2 + 1) { sin(2.0 * PI * it / size) }).also { tables = tables + it }
        }
    }
}

/**
 * For each grid point the [SPAN] nearest bins and their shares. With `s(x) = sin(pi x) / (pi x)` (x in bins) a Hann window's transform
 * is `H(x) = s(x) / (2 (1 - x^2))` and a Hamming window's `0.08 s(x) + 0.92 H(x)`. One window cuts the block out, the other fades it
 * back in, so the share of a bin is their product at `f / step - k`. The shares are normalised over the bins taken. A bin below 0 or
 * above Nyquist mirrors back.
 */
internal class BlockWeights(val rateHz: Double, val size: Int, val bins: IntArray, val weights: DoubleArray) {
    companion object {
        const val SPAN = 16

        fun of(freqs: DoubleArray, rateHz: Double, size: Int): BlockWeights {
            val bins = IntArray(freqs.size * SPAN)
            val weights = DoubleArray(freqs.size * SPAN)
            val step = rateHz / size
            val top = Dsp.topHz(rateHz)
            for (i in freqs.indices) {
                val at = minOf(freqs[i], top) / step
                val first = floor(at).toInt() - SPAN / 2 + 1
                var sum = 0.0
                for (j in 0 until SPAN) {
                    var k = first + j
                    val w = share(at - k)
                    sum += w
                    if (k < 0) k = -k
                    if (k > size / 2) k = size - k
                    bins[i * SPAN + j] = k
                    weights[i * SPAN + j] = w
                }
                for (j in 0 until SPAN) weights[i * SPAN + j] /= sum
            }
            return BlockWeights(rateHz, size, bins, weights)
        }

        private fun share(x: Double): Double {
            val s = if (abs(x) < 1e-6) 1.0 else sin(PI * x) / (PI * x)
            val hann = if (abs(abs(x) - 1.0) < 1e-6) 0.25 else s / (2.0 * (1.0 - x * x))
            return hann * (0.08 * s + 0.92 * hann)
        }
    }
}
