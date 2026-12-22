package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*

internal object KtRecords {
    fun load(id: String): KtBoundDevice {
        val text = requireNotNull(javaClass.getResource("/$id.json")).readText()
        return KtFamilyDriver.bind(RecordV2Loader.load(text, id))
    }
}

class KtFamilyDriverTest {
    private val allegro = KtRecords.load("kiwi-ears-allegro-mini")
    private val jm12 = KtRecords.load("jcally-jm12")

    @Test fun userAddedEnableIsPartOfEqOnlyAndCannotTurnItOff() {
        val added = KtFamilyDriver.bind(jm12.record.copy(id = "user-added:kt", settings = emptyList(),
            transports = jm12.record.transports.map { it.copy(stage = Stage.REPORT) },
            stage = Stage.REPORT, tested = TestedEvidence()), setOf("kt-type8-read"))
        assertTrue(added.added && added.requiresTesterWatch && added.type8ReadEnabled)
        assertTrue(added.digitalGainAsFound && added.eqSwitchLooseVerify)
        assertFalse(added.writable("eq-switch") || added.resetOffered)
        assertNull(added.globalGainUserSteps)
        assertEquals(WRITE_PERSISTENT, classify(frame(0x24, 0x57, 3), added))
        for (reg in listOf(0x24, 0x66, 0x3b)) assertEquals(FORBIDDEN, classify(frame(reg, 0x57, 2), added))
    }

    @Test fun bindRealRecordsAndKeepTheirOwnLimits() {
        val ad1 = KtRecords.load("kiwi-ears-ad1")
        val chu = KtRecords.load("moondrop-chu-ii-dsp")
        val pro = KtRecords.load("kiwi-ears-ad1-pro")
        val devices = listOf(allegro, jm12, ad1, chu, pro)
        assertEquals(listOf("Kiwi Ears-Allegro Mini", "KT02H20 HIFI Audio", "AD1", "Chu2 DSP", "Kiwi Ears AD1 Pro"),
            devices.map { it.productName })
        assertEquals(listOf(40.0, 20.0, 20.0, 10.0, 10.0), devices.map { it.minFrequencyHz })
        assertEquals(listOf(500.0, 500.0, 500.0, 1000.0, 1000.0), devices.map { it.registerFrequency(1000.0) })
        assertEquals(listOf(pro), devices.filter { it.eqSwitchLooseVerify })
        assertEquals(listOf(allegro), devices.filter { it.resetOffered })
        for (device in devices) {
            assertEquals(5, device.bandCount)
            assertTrue(device.reconnectAfterSave)
            for (query in KtCodec.readQueries(device)) assertEquals(READ, classify(query.payload, device))
        }
    }

    @Test fun rejectUnrecognizedLayoutAndWrongIdentityRules() {
        val record = jm12.record
        for ((key, value) in listOf("writeAck" to "4", "saveCommand" to "0x43", "eqEnableRegister" to "0x66",
            "payloadBytes" to "11", "clearCommand" to "0x43", "reportId" to "77")) {
            val driver = JsonObject(record.driver + (key to JsonPrimitive(value)))
            assertFailsWith<IllegalArgumentException>(key) { KtFamilyDriver.bind(record.copy(driver = driver)) }
        }
        val route = record.transports.single()
        assertFailsWith<IllegalArgumentException> {
            KtFamilyDriver.bind(record.copy(transports = listOf(route.copy(usb = jm12.usb.copy(matchByName = false)))))
        }
        assertFailsWith<IllegalArgumentException> { KtFamilyDriver.bind(record.copy(family = FamilyId.FIIO)) }
    }

    private fun classify(bytes: ByteArray, device: KtBoundDevice = jm12, id: Int? = 0x4b, kind: TransportKind = TransportKind.USB_HID) =
        KtFamilyDriver.classifyFrame(device, WireFrame(kind, id, bytes))
    private fun frame(reg: Int, cmd: Int, v: Int = 0) = byteArrayOf(reg.toByte(), 0, 0, 0, cmd.toByte(), 0, v.toByte(), 0, 0, 0)

    @Test fun onlyKnownReportAndRegisterShapesPass() {
        val band = frame(0x26, 0x57)
        for (bytes in listOf(band, frame(0x24, 0x57, 3), frame(0x3b, 0x57, 13), frame(0, 0x53))) {
            assertEquals(WRITE_PERSISTENT, classify(bytes))
        }
        assertEquals(READ, classify(frame(0x66, 0x52)))
        assertEquals(RESET_FACTORY, classify(frame(0, 0x43), allegro))
        assertEquals(FORBIDDEN, classify(frame(0, 0x43)))
        assertEquals(FORBIDDEN, classify(frame(0, 0x43, 1), allegro))
        for (bytes in listOf(frame(0x66, 0x57), frame(1, 0x57), frame(0x26, 0x99), frame(0x34, 0x57),
            frame(0x3b, 0x57, 16), frame(0x24, 0x57, 4), frame(0, 0x53, 1), frame(1, 0x53),
            frame(0x26, 0x52, 1), band.copyOf(9), band.copyOf(11), band.copyOf().apply { this[5] = 1 })) {
            assertEquals(FORBIDDEN, classify(bytes))
        }
        assertEquals(FORBIDDEN, classify(band, id = null))
        assertEquals(FORBIDDEN, classify(band, id = 0x54))
        assertEquals(FORBIDDEN, classify(band, kind = TransportKind.BT_RFCOMM))
        assertFailsWith<IllegalArgumentException> { KtCodec.rawRegisterWrite(0x66, listOf(0, 0, 0, 0)) }
    }
}
