package io.github.chronosauros.contour.ui.tune

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The new FREQ slider and the zoomed graph under one finger, frame by frame. */
class ZoomWindowTest {
    private val slider = 263.0
    private val plot = 325.0 // dp of the graph

    private inner class Hand(hz: Double, var w: ZoomWindow = ZoomWindow.around(octaves(hz)), var at: Double = slider / 2) {
        val drag = ZoomDrag(octaves(hz), slider, 0.0)
        val hz get() = hertz(drag.x)
        val fill get() = w.onSlider(drag.x) * slider
        val node get() = w.onGraph(drag.x) * plot

        fun go(speed: Double, frames: Int, each: () -> Unit = {}) = repeat(frames) {
            at += speed * 8
            drag.move(w, speed * 8, 8, at)
            w = drag.run(w, 8.0)!!
            each()
        }

        fun rest(frames: Int, each: () -> Unit = {}) = repeat(frames) { w = drag.run(w, 8.0)!!; each() }
    }

    /** "przy 12 000 Hz mamy już prawie wypełniony pasek": with its block of 48 dp the old bar was filled to 94 %. */
    @Test fun thereIsRoomForTheHandInTheHighs() {
        fun filled(hz: Double) = ZoomWindow.around(octaves(hz)).onSlider(octaves(hz))
        assertTrue(filled(12_000.0) < 0.66, "${filled(12_000.0)}")
        assertTrue(filled(10_000.0) < 0.6, "${filled(10_000.0)}")
        assertTrue(filled(15_000.0) < 0.83, "${filled(15_000.0)}")
        for (hz in listOf(100.0, 500.0, 1000.0, 5000.0)) assertTrue(filled(hz) in 0.45..0.55, "$hz ${filled(hz)}")
    }

    @Test fun theFingerTheFillAndTheNodeGoTogether() {
        for (hz in listOf(100.0, 1000.0, 5000.0, 12_000.0)) for (speed in listOf(0.06, 0.3, 0.9)) for (way in listOf(1, -1)) {
            val h = Hand(hz)
            h.go(way * speed, 2)
            val fill = h.fill
            val node = h.node
            h.go(way * speed, 5)
            val finger = way * speed * 8 * 5
            assertEquals(finger, h.fill - fill, 0.01, "fill $hz $speed $way")
            assertTrue((h.node - node) / finger in 0.7..0.95, "node $hz $speed $way: ${(h.node - node) / finger}")
        }
    }

    /** "jak dojeżdżam do końca, to nie mogę sobie przewinąć dalej": a finger that stays at an end takes the value on, to the last hertz. */
    @Test fun atAnEndItRunsOnForAsLongAsTheFingerStays() {
        for (way in listOf(1, -1)) {
            val h = Hand(if (way > 0) 300.0 else 12_000.0)
            h.go(way * 0.5, 26)
            val before = h.drag.x
            val fill = h.fill
            h.rest(40)
            assertTrue((h.drag.x - before) * way > 0.1, "$way: ${h.hz}")
            assertEquals(fill, h.fill, 0.5, "the fill stays under the finger")
            h.rest(4000)
            assertEquals(if (way > 0) OCTAVES else 0.0, h.drag.x, 1e-6, "$way")
        }
    }

    /** The finger can be at the edge of the phone while the fill is still in the middle. */
    @Test fun aFingerAtTheEdgeOfTheBarRunsOnToo() {
        val h = Hand(1000.0, at = slider - 50)
        h.go(0.5, 9)
        assertTrue(h.fill < 0.8 * slider && h.drag.runs(h.w))
        val x = h.drag.x
        h.rest(100)
        assertTrue(h.drag.x > x + 0.5)
        h.go(-0.4, 3)
        assertTrue(!h.drag.runs(h.w), "turning back stops it")
    }

    /** One drag gets to 20 Hz and to 20 kHz from anywhere, wherever on the bar it starts, also when the graph comes to the end of the scale long before the fill (22 Hz to the right stopped at 11 490 Hz). */
    @Test fun oneDragGetsToTheEndsOfTheScale() {
        for (hz in listOf(22.0, 60.0, 1000.0, 9000.0, 12_000.0, 19_000.0)) for (way in listOf(1, -1)) for (speed in listOf(0.06, 0.4, 3.0)) for (start in listOf(0.2, 0.5, 0.8)) {
            val h = Hand(hz, at = start * slider)
            var x = h.drag.x
            var node = h.node
            var stood = false
            val check = {
                val stands = if (way > 0) h.w.to >= OCTAVES - 1e-9 else h.w.from <= 1e-9
                // the finger stays: the value goes on at one pace while the graph runs, when it comes to its end and after
                assertTrue((h.drag.x - x) * way in -1e-9..0.03, "value $hz $way $speed $start at ${h.hz}")
                if (stands && stood) assertTrue((h.node - node) * way in -1e-6..4.0, "node at ${h.hz}")
                x = h.drag.x; node = h.node; stood = stands
            }
            fun room() = if (way > 0) slider - h.at else h.at
            h.go(way * speed, (room() / (speed * 8)).toInt())
            h.go(way * room() / 8, 1)
            x = h.drag.x; node = h.node
            h.rest(3500, check)
            assertEquals(if (way > 0) OCTAVES else 0.0, h.drag.x, 1e-6, "$hz $way $speed $start: ${h.hz}")
            assertTrue(!h.drag.runs(h.w), "it stops at the end")
        }
    }

    /** The highs can still be set: a finger that brought the fill to 18 kHz and rests leaves it there. */
    @Test fun aFingerThatRestsNearTheEndOfTheScaleSetsTheValue() {
        for ((hz, way) in listOf(12_000.0 to 1, 45.0 to -1)) {
            val h = Hand(hz)
            while (if (way > 0) h.hz < 18_000 else h.hz > 23) h.go(way * 0.2, 1)
            val x = h.drag.x
            h.rest(500)
            assertEquals(x, h.drag.x, "$hz")
        }
    }

    @Test fun nothingGoesAgainstTheFingerAndNothingJumps() {
        for (hz in listOf(30.0, 300.0, 3000.0, 15_000.0)) for (way in listOf(1, -1)) {
            val h = Hand(hz)
            var x = h.drag.x
            var fill = h.fill
            var from = h.w.from
            val check = {
                assertTrue((h.drag.x - x) * way >= -1e-9, "value at ${h.hz}")
                assertTrue((h.fill - fill) * way >= -0.35, "fill $fill -> ${h.fill} at ${h.hz}")
                assertTrue(abs(h.w.from - from) < 0.08, "window at ${h.hz}")
                x = h.drag.x; fill = h.fill; from = h.w.from
            }
            h.go(way * 0.4, 70, check)
            h.rest(900, check)
        }
    }

    @Test fun aFingerThatRestsInTheMiddleLeavesEverythingStill() {
        val h = Hand(2000.0)
        h.go(0.3, 12)
        val x = h.drag.x
        val w = h.w
        h.rest(500)
        assertEquals(x, h.drag.x); assertEquals(w, h.w)
    }

    /** Not zoomed in: the whole scale, one pace for a calm and a quick finger, and it does not stop at the end of the bar either. */
    @Test fun withoutAZoomAnOctaveIsAlwaysAsLong() {
        for (speed in listOf(0.06, 0.3, 1.0)) {
            val d = ZoomDrag(octaves(6000.0), slider, 0.0)
            val x = d.x
            repeat(5) { d.move(null, -speed * 8, 8, slider / 2) }
            assertEquals(speed * 8 * 5 / 60, x - d.x, 1e-9)
        }
        val d = ZoomDrag(octaves(300.0), slider, 0.0)
        repeat(20) { d.move(null, 4.0, 8, slider - 80 + it * 4); d.run(null, 8.0) }
        repeat(1500) { d.run(null, 8.0) }
        assertEquals(OCTAVES, d.x, 1e-9)
    }

    @Test fun theSliderRunsBothWays() {
        for (w in List(20) { ZoomWindow.around(it * 0.5) }) {
            assertEquals(0.0, w.onSlider(w.from), 1e-9); assertEquals(1.0, w.onSlider(w.to), 1e-9)
            for (p in listOf(0.01, 0.2, 0.5, 0.77, 0.99)) assertEquals(p, w.onSlider(w.at(p)), 1e-6)
            assertTrue(w.from >= 0 && w.to <= OCTAVES + 1e-9)
        }
    }

    @Test fun aSlowFingerHitsRoundNumbers() {
        val h = Hand(12_400.0)
        val seen = HashSet<Double>()
        h.go(-0.015, 3000) { seen += ZoomDrag.round(h.hz) }
        for (hz in listOf(12_300.0, 12_000.0, 11_500.0)) assertTrue(hz in seen, "$hz")
    }
}
