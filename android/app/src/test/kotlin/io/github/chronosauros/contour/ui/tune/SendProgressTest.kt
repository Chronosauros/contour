@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.AppSessionFixture
import io.github.chronosauros.contour.platform.nameDigest
import io.github.chronosauros.contour.session.*
import kotlin.math.abs
import kotlin.test.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*

/** The fill of HOLD TO SEND while a simulated DAC takes its real protocol pauses, in virtual time. */
internal class SendProgressTest : AppSessionFixture() {
    private var latency = 20L

    private fun TestScope.plug(name: String) {
        latency = 20
        beforeRead = { delay(latency) }
        beforeSend = { delay(latency / 4) }
        onPause = { delay(it.toLong()) }
        start(name)
        settle { device.snapshot != null && !device.busy }
        if (device.slotPicker && device.playingSlot == null) {
            device.editor.tapSlot(device.pickerSlots.first { it !in device.caps?.selectablePresets.orEmpty() })
            settle { device.playingSlot != null && !device.busy }
        }
    }

    private fun TestScope.settle(done: () -> Boolean) {
        repeat(20_000) { if (done()) return; advanceTimeBy(1); flush() }
        fail("The simulated DAC never settled")
    }

    private var gain = 0.0
    private fun TestScope.profile(): Profile {
        gain -= 0.5
        return model.create(listOf(Band("peak", FilterType.PEAK, 1000.0, gain, 1.0)), 0.0).also { flush() }
    }

    /** The fill at every millisecond from the shot until the button leaves SAVING. */
    private fun TestScope.fill(p: Profile): List<Float> {
        val seen = mutableListOf<Float>()
        device.sender.send(p)
        while (device.sender.sendingId != null) {
            seen += device.sender.sendProgress
            assertTrue(seen.size < 60_000, "The send never ended")
            advanceTimeBy(1)
            flush()
        }
        return seen
    }

    private fun check(name: String, seen: List<Float>) {
        assertTrue(seen.first() < 0.01f, "$name starts at ${seen.first()}")
        for (i in 1 until seen.size) assertTrue(seen[i] >= seen[i - 1], "$name falls at $i ms")
        val saving = seen.takeWhile { it < 1f }
        for (i in 200 until saving.size)
            assertTrue(saving[i] > saving[i - 200], "$name stands at ${saving[i]} from ${i - 200} to $i ms of ${saving.size}")
    }

    @Test fun aSendFillsWithoutStandingStill() = wiring {
        for (name in listOf("melody", "micro", "ds3", "jm12", "ad1pro", "dusk", "may")) {
            plug(name)
            repeat(2) {
                val p = profile()
                val seen = fill(p)
                assertTrue(device.sender.isOnDac(p), "$name ${device.sender.failure}")
                check(name, seen)
                assertEquals(1f, seen.last(), name)
            }
            app.dispose()
        }
    }

    private fun usual() = device.profiles.sendTime(assertNotNull(device.snapshot))

    @Test fun theSecondSendRunsOnTheTimeOfTheFirst() = wiring {
        for (name in listOf("melody", "micro", "ds3", "k13", "jm12", "dusk")) {
            plug(name)
            assertNull(usual(), name)
            fill(profile())
            val saving = fill(profile()).takeWhile { it < 1f }
            check(name, saving)
            assertTrue(saving.last() in 0.85f..0.95f, "$name ends at ${saving.last()}")
            for (i in saving.indices) {
                val done = i / saving.size.toFloat()
                assertTrue(abs(saving[i] - done) < 0.12f, "$name shows ${saving[i]} at $done")
            }
            app.dispose()
        }
    }

    @Test fun aSlowerSendSlowsDownButNeverFillsBeforeTheDacConfirms() = wiring {
        plug("melody")
        fill(profile())
        latency = 150
        val p = profile()
        val seen = fill(p)
        check("slow melody", seen)
        assertTrue(device.sender.isOnDac(p))
        assertTrue(seen.takeWhile { it < 1f }.last() < 0.98f)
    }

    @Test fun onlyAVerifiedWriteChangesTheUsualTime() = wiring {
        plug("melody")
        val p = profile()
        fill(p)
        val read = assertNotNull(device.snapshot)
        val usual = assertNotNull(usual())
        assertTrue(usual in 2000..3000, "$usual ms")

        fill(p) // the DAC holds this EQ already: nothing is written
        assertEquals(usual, usual())

        onPause = { throw java.io.IOException("cable") }
        val seen = fill(profile())
        assertNotNull(device.sender.failedId)
        assertTrue(seen.max() < 0.98f)
        assertEquals(usual, device.profiles.sendTime(read))
    }

    @Test fun oneSlowSendMovesTheUsualTimeByHalfAtMost() = wiring {
        plug("melody")
        val read = assertNotNull(device.snapshot)
        device.profiles.rememberSendTime(read, 3000)
        device.profiles.rememberSendTime(read, 4000)
        assertEquals(3500, usual())
        device.profiles.rememberSendTime(read, 60_000)
        assertEquals(5250, usual())
    }

    @Test fun waitingForPermissionAfterTheRestartIsNotPartOfTheSend() = wiring {
        plug("jm12")
        fill(profile())
        val usual = assertNotNull(usual())
        noReturn = true
        val p = profile()
        device.sender.send(p)
        settle { device.verifyingSave && device.connected == null && tx > 0 }
        advanceTimeBy(1000) // the write itself, then the DAC is off the bus
        flush()
        val usb = catalog.record("jcally-jm12").transports.single().usb!!
        app.simulate(TransportKind.USB_HID, listOf(AttachedEndpoint(PhysicalEndpointId("asks"), TransportKind.USB_HID,
            false, usb.vid, usb.pid, usb.productName, localUnitKey = nameDigest("review-unit"))))
        flush()
        assertNotNull(device.permission)
        val asked = device.sender.sendProgress
        advanceTimeBy(10_000)
        flush()
        assertEquals(asked, device.sender.sendProgress)
        assertNotNull(link).attach(app)
        settle { device.sender.sendingId == null }
        assertTrue(device.sender.isOnDac(p), "${device.sender.failure}")
        assertTrue(assertNotNull(usual()) < 2 * usual, "$usual ms, then ${usual()} ms")
    }
}
