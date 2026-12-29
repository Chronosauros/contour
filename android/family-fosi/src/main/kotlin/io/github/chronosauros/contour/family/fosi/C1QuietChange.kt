package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.Preamp
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.family.fosi.C1Codec.RawBand
import kotlin.math.ceil

/**
 * How far the C1's own volume goes down while Contour leaves a mode and comes back. The unit plays the Pre Gain of the new mode
 * 55-130 ms after `B7` and its bands about 0.4 s later, on the way back too (run 2026-12-28-fosi-audio-c1, `mode-change/`): a
 * mode at -12 dB left for one at 0 dB played 12 dB louder for 111-154 ms, and 24 dB louder once that mode's +12 dB band came in.
 */
internal object C1QuietChange {
    /** Between the volume's answer and `B7`: 12 of 12 changes were quiet with this much. */
    const val AHEAD_MS = 100L
    /** From the confirmed way back until the old Pre Gain and bands play again: they needed 0.5 s after `B7`. */
    const val SETTLE_MS = 600L
    /** The volume moves 1 dB a step from here up. */
    private const val EVEN_FROM = 10

    /**
     * The volume that makes up for the worst rise: the higher Pre Gain and, should the unit stay longer, the peak of the other
     * mode's curve. [found] when that mode plays no louder; 0 where the steps do not reach or a band's curve is unknown. Not
     * quite 0 otherwise, so that a cable pulled in this second leaves a DAC that still plays.
     */
    fun volume(model: C1BoundDevice, found: Int, ownPreamp: Int, otherPreamp: Int, otherBands: List<RawBand>): Int {
        val on = otherBands.filter { it.on }
        val bands = on.mapNotNull { C1Codec.toBand(model, it) }
        val preGain = C1Codec.number(otherPreamp) - C1Codec.number(ownPreamp)
        if (bands.size < on.size || !preGain.isFinite()) return 0
        val steps = ceil(preGain.coerceIn(0.0, 100.0) - 1e-4).toInt() - Preamp.auto(bands, model.record.peq.acoustic.dsp(ShelfForm.Q))
        return if (steps == 0) found else (found - steps).takeIf { it >= EVEN_FROM } ?: 0
    }
}
