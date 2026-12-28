package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.PeakQLimit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * What a FiiO Air Link plays for its frequency and Q registers (firmware 2.2.0, 48 kHz stream; dac-lab run 2026-12-25-fiio-air-link-13-mac-law, every filter type, both channels).
 *
 * The unit builds RBJ filters at 48 kHz from a tangent of its own that is up to 0.7 % off, so every type plays at [centreHz] of its frequency register: 8000 plays at 7972 Hz, 12000 at 12079 Hz.
 * Shelves and pass filters play the register Q there. A PEAK takes its width from the lower half-gain edge of the analogue filter instead, and the bilinear transform squeezes the upper edge:
 * register Q 2 plays Q 1.70 at 8 kHz and 1.04 at 16 kHz. The gain changes neither.
 *
 * The registers are the ones that play nearest to the band, so what is read back from them compiles to the same registers.
 */
internal object AirLinkLaw : PeakQLimit {
    private const val FS = 48_000.0
    private const val HALF_FS = 24_000.0
    /** Fitted to 172 measured curves; the 66 taken at the lowest noise fit within 0.05 dB. The highest register is 20000 Hz. */
    private val WARP = doubleArrayOf(-0.272909, 3.501016, -14.290496, 24.374424, -17.251055, 3.651356)

    /** The register's own field: 15.99 is the highest that holds, 16.00 is stored as 0. A lower one than 0.25 plays 0.25. */
    const val MIN_Q = 25
    const val MAX_Q = 1599
    private const val MIN_HZ = 20
    private const val PLAIN_HZ = 1000
    private const val TOP_HZ = 20_000.0
    /** The frequency register for 20 kHz. The unit takes registers up to 20000, which play up to 20.1 kHz. */
    val topRegister: Int by lazy { registerHz(TOP_HZ) }

    /** Where a filter with the frequency register [register] plays. */
    fun centreHz(register: Double): Double {
        val x = (register / HALF_FS) * (register / HALF_FS)
        return register * (1 + x * (WARP[0] + x * (WARP[1] + x * (WARP[2] + x * (WARP[3] + x * (WARP[4] + x * WARP[5]))))))
    }

    /** The register that plays nearest to [hz]. */
    fun registerHz(hz: Double): Int {
        val near = floor(hz).toInt()
        val span = 2 + near / 100
        return nearest(maxOf(MIN_HZ, near - span), minOf(TOP_HZ.toInt(), near + span), hz) { centreHz(it.toDouble()) }
    }

    /** The frequency to show for [register]: a whole one wherever that compiles to the same register. */
    fun hz(register: Int): Double = tidy(centreHz(register.toDouble()), 1.0) { registerHz(it) == register }

    /** The RBJ Q a PEAK plays with the Q register [hundredths] on the frequency register [register]. Up to 1 kHz the two are within 0.03 dB at Q 3 and 0.1 dB at Q 10, and the register is the Q. */
    fun peakQ(register: Int, hundredths: Int): Double {
        val q = hundredths / 100.0
        if (register <= PLAIN_HZ) return q
        val edge = sqrt(1 + 0.25 / (q * q)) - 0.5 / q
        val played = tan(PI * centreHz(register * edge) / FS) / tan(PI * centreHz(register.toDouble()) / FS)
        return 1 / (1 / played - played)
    }

    /** The Q register that plays nearest to [q] on the frequency register [register]. */
    fun peakRegister(register: Int, q: Double): Int = nearest(MIN_Q, MAX_Q, q) { peakQ(register, it) }

    /** The Q to show for a PEAK: two decimals wherever that compiles to the same register. */
    fun shownPeakQ(register: Int, hundredths: Int): Double = tidy(peakQ(register, hundredths), 100.0) { peakRegister(register, it) == hundredths }

    /** Rounded outwards to 0.01, so every register can be shown and sent again. */
    override fun range(freqHz: Double): ClosedFloatingPointRange<Double> {
        val register = registerHz(freqHz.takeIf { it.isFinite() }?.coerceIn(MIN_HZ.toDouble(), TOP_HZ) ?: 1000.0)
        return floor(peakQ(register, MIN_Q) * 100 + 1e-9) / 100..ceil(peakQ(register, MAX_Q) * 100 - 1e-9) / 100
    }

    /** What is read from the unit, as it plays: a Q below 0.25 plays 0.25, and a frequency register above [topRegister] is shown as 20 kHz. */
    fun asPlayed(r: FiioRegisters): FiioRegisters =
        r.copy(frequencyHz = minOf(r.frequencyHz, topRegister), qHundredths = if (r.qHundredths in 1 until MIN_Q) MIN_Q else r.qHundredths)

    /** [plays] rises with the register, so the two around [wanted] are found by halving. */
    private inline fun nearest(from: Int, to: Int, wanted: Double, plays: (Int) -> Double): Int {
        var low = from
        var high = to
        while (high - low > 1) {
            val middle = (low + high) / 2
            if (plays(middle) <= wanted) low = middle else high = middle
        }
        return if (abs(plays(high) - wanted) < abs(plays(low) - wanted)) high else low
    }

    private inline fun tidy(value: Double, scale: Double, same: (Double) -> Boolean): Double {
        var s = scale
        repeat(3) {
            val rounded = floor(value * s + 0.5) / s
            if (rounded > 0 && same(rounded)) return rounded
            s *= 10
        }
        return value
    }
}
