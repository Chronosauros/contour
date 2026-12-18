package io.github.chronosauros.contour.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.unit.sp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.ResponseThumb
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.ProfileIcons
import io.github.chronosauros.contour.ui.pal
import kotlin.math.roundToInt

/** The name of a row: the row name role a step smaller (17 sp), as in the index of the prototype. */
internal val ROW_NAME = Type.rowName.copy(fontSize = 17.sp)

/** The sliding surface. Read the offset in placement and the lift in drawing. */
@Composable
internal fun LibraryRowFace(
    p: Profile?,
    name: String,
    current: Boolean,
    edited: Boolean,
    dim: Boolean,
    onDac: Boolean,
    onDacNote: String?,
    saved: List<Band>?,
    shelfForm: ShelfForm,
    surface: Color,
    hairline: Boolean,
    fx: RowFx?,
    offset: () -> Float,
) {
    val c = pal
    val liftedColor = c.surface2
    val gridColor = c.grid
    Row(
        Modifier
            .offset { IntOffset(offset().roundToInt(), 0) }
            .fillMaxSize()
            // the row's surface (the dragged card a step lighter) and the hairline under it, across the block's full width (owner 25.11.2026);
            // the hairline slides with the row and fades as the cards part
            .drawBehind {
                drawRect(if (fx == null) surface else lerp(surface, liftedColor, fx.lifted))
                val fade = 1f - (fx?.apart ?: 0f)
                if (hairline && fade > 0f) {
                    val y = size.height - 0.5.dp.toPx()
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx(), alpha = fade)
                }
            }
            .padding(horizontal = if (p == null) Grid.GAP else ROW_PAD)
            .testTag(if (p == null) "empty_slot" else "profile_card"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (p == null) {
            // the empty slot: the grey button of the bottom (48 dp, 8 dp of air) with the + in the accent colour; the row takes the tap
            GreyButton(Modifier.fillMaxSize().padding(vertical = Grid.GAP)) {
                Icon(Icons.Rounded.Add, null, tint = c.accent, modifier = Modifier.size(24.dp))
            }
            return@Row
        }
        val faded = if (dim) 0.8f else 1f
        Box(Modifier.width(ICON_COL).graphicsLayer { alpha = faded }, contentAlignment = Alignment.CenterStart) {
            Icon(
                ProfileIcons.of(p.icon),
                contentDescription = null,
                tint = if (current) c.accent else c.textDim,
                modifier = Modifier.size(24.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    p.name,
                    style = ROW_NAME,
                    color = if (dim) c.textDim else c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).graphicsLayer { alpha = faded },
                )
                // unsaved changes: the working copy differs from the SAVED version (SAVE / RESTORE would change something)
                if (edited) {
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.size(6.dp).background(c.accent, CircleShape).testTag("row_${name}_edited"))
                }
            }
            val sub = p.subtitle
            if (onDac || sub.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                val onDacWord = stringResource(R.string.library_on_dac)
                val line = if (!onDac) null else buildAnnotatedString {
                    // EQ simplified goes right after ON DAC, in its colour, so a long subtitle is what the line cuts
                    withStyle(SpanStyle(color = c.accent)) { append(onDacWord); if (onDacNote != null) append(" · $onDacNote") }
                    if (sub.isNotEmpty()) append(" · $sub")
                }
                if (line != null && onDacNote != null) {
                    // "ON DAC · SIMPLIFIED 10 TO 8 BANDS" is longer than the line on most phones: it steps down to the small text size before it is cut
                    BasicText(line, style = Type.sub.copy(color = c.textDim), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("row_${name}_ondac"),
                        autoSize = TextAutoSize.StepBased(minFontSize = Type.small.fontSize, maxFontSize = Type.sub.fontSize, stepSize = 1.sp))
                } else if (line != null) {
                    Text(line, style = Type.sub, color = c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("row_${name}_ondac"))
                } else {
                    Text(sub, style = Type.sub, color = if (dim) c.textMute else c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        // the curve is the SAVED version; RESTORE / SAVE live only behind the rightward swipe
        Spacer(Modifier.width(10.dp))
        ResponseThumb(saved ?: p.bands, shelfForm, if (dim) c.textMute else c.textDim, Modifier.size(72.dp, 28.dp).graphicsLayer { alpha = faded })
    }
}
