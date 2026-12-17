package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.runTest

class FamiliesRegistryTest {
    private val ka15 = RecordV2Loader.load(requireNotNull(javaClass.getResource("/fiio-ka15.json")).readText())
    private val retro = RecordV2Loader.load(requireNotNull(javaClass.getResource("/snowsky-retro-nano.json")).readText())
    private val kt = RecordV2Loader.load(requireNotNull(javaClass.getResource("/jcally-jm12.json")).readText())
    private val fosi = RecordV2Loader.load(requireNotNull(javaClass.getResource("/fosi-audio-ds3.json")).readText())
    private val dusk = RecordV2Loader.load(requireNotNull(javaClass.getResource("/moondrop-dusk.json")).readText())
    private val micro = RecordV2Loader.load(requireNotNull(javaClass.getResource("/crinear-protocol-micro.json")).readText())
    private val dawn = RecordV2Loader.load(requireNotNull(javaClass.getResource("/moondrop-dawn-pro-2.json")).readText())
    private fun sample(id: FamilyId) = when (id) {
        FamilyId.KTMICRO -> kt
        FamilyId.FOSI -> fosi
        FamilyId.MOONDROP_GEN1 -> dusk
        FamilyId.MOONDROP -> dawn
        FamilyId.WALKPLAY -> micro
        FamilyId.FIIO -> ka15
    }

    @Test fun sixDistinctDriversAndTheirTransports() {
        assertEquals(6, FamilyId.entries.size)
        for (id in FamilyId.entries) {
            val driver = Families[id]
            assertEquals(id, driver.id)
            val usb = setOf(TransportKind.USB_HID)
            assertEquals(if (id == FamilyId.FIIO) usb + TransportKind.BT_RFCOMM else usb, driver.transports)
        }
    }

    @Test fun eachDriverBindsOnlyItsOwnFamily() {
        for (id in FamilyId.entries) {
            for (family in FamilyId.entries) {
                val record = sample(family)
                if (family == id) assertSame(record, Families[id].bind(record).record)
                else assertFailsWith<IllegalArgumentException> { Families[id].bind(record) }
            }
        }
    }

    @Test fun allSixDriversOpenWithoutTrafficIncludingBothRetroNanoRoutes() = runTest {
        val link = object : ReportLink {
            override val capabilities = LinkCapabilities(false, false)
            override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) = error("Unexpected TX")
            override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean) =
                error("Unexpected request")
            override suspend fun getReport(reportId: Int, kind: ReportKind) = error("Unexpected read")
            override suspend fun pause(ms: Int) = error("Unexpected pause")
        }
        for (id in FamilyId.entries) {
            val driver = Families[id]
            val device = driver.bind(sample(id))
            for (kind in driver.transports) {
                assertEquals(FrameClass.FORBIDDEN, driver.classifyFrame(device, WireFrame(kind, 1, byteArrayOf(1))))
            }
            assertNull(driver.probe(link))
            assertNotNull(driver.openSession(device, DeviceLink.UsbHid(link)))
        }
        val bt = DeviceLink.BtRfcomm(object : PacketLink {
            override val maxPacket = 263
            override suspend fun write(bytes: ByteArray) = error("Unexpected Bluetooth TX")
            override suspend fun read(timeoutMs: Int) = error("Unexpected Bluetooth RX")
            override suspend fun pause(ms: Int) = error("Unexpected pause")
        })
        val driver = Families[FamilyId.FIIO]
        val nano = driver.bind(retro)
        assertNotNull(driver.openSession(nano, DeviceLink.UsbHid(link)))
        assertNotNull(driver.openSession(nano, bt))
        assertFailsWith<IllegalArgumentException> { driver.openSession(driver.bind(ka15), bt) }
    }
}
