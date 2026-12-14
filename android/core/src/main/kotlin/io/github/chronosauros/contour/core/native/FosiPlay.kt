package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.FilterType
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * What the Fosi Audio DS3 plays for the numbers a band holds, from our own measurements of 11.12.2026 (a unit on firmware 1.6.10, 48 kHz stream, stepped tones against the flat unit) and devicePEQ's, which match:
 *
 *  - A PEAK plays an RBJ peak with Q played = Q held / A, A = 10^(|gain| / 40), at every frequency tried (largest error 0.01-0.17 dB; the plain RBJ peak at the Q held is 1.1-1.7 dB off). Code 2 and code 8 play the same filter.
 *  - The Q held by a shelf does nothing. The unit plays an RBJ shelf with Q 0.7071 whose corner is shifted: tan(pi f_played / fs) = tan(pi f_held / fs) x sqrt(A) for a LOW SHELF and / sqrt(A) for a HIGH SHELF
 *    (fs the rate of the stream, read with 9F; largest error 0.06-0.23 dB at 48 kHz).
 *  - LP, HP and NOTCH use the Q held. ALL_PASS has flat magnitude. BAND_PASS and BAND_STOP use the bandwidth in octaves and ignore Q (12.12.2026, run -33-eq-max).
 *
 * [held] computes the registers for the requested response and [wanted] reads the response back. Both shelf corners and octave widths depend on the stream rate ([rateOr48k]).
 */
object FosiPlay {
    /** A held value this far past a limit, relative to that limit, is within the rounding of a read-back. */
    private const val READ_BACK_TOLERANCE = 1e-3

    /** The rate assumed when the unit did not say which one it is playing (and the one the log says was assumed). */
    const val DEFAULT_RATE_HZ = 48000

    /** The unit's rate as a number the maps can use: the one it reported, else [DEFAULT_RATE_HZ]. */
    fun rateOr48k(reported: Int?): Int = reported?.takeIf { it in 8000..768000 } ?: DEFAULT_RATE_HZ

    /** A = 10^(|gain| / 40): the level factor that turns the Q held by a peak into the Q played, and the square of the factor that moves the corner of a shelf. */
    fun levelFactor(gainDb: Double): Double = 10.0.pow(abs(gainDb) / 40.0)

    /** Only BAND_PASS and BAND_STOP override the record's default bandwidth. */
    data class Held(val freqHz: Double, val q: Double, val bandwidth: Double? = null)

    // Contour guard, not measured firmware limits. Covers Q 0.1–20 throughout 20–20000 Hz at 44.1 kHz and up.
    private val octaveRange = 0.001..7.0

    /** RBJ: sinh(BW / scale) = 1 / (2Q). The digital correction sin(w0) / w0 matters near Nyquist. */
    private fun octaveScale(freqHz: Double, rateHz: Int): Double? {
        if (!(freqHz > 0.0 && freqHz < rateHz / 2.0)) return null
        val w0 = 2.0 * PI * freqHz / rateHz
        return 2.0 * sin(w0) / (ln(2.0) * w0)
    }

    /** The numbers to write for the requested sound, or null for a corner or centre outside the stream's range. */
    fun held(model: FosiCatalog.Model, type: FilterType, freqHz: Double, q: Double, gainDb: Double, rateHz: Int): Held? = when (type) {
        FilterType.PEAK -> Held(freqHz, q * levelFactor(gainDb))
        FilterType.LOW_SHELF -> corner(freqHz, rateHz, 1.0 / sqrt(levelFactor(gainDb)))?.let { Held(it, model.shelfNativeQ) }
        FilterType.HIGH_SHELF -> corner(freqHz, rateHz, sqrt(levelFactor(gainDb)))?.let { Held(it, model.shelfNativeQ) }
        FilterType.BAND_PASS, FilterType.BAND_STOP -> octaveScale(freqHz, rateHz)?.let { Held(freqHz, q, it * asinh(0.5 / q)) }
        else -> Held(freqHz, q)
    }

    /** A slot from another editor can have zero bandwidth. Check the same conversion before offering the slot for import. */
    internal fun octaveIssue(freqHz: Double, rateHz: Int, bandwidth: Double): String? {
        octaveQ(freqHz, rateHz, bandwidth) { return it }
        return null
    }

    private inline fun octaveQ(freqHz: Double, rateHz: Int, bandwidth: Double?, invalid: (String) -> Nothing): Double {
        val scale = octaveScale(freqHz, rateHz)
            ?: invalid("centre $freqHz Hz must be above 0 and below half the sample rate (${rateHz / 2.0} Hz)")
        if (bandwidth == null || !bandwidth.isFinite() || bandwidth <= 0)
            invalid("bandwidth must be finite and above 0 octaves (read $bandwidth)")
        val q = 0.5 / sinh(bandwidth / scale)
        if (!q.isFinite() || q <= 0) invalid("cannot derive Q from $bandwidth octaves at $freqHz Hz")
        return q
    }

    /** What the unit plays for a band that holds [freqHz] and [q] at [gainDb]: the inverse of [held]. A shelf's Q is the one the editor offers. */
    fun wanted(model: FosiCatalog.Model, type: FilterType, freqHz: Double, q: Double, gainDb: Double, rateHz: Int, bandwidth: Double? = null): Held = when (type) {
        FilterType.PEAK -> Held(freqHz, q / levelFactor(gainDb))
        FilterType.LOW_SHELF -> Held(corner(freqHz, rateHz, sqrt(levelFactor(gainDb))) ?: freqHz, model.shelfWantedQ)
        FilterType.HIGH_SHELF -> Held(corner(freqHz, rateHz, 1.0 / sqrt(levelFactor(gainDb))) ?: freqHz, model.shelfWantedQ)
        FilterType.BAND_PASS, FilterType.BAND_STOP -> Held(freqHz, octaveQ(freqHz, rateHz, bandwidth) { throw IllegalArgumentException(it) })
        else -> Held(freqHz, q)
    }

    /** tan(pi f' / fs) = tan(pi f / fs) x [factor]; null when f is not below half the rate (the tangent has no value there). */
    private fun corner(freqHz: Double, rateHz: Int, factor: Double): Double? {
        if (!(freqHz > 0.0 && freqHz < rateHz / 2.0)) return null
        if (factor == 1.0) return freqHz
        return atan(tan(PI * freqHz / rateHz) * factor) * rateHz / PI
    }

    private fun f(x: Double) = "%.1f".format(Locale.ROOT, x)
    private fun f2(x: Double) = "%.2f".format(Locale.ROOT, x)

    /** Check rate-dependent limits once the stream rate is known. [n] is the band's number for the message. */
    fun refusal(model: FosiCatalog.Model, n: Int, type: FilterType, freqHz: Double, q: Double, gainDb: Double, rateHz: Int?): String? =
        refusalReason(model, n, type, freqHz, q, gainDb, rateHz)?.invoke()

    /** Library matching only needs to know whether there is a refusal. */
    internal fun refusalReason(model: FosiCatalog.Model, n: Int, type: FilterType, freqHz: Double, q: Double, gainDb: Double, rateHz: Int?): (() -> String)? {
        val a = levelFactor(gainDb)
        fun gain() = "%+.1f".format(Locale.ROOT, gainDb)
        when (type) {
            FilterType.PEAK -> {
                val h = q * a
                if (h > model.maxQ + model.maxQ * READ_BACK_TOLERANCE) return { "Band $n: a peak of ${gain()} dB is held at Q x ${f2(a)} on the DS3, so Q ${f2(q)} would need Q ${f2(h)} (the unit takes up to ${f(model.maxQ)}): use Q ${f2(floor2(model.maxQ / a))} or less" }
            }
            FilterType.BAND_PASS, FilterType.BAND_STOP -> {
                if (rateHz == null) return null
                val width = held(model, type, freqHz, q, gainDb, rateHz)?.bandwidth
                    ?: return { "Band $n: ${f(freqHz)} Hz is not below half the sample rate (${rateHz / 2} Hz)" }
                if (width !in octaveRange) return { "Band $n: Q ${f2(q)} at ${f(freqHz)} Hz needs a bandwidth outside $octaveRange octaves at $rateHz Hz: lower the frequency or Q" }
            }
            FilterType.LOW_SHELF, FilterType.HIGH_SHELF -> {
                if (rateHz == null) return null
                val h = held(model, type, freqHz, q, gainDb, rateHz)?.freqHz
                    ?: return { "Band $n: ${f(freqHz)} Hz is not below half the sample rate (${rateHz / 2} Hz)" }
                if (h < model.minFrequencyHz - model.minFrequencyHz * READ_BACK_TOLERANCE) return { "Band $n: a low shelf of ${gain()} dB plays its corner ${f2(sqrt(a))} times higher than it is set, so ${f(freqHz)} Hz would be set at ${f(h)} Hz (the unit takes ${f(model.minFrequencyHz)} Hz and up): use ${f(ceil1(wanted(model, type, model.minFrequencyHz, q, gainDb, rateHz).freqHz))} Hz or more" }
                if (h > model.maxFrequencyHz + model.maxFrequencyHz * READ_BACK_TOLERANCE) return { "Band $n: a high shelf of ${gain()} dB plays its corner ${f2(sqrt(a))} times lower than it is set, so ${f(freqHz)} Hz would be set at ${f(h)} Hz (the unit takes up to ${f(model.maxFrequencyHz)} Hz): use ${f(floor1(wanted(model, type, model.maxFrequencyHz, q, gainDb, rateHz).freqHz))} Hz or less" }
            }
            else -> {}
        }
        return null
    }

    private fun floor2(x: Double) = kotlin.math.floor(x * 100 + 1e-9) / 100
    private fun floor1(x: Double) = kotlin.math.floor(x * 10 + 1e-9) / 10
    private fun ceil1(x: Double) = kotlin.math.ceil(x * 10 - 1e-9) / 10
}
