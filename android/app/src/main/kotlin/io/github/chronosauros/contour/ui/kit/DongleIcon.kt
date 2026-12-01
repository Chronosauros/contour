package io.github.chronosauros.contour.ui.kit

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** A USB DAC dongle in line style (a plug and the body behind it), the icon of the NEW DAC card of the Library. Own drawing: nothing for THIRD_PARTY_NOTICES. */
internal val DongleIcon: ImageVector by lazy {
    ImageVector.Builder("Dongle", 24.dp, 24.dp, 24f, 24f).apply {
        path(
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.75f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
        ) {
            // the plug
            moveTo(2.5f, 10.2f); lineTo(6.5f, 10.2f); lineTo(6.5f, 13.8f); lineTo(2.5f, 13.8f); close()
            // the body
            moveTo(9f, 7.5f); lineTo(19f, 7.5f)
            arcTo(2.5f, 2.5f, 0f, false, true, 21.5f, 10f)
            lineTo(21.5f, 14f)
            arcTo(2.5f, 2.5f, 0f, false, true, 19f, 16.5f)
            lineTo(9f, 16.5f)
            arcTo(2.5f, 2.5f, 0f, false, true, 6.5f, 14f)
            lineTo(6.5f, 10f)
            arcTo(2.5f, 2.5f, 0f, false, true, 9f, 7.5f)
            close()
            // the jack
            moveTo(15.2f, 12f); lineTo(18f, 12f)
        }
    }.build()
}
