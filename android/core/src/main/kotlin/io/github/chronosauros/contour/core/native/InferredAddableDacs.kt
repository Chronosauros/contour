package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.FeatureGates

/**
 * WalkPlay product ids (VID 0x3302) that neither devicePEQ nor FreeDSP-Studio lists, written by hand beside the generated [AddableDacs]: each one's
 * scheme is inferred from its neighbours in walkplay.json, and each unit already passed TEST EQ on its owner's phone. [io.github.chronosauros.contour.core.AddedDacs.templateFor]
 * offers ADD TO CONTOUR for one only while [walkplayInferredEnabled] is true, only after a passed TEST EQ, and only with the band count of its
 * template (8 for SchemeNo11, 10 for SchemeNo16 and SchemeNo18; a SchemeNo18 id takes PEAK only, [io.github.chronosauros.contour.core.AddedDac.offeredTypes]).
 */
internal object InferredAddableDacs {
    /**
     * The inferred ids stay enabled in stable 1.9.8. The UAC 1.0 block protects TEST EQ and subsequent writes.
     * The KEYSION of #83 passed the eight-band test with the same HID descriptor as 0xC200.
     */
    internal val walkplayInferredEnabled: Boolean get() = FeatureGates.isEnabled("walkplay-inferred")

    /** SchemeNo11, driven like the Echo-A (8 bands): the 0x129x block and every catalogued 0xC2xx id are SchemeNo11. */
    val SCHEME_11: Set<Int> = setOf(
        0x129E, // YUANDAO Tears DSP, issue #41 (siblings TEARS DSP-W 0x1295 and DSP-B 0x1296 are SchemeNo11)
        0xC200, // YUANDAO "10th Anniversary Edition", issue #42 (devicePEQ adds 0xC20C to SchemeNo11 on the same argument)
        0xC233, // KEYSION HiFi Turbo S2, issue #83
        0xC20C, // TANCHJIM OLA II DSP, issue #159 (eight bands and the HID descriptor of 0xC200 and 0xC233; devicePEQ routes it to SchemeNo11)
    )

    /** SchemeNo15, eight bands: devicePEQ's capture of this unit (tests/captures/walkplay_schemeno15_tanchjim_stargate_ii.json at f4630d2e) names the scheme and firmware 0.3, as in the report. */
    val SCHEME_15: Set<Int> = setOf(
        0x43D4, // TANCHJIM STARGATE II, issue #113
    )

    /** SchemeNo16, driven like the Protocol Max (10 bands): the neighbours of 0x4317, 0x4316 (EPZ TP16) and 0x4318, and those of 0x4307, 0x4304 to 0x4306, are SchemeNo16. */
    val SCHEME_16: Set<Int> = setOf(
        0x4307, // TANCHJIM SPACE PRO AT, issue #140: the HID descriptor, ten bands and flat EQ of the SPACE PRO 0x4367 (SchemeNo16)
        0x4317, // Audiocular Aura PRO (USB maker "Kart"), issue #51
    )

    /** SchemeNo18, driven like the Protocol Max (10 bands), PEAK only: its neighbours 0x39A0 (Litz, the same model name), 0x39A2 (SONICSAND S1) and 0x39A3 (JILAI ET1) are SchemeNo18. */
    val SCHEME_18: Set<Int> = setOf(
        0x39A4, // Litz "ES9039Q2M+SGM8262*2", WalkPlay firmware 1.6, issue #53 (walkplay.json lists the same model at 0x39A0 under SchemeNo18)
    )
}
