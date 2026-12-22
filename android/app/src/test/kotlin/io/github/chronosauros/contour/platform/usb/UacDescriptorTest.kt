package io.github.chronosauros.contour.platform.usb

import io.github.chronosauros.contour.core.Decimal
import kotlin.test.*

class UacDescriptorTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun truncatedOrUnknownAudioControlNeverDefaultsToUacOne() {
        assertNull(UacDescriptor.parse(byteArrayOf()))
        assertNull(UacDescriptor.parse(uac2.copyOf(17)))
        assertNull(UacDescriptor.parse(uac2.copyOf(uac2.size - 1)))
        assertNull(UacDescriptor.parse(uac2.copyOf().apply { this[16] = 0x30 }))
        assertNull(UacDescriptor.parse(uac2.copyOf().apply { this[2] = 0xff.toByte() }))
    }

    private val config = bytes(0x09, 0x02, 0, 0, 2, 1, 0, 0x80, 0x32)

    /** The Protocol Micro's shape: UAC 2.0, IT 0x0E (USB streaming, 2 ch) -> FU 0x10 (volume on channels 1 and 2) -> mixer 0x24 -> OT 0x0F (speaker); a mic path next to it. */
    private val uac2 = config + bytes(0x09, 0x04, 0, 0, 0, 1, 1, 0x20, 0) +
        bytes(0x09, 0x24, 0x01, 0x00, 0x02, 0x08, 0x3C, 0, 0) +
        bytes(0x08, 0x24, 0x0A, 0x29, 0x01, 0x07, 0, 0) +
        bytes(0x11, 0x24, 0x02, 0x0E, 0x01, 0x01, 0, 0x29, 0x02, 0x03, 0, 0, 0, 0, 0, 0, 0) +
        bytes(0x12, 0x24, 0x06, 0x10, 0x0E, 0, 0, 0, 0, 0x0C, 0, 0, 0, 0x0C, 0, 0, 0, 0) +
        bytes(0x0C, 0x24, 0x04, 0x24, 0x01, 0x10, 0x02, 0x03, 0, 0, 0, 0) +
        bytes(0x0C, 0x24, 0x03, 0x0F, 0x01, 0x03, 0, 0x24, 0x29, 0, 0, 0) +
        // capture: IT 0x20 (microphone 0x0201) -> FU 0x21 (mute on the master) -> OT 0x22 (USB streaming)
        bytes(0x11, 0x24, 0x02, 0x20, 0x01, 0x02, 0, 0x29, 0x01, 0x04, 0, 0, 0, 0, 0, 0, 0) +
        bytes(0x0E, 0x24, 0x06, 0x21, 0x20, 0x03, 0, 0, 0, 0, 0, 0, 0, 0) +
        bytes(0x0C, 0x24, 0x03, 0x22, 0x01, 0x01, 0, 0x21, 0x29, 0, 0, 0)

    @Test fun `UAC 2_0 descriptors give the interface, bcdADC, the units and the playback path`() {
        val ac = assertNotNull(UacDescriptor.parse(uac2))
        assertEquals(0, ac.interfaceNumber)
        assertTrue(ac.uac2); assertEquals("UAC 2.0", ac.version); assertEquals(0x0200, ac.bcdAdc)
        val fu = ac.featureUnits.single { it.id == 0x10 }
        assertEquals(listOf(1, 2), fu.channels.map { it.index }) // the master has no control
        assertTrue(fu.channels.all { it.volume == 3 && !it.hasMute })
        assertEquals(listOf(0x0E), ac.units.filter { it.kind == UacDescriptor.Kind.INPUT && it.terminalType == UacDescriptor.USB_STREAMING }.map { it.id })
        assertEquals(listOf(listOf(0x0E, 0x10, 0x24, 0x0F)), ac.playbackPaths())
        assertEquals(listOf(0x10), ac.playbackFeatureUnits().map { it.id })
        assertTrue(ac.featureUnits.single { it.id == 0x21 }.channels.single().hasMute)
    }

    @Test fun `UAC 1_0 descriptors read mute and volume bits per channel`() {
        val uac1 = config + bytes(0x09, 0x04, 0, 0, 0, 1, 1, 0, 0) +
            bytes(0x09, 0x24, 0x01, 0x00, 0x01, 0x1E, 0, 1, 1) +
            bytes(0x0C, 0x24, 0x02, 0x01, 0x01, 0x01, 0, 0x02, 0x03, 0, 0, 0) +
            bytes(0x0A, 0x24, 0x06, 0x02, 0x01, 0x01, 0x01, 0x03, 0x03, 0) +
            bytes(0x09, 0x24, 0x03, 0x03, 0x01, 0x03, 0, 0x02, 0)
        val ac = assertNotNull(UacDescriptor.parse(uac1))
        assertTrue(!ac.uac2); assertEquals("UAC 1.0", ac.version); assertEquals(0x0100, ac.bcdAdc)
        val fu = ac.featureUnits.single()
        assertEquals(listOf(0, 1, 2), fu.channels.map { it.index })
        assertEquals(listOf(true, true, true), fu.channels.map { it.hasMute })
        assertEquals(listOf(false, true, true), fu.channels.map { it.hasVolume })
        assertEquals(listOf(listOf(1, 2, 3)), ac.playbackPaths())
    }

    @Test fun `no AudioControl interface is null and a second configuration is ignored`() {
        assertEquals(null, UacDescriptor.parse(config + bytes(0x09, 0x04, 0, 0, 0, 3, 0, 0, 0)))
        val twice = uac2 + uac2
        assertEquals(1, assertNotNull(UacDescriptor.parse(twice)).featureUnits.count { it.id == 0x10 })
    }

    @Test fun `volume values are signed 1 over 256 dB and 0x8000 is silence`() {
        assertEquals("-1.00 dB (raw -256)", volumeText(bytes(0x00, 0xFF), 2))
        assertEquals("silence (raw -32768)", volumeText(bytes(0x00, 0x80), 2))
        assertEquals("short reply", volumeText(bytes(0), 1))
        assertEquals("1 sub-range(s): -24.00 dB (raw -6144) .. 0.00 dB (raw 0) step 1.00 dB (raw 256)", volumeRangeText(bytes(0x01, 0x00, 0x00, 0xE8, 0x00, 0x00, 0x00, 0x01), 8))
    }

    /** A volume value: signed 1/256 dB (UAC 1.0 and 2.0 alike); 0x8000 is silence (minus infinity). */
    private fun volumeDb(raw: Int): Double? = raw.toShort().toInt().takeIf { it != Short.MIN_VALUE.toInt() }?.let { it / 256.0 }

    private fun s16(b: ByteArray, at: Int): Int = ((b[at].toInt() and 0xFF) or (b[at + 1].toInt() shl 8)).toShort().toInt()

    /** The text for a volume GET_CUR / GET_MIN / GET_MAX / GET_RES reply of [n] bytes: "-30.00 dB (raw -7680)". */
    private fun volumeText(b: ByteArray, n: Int): String =
        if (n < 2) "short reply" else s16(b, 0).let { v -> "${volumeDb(v)?.let { Decimal.fixed(it, 2) + " dB" } ?: "silence"} (raw $v)" }

    /** The text for a UAC 2.0 volume GET_RANGE reply: wNumSubRanges, then min / max / res per sub-range. */
    private fun volumeRangeText(b: ByteArray, n: Int): String {
        if (n < 2) return "short reply"
        val count = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
        val parts = (0 until count).filter { 2 + it * 6 + 5 < n }.map { k ->
            val o = 2 + k * 6
            "${volumeText(b.copyOfRange(o, o + 2), 2)} .. ${volumeText(b.copyOfRange(o + 2, o + 4), 2)} step ${volumeText(b.copyOfRange(o + 4, o + 6), 2)}"
        }
        return "$count sub-range(s): " + parts.joinToString("; ")
    }
}
