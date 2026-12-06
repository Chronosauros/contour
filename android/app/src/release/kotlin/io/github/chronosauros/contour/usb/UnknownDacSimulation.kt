package io.github.chronosauros.contour.usb

import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownTest

/** The release, beta and cn builds simulate no USB device: this stub is all they have of `--es simulate keyx|keyx-fail|keyx-silent|newchip|plain` (the perf and debug builds compile the real object from src/perf). */
object UnknownDacSimulation {
    fun open(name: String): List<UnknownDac>? = null

    fun realAsUnknown(name: String): Boolean = false

    /** Nothing: the real-hardware review hook (`unknown-real`) does not exist outside the perf build. */
    fun applyRealHardware(on: Boolean) {}

    fun probe(dac: UnknownDac): UnknownProbe.Outcome? = null

    fun test(consent: UnknownTest.Consent, dac: UnknownDac, onStep: (UnknownTest.Step) -> Unit): UnknownTest.Outcome? = null

}
