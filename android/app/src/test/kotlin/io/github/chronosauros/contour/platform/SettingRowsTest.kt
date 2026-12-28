package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.native.SettingReading
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.device.LinkTimeoutException
import io.github.chronosauros.contour.device.UnitIdentity
import io.github.chronosauros.contour.model.DacRead
import io.github.chronosauros.contour.platform.usb.UacDescriptor
import kotlinx.coroutines.test.advanceTimeBy
import kotlin.test.*

internal class SettingRowsTest : AppSessionFixture() {
    @Test fun microAppendsOnlyAnsweredTextRowsAndNeverSendsForThem() = wiring {
        start("micro")
        val settings = device.settings
        val read = assertNotNull(device.snapshot)
        val count = tx
        assertEquals(listOf("max-volume", "firmware"), settings.rows.map { it.id })
        assertEquals("0.6", settings.values["firmware"]?.note)
        val ac = byteArrayOf(9, 4, 0, 0, 0, 1, 1, 0, 0)
        for ((protocol, version) in listOf(0 to "UAC 1.0", 0x20 to "UAC 2.0")) {
            ac[7] = protocol.toByte()
            settings.read(read, UacDescriptor.parse(ac)?.version)
            assertEquals(listOf("max-volume", "usb-mode", "firmware"), settings.rows.map { it.id })
            assertEquals(version, settings.values["usb-mode"]?.note)
            for (row in settings.rows.takeLast(2)) {
                assertTrue(row.readOnly && row.noteAsValue && !row.writeEnabled)
                settings.writeSetting(row.id, 0) { assertNull(it) }
            }
        }
        for (invalid in listOf(ac.copyOf(8), ac.copyOf().apply { this[5] = 3 })) {
            settings.read(read, UacDescriptor.parse(invalid)?.version)
            assertFalse(settings.rows.any { it.id == "usb-mode" })
        }
        assertSame(read, device.snapshot)
        assertEquals(count, tx)
    }

    @Test fun descriptorAloneOpensTheSettingsPageAndIsNeverUsedForBluetooth() = wiring {
        start("k13")
        val settings = device.settings
        val read = assertNotNull(device.snapshot)
        settings.read(read, "UAC 2.0")
        assertNotNull(settings.target)
        assertEquals("usb-mode", settings.rows.single().id)
        val bt = app.editors["snowsky-retro-nano", "bt-rfcomm"]
        val state = read.raw.copy(unit = UnitIdentity(bt.recordId, bt.routeId))
        settings.read(DacRead(state, bt, 0), "UAC 2.0")
        assertFalse(settings.rows.any { it.id == "usb-mode" })
        assertTrue(settings.values.isEmpty())
    }

    @Test fun fiioKeepsItsUsbAudioControlAndFormatsTheAnsweredFirmware() = wiring {
        start("ka15")
        val settings = device.settings
        val read = assertNotNull(device.snapshot)
        val control = settings.rows.single { it.id == "uac" }
        val mode = control.options[read.raw.settings.getValue("uac")]
        val other = control.options.single { it != mode }
        val messages = mutableListOf<String>()
        settings.read(read, mode, messages::add)
        assertTrue(messages.isEmpty())
        settings.read(read, other, messages::add)
        assertEquals("USB mode mismatch: DAC $mode, descriptor $other", messages.single())
        assertEquals(control, settings.rows.single { it.id == "uac" || it.id == "usb-mode" })
        assertEquals("firmware", settings.rows.last().id)
        assertEquals("1.1.6", settings.values["firmware"]?.note)

        val silent = read.raw.copy(settings = read.raw.settings - "uac" - "fw", settingNotes = emptyMap())
        settings.read(DacRead(silent, read.target, 0), other)
        val fallback = settings.rows.single { it.id == "uac" || it.id == "usb-mode" }
        assertTrue(fallback.readOnly && !fallback.writeEnabled)
        assertEquals(other, settings.values[fallback.id]?.note)
        assertFalse(settings.rows.any { it.id == "firmware" })
        settings.read(DacRead(silent, read.target, 0), null)
        assertFalse(settings.rows.any { it.id == "uac" || it.id == "usb-mode" })
    }

    @Test fun theHeaderKeepsTheRateAndFirmwareTheFiioDacsAnswer() {
        val changed = mutableSetOf<String>()
        for ((dac, expected) in mapOf("ka15" to listOf("48 kHz", "FW 1.1.6"), "melody" to listOf("48 kHz", "FW 1.1.6"),
                "tinya" to listOf("48 kHz", "FW 1.1.6"), "fiio-ja11" to listOf("48 kHz", "FW 2.20"), "fiio-jiezi" to listOf("48 kHz"))) wiring {
            start(dac)
            val settings = device.settings
            fun header() = assertNotNull(settings.target).info.mapNotNull { i -> settings.values[i.id]?.value?.let(i.format) }
            assertEquals(expected, header(), dac)
            // The header parts are no rows of their own.
            val info = assertNotNull(settings.target).info.map { it.id }
            assertTrue(settings.rows.none { it.id in info }, dac)
            // A verified change keeps them.
            settings.rows.firstOrNull { it.writeEnabled && !it.reconnectsAfterWrite && it.options.size >= 2 }?.let { row ->
                val next = if (settings.values.getValue(row.id).value == 0) 1 else 0
                var outcome: SettingWriteOutcome? = null
                settings.writeSetting(row.id, next, confirmed = true) { outcome = it }
                advanceTimeBy(301)
                flush()
                assertEquals(SettingWriteOutcome.Verified, outcome, "$dac ${row.id}")
                assertEquals(next, settings.values[row.id]?.value, dac)
                assertEquals(expected, header(), dac)
                changed += dac
            }
            // An unanswered part is left out.
            val read = assertNotNull(device.snapshot)
            settings.read(DacRead(read.raw.copy(settings = read.raw.settings - "rate"), read.target, 0))
            assertEquals(expected.drop(1), header(), dac)
        }
        assertTrue(changed.containsAll(listOf("ka15", "melody", "tinya")), "$changed")
    }

    @Test fun ds3UsesItsOwnOptionOrderAndKeepsOneUsbMode() = wiring {
        start("ds3")
        val settings = device.settings
        val messages = mutableListOf<String>()
        settings.read(assertNotNull(device.snapshot), "UAC 1.0", messages::add)
        assertEquals("USB mode mismatch: DAC UAC 2.0, descriptor UAC 1.0", messages.single())
        val row = settings.rows.single { it.id == "usb-mode" }
        assertFalse(row.noteAsValue)
        assertEquals(0, settings.values[row.id]?.value)
        assertEquals("1.6.10", settings.values["firmware"]?.note)
    }

    @Test fun statusRowsKeepTheReplyEvenWhenTheRateIsUnknown() = wiring {
        start("ds3")
        val settings = device.settings
        val colour = settings.rows.single { it.id == "led-colour" }
        val format = settings.rows.single { it.id == "sample-format" }
        assertTrue(colour.readOnly && format.readOnly)
        assertEquals(SettingReading(colour.id, 0xff0000, "STEADY"), settings.values[colour.id])
        assertEquals("#FF0000", colour.valueText?.invoke(settings.values.getValue(colour.id).value!!))
        assertEquals(SettingReading(format.id, 44100, "PCM"), settings.values[format.id])

        onReply = { reply ->
            if (reply[1] == 0x9f.toByte()) {
                reply.fill(0, 2, 6)
                reply[6] = 2
            }
        }
        device.read()
        flush()
        assertEquals(SettingReading(format.id, null, "DSD"), settings.values[format.id])

        onReply = { reply ->
            if (reply[1] == 0x98.toByte() || reply[1] == 0x9f.toByte()) throw LinkTimeoutException("No status")
        }
        device.read()
        flush()
        assertNotNull(settings.values["filter"])
        assertNull(settings.values[colour.id])
        assertNull(settings.values[format.id])
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun losingTheRateDuringSettingReadbackDoesNotStartAnotherRead() = wiring {
        start("ds3")
        device.editor.tapSlot(8)
        flush()
        assertEquals(44100, device.settings.values["sample-format"]?.value)
        var formatReads = 0
        onReply = { reply ->
            if (reply[1] == 0x9f.toByte()) {
                formatReads++
                reply.fill(0, 2, 6)
            }
        }
        var result: SettingWriteOutcome? = null
        device.settings.writeSetting("filter", 1) { result = it }
        advanceTimeBy(301)
        flush()
        assertEquals(SettingWriteOutcome.Verified, result)
        assertEquals(1, formatReads)
        assertEquals(SettingReading("sample-format", null, "PCM"), device.settings.values["sample-format"])
    }
}
