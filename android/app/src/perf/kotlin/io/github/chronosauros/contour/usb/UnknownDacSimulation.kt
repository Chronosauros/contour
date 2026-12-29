package io.github.chronosauros.contour.usb

import android.hardware.usb.UsbConstants
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.usb.sim.SimCayinRu3

/**
 * The simulated unknown USB audio devices of the review builds (perf and debug; release, beta and cn compile a stub of this object that simulates nothing): `--es simulate keyx|keyx-fail|keyx-silent|newchip|plain`
 * shows a USB audio device Contour does not support, with no USB involved, so the NEW DAC / ADD flow can be seen without the hardware (see [UnknownDacs.simulate] and MainActivity).
 *  - `keyx`: the Truthear KEYX of issue #3 (a likely EQ DAC: HID interface 3 with 64-byte interrupt IN and OUT) with the Protocol Micro's report descriptor. It answers the full read ([UnknownRead]: version "0.2",
 *    slot 0 Custom, preamp -3 dB, ten PEAK bands) and takes the write test: the steps run through the REAL engine ([UnknownTest]) and the real allow-lists over [KeyxPort], with a pause long enough to be seen;
 *    the test passes (EQ WORKS);
 *  - `keyx-fail`: the same, but the DAC ignores the test write, so the test EQ does not read back (the original EQ is still restored);
 *  - `keyx-owed`: the same, and an earlier test left its backup, which cannot be put back now (TEST DID NOT FINISH, RESTORE EQ);
 *  - `keyx-silent`: the same descriptor, and the DAC answers nothing (THIS DAC DID NOT ANSWER);
 *  - `newchip`: a likely EQ DAC whose report descriptor is no row of the table, so no frame is sent (CONTOUR DOES NOT KNOW THIS CHIP YET);
 *  - `ru3`: the Cayin RU3 of issue #114 in Custom PEQ ([SimCayinRu3]); `ru3-off`: the same with the EQ off; `ru3-fw`: the same on another firmware;
 *  - `plain`: a plain adapter (audio only and a HID interface with 4-byte input reports, the volume keys), which has only a Consumer-page descriptor and gets no frame at all.
 */
object UnknownDacSimulation {
    private const val ISO = UsbConstants.USB_ENDPOINT_XFER_ISOC
    private const val INT = UsbConstants.USB_ENDPOINT_XFER_INT

    private fun audio(id: Int, alt: Int, sub: Int, vararg eps: UsbEndpointInfo) = UsbInterfaceInfo(id, alt, 1, sub, 0, eps.toList())

    private fun keyx(key: String) = UnknownDac(
        key, 0x3302, 0x4321, "Truthear KEYX", "Truthear Co.", "1.00",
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
        ).map { if (it.cls == 1) it.copy(pro = 0x20) else it },
    )

    /** The simulated list for [name], or null for a name that is not an unknown device (the caller then treats it as a DAC name or `off`). */
    fun open(name: String): List<UnknownDac>? = when (name) {
        "keyx", "keyx-fail", "keyx-silent", "keyx-owed" -> listOf(keyx("simulated:$name"))
        "newchip" -> listOf(
            UnknownDac(
                "simulated:newchip", 0x2D87, 0x0A0A, "Example DAC One", "Example Audio", "1.00",
                listOf(
                    audio(0, 0, 1),
                    audio(1, 0, 2),
                    audio(1, 1, 2, UsbEndpointInfo(0x81, ISO, true, 96)),
                    UsbInterfaceInfo(2, 0, 3, 0, 0, listOf(UsbEndpointInfo(0x84, INT, true, 32), UsbEndpointInfo(0x03, INT, false, 32))),
                ),
            ),
        )
        "ru3", "ru3-off", "ru3-fw" -> listOf(
            UnknownDac(
                "simulated:$name", 0x2D87, 0x003B, "Cayin RU3 (U2)", "Cayin", "1.00",
                listOf(
                    UsbInterfaceInfo(0, 0, 3, 0, 0, listOf(UsbEndpointInfo(0x86, INT, true, 64), UsbEndpointInfo(0x05, INT, false, 64))),
                    audio(1, 0, 1),
                    audio(2, 0, 2),
                    audio(2, 1, 2, UsbEndpointInfo(0x01, ISO, false, 776)),
                ).map { if (it.cls == 1) it.copy(pro = 0x20) else it },
            ),
        )
        // on the shared list of rejected DACs (Hidizs S9Pro Plus, 2FC6:F093, issue 15): its card and sheet show the reason and the issue link instead of ADD and SEND REPORT
        "rejected" -> listOf(
            UnknownDac(
                "simulated:rejected", 0x2FC6, 0xF093, "S9Pro Plus", "Hidizs", "1.00",
                listOf(
                    audio(0, 0, 1),
                    audio(1, 0, 2),
                    audio(1, 1, 2, UsbEndpointInfo(0x01, ISO, false, 200)),
                    UsbInterfaceInfo(3, 0, 3, 0, 0, listOf(UsbEndpointInfo(0x83, INT, true, 64), UsbEndpointInfo(0x04, INT, false, 64))),
                ).map { if (it.cls == 1) it.copy(pro = 0x20) else it },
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

    /** A vendor-page report (0xFF02, report 5, 31 data bytes each way) that no row of the table has: the chip is new. */
    private val NEWCHIP_DESCRIPTOR = bytes("06 02 ff 09 01 a1 01 85 05 15 00 26 ff 00 75 08 95 1f 09 01 81 02 09 02 91 02 c0")

    /**
     * `--es simulate unknown-real`: the real supported DAC that is attached is shown as an unknown device and CHECK runs the real [ChipCheck] on the real unit (no simulated answer).
     * True for that name only.
     */
    fun realAsUnknown(name: String): Boolean = name == "unknown-real"

    /**
     * `unknown-real` on real hardware: the device records are ignored while it is on ([io.github.chronosauros.contour.core.AddedDacs.setReviewRealHardware]), so the SUPPORTED DAC at hand can go the whole way - card, ADD, read,
     * TEST EQ, ADD TO CONTOUR, a working TEST DAC, KEPT or LOST. The stand-ins: the SnowSky Tiny A for the Tiny B, the Echo-A for SchemeNo11, the Protocol Max and the Space II for SchemeNo16, the CHU II DSP
     * (48 kHz) and the AD1 or JM12 (24 kHz) for KT Micro. Off (`--es simulate off`, any other simulate value, or a restart) brings the records back and the added entry is dropped. This is the only caller of the setter, and it is
     * in the perf source set: release, beta and cn compile the stub, which does nothing.
     */
    fun applyRealHardware(on: Boolean) {
        if (on == io.github.chronosauros.contour.core.AddedDacs.recordsIgnored) return
        runCatching { io.github.chronosauros.contour.core.AddedDacs.setReviewRealHardware(on) }.onFailure { UsbLog.line("unknown-real: ${it.message}"); return }
        UsbLog.line("unknown-real: device records " + if (on) "IGNORED (a supported DAC goes the whole way as an unknown one)" else "BACK (added entries of a supported identity are dropped)")
    }

    /** How long the simulated DAC takes before it answers the first frame, and after each write: long enough to see the READING and the TESTING screens. */
    private const val READ_DELAY_MS = 2500L
    private const val STEP_DELAY_MS = 1200L

    /**
     * The simulated KEYX as a Protocol Micro answers the WalkPlay reads: version "0.2", the PEQ read of band 0 (the slot, 0 = Custom), each band by index and the preamp -3 dB; ten PEAK bands at
     * 31 Hz to 16 kHz with Q 0.71 and small gains. It takes the band write (a `01 09` frame changes the band) unless [ignoreWrites]; [silent] answers nothing. Every frame comes through [UnknownRead] or
     * [UnknownTest], so it passes the real allow-lists; a frame the real device would not answer gets no reply.
     */
    private class KeyxPort(private val silent: Boolean, private val ignoreWrites: Boolean) : ProbePort {
        private val freqs = intArrayOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        private val gains = doubleArrayOf(2.0, 1.0, 0.0, -1.5, -1.0, 0.5, 1.5, 2.0, -2.0, 1.0)

        private val bands = Array(10) { i ->
            ByteArray(63).also { r ->
                bytes("80 09 18 00").copyInto(r); r[4] = i.toByte()
                for (k in 0 until 20) r[7 + k] = (i * 7 + k * 3 + 1).toByte()
                val q = (0.71 * 256).toInt(); val g = (gains[i] * 256).toInt() and 0xFFFF
                r[27] = freqs[i].toByte(); r[28] = (freqs[i] shr 8).toByte()
                r[29] = q.toByte(); r[30] = (q shr 8).toByte()
                r[31] = g.toByte(); r[32] = (g shr 8).toByte()
                r[33] = 2 // PEAK
                r[35] = 0 // slot 0, Custom
            }
        }
        private var firstFrame = true

        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            val d = wire.copyOfRange(1, wire.size)
            if (firstFrame && !silent) { firstFrame = false; Thread.sleep(READ_DELAY_MS) }
            if (silent) return null
            if (d[0] == 0x01.toByte()) {
                if (d[1] == 0x09.toByte() && !ignoreWrites) d.copyOfRange(7, 37).copyInto(bands[d[4].toInt()], 7)
                return null
            }
            val reply = when {
                d[0] != 0x80.toByte() -> null
                d[1] == 0x0C.toByte() -> ByteArray(63).also { bytes("80 0c 00 30 2e 32").copyInto(it) }
                d[1] == 0x09.toByte() -> if (d[4] in 0..9) bands[d[4].toInt()].copyOf() else null
                d[1] == 0x03.toByte() -> ByteArray(63).also { bytes("80 03 00 00 fd").copyInto(it) }
                else -> null
            }
            return reply?.takeIf(match)
        }

        override fun pause(ms: Long) { Thread.sleep(STEP_DELAY_MS) }
    }

    /** The RU3 at the pace of a real read and test. */
    private class Ru3Port(private val unit: SimCayinRu3) : ProbePort by unit {
        private var firstFrame = true
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            if (firstFrame) { firstFrame = false; Thread.sleep(READ_DELAY_MS) }
            return unit.exchange(wire, timeoutMs, match)
        }
        override fun pause(ms: Long) { Thread.sleep(STEP_DELAY_MS) }
    }

    /** One simulated device per key, so a test after the read finds the bands the read saw. */
    private val ports = HashMap<String, ProbePort>()

    private fun portOf(dac: UnknownDac): ProbePort = synchronized(ports) {
        if (dac.key.startsWith("simulated:ru3")) ports.getOrPut(dac.key) {
            Ru3Port(SimCayinRu3(mode = if (dac.key == "simulated:ru3-off") 0 else 9, firmware = if (dac.key == "simulated:ru3-fw") "V1.0.4" else "V1.0.3"))
        } else ports.getOrPut(dac.key) { KeyxPort(silent = dac.key == "simulated:keyx-silent", ignoreWrites = dac.key == "simulated:keyx-fail") }
    }


    private fun planOf(dac: UnknownDac): Pair<UnknownProbe.Hid, UnknownProbe.Plan?>? {
        val hid = UnknownProbe.Hid(3, when {
            dac.key.startsWith("simulated:keyx") -> KEYX_DESCRIPTOR
            dac.key == "simulated:newchip" -> NEWCHIP_DESCRIPTOR
            dac.key.startsWith("simulated:ru3") -> SimCayinRu3.DESCRIPTOR
            dac.key == "simulated:plain" -> PLAIN_DESCRIPTOR
            else -> return null
        })
        return hid to UnknownProbe.plan(dac.vid, listOf(hid), false, dac.pid, productName = dac.name, audioProtocols = dac.interfaces.filter { it.cls == 1 }.map { it.pro })
    }

    /** What the chip check finds on the simulated [dac]: its descriptor goes through the real gate, and the full read of the real [UnknownRead] runs on it. Null for a device that is not simulated. */
    fun probe(dac: UnknownDac): UnknownProbe.Outcome? {
        val (hid, plan) = planOf(dac) ?: return null
        synchronized(ports) { ports.remove(dac.key) }
        val read = if (plan != null) UnknownRead.read(plan, portOf(dac)) else null
        return UnknownProbe.Outcome(listOf(hid), plan, read)
    }

    /** The write test on the simulated [dac]
, through the real [UnknownTest] (the steps come with a pause so the screen can be seen). Null for a device that is not simulated or has no row. */
    fun test(consent: UnknownTest.Consent, dac: UnknownDac, onStep: (UnknownTest.Step) -> Unit): UnknownTest.Outcome? {
        val plan = planOf(dac)?.second ?: return null
        val store = object : UnknownTest.BackupStore {
            private val files = HashMap<String, String>()
            override fun save(key: String, json: String) { files[key] = json }
            override fun load(key: String): String? = files[key]
            override fun delete(key: String) { files.remove(key) }
        }
        return UnknownTest.run(consent, plan, portOf(dac), store, dac.name, dac.pid, onStep)
    }
}
