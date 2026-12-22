package io.github.chronosauros.contour.core

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** devicePEQ (0BSD) coefficient maths and JS quantizer, with RBJ pass filters.
 * The caller owns the wire rate and the measured exceptions for register-driven devices. */
object Q30Biquad {
    private const val TYPE_LSQ = 1
    private const val TYPE_HSQ = 3
    private const val TYPE_LP = 4
    private const val TYPE_HP = 5
    const val DESIGN_FS = 96000.0

    fun jsRound(x: Double): Double = floor(x + 0.5)
    fun toInt32(x: Double): Int = x.toLong().toInt()

    /** A band whose biquad does not fit signed Q30: refused, never wrapped into a different filter. */
    class Q30Overflow(message: String) : IllegalArgumentException(message)

    private val COEFFICIENT_NAMES = arrayOf("b0", "b1", "b2", "-a1", "-a2")

    /** Null when the biquad for these values fits signed Q30 exactly as [computeIir] writes it; else why not. */
    fun q30Violation(freq: Double, gainDb: Double, q: Double, typeCode: Int, rateHz: Double = DESIGN_FS): String? =
        q30Violation(scaledCoefficients(freq, gainDb, q, typeCode, rateHz))

    /** The first of the five [scaled] values that [computeIir] could not store as an int32 after its rounding. */
    private fun q30Violation(scaled: DoubleArray): String? {
        scaled.forEachIndexed { i, v ->
            val k = if (i < 3) jsRound(v) else -jsRound(-v)
            // Compared as Double, never through toInt32; false for NaN and infinity too.
            if (!(k >= Int.MIN_VALUE.toDouble() && k <= Int.MAX_VALUE.toDouble())) {
                return "Coefficient ${COEFFICIENT_NAMES[i]}=$k not representable as signed Q30"
            }
        }
        return null
    }

    /** computeIIRFilter before rounding: 2^30 x [b0, b1, b2, -a1, -a2] / a0, RBJ at [rateHz] (the vendor's tool designs for [DESIGN_FS]). */
    private fun scaledCoefficients(freq: Double, gainDb: Double, q: Double, typeCode: Int, rateHz: Double, qShelfFallback: Boolean = false): DoubleArray {
        val a = sqrt(10.0.pow(gainDb / 20))
        val w0 = freq * 6.283185307179586 / rateHz
        val s = sin(w0)
        val c = cos(w0)
        val alpha = s / (2 * q)
        val b0: Double
        val b1: Double
        val b2: Double
        val a0: Double
        val a1: Double
        val a2: Double
        if (typeCode == TYPE_LSQ || typeCode == TYPE_HSQ) {
            val radicand = (a + 1 / a) * (1 / q - 1) + 2
            // Retain every defined vendor byte. Only a register-driven Q shelf can have a valid
            // response when the auxiliary slope equation has no real solution.
            val sa = if (qShelfFallback && radicand < 0 && q.isFinite() && q > 0) alpha else (s / 2) * sqrt(radicand)
            val k = 2 * sqrt(a) * sa
            if (typeCode == TYPE_LSQ) {
                b0 = a * ((a + 1) - (a - 1) * c + k); b1 = 2 * a * ((a - 1) - (a + 1) * c)
                b2 = a * ((a + 1) - (a - 1) * c - k); a0 = (a + 1) + (a - 1) * c + k
                a1 = -2 * ((a - 1) + (a + 1) * c); a2 = (a + 1) + (a - 1) * c - k
            } else {
                b0 = a * ((a + 1) + (a - 1) * c + k); b1 = -2 * a * ((a - 1) + (a + 1) * c)
                b2 = a * ((a + 1) + (a - 1) * c - k); a0 = (a + 1) - (a - 1) * c + k
                a1 = 2 * ((a - 1) - (a + 1) * c); a2 = (a + 1) - (a - 1) * c - k
            }
        } else if (typeCode == TYPE_LP || typeCode == TYPE_HP) {
            // Plain RBJ low-pass / high-pass (no gain term).
            if (typeCode == TYPE_LP) {
                b0 = (1 - c) / 2; b1 = 1 - c; b2 = (1 - c) / 2
            } else {
                b0 = (1 + c) / 2; b1 = -(1 + c); b2 = (1 + c) / 2
            }
            a0 = 1 + alpha; a1 = -2 * c; a2 = 1 - alpha
        } else { // PK
            b0 = 1 + alpha * a; b1 = -2 * c; b2 = 1 - alpha * a
            a0 = 1 + alpha / a; a1 = -2 * c; a2 = 1 - alpha / a
        }
        val scale = 1073741824.0
        return doubleArrayOf(
            b0 / a0 * scale, b1 / a0 * scale, b2 / a0 * scale,
            -a1 / a0 * scale, -a2 / a0 * scale,
        )
    }

    fun computeIir(freq: Double, gainDb: Double, q: Double, typeCode: Int, rateHz: Double = DESIGN_FS, wrapQ30: Boolean = false, qShelfFallback: Boolean = false): ByteArray {
        val values = scaledCoefficients(freq, gainDb, q, typeCode, rateHz, wrapQ30 && qShelfFallback)
        require(values.all { it.isFinite() }) { "non-finite biquad coefficients" }
        // [wrapQ30]: devicePEQ's quantizer rounds and its byte split (`value >> (8 * i)`) takes the low 32 bits, so an overflowing coefficient goes out wrapped; only a DAC that plays the registers asks for it
        if (!wrapQ30) q30Violation(values)?.let { throw Q30Overflow(it) }
        val out = ByteArray(20)
        values.forEachIndexed { i, v ->
            val n = toInt32(if (i < 3) jsRound(v) else -jsRound(-v))
            out[i * 4] = (n and 0xFF).toByte()
            out[i * 4 + 1] = ((n shr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((n shr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((n shr 24) and 0xFF).toByte()
        }
        return out
    }
}
