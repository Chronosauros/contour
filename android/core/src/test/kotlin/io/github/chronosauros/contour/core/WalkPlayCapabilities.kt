package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.device.ReleaseChannel

/**
 * TRN Black Pearl (WalkPlay SchemeNo16): its LOW PASS and HIGH PASS. The TRN stores both as sent (written and read back from a PC, 19.10.2026; runs RUN-TRN1..3 of the evidence matrix: LP and HP pass on the
 * PC) and the record holds them in `peq.heldTypes`; like the Micro's ([ProtocolMicro.passFiltersStored]) and the SnowSky Melody's, they are offered behind one flag and [Proven.on]: a review build offers
 * them, a release does not until a phone has taken them.
 */
object ProtocolTrn {
    private val CAPS_PLAIN: DeviceCapabilities = capabilities(false)
    private val CAPS_WITH_PASS: DeviceCapabilities = capabilities(true)

    /** The caps the app plans with now: the record's, plus LOW PASS and HIGH PASS where [passFiltersOn]. */
    val CAPABILITIES: DeviceCapabilities get() = if (passFiltersOn) CAPS_WITH_PASS else CAPS_PLAIN

    /** LOW PASS and HIGH PASS are offered on the TRN: proven ([passFiltersStored]) or a review build ([Proven.on]). */
    val passFiltersOn: Boolean get() = Proven.on(passFiltersStored)

    /**
     * Stored types for LOW PASS and HIGH PASS on the TRN Black Pearl in the app. False until a phone has written them and read them back (PC registers 19.10.2026, LP 8000 and HP 100 measured 15.12.2026): the TRN then
     * offers PEAK and the shelves only, as released.
     */
    val passFiltersStored: Boolean get() = FilterType.LOW_PASS in editorsFor(ReleaseChannel.RELEASE)["trn-black-pearl"].caps.types

    /** The TRN's record caps; with [passFilters] LOW PASS and HIGH PASS are offered too (the tests build both). */
    fun capabilities(passFilters: Boolean): DeviceCapabilities = editorsFor(ReleaseChannel.RELEASE)["trn-black-pearl"].caps.let { base ->
        if (passFilters) base.copy(types = base.types + setOf(FilterType.LOW_PASS, FilterType.HIGH_PASS)) else base
    }
}

/**
 * CrinEar Protocol Max (WalkPlay SchemeNo16). What a unit measured on the Mac (dac-lab runs 2026-11-10-crinear-protocol-max-07 to -14) says about it: the DSP plays the REGISTERS (frequency, gain, Q) at the stream
 * rate and not the coefficient bytes, and a shelf plays Q = register / sqrt(2) (the record's `shelfQScale`, the TRN's convention, in every build). Three things were CANDIDATES behind one flag,
 * [CANDIDATES_VERIFIED], and [Proven]: LOW PASS and HIGH PASS (native codes 4 and 5, the TRN's frames; they played within 0.1 dB, runs 12 and 20), gain up to +-[CANDIDATE_GAIN_DB] dB for peaks and shelves
 * (registers kept, run 08; -12 dB cuts and +9 dB boosts played, runs 16 and 19; devicePEQ's profile stops at +-10) and shelf boosts whose coefficient bytes overflow signed Q30 (sent wrapped to int32 as
 * devicePEQ sends them, [DeviceCapabilities.wrapQ30]; the unit plays the registers, run 16). The flag is true since the phone run of 10.11.2026 (dac-lab run 2026-11-10-crinear-protocol-max-22-phone: a full edge
 * profile with all three, VERIFIED, byte-identical after a replug), so a release offers them and the record states them (`peq.types`, `peq.gainDb`); the record also states wrapQ30. Set false, a release goes back to PEAK
 * and the two shelves at +-10 dB with the refusal of an overflowing shelf. The bench's `--pass-filters`, `--wide-gain` and `--wrap-q30` ([capabilities]) add the candidates one by one on top of that.
 */
object ProtocolMax {
    /** The edge beyond devicePEQ's +-10 dB. */
    const val CANDIDATE_GAIN_DB = 12.0

    /** devicePEQ's gain edge: what a Max offers while the candidates are off. */
    private const val VENDOR_GAIN_DB = 10.0

    private val CAPS_PLAIN: DeviceCapabilities = capabilities(passFilters = false, wideGain = false, wrapQ30 = false)
    private val CAPS_CANDIDATES: DeviceCapabilities = capabilities(passFilters = true, wideGain = true, wrapQ30 = true)

    /** The caps the app plans with now: the record's (LOW PASS, HIGH PASS, +-12 dB) with wrapped Q30 where [candidatesOn]; without it PEAK and the shelves at +-10 dB, no wrap. */
    val CAPABILITIES: DeviceCapabilities get() = if (candidatesOn) CAPS_CANDIDATES else CAPS_PLAIN

    /** LOW PASS, HIGH PASS, +-12 dB and wrapped shelf boosts are offered on the Max: proven ([CANDIDATES_VERIFIED], true) or a review build ([Proven.on]). */
    val candidatesOn: Boolean get() = Proven.on(CANDIDATES_VERIFIED)

    /**
     * THE verification flag of the Max candidates above. True since the phone run of 10.11.2026 (dac-lab run 2026-11-10-crinear-protocol-max-22-phone: the edge profile with LOW PASS, HIGH PASS, +-12 dB
     * peaks and shelves and a wrapped shelf boost written, VERIFIED, and read back byte for byte after an unplug), after the Mac had played them. One line to disable: set this to false.
     */
    const val CANDIDATES_VERIFIED = true

    /** The Max's record caps (which state LOW PASS, HIGH PASS and +-12 dB), narrowed to PEAK, the shelves and +-10 dB unless [passFilters] and [wideGain]; wrapped Q30 overflow when [wrapQ30]. */
    fun capabilities(passFilters: Boolean, wideGain: Boolean, wrapQ30: Boolean = false): DeviceCapabilities = editorsFor(ReleaseChannel.RELEASE)["crinear-protocol-max"].caps.let { base ->
        base.copy(
            types = if (passFilters) base.types + setOf(FilterType.LOW_PASS, FilterType.HIGH_PASS) else base.types - setOf(FilterType.LOW_PASS, FilterType.HIGH_PASS),
            gainMinDb = if (wideGain) -CANDIDATE_GAIN_DB else -VENDOR_GAIN_DB,
            gainMaxDb = if (wideGain) CANDIDATE_GAIN_DB else VENDOR_GAIN_DB,
            wrapQ30 = wrapQ30,
            qShelfFallback = wrapQ30 && base.qShelfFallback,
            qHighShelfFallback = wrapQ30 && base.qHighShelfFallback,
        )
    }
}
