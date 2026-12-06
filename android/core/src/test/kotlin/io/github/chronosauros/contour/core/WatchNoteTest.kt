package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.WatchNote
import io.github.chronosauros.contour.core.native.withWatchNote
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The TestWatch line of a device report ([WatchNote]) and where it goes in the report (`probe.notes`, the format of the page does not change). */
class WatchNoteTest {
    private val usb = UnknownReport.Usb(0x3302, 0x39C3, "Octave", null, "1.00", "HID", emptyList())
    private val env = UnknownReport.Env("Google Pixel 9 Pro", "16", 36, "1.9.3", "beta")

    private fun notes(o: JsonObject) = o.getValue("probe").jsonObject["notes"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }

    @Test fun `the line says if the first send saved, why not, the unplug and the card`() {
        assertEquals("TestWatch 3302:39C3: first send saved=yes, unplug seen=yes, card=shown", WatchNote.line(0x3302, 0x39C3, WatchNote.Send.Saved, true, WatchNote.Card.SHOWN))
        assertEquals("TestWatch 3302:39C3: first send saved=no (not sent yet), unplug seen=no, card=none", WatchNote.line(0x3302, 0x39C3, WatchNote.Send.None, false, WatchNote.Card.NONE))
        assertEquals("TestWatch 3302:12CA: first send saved=no (unverified), unplug seen=no, card=none", WatchNote.line(0x3302, 0x12CA, WatchNote.Send.Unverified, false, WatchNote.Card.NONE))
        assertEquals("TestWatch 3302:12CA: first send saved=yes, unplug seen=yes, card=closed", WatchNote.line(0x3302, 0x12CA, WatchNote.Send.Saved, true, WatchNote.Card.CLOSED))
    }

    @Test fun `the reason of a refused read-back has no numbers and the line fits the page's 120 characters`() {
        assertEquals("DAC band #: unsupported type", WatchNote.reason("DAC band 3: unsupported type"))
        assertEquals("DAC preamp # dB outside #..# dB", WatchNote.reason("DAC preamp -12.5 dB outside -30..6 dB"))
        val longest = WatchNote.line(0x3302, 0x39C3, WatchNote.Send.Rejected(WatchNote.reason("x".repeat(200))), false, WatchNote.Card.CLOSED)
        assertTrue(longest.length <= 120, "the line is ${longest.length} characters")
        assertTrue(longest.contains("rejected: " + "x".repeat(34) + ")"))
    }

    @Test fun `the report carries the line in its notes, also when the page's 8 notes are full, and the other notes make room`() {
        val line = WatchNote.line(0x3302, 0x39C3, WatchNote.Send.Saved, false, WatchNote.Card.NONE)
        val plain = UnknownReport.payload(usb, env)
        assertFalse(notes(plain).any { it.startsWith(WatchNote.PREFIX) })
        assertTrue(line in notes(UnknownReport.payload(usb, env, watchNote = line)))
        val full = JsonObject(plain + mapOf("probe" to JsonObject(plain.getValue("probe").jsonObject + mapOf("notes" to kotlinx.serialization.json.JsonArray((1..8).map { kotlinx.serialization.json.JsonPrimitive("note $it") })))))
        assertEquals(8, notes(full).size)
        val withLine = notes(withWatchNote(full, line))
        assertEquals(8, withLine.size)
        assertEquals(line, withLine.last())
        assertEquals((1..7).map { "note $it" }, withLine.dropLast(1))
    }

    @Test fun `a newer TestWatch line replaces the older one in a kept report`() {
        val first = withWatchNote(UnknownReport.payload(usb, env), WatchNote.line(0x3302, 0x39C3, WatchNote.Send.None, false, WatchNote.Card.NONE))
        val second = withWatchNote(first, WatchNote.line(0x3302, 0x39C3, WatchNote.Send.Saved, true, WatchNote.Card.CLOSED))
        assertEquals(1, notes(second).count { it.startsWith(WatchNote.PREFIX) })
        assertEquals(notes(first).size, notes(second).size)
        assertTrue(notes(second).last().endsWith("card=closed"))
    }
}
