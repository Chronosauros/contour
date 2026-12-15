package io.github.chronosauros.contour.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import io.github.chronosauros.contour.R
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.random.Random

/** Geom 500, the Soundblooms wordmark font (SIL OFL 1.1, THIRD_PARTY_NOTICES.md section 3). */
private val GEOM = FontFamily(Font(R.font.geom_500, FontWeight.Medium))

/** soundblooms.com's easing curves (lib/motion-core/motion-constants.ts): the drift into the tilt, and the bounce of the band back to level (its CSS linear() points). */
private val EASE_DRIFT = CubicBezierEasing(0.45f, 0.05f, 0.55f, 0.95f)
private val BOUNCE_POINTS = floatArrayOf(0f, 0f, 0.16f, 0.45f, 0.32f, 0.83f, 0.52f, 1.05f, 0.66f, 0.985f, 0.80f, 1.018f, 0.90f, 0.997f, 1f, 1f)
private val EASE_BOUNCE = Easing { t ->
    val pts = BOUNCE_POINTS
    var i = 0
    while (i < pts.size - 4 && t > pts[i + 2]) i += 2
    val x0 = pts[i]; val y0 = pts[i + 1]; val x1 = pts[i + 2]; val y1 = pts[i + 3]
    if (x1 == x0) y1 else y0 + (y1 - y0) * ((t - x0) / (x1 - x0)).coerceIn(0f, 1f)
}

/** The word "by" of the lockup (0.8 of the wordmark), in Geom like the wordmark. */
@Composable
internal fun SoundbloomsBy(fontSize: TextUnit, ink: Color, modifier: Modifier = Modifier) {
    Text("by", style = TextStyle(fontFamily = GEOM, fontWeight = FontWeight.Medium, fontSize = fontSize * 0.8f, color = ink), modifier = modifier)
}

/**
 * The Soundblooms wordmark of soundblooms.com: "sound", the face, "blooms" in Geom 500 (skill soundblooms-mark; the face geometry is the old Play beta board's: 0.62 x 1 em
 * with 0.05 em at each side, its bottom on the baseline; band 0.56 x 0.085 em with its bottom 0.6 em up; eyes 0.14 em, 0.15 em apart, their bottom 0.24 em up; flat eyes
 * 0.28 x 0.105 em, 0.22 em wide here; arcs "^ ^"). The face lives like the site's header wordmark (soundblooms.js): calm 9-15 s, the band drifts 10-18 s into a 13-22
 * degree tilt, the eyes go flat 2.3 s before the end, the band bounces back level, a blink, "^ ^" for 2 s, a blink, again. Still when the phone's animations are off.
 * A brand name, so it reads left to right on a right-to-left phone too (a Row there put "blooms" before "sound").
 */
@Composable
internal fun SoundbloomsWordmark(fontSize: TextUnit, ink: Color, modifier: Modifier = Modifier) {
    val style = TextStyle(fontFamily = GEOM, fontWeight = FontWeight.Medium, fontSize = fontSize, color = ink)
    val faceWidth = with(LocalDensity.current) { (fontSize * 0.72f).toDp() } // 0.62 em + 0.05 em at each side
    val faceHeight = with(LocalDensity.current) { fontSize.toDp() }
    val context = LocalContext.current
    val tilt = remember { Animatable(0f) }
    val flat = remember { Animatable(0f) }
    val open = remember { Animatable(1f) }
    val happy = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        // the phone's "Remove animations" (animator scale 0) is the app's reduced motion: the face stays calm
        if (Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f) return@LaunchedEffect
        suspend fun blink() { open.snapTo(0.16f); open.animateTo(1f, tween(550)) }
        while (true) coroutineScope {
            delay(Random.nextLong(9_000, 15_000))
            val driftMs = Random.nextInt(10_000, 18_000)
            val angle = (if (Random.nextBoolean()) -1f else 1f) * Random.nextInt(13, 23).toFloat()
            launch { tilt.animateTo(angle, tween(driftMs, easing = EASE_DRIFT)) }
            delay(driftMs - 2_300L)
            launch { flat.animateTo(1f, tween(350)) } // annoyed
            delay(2_300L + 350 + 560) // the end of the drift, then the eyes push the band
            launch { tilt.animateTo(0f, tween(1_300, easing = EASE_BOUNCE)) }
            delay(490) // blink 1050 ms after the push started (fixAt + 1050)
            flat.snapTo(0f)
            blink()
            happy.animateTo(1f, tween(280))
            delay(2_000 - 280L)
            happy.snapTo(0f)
            blink()
        }
    }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { Row(modifier) {
        Text("sound", style = style, modifier = Modifier.alignByBaseline())
        Canvas(Modifier.size(faceWidth, faceHeight).alignBy { it.measuredHeight }) {
            val em = this.size.height
            val cx = this.size.width / 2
            val bw = em * 0.56f; val bh = em * 0.085f; val by = em - em * 0.6f - bh
            rotate(tilt.value, pivot = Offset(cx, by + bh / 2)) {
                drawRoundRect(ink, Offset(cx - bw / 2, by), Size(bw, bh), CornerRadius(bh / 2))
            }
            val eyeY = em - em * 0.24f - em * 0.07f
            for (side in listOf(-1f, 1f)) {
                val ex = cx + side * em * 0.145f
                val dots = 1f - happy.value
                if (dots > 0.01f) {
                    val w = em * (0.14f + 0.08f * flat.value)
                    val h = em * (0.14f - 0.035f * flat.value) * open.value
                    drawRoundRect(ink.copy(alpha = ink.alpha * dots), Offset(ex - w / 2, eyeY - h / 2), Size(w, h), CornerRadius(minOf(w, h) / 2))
                }
                if (happy.value > 0.01f) {
                    val aw = em * 0.245f; val ah = em * 0.189f
                    val x0 = ex - aw / 2; val y0 = eyeY - ah / 2
                    scale(0.8f + 0.2f * happy.value, pivot = Offset(ex, eyeY)) {
                        val path = Path().apply {
                            moveTo(x0 + aw * 3 / 22, y0 + ah * 13 / 17)
                            quadraticTo(x0 + aw * 11 / 22, y0 + ah * 2.6f / 17, x0 + aw * 19 / 22, y0 + ah * 13 / 17)
                        }
                        drawPath(path, ink.copy(alpha = ink.alpha * happy.value), style = Stroke(width = aw * 4.6f / 22, cap = StrokeCap.Round))
                    }
                }
            }
        }
        Text("blooms", style = style, modifier = Modifier.alignByBaseline())
    } }
}
