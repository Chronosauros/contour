package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.FilterType

/**
 * The one place between what a band asks for and what the C1 holds. Nothing has been measured on a C1, so both directions are
 * the identity: a measured law changes these two functions and nothing else. The DS3's laws do not apply.
 */
internal object C1Play {
    data class Words(val freqHz: Double, val q: Double, val gainDb: Double)

    /** The registers to write for a band that should sound like this. */
    fun held(type: FilterType, freqHz: Double, q: Double, gainDb: Double) = Words(freqHz, q, gainDb)

    /** How a band with these registers sounds. */
    fun heard(type: FilterType, freqHz: Double, q: Double, gainDb: Double) = Words(freqHz, q, gainDb)
}
