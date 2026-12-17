package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*

internal fun loadModel(mini: Boolean): MoondropBoundDevice {
    val id = if (mini) "moondrop-freedsp-mini" else "moondrop-dawn-pro-2"
    return MoondropFamilyDriver.bind(RecordV2Loader.load(requireNotNull(
        MoondropFamilyDriver.javaClass.getResource("/$id.json")).readText(), id))
}

class MoondropFamilyDriverTest {
    private val dawn = loadModel(false)
    private val mini = loadModel(true)
    private val driver = MoondropFamilyDriver

    @Test fun identityAndSeparateEvidence() {
        assertEquals(dawn.record, dawn.forUsb(0x35d8, 0x011d, "DAWN PRO2").record)
        assertFailsWith<IllegalArgumentException> { dawn.forUsb(0x35d8, 0x011d, "DAWN PRO 2") }
        assertEquals(mini.record, mini.forUsb(0x35d8, 0x98d4, null).record)
        assertFailsWith<IllegalArgumentException> { mini.forUsb(0x35d8, 0x011d, "FreeDSP Mini") }
        assertEquals(DspExecution.UNKNOWN, mini.record.peq.acoustic.dspExecution.value)
        assertEquals(ShelfForm.SLOPE, mini.shelfForm)
        assertEquals(48000.0, dawn.record.peq.acoustic.designRateHz?.value)
        val route = dawn.record.transports.single()
        for (bad in listOf(dawn.record.copy(family = FamilyId.FOSI),
            dawn.record.copy(transports = listOf(route.copy(usb = dawn.usb.copy(productName = "DAWN PRO 2")))),
            dawn.record.copy(transports = listOf(route.copy(usb = dawn.usb.copy(pid = 0x98d4)))),
            mini.record.copy(slots = dawn.record.slots), mini.record.copy(peq = mini.record.peq.copy(
                acoustic = mini.record.peq.acoustic.copy(dspExecution = dawn.record.peq.acoustic.dspExecution))),
            mini.record.copy(peq = mini.record.peq.copy(wireEncoding = mini.record.peq.wireEncoding.copy(
                wrapQ30 = dawn.record.peq.wireEncoding.wrapQ30))),
            dawn.record.copy(driver = JsonObject(dawn.record.driver + ("designRateHz" to JsonPrimitive(48000)))))) {
            assertFailsWith<IllegalArgumentException> { driver.bind(bad) }
        }
    }

    private fun classify(d: MoondropBoundDevice, hex: String, id: Int? = 0x4b, kind: TransportKind = TransportKind.USB_HID) =
        driver.classifyFrame(d, WireFrame(kind, id, hex.hexToByteArray()))

    @Test fun disjointReadAndWriteLists() {
        for (d in listOf(dawn, mini)) {
            val blocked = driver.bind(d.record.copy(transports = listOf(d.record.transports.single().copy(readOnly = true))))
            val reads = if (d.freedspMini) listOf("800c0100", "800903000700", "802300")
                else listOf("800f00", "800918000700", "8003", "802300", "800c")
            val specific = if (d.freedspMini) listOf("010400") else listOf("010f0107", "01030234ff")
            for (r in reads) {
                assertEquals(FrameClass.READ, classify(d, r))
                assertEquals(FrameClass.READ, classify(blocked, r))
                assertEquals(FrameClass.FORBIDDEN, classify(d, r, 0x54))
                assertEquals(FrameClass.FORBIDDEN, classify(d, r, null))
                assertEquals(FrameClass.FORBIDDEN, classify(d, r, kind = TransportKind.BT_RFCOMM))
            }
            val frames = (1..5).map { code ->
                MoondropCodec.bandPayload(MoondropCodec.BandWrite(0, 100, 256, 0, code, ByteArray(20)), 7)
            }
            for ((i, frame) in frames.withIndex()) {
                val expected = if (d.freedspMini && i >= 3) FrameClass.FORBIDDEN else FrameClass.WRITE_PERSISTENT
                assertEquals(expected, classify(d, frame.toHexString()))
                assertEquals(FrameClass.FORBIDDEN, classify(blocked, frame.toHexString()))
                for (offset in listOf(2, 4, 35, 36)) {
                    val bad = frame.copyOf().also { it[offset] = 9 }
                    assertEquals(FrameClass.FORBIDDEN, classify(d, bad.toHexString()))
                }
            }
            for (w in specific + listOf("010100", "010a040000ffff", "01230200e2", "0123020000")) {
                assertEquals(FrameClass.WRITE_PERSISTENT, classify(d, w))
                assertEquals(FrameClass.FORBIDDEN, classify(blocked, w))
            }
            for (bad in listOf("", "01", "01050104", "01ff00", "010a040100ffff", "8009", "020100", "017700",
                "800903000800", "01010000", "0123020100")) assertEquals(FrameClass.FORBIDDEN, classify(d, bad))
        }
        for (bad in listOf("800f00", "8003", "800918000000", "800c", "010f0107", "0103020000", "012302ffe1"))
            assertEquals(FrameClass.FORBIDDEN, classify(mini, bad))
        for (bad in listOf("010400", "800903000000", "800c0100", "010f0101"))
            assertEquals(FrameClass.FORBIDDEN, classify(dawn, bad))
    }

    @Test fun dawnWrapAndFallbackAreNotMiniCapabilities() {
        val hs = Band("0", FilterType.HIGH_SHELF, 5000.0, 12.0, 0.7)
        assertFailsWith<Q30Biquad.Q30Overflow> { FreeDspMiniCodec.bandWrite(0, hs) }
        assertTrue(MoondropCodec.planFor(dawn, listOf(hs), null).issues.isEmpty())
        val ls = Band("1", FilterType.LOW_SHELF, 105.0, -12.0, 6.0)
        val plan = MoondropCodec.planFor(dawn, listOf(ls), null)
        assertTrue(plan.issues.isEmpty())
        assertEquals(2172, plan.bands.first().qQ8)
        assertTrue(FreeDspMiniCodec.issues(mini, listOf(ls)).isNotEmpty())
        assertEquals(179, FreeDspMiniCodec.bandWrite(0, ls.copy(q = 0.7)).qQ8)
    }
}
