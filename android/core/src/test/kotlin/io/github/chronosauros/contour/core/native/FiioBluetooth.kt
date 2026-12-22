package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*

typealias FiioBluetooth = io.github.chronosauros.contour.family.fiio.FiioBluetooth

/** The RFCOMM transport has its own stage, independent of USB. */
object RetroNanoBluetooth {
    val enabled: Boolean get() = editorsFor().find("snowsky-retro-nano", "bt-rfcomm") != null
}
