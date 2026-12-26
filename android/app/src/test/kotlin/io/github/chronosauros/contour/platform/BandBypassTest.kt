@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.session.*
import kotlin.test.*
import kotlinx.coroutines.test.*

/** Holding a band: the profile keeps every band and its values, the DAC gets the EQ without the bypassed one. */
internal class BandBypassTest : AppSessionFixture() {
    private val eq = listOf(
        Band("a", FilterType.PEAK, 120.0, -3.0, 1.0),
        Band("b", FilterType.PEAK, 1000.0, -2.0, 1.4),
        Band("c", FilterType.PEAK, 6000.0, -4.0, 2.0),
    )

    /** As the screen does it: the toggle comes while the finger is still down. */
    private fun hold(index: Int): Boolean? {
        val p = assertNotNull(model.current)
        model.beginGesture()
        return model.toggleBypass(p.id, index, p.bands[index].id).also { model.endGesture() }
    }

    private fun TestScope.send() {
        device.sender.send(assertNotNull(model.current))
        flush()
        advanceTimeBy(301)
        flush()
        assertIs<VerificationResult.Verified>(device.state.verification, "failure ${device.state.failure}")
        assertTrue(device.sender.isOnDac(assertNotNull(model.current)))
    }

    private fun TestScope.replug() {
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
        assertNull(device.snapshot)
        link!!.attach(app)
        flush()
        assertNotNull(device.snapshot)
    }

    private fun curveGap(a: List<Band>, b: List<Band>): Double {
        val x = Dsp.responseDb(a, DacDsp(ShelfForm.entries.first()))
        val y = Dsp.responseDb(b, DacDsp(ShelfForm.entries.first()))
        return x.indices.maxOf { kotlin.math.abs(x[it] - y[it]) }
    }

    @Test fun holdSwitchesOneBandAndUndoTakesItBack() = wiring {
        start(null)
        val p = model.create(eq, -2.0)
        val bands = p.bands // create gives the bands their own ids
        assertEquals(false, hold(1))
        assertEquals(bands.mapIndexed { i, b -> b.copy(enabled = i != 1) }, model.current?.bands)
        assertTrue(model.canUndo(assertNotNull(model.current)))
        model.undo()
        assertEquals(bands, model.current?.bands)
        model.redo()
        assertEquals(false, model.current?.bands?.get(1)?.enabled)
        assertEquals(true, hold(1))
        assertEquals(bands, model.current?.bands)
        // the page shows another profile by the time A/B has ended, or another band sits at that place
        assertNull(model.toggleBypass("other", 1, bands[1].id))
        assertNull(model.toggleBypass(p.id, 1, bands[0].id))
        assertNull(model.toggleBypass(p.id, 9, bands[1].id))
        assertEquals(bands, model.current?.bands)
    }

    @Test fun bypassedBandStaysOutOfTheDacAndInTheLibrary() = bypassed("micro", listOf(1))

    @Test fun everyBandBypassedStillSends() = bypassed("micro", listOf(0, 1, 2))

    @Test fun bypassedBandOnFiio() = bypassed("ka15", listOf(1))

    @Test fun everyBandBypassedOnFiio() = bypassed("ka15", listOf(0, 1, 2))

    private fun bypassed(dac: String, off: List<Int>) = wiring {
        start(dac)
        val p = model.create(eq, -2.0)
        val bands = p.bands // create gives the bands their own ids
        off.forEach { assertEquals(false, hold(it)) }
        val expected = bands.mapIndexed { i, b -> b.copy(enabled = i !in off) }
        send()
        assertEquals(expected, model.current?.bands)
        val profiles = model.profiles.map { it.id }.toSet()
        replug()
        // what a fresh read finds on the DAC: the curve of the enabled bands only
        val held = assertNotNull(device.snapshot).bands
        val gap = curveGap(held, bands.filterIndexed { i, _ -> i !in off })
        assertTrue(gap < 0.2, "the DAC is $gap dB off the EQ without the bypassed bands: $held")
        assertTrue(curveGap(held, bands) > 1.5, "the DAC still plays a bypassed band: $held")
        assertEquals(profiles, model.profiles.map { it.id }.toSet(), "a second profile after the replug")
        assertEquals(p.id, model.currentId)
        assertTrue(device.sender.isOnDac(assertNotNull(model.current)), "not ON DAC after the replug")
        assertEquals(expected, model.current?.bands)
        advanceTimeBy(5_000)
        flush()
        assertEquals(expected, store.loadProfiles().first { it.id == p.id }.bands)
        off.forEach { assertEquals(true, hold(it)) }
        assertEquals(bands, model.current?.bands)
        assertFalse(device.sender.isOnDac(assertNotNull(model.current)))
    }
}
