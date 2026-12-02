package io.github.chronosauros.contour.usb

import android.hardware.usb.UsbConstants
import io.github.chronosauros.contour.core.native.UnknownProbe

/**
 * The simulated unknown USB audio devices of the review builds (perf and debug; release, beta and cn compile a stub of this object that simulates nothing): `--es simulate keyx|plain` shows a
 * USB audio device Contour does not support, with no USB involved, so the NEW DAC / USB AUDIO flow can be seen without the hardware (see [UnknownDacs.simulate] and MainActivity).
 * `keyx` is the Truthear KEYX of issue #3 (a likely EQ DAC: HID interface 3 with 64-byte interrupt IN and OUT); `plain` is a plain adapter (audio only and a HID interface with 4-byte
 * input reports, the volume keys). The chip check ([ChipCheck]) runs on them through the real allow-list ([UnknownProbe.plan]) with no USB: the KEYX has the Protocol Micro's report
 * descriptor and answers the VERSION read with `80 0C 00 30 2E 32` ("0.2"); the plain adapter has only a Consumer-page descriptor, so it gets no frame at all.
 */
object UnknownDacSimulation {
    private const val ISO = UsbConstants.USB_ENDPOINT_XFER_ISOC
    private const val INT = UsbConstants.USB_ENDPOINT_XFER_INT

    private fun audio(id: Int, alt: Int, sub: Int, vararg eps: UsbEndpointInfo) = UsbInterfaceInfo(id, alt, 1, sub, 0, eps.toList())

    /** The simulated list for [name], or null for a name that is not an unknown device (the caller then treats it as a DAC name or `off`). */
    fun open(name: String): List<UnknownDac>? = when (name) {
        "keyx" -> listOf(
            UnknownDac(
                "simulated:keyx", 0x3302, 0x4362, "Truthear KEYX", "Truthear Co.", "1.00",
                listOf(
                    audio(0, 0, 1),
                    audio(1, 0, 2),
                    audio(1, 1, 2, UsbEndpointInfo(0x81, ISO, true, 96)),
                    audio(1, 2, 2, UsbEndpointInfo(0x81, ISO, true, 144)),
                    audio(2, 0, 2),
                    audio(2, 1, 2, UsbEndpointInfo(0x07, ISO, false, 776), UsbEndpointInfo(0x83, ISO, true, 4)),
                    audio(2, 2, 2, UsbEndpointInfo(0x07, ISO, false, 776), UsbEndpointInfo(0x83, ISO, true, 4)),
                    audio(2, 3, 2, UsbEndpointInfo(0x07, ISO, false, 776), UsbEndpointInfo(0x83, ISO, true, 4)),
                    audio(2, 4, 2, UsbEndpointInfo(0x07, ISO, false, 776), UsbEndpointInfo(0x83, ISO, true, 4)),
                    UsbInterfaceInfo(3, 0, 3, 0, 0, listOf(UsbEndpointInfo(0x86, INT, true, 64), UsbEndpointInfo(0x05, INT, false, 64))),
                ),
            ),
        )
        "plain" -> listOf(
            UnknownDac(
                "simulated:plain", 0x2A1B, 0x0C01, "USB-C to 3.5mm Adapter", "Example Audio", "1.00",
                listOf(
                    audio(0, 0, 1),
                    audio(1, 0, 2),
                    audio(1, 1, 2, UsbEndpointInfo(0x01, ISO, false, 200)),
                    UsbInterfaceInfo(2, 0, 3, 0, 0, listOf(UsbEndpointInfo(0x82, INT, true, 4))),
                ),
            ),
        )
        else -> null
    }

    private fun bytes(hex: String) = hex.trim().split(' ').map { it.toInt(16).toByte() }.toByteArray()

    /** The Protocol Micro's report descriptor (research/protocol/report-descriptor.txt): report 0x4B, 63 data bytes each way, on the vendor page 0xFF01. */
    private val KEYX_DESCRIPTOR = bytes(
        "05 0c 09 01 a1 01 85 03 09 e9 09 ea 09 cd 09 cf 15 00 25 01 75 01 95 04 81 02 75 04 95 01 81 03 85 4b 06 01 ff 09 01 15 00 25 03 75 08 95 3f 81 03 " +
            "85 54 09 03 15 00 25 03 75 08 95 3f 81 03 85 4b 09 02 15 00 25 03 75 08 95 3f 91 02 85 54 09 04 15 00 25 03 75 08 95 3f 91 02 c0")

    /** The volume keys of an adapter: one input report on the Consumer page. */
    private val PLAIN_DESCRIPTOR = bytes("05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 06 81 03 c0")

    /**
     * `--es simulate unknown-real`: the real supported DAC that is attached is shown as an unknown device and CHECK runs the real [ChipCheck] on the real unit (no simulated answer).
     * True for that name only.
     */
    fun realAsUnknown(name: String): Boolean = name == "unknown-real"

    /** What the chip check finds on the simulated [dac]: its descriptor goes through the real gate, and a frame that passes it is answered the way the table says. Null for a device that is not simulated. */
    fun probe(dac: UnknownDac): UnknownProbe.Outcome? {
        val hid = UnknownProbe.Hid(3, when (dac.key) { "simulated:keyx" -> KEYX_DESCRIPTOR; "simulated:plain" -> PLAIN_DESCRIPTOR; else -> return null })
        val plan = UnknownProbe.plan(dac.vid, listOf(hid), false)
        val rx = if (plan != null && dac.key == "simulated:keyx") ByteArray(64).also { bytes("4b 80 0c 00 30 2e 32").copyInto(it) }.takeIf { plan.isReply(it) } else null
        return UnknownProbe.Outcome(listOf(hid), plan, rx)
    }
}
