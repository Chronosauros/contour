package io.github.chronosauros.contour.usb

import io.github.chronosauros.contour.core.native.UnknownProbe

/** The release, beta and cn builds simulate no USB device: this stub is all they have of `--es simulate keyx|plain` (the perf and debug builds compile the real object from src/perf). */
object UnknownDacSimulation {
    fun open(name: String): List<UnknownDac>? = null

    fun realAsUnknown(name: String): Boolean = false

    fun probe(dac: UnknownDac): UnknownProbe.Outcome? = null
}
