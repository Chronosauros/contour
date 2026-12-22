@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.session.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*

/** A FiiO DAC is ready with its first EQ. Known slots open on the tap, and the last tap wins. */
internal class SlotMemoryTest : AppSessionFixture() {
    private val quiet = MutableStateFlow(false)
    private var hold: CompletableDeferred<Unit>? = null
    private fun TestScope.plug() {
        beforeRead = { hold?.await() }
        start("ka15", quiet = quiet)
        advanceTimeBy(5000)
        flush()
    }
    private fun command(frame: ByteArray) = frame[4].toInt() and 255
    private fun TestScope.send(p: Profile) {
        device.sender.send(p)
        advanceTimeBy(8000)
        flush()
    }
    private fun curve(gain: Double) = listOf(Band("b", FilterType.PEAK, 1000.0, gain, 1.0))
    /** Three slots with three profiles, the pill on the first. */
    private fun TestScope.filled(): List<Profile> {
        plug()
        val all = device.pickerSlots.mapIndexed { i, slot ->
            device.editor.tapSlot(slot)
            advanceTimeBy(5000)
            flush()
            assertEquals(slot, device.playingSlot)
            model.create(curve(-1.0 - i), -1.0, name = "SLOT$i").also { send(it) }
        }
        device.editor.tapSlot(device.pickerSlots.first())
        advanceTimeBy(5000)
        flush()
        assertEquals(all[0].id, model.current?.id)
        return all
    }

    @Test fun theEqIsUsableWhileTheSettingsAreStillRead() = wiring {
        val settings = CompletableDeferred<Unit>()
        onRequest = {}
        beforeRead = {}
        var pause = false
        onPause = { if (pause && it == 200) settings.await() }
        pause = true
        start("ka15", quiet = quiet)
        advanceTimeBy(2000)
        flush()
        assertNotNull(device.snapshot)
        assertTrue(device.settings.unread && device.settings.reading)
        assertFalse(device.busy)
        val p = assertNotNull(model.current)
        assertTrue(device.sender.isOnDac(p))
        // The same EQ stays ON DAC when the settings arrive.
        settings.complete(Unit)
        advanceTimeBy(6000)
        device.present()
        assertTrue(device.sender.isOnDac(p))
        flush()
        assertFalse(device.settings.unread)
        assertTrue(device.settings.values.isNotEmpty())
        assertTrue(device.sender.isOnDac(p))
    }

    @Test fun aHoldBetweenTheEqAndTheSettingsReachesTheDac() = wiring {
        val settings = CompletableDeferred<Unit>()
        onPause = { if (it == 200) settings.await() }
        start("ka15", quiet = quiet)
        advanceTimeBy(2000)
        flush()
        assertTrue(device.settings.unread)
        val p = model.create(curve(-4.0), -1.0, name = "HOLD")
        flush()
        device.sender.send(p)
        settings.complete(Unit)
        advanceTimeBy(9000)
        flush()
        assertNull(device.sender.failure)
        assertTrue(device.sender.isOnDac(p))
        assertFalse(device.settings.unread)
    }

    @Test fun aKnownSlotOpensOnTheTapAndTheDacFollows() = wiring {
        val all = filled()
        val slots = device.pickerSlots
        assertTrue(device.holds(slots[1], all[1]))
        assertFalse(device.holds(slots[1], all[2]))
        hold = CompletableDeferred()
        device.editor.tapSlot(slots[1])
        // Nothing has answered yet.
        assertEquals(slots[1], device.chosenSlot)
        assertEquals(slots[0], device.playingSlot)
        assertEquals(all[1].id, model.current?.id)
        assertTrue(device.reading && device.busy && device.canTapSlot)
        assertNull(device.loadingSlot)
        hold!!.complete(Unit)
        advanceTimeBy(5000)
        flush()
        assertEquals(slots[1], device.playingSlot)
        assertNull(device.follower.wanted)
        assertEquals(all[1].id, model.current?.id)
        assertTrue(device.sender.isOnDac(all[1]))
        assertEquals(all.size, model.profiles.count { it.name.startsWith("SLOT") })
    }

    @Test fun tapsDuringASwitchAreNotLost() = wiring {
        val all = filled()
        val slots = device.pickerSlots
        val selected = mutableListOf<Int>()
        onRequest = { if (it[0] == 0xaa.toByte() && command(it) == 22) selected += it[6].toInt() and 255 }
        hold = CompletableDeferred()
        device.editor.tapSlot(slots[1])
        flush()
        device.editor.tapSlot(slots[0])
        device.editor.tapSlot(slots[2])
        assertEquals(slots[2], device.chosenSlot)
        assertEquals(all[2].id, model.current?.id)
        hold!!.complete(Unit)
        advanceTimeBy(9000)
        flush()
        assertEquals(slots[2], device.playingSlot)
        assertEquals(all[2].id, model.current?.id)
        assertEquals(listOf(slots[1], slots[2]), selected)
        assertFalse(device.busy)
    }

    @Test fun anEditMadeWhileTheDacFollowsStays() = wiring {
        val all = filled()
        val slots = device.pickerSlots
        hold = CompletableDeferred()
        device.editor.tapSlot(slots[1])
        val opened = assertNotNull(model.current)
        model.setBand(0, opened.bands.first().copy(gainDb = -9.0))
        hold!!.complete(Unit)
        advanceTimeBy(5000)
        flush()
        assertEquals(slots[1], device.playingSlot)
        assertEquals(all[1].id, model.current?.id)
        assertEquals(-9.0, model.current?.bands?.first()?.gainDb)
        assertFalse(device.sender.isOnDac(assertNotNull(model.current)))
    }

    @Test fun unknownSlotsArriveInSilenceAndTheProfileOnScreenStays() = wiring {
        plug()
        val before = assertNotNull(model.current)
        val slots = device.pickerSlots
        val other = slots.first { it != device.playingSlot }
        assertNull(device.remembered(other))
        val library = model.profiles.size
        quiet.value = true
        advanceTimeBy(30000)
        flush()
        assertTrue(slots.all { it == device.playingSlot || device.remembered(it) != null })
        assertEquals(before.id, model.current?.id)
        assertEquals(library, model.profiles.size)
        assertFalse(device.scanning || device.busy)
        assertNull(device.error)
    }

    @Test fun aCurveNoProfileHoldsOpensOnceFromMemory() = wiring {
        plug()
        quiet.value = true
        advanceTimeBy(30000)
        flush()
        val other = device.pickerSlots.first { slot ->
            slot != device.playingSlot && model.profiles.none { device.holds(slot, it) }
        }
        val library = model.profiles.size
        hold = CompletableDeferred()
        device.editor.tapSlot(other)
        assertEquals(library + 1, model.profiles.size)
        val opened = assertNotNull(model.current)
        hold!!.complete(Unit)
        advanceTimeBy(5000)
        flush()
        assertEquals(opened.id, model.current?.id)
        assertEquals(library + 1, model.profiles.size)
        assertTrue(device.sender.isOnDac(assertNotNull(model.current)))
    }

    @Test fun aSecondTapOpensItsOwnCurveWhileTheDacIsStillOnTheFirst() = wiring {
        plug()
        quiet.value = true
        advanceTimeBy(30000)
        flush()
        val (a, b) = device.pickerSlots.filter { it != device.playingSlot }
        hold = CompletableDeferred()
        device.editor.tapSlot(a)
        flush()
        val first = assertNotNull(model.current)
        // The profile opened a moment ago is new. The DAC has not answered anything yet.
        device.editor.tapSlot(b)
        flush()
        val second = assertNotNull(model.current)
        assertNotEquals(first.id, second.id)
        assertEquals(assertNotNull(device.slotBands(b)).map { it.gainDb }, second.bands.map { it.gainDb })
        assertTrue(device.holds(b, second))
        assertFalse(device.holds(b, first))
        val shown = io.github.chronosauros.contour.ui.tune.tunePlayback(first, device, device.sender)
        assertFalse(shown.highlightSlot || shown.onDac)
        // The slot holds this curve, so the pill is orange. ON DAC waits for the DAC.
        val now = io.github.chronosauros.contour.ui.tune.tunePlayback(second, device, device.sender)
        assertTrue(now.highlightSlot)
        assertFalse(now.onDac)
        hold!!.complete(Unit)
        advanceTimeBy(9000)
        flush()
        assertEquals(b, device.playingSlot)
        assertEquals(second.id, model.current?.id)
        assertTrue(device.sender.isOnDac(second))
    }

    @Test fun theDacWinsOverAnOutdatedMemory() = wiring {
        val all = filled()
        val slots = device.pickerSlots
        val stored = assertNotNull(app.stores.ledger.read("fiio-ka15", "usb-hid"))
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
        // Another app wrote the EQ of the first slot into the second.
        app.stores.ledger.write(stored.copy(fingerprints = stored.fingerprints +
            (slots[1] to stored.fingerprints.getValue(slots[2]).replace("fiio:${slots[2]}:", "fiio:${slots[1]}:"))))
        link!!.attach(app)
        advanceTimeBy(6000)
        flush()
        device.editor.tapSlot(slots[1])
        assertEquals(all[2].id, model.current?.id)
        advanceTimeBy(5000)
        flush()
        assertEquals(all[1].id, model.current?.id)
        assertTrue(device.sender.isOnDac(all[1]))
        assertTrue(device.holds(slots[1], all[1]))
    }
}
