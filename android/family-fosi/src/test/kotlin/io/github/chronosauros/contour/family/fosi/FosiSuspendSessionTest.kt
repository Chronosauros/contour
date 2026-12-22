package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.device.*
import kotlin.test.*

class FosiSuspendSessionTest {
    private val device = ds3()
    private val link = FosiTestLink()
    private val session = FosiSuspendSession(device, link)

    @Test fun descriptorMustProveBothKindsForReportOne() = runSync {
        for (missing in listOf(ReportKind.OUTPUT, ReportKind.FEATURE)) {
            for (size in listOf(null, 62, 64)) {
                link.capabilities = LinkCapabilities(false, false, mapOf(1 to 63)) { id, kind ->
                    if (id == 1 && kind == missing) size else 63
                }
                assertFailsWith<IllegalArgumentException> { session.read() }
            }
        }
        link.capabilities = LinkCapabilities(false, false, mapOf(1 to 63))
        assertFailsWith<IllegalArgumentException> { session.writeSwitch(true, true) }
        assertTrue(link.commands.isEmpty())
    }

    @Test fun pickerDiscardsStaleActiveReply() = runSync {
        link.stale = 9
        link.active = 2
        val read = session.readPicker()
        assertEquals(listOf(0xa6, 0x91, 0x9e, 0x8b, 0x8b), link.commands.take(5))
        assertEquals(12, link.commands.count { it == 0x8b })
        assertEquals(2, read.slot)
        assertEquals(8, read.bands.size)
        assertTrue(link.commands.none { it in FosiCodec.MUTATING })
    }

    @Test fun noFactoryContentWriteOrImplicitHold() = runSync {
        for (slot in 0..6) {
            assertFailsWith<IllegalArgumentException> { session.write(slot, emptyList(), 0.0, true) }
            assertFailsWith<IllegalArgumentException> { session.rename(slot, "test", true) }
        }
        assertFailsWith<IllegalArgumentException> { session.write(7, emptyList(), 0.0, false) }
        assertTrue(link.commands.isEmpty())
    }

    @Test fun readRetriesButMissingWriteAckOnlyTriggersReadback() = runSync {
        link.timeouts = 2
        link.silentWrite = true
        assertTrue(session.writeSwitch(true, true))
        assertEquals(listOf(0x9e, 0x9e, 0x9e, 0x9d, 0x9e), link.commands)
        assertEquals(listOf(40, 40, 50), link.pauses)
    }

    @Test fun sixSilentReadsLeaveOptionalValueUnknown() = runSync {
        link.timeouts = 6
        assertNull(session.readSetting("gain"))
        assertEquals(List(6) { 0xa1 }, link.commands)
        assertEquals(List(5) { 40 }, link.pauses)
    }

    @Test fun exclusiveSwitchNeedsConsentAndChecksBothRows() = runSync {
        link.up = 1
        assertFailsWith<FosiWriteRefused> { session.enableExclusive("eq-switch", false, true) }
        assertTrue(link.commands.none { it in FosiCodec.MUTATING })
        assertTrue(session.enableExclusive("eq-switch", true, true))
        assertEquals(listOf(0x80, 0x9d, 0x81, 0x9e), link.commands.takeLast(4))
        assertTrue(session.enableExclusive("upsampling", true, true))
        assertEquals(listOf(0x9d, 0x80, 0x9e, 0x81), link.commands.takeLast(4))
    }

    @Test fun detachDuringUsbModeOrGameNeverRepeatsOutput() = runSync {
        for (mode in 0..1) {
            val port = FosiTestLink(mode)
            port.onLeave = { throw LinkClosedException("Detached") }
            FosiSuspendSession(if (mode == 0) device else device.alternateBank(), port)
                .sendSettingThenLeave(if (mode == 0) "usb-mode" else "game", 1, true)
            assertEquals(if (mode == 0) listOf(0x9c, 0x9b) else listOf(0x9c, 0xa5, 0xa4), port.commands)
        }
    }

    @Test fun negativeSelectionStatusIsNotOverruledByMatchingSlot() = runSync {
        link.selectStatus = 1
        assertFailsWith<LinkClosedException> { session.selectAndRead(8, true) }
        assertEquals(1, link.commands.count { it == 0x92 })
    }

    @Test fun changedRateInvalidatesRateDependentBands() = runSync {
        for (type in listOf(FilterType.LOW_SHELF, FilterType.HIGH_SHELF, FilterType.BAND_PASS, FilterType.BAND_STOP)) {
            link.rate = 48000
            link.onBand = { link.rate = 96000 }
            val result = session.write(7, listOf(Band("b", type, 1000.0, -3.0, 0.71)), -2.0, true)
            assertFalse(result.verified)
            assertContains(requireNotNull(result.reason), "sample-format")
        }
    }
}
