package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.core.Dsp
import kotlin.math.ln

/** Octaves above 20 Hz. */
internal fun octaves(hz: Double): Double = ln(hz / Dsp.FMIN) / ln(2.0)

internal fun hertz(octaves: Double): Double = Dsp.FMIN * Math.pow(2.0, octaves)

/** The whole scale of the graph, 20 Hz - 20 kHz, in octaves. */
internal val OCTAVES = octaves(Dsp.FMAX)

/**
 * The part of the frequency scale the graph is zoomed in on: [width] octaves from [from]. It takes [SHARE] of the graph and the rest stays in view on both sides, narrower. The new FREQ
 * slider shows just this part over its whole length (owner 28.12.2026: "przy przybliżeniu po prostu jego skala powinna działać tak jak skala na wykresie"). The end of the fill goes one to one
 * with the finger. The slider is 263 dp long on a phone of 412 dp and the part takes 215 of the plot's 325, so the node goes 0.8 of the finger's way.
 */
internal data class ZoomWindow(val from: Double, val width: Double) {
    val to: Double get() = from + width
    private val blend: Double get() = 0.45 * width

    // At an end of the scale the open part goes past it, so the last frequencies are as wide as the ones before them.
    private fun rise(lo: Double) = from - blend / 2 * (1 - smooth((from - lo) / 0.5))
    private fun fall() = to + blend / 2 * (1 - smooth((OCTAVES - to) / 0.5))

    /** How much of the open part lies below a point [y] octaves above one of its edges: the scale widens gradually there, so a curve gets no knee. */
    private fun area(y: Double): Double {
        val t = y / blend + 0.5
        return if (t <= 0) 0.0 else if (t >= 1) y else blend * (t * t * t - t * t * t * t / 2)
    }

    private fun mass(x: Double, lo: Double): Double {
        val squeezed = (1 - SHARE) / (OCTAVES - width)
        return squeezed * x + (SHARE / width - squeezed) * (area(x - rise(lo)) - area(x - fall()))
    }

    /** Where [x] is on the graph, 20 Hz = 0 and 20 kHz = 1; it goes on past the ends. */
    fun onGraph(x: Double, lo: Double = 0.0): Double = mass(0.0, lo).let { (mass(x, lo) - it) / (mass(OCTAVES, lo) - it) }

    /** Where [x] is on the slider, the ends of the window = 0 and 1. Below 0 or above 1 outside of it. */
    fun onSlider(x: Double, lo: Double = 0.0): Double = mass(from, lo).let { (mass(x, lo) - it) / (mass(to, lo) - it) }

    /** The frequency at [p] of the slider. */
    fun at(p: Double, lo: Double = 0.0): Double {
        var a = from
        var b = to
        if (p <= 0) return a
        if (p >= 1) return b
        repeat(48) { ((a + b) / 2).let { m -> if (onSlider(m, lo) < p) a = m else b = m } }
        return (a + b) / 2
    }

    companion object {
        const val SHARE = 0.66

        /** The window kept inside [lo] - 20 kHz. */
        fun inside(from: Double, width: Double, lo: Double = 0.0) = ZoomWindow(from.coerceIn(lo, OCTAVES - width), width)

        /**
         * How much AUTO shows around [x]: three octaves in the bass and the mids, closing to [CLOSEST] in the highs. There 20 kHz is near, and only a closer look leaves the hand room on
         * both sides: at 12 kHz the slider is filled to 56 % ("przy 12 000 Hz mamy już prawie wypełniony pasek i nie mamy miejsca na to, żeby ruszać ręką").
         */
        fun widthAt(x: Double): Double = WIDEST - (WIDEST - CLOSEST) * smooth((x - octaves(1500.0)) / (octaves(9000.0) - octaves(1500.0)))
        const val WIDEST = 3.0
        const val CLOSEST = 1.7

        /** [x] in the middle, [width] octaves around it; near an end of the scale as close to the middle as that allows. */
        fun around(x: Double, width: Double = widthAt(x), lo: Double = 0.0) = inside(x - width / 2, width, lo)
    }
}

/**
 * A drag of the new FREQ slider over a [ZoomWindow]. In the window the end of the fill goes one to one with the finger. When it, or the finger, comes to an end of the slider, the window runs
 * on in that direction for as long as the finger stays there, and the graph with it (owner: "jak dojeżdżam do końca, to nie mogę sobie przewinąć dalej, bo się zatrzymuje"). When the
 * window comes to the end of the scale the fill goes on in it, so one drag gets to 20 Hz and to 20 kHz (owner 29.12.2026: "Popraw pasek FREQ").
 * Lengths in dp from the slider's low end; [slider] is the whole of it, which is also the way of the fill. The window gets narrower towards the highs ([ZoomWindow.widthAt]).
 * While the graph is not zoomed in (no window) the whole scale is on the slider: an octave is [FLAT_OCTAVE] of the finger, at any pace, and the value runs on by itself at an end.
 */
internal class ZoomDrag(var x: Double, private val slider: Double, private val lo: Double) {
    private var speed = -1.0
    private var way = 0
    private var turn = 0.0
    private var gone = 0.0
    private var finger = slider / 2
    private var run = 0.0
    /** It has run on in this direction: at the end of the scale the fill goes on where the window stops. */
    private var carried = false

    val speedDp: Float get() = speed.coerceAtLeast(0.0).toFloat()

    /** The last step pushed past an end of the whole scale. */
    var pastEnd = false
        private set

    /** The finger went [dx] in [dtMs] and is now at [at]. */
    fun move(w: ZoomWindow?, dx: Double, dtMs: Long, at: Double) {
        val now = Math.abs(dx) / dtMs.coerceAtLeast(1L)
        speed = if (speed < 0) now else 0.6 * speed + 0.4 * now
        finger = at
        gone += Math.abs(dx)
        // a turn back counts after 2 dp, a trembling finger does not stop a run
        if (dx * way > 0) turn = 0.0 else turn += dx
        if (Math.abs(turn) >= 2 || way == 0) {
            val to = if (dx > 0) 1 else if (dx < 0) -1 else way
            if (to != way) carried = false
            way = to; turn = 0.0
        }
        if (w == null) {
            val next = x + dx * pace(speed) / FLAT_OCTAVE
            pastEnd = next > OCTAVES || next < lo
            x = next.coerceIn(lo, OCTAVES)
            if (depth(null) == 0.0) stand()
            return
        }
        val d = dx * pace(speed) / slider
        val p = w.onSlider(x, lo)
        val next = if (p in -1e-9..1.0 + 1e-9) w.at((p + d).coerceIn(0.0, 1.0), lo) else x + d * w.width
        pastEnd = p + d > 1 && w.to >= OCTAVES - 1e-9 || p + d < 0 && w.from <= lo + 1e-9
        x = next.coerceIn(lo, OCTAVES)
        if (depth(w) == 0.0) stand()
    }

    private fun stand() { run = 0.0; carried = false }

    /** The window is at the end of the scale the finger goes to. */
    private fun atEnd(w: ZoomWindow) = if (way > 0) w.to >= OCTAVES - 1e-9 else w.from <= lo + 1e-9

    /**
     * The window stands at the end of the scale and nothing ran on before: only a finger at the very end of the slider that has less way left than the fill takes the value on. Any other
     * finger can get there by itself, and one that rests at 18 kHz stays at 18 kHz.
     */
    private fun stuck(w: ZoomWindow): Boolean {
        val p = w.onSlider(x, lo)
        val room = if (way > 0) slider - finger else finger
        return gone >= 12 && room <= EDGE && (if (way > 0) 1 - p else p) * slider > room
    }

    /** How far into the end of the slider the fill or the finger is, 0..1; 0 = the value stands. */
    private fun depth(w: ZoomWindow?): Double {
        if (way == 0) return 0.0
        if (way > 0 && x >= OCTAVES - 1e-9 || way < 0 && x <= lo + 1e-9) return 0.0
        if (w != null && atEnd(w) && !carried && !stuck(w)) return 0.0
        val p = w?.onSlider(x, lo) ?: 0.5
        val fill = if (way > 0) (p - (1 - ZONE)) / ZONE else (ZONE - p) / ZONE
        val touch = if (gone < 12) 0.0 else if (way > 0) (finger - (slider - TOUCH_ZONE)) / TOUCH_ZONE else (TOUCH_ZONE - finger) / TOUCH_ZONE
        return maxOf(fill, touch).coerceIn(0.0, 1.0)
    }

    fun runs(w: ZoomWindow?): Boolean = depth(w) > 0

    /** The window after [dtMs] more of the finger staying where it is; the fill stays where it is too, so the value goes on. At the end of the scale the window stays and the fill goes on. */
    fun run(w: ZoomWindow?, dtMs: Double): ZoomWindow? {
        val d = depth(w)
        if (d == 0.0) return w
        // it gets going within a fifth of a second and goes faster deeper in the end
        val pace = (w?.width ?: ZoomWindow.WIDEST) * (0.25 + 0.65 * d * d) / 1000
        run += (pace - run) * (dtMs / 70).coerceAtMost(1.0)
        val step = way * run * dtMs
        carried = true
        if (w == null || atEnd(w)) {
            x = (x + step).coerceIn(lo, OCTAVES)
            return w
        }
        val p = w.onSlider(x, lo).coerceIn(0.0, 1.0)
        val width = w.width + (ZoomWindow.widthAt(x) - w.width).coerceIn(-0.6 * Math.abs(step), 0.6 * Math.abs(step))
        val next = ZoomWindow.inside(w.from + step, width, lo)
        x = next.at(p, lo).let { if (way > 0) maxOf(it, x) else minOf(it, x) }
        return next
    }

    companion object {
        /** The last part of the slider's length where the window runs on. */
        const val ZONE = 0.12
        private const val TOUCH_ZONE = 32.0
        /** The very end of the slider, in dp. */
        private const val EDGE = 12.0
        private const val FLAT_OCTAVE = 60.0

        /** One to one, a calm drag too. Only a finger that all but stands sets a quarter, for the last few hertz. */
        fun pace(speed: Double): Double = 0.25 + 0.75 * smooth((speed - 0.015) / 0.035)

        /** Whole steps that read well: 10 Hz from 5 kHz, 5 Hz from 1 kHz, else 1 Hz. */
        fun round(hz: Double): Double {
            val step = if (hz >= 5000) 10.0 else if (hz >= 1000) 5.0 else 1.0
            return Math.round(hz / step) * step
        }
    }
}
