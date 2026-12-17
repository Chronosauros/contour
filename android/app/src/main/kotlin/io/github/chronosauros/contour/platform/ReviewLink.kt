package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.session.LinkOpener

/** Implemented in review builds only. The physical hosts are stopped before attach. */
internal interface ReviewLink : LinkOpener {
    fun attach(container: ContourAppContainer)
}
