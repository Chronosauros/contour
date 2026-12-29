package io.github.chronosauros.contour.ui.kit

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** The two icons of a DAC's effects on the graph (owner's pick 28.12.2026). Own drawing, filled, tinted by the caller. */
internal object EffectIcons {
    /** Two footprints. */
    val steps by lazy {
        icon("steps",
            "M7.7 2.2c2 0 3.2 2.1 3.2 4.7 0 1.8-.5 3-.8 4.3H5.3C5 9.9 4.3 8.7 4.3 6.8c0-2.6 1.4-4.6 3.4-4.6z" +
                "M5.5 13.1h4.5c0 .4.1.7.1 1.1 0 1.6-.9 2.8-2.2 2.8s-2.3-1.2-2.4-2.8z",
            "M16.3 7c-2 0-3.2 2.1-3.2 4.7 0 1.8.5 3 .8 4.3h4.8c.3-1.3 1-2.5 1-4.4 0-2.6-1.4-4.6-3.4-4.6z" +
                "M18.5 17.9H14c0 .4-.1.7-.1 1.1 0 1.6.9 2.8 2.2 2.8s2.3-1.2 2.4-2.8z",
        )
    }

    /** Levels under a ceiling. */
    val limiter by lazy {
        icon("limiter",
            "M3.7 3.5h16.6a1.2 1.2 0 0 1 0 2.4H3.7a1.2 1.2 0 0 1 0-2.4z",
            "M3.2 15.8a1.3 1.3 0 0 1 2.6 0v3.4a1.3 1.3 0 0 1-2.6 0z",
            "M7.1 8.6h2.6v10.6a1.3 1.3 0 0 1-2.6 0z",
            "M11 13a1.3 1.3 0 0 1 2.6 0v6.2a1.3 1.3 0 0 1-2.6 0z",
            "M14.9 8.6h2.6v10.6a1.3 1.3 0 0 1-2.6 0z",
            "M18.8 16.8a1.3 1.3 0 0 1 2.6 0v2.4a1.3 1.3 0 0 1-2.6 0z",
        )
    }

    private fun icon(name: String, vararg paths: String): ImageVector {
        val b = ImageVector.Builder(name = "effect.$name", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        for (d in paths) b.addPath(pathData = addPathNodes(d), fill = SolidColor(Color.Black))
        return b.build()
    }
}
