package io.github.chronosauros.contour.usb

import io.github.chronosauros.contour.platform.ContourAppContainer
import io.github.chronosauros.contour.platform.ReviewLink
import io.github.chronosauros.contour.session.DeviceCatalog
import java.io.File

internal object DacSimulation {
    fun open(name: String, catalog: DeviceCatalog): ReviewLink? = null
    fun create(request: String, host: ContourAppContainer, root: File): Pair<ContourAppContainer, ReviewLink?>? = null
}
