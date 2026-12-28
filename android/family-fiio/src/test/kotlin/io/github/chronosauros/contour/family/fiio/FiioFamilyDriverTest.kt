package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*
import kotlinx.serialization.json.*
import kotlin.math.sqrt
import kotlin.test.*

internal fun record(id: String) = RecordV2Loader.load(
    requireNotNull(FiioFamilyDriverTest::class.java.getResource("/$id.json")).readText())
internal fun bound(id: String) = FiioFamilyDriver.bind(record(id))

class FiioFamilyDriverTest {
    private val devices = listOf("fiio-ka15", "fiio-k13-r2r", "snowsky-melody", "snowsky-tiny-a",
        "fiio-ja11", "snowsky-retro-nano", "fiio-jiezi", "fiio-air-link").associateWith(::bound)
    private fun FiioBoundDevice.classify(frame: FiioFrame) = FiioFamilyDriver.classifyFrame(this,
        WireFrame(TransportKind.USB_HID, frame.reportId, frame.payload()))
    private fun FiioBoundDevice.raw(read: Boolean, cmd: Int, vararg data: Int): FrameClass {
        val head = if (read) listOf(187, 11) else listOf(170, 10)
        val bytes = head + listOf(0, 3, cmd, data.size) + data.toList()
        return classify(FiioFrame(config.reportId, bytes + listOf(crc8Maxim(bytes), 238), FiioEffect.READ_ONLY))
    }

    @Test fun addedTinyAllowsReadingAllTypesButBlocksForeignWritesAtTheFrameBoundary() {
        val r = record("snowsky-tiny-a")
        val t = r.transports.single()
        val types = setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF)
        val d = FiioFamilyDriver.bind(r.copy(id = "user-added:tiny", stage = Stage.REPORT, tested = TestedEvidence(),
            settings = emptyList(), transports = listOf(t.copy(stage = Stage.REPORT, altIds = emptyList(),
                usb = t.usb!!.copy(productName = r.name, matchByName = true))),
            slots = r.slots.copy(namesMode = NamesMode.NONE),
            peq = r.peq.copy(stored = r.peq.stored.copy(types = r.peq.stored.types.copy(value = types)))))
        assertTrue(d.requiresTesterWatch)
        assertFalse(FiioReset.inApp(d.config) || d.config.userSlotNames)
        assertEquals(0, d.config.nameLength)
        assertEquals((0..6).toSet(), d.config.typeCodes.values.toSet())
        for (type in 0..6) {
            val frame = FiioCodec(d.config).rawBandWrite(0, 0, 1000, 100, type)
            assertEquals(if (type <= 2) WRITE_PERSISTENT else FORBIDDEN, d.classify(frame))
        }
    }

    @Test fun eightDistinctIdentities() {
        for ((key, d) in devices) {
            assertEquals(key, d.record.id)
            assertEquals(AbMode.NONE, d.record.ab.mode)
            assertEquals(0x19, d.config.saveCommand)
            assertTrue(d.config.qReadbackSlack)
            assertEquals(key == "snowsky-retro-nano", d.bt != null)
            assertEquals(key in setOf("fiio-air-link", "fiio-ka15"), d.config.needsAudioStream)
            assertEquals(if (key == "fiio-ja11") 2 else 7, d.config.reportId)
            assertEquals(if (key == "fiio-ja11") 5 else 10, d.config.maxFilters)
            assertFailsWith<IllegalArgumentException> { d.forUsb(d.usbId.vid, d.usbId.pid, "foreign") }
        }
        with(devices.getValue("fiio-ka15").config) {
            assertTrue(checksumFrames && consumeWriteEchoes && userSlotNames)
            assertEquals(7, nameLength)
            assertEquals(12.0, preampOffsetDb)
            assertEquals(2000, afterSaveMs)
            assertEquals(sqrt(2.0), shelfQScale)
        }
        with(devices.getValue("fiio-k13-r2r").config) {
            assertEquals(sqrt(2.0), peakQScale)
            assertNull(probeGapMs)
        }
        for (key in listOf("snowsky-melody", "snowsky-tiny-a")) with(devices.getValue(key).config) {
            assertTrue(snowskyExchange && nameBySlotId && preampWholeDb && nameLength == 8)
        }
        assertEquals(8.0, devices.getValue("snowsky-melody").config.shelfQMaxOverride)
        assertEquals(setOf("volume", "balance", "mic"),
            devices.getValue("fiio-jiezi").config.settings.filter { it.writeVerified }.map { it.id }.toSet())
        with(devices.getValue("snowsky-retro-nano").config) {
            assertTrue(bypassPreampAnswersAsCount && FilterType.ALL_PASS in typeCodes && typeCodes.size == 6)
            assertFalse(forBluetooth().preampWholeDb)
            assertEquals(typeCodes.keys - FilterType.ALL_PASS, forBluetooth().typeCodes.keys)
        }
        with(devices.getValue("fiio-air-link").config) {
            assertTrue(replyOnCollectionInputs && writesActiveUserSlot)
            assertEquals(setOf(160, 161, 162), userSlots)
            assertEquals(6, slotConfirmQueries)
        }
        val added = devices.getValue("snowsky-tiny-a").config.addedTiny(1, 2, "FIIO KA15", 10)
        assertFalse(added.userSlotNames || FiioReset.offered(added))
        assertTrue(added.settings.isEmpty() && added.info.isEmpty())
    }

    @Test fun rejectCrossedModelsAndRoutes() {
        val ja = record("fiio-ja11")
        val retro = record("snowsky-retro-nano")
        fun DeviceRecord.change(key: String, value: JsonPrimitive) = copy(driver = JsonObject(driver + (key to value)))
        fun reject(r: DeviceRecord) { assertFailsWith<IllegalArgumentException> { FiioFamilyDriver.bind(r) } }
        reject(ja.copy(family = FamilyId.WALKPLAY))
        reject(ja.copy(name = "Other"))
        reject(ja.copy(timing = ja.timing.copy(returnWithinMs = 0)))
        val usb = ja.transports.single()
        val id = requireNotNull(usb.usb)
        for (bad in listOf(id.copy(vid = 10), id.copy(pid = 3), id.copy(productName = "KA15")))
            reject(ja.copy(transports = listOf(usb.copy(usb = bad))))
        reject(ja.change("saveCommand", JsonPrimitive(33)))
        reject(ja.copy(transports = ja.transports + retro.transports.last()))
        reject(retro.change("snowskyExchange", JsonPrimitive(true)))
        reject(retro.copy(driver = JsonObject(retro.driver - "bluetooth")))
    }

    @Test fun readAndWriteShapesAndNeverSend() {
        for ((key, d) in devices) with(d) {
            val codec = FiioCodec(config)
            val user = config.userSlots.min()
            for (f in codec.activeReadQueries(config.maxFilters)) assertEquals(READ, classify(f))
            assertEquals(FORBIDDEN, classify(codec.querySlot().copy(reportId = 99)))
            assertEquals(FORBIDDEN, classify(codec.queryCount().let { it.copy(bytes = it.bytes.dropLast(1) + 0) }))
            assertEquals(FORBIDDEN, raw(true, 21, config.maxFilters))
            assertEquals(FORBIDDEN, raw(true, 22, 0))
            assertEquals(FORBIDDEN, raw(true, 48, 255))
            assertEquals(WRITE_PERSISTENT, classify(codec.selectBypassSlot()))
            assertEquals(WRITE_PERSISTENT, classify(codec.selectUserSlot(user)))
            assertEquals(WRITE_PERSISTENT, raw(false, 25, user))
            assertEquals(FORBIDDEN, raw(false, 25, requireNotNull(config.bypassSlot)))
            assertEquals(FORBIDDEN, raw(false, 22, 0))
            assertEquals(FORBIDDEN, raw(false, 21, config.maxFilters, 0, 0, 0, 100, 0, 100, 0))
            assertEquals(FORBIDDEN, raw(false, 23, 127, 255))
            assertEquals(FORBIDDEN, raw(false, 24, 255))
            if (config.userSlotNames) {
                assertEquals(READ, classify(codec.queryName(user)))
                assertEquals(WRITE_PERSISTENT, classify(codec.writeName(user, "AB12")))
            }
            assertEquals(if (config.eqSwitch) READ else FORBIDDEN, raw(true, 26))
            assertEquals(if (config.eqSwitch) WRITE_PERSISTENT else FORBIDDEN, raw(false, 26, 1))
            assertEquals(FORBIDDEN, raw(false, 26, 0))
            for (cmd in DacWrite.NEVER_SEND) {
                if (cmd != 26) assertEquals(FORBIDDEN, raw(true, cmd))
                assertEquals(FORBIDDEN, raw(false, cmd))
            }
            assertEquals(if (key in setOf("fiio-ka15", "snowsky-melody")) RESET_FACTORY else FORBIDDEN,
                raw(false, 33, 0))
            assertEquals(FORBIDDEN, raw(false, 33, 1))
            assertEquals(if (key == "fiio-ka15") WRITE_PERSISTENT else FORBIDDEN, raw(false, 32, 1))
            assertEquals(FORBIDDEN, raw(false, 32, 2))
            config.settings.singleOrNull { it.id == "uac" }?.let { row ->
                if (key == "fiio-ka15") assertEquals(WRITE_PERSISTENT, classify(codec.setSetting(row, 1)))
                else assertFailsWith<IllegalArgumentException> { codec.setSetting(row, 1) }
            }
            assertEquals(FORBIDDEN, raw(false, 7, 1, 1))
            assertEquals(FORBIDDEN, raw(false, 3, 5))
            for (cmd in FiioProbe.FIIO_COMMANDS)
                assertEquals(if (config.probeGapMs != null || cmd == 9 || cmd == 11) READ else FORBIDDEN, raw(true, cmd))
        }
    }

    @Test fun airLinkCodecModesCountFromOneOnTheWire() {
        val d = devices.getValue("fiio-air-link")
        val codec = FiioCodec(d.config)
        val ldac = d.config.settings.single { it.id == "ldac-mode" }
        val read = ldac.read as io.github.chronosauros.contour.core.native.SettingRead.FiioGet
        fun decode(byte: Int) = read.decode(byteArrayOf(0, 0, 0, 0, 0, 0, byte.toByte()))
        assertEquals(listOf(null, 0, 1, 2, null), (0..4).map(::decode))
        for (option in ldac.options.indices) {
            val frame = codec.setSetting(ldac, option)
            assertEquals(option + 1, frame.bytes[6])
            assertEquals(WRITE_PERSISTENT, d.classify(frame))
        }
        assertEquals(READ, d.classify(codec.querySetting(read.command)))
    }

    @Test fun allReadOnlyAlternatesDenyEveryMutation() {
        for (key in listOf("snowsky-melody", "fiio-jiezi", "fiio-ja11")) {
            val d = devices.getValue(key)
            val alt = d.usb.altIds.single()
            val pinned = d.forUsb(alt.vid, alt.pid, alt.productName)
            assertTrue(pinned.readOnly)
            assertEquals(READ, pinned.classify(FiioCodec(d.config).querySlot()))
            for (cmd in 0..255) assertEquals(FORBIDDEN, pinned.raw(false, cmd, d.config.userSlots.min()))
            assertEquals(FORBIDDEN, pinned.raw(false, 33, 0))
        }
    }

    @Test fun gaiaRequiresTheBluetoothRouteAndNoReportId() {
        val retro = record("snowsky-retro-nano")
        val readOnly = FiioFamilyDriver.bind(retro.copy(transports = retro.transports.map {
            if (it.kind == TransportKind.BT_RFCOMM) it.copy(readOnly = true) else it
        }))
        fun classify(d: FiioBoundDevice, f: GaiaFrame, id: Int? = null) =
            FiioFamilyDriver.classifyFrame(d, WireFrame(TransportKind.BT_RFCOMM, id, f.encode()))
        for (frame in listOf(GaiaCodec.apiVersionRequest(), GaiaCodec.versionRequest(), GaiaCodec.readPreset(),
            GaiaCodec.readEqSwitch(), GaiaCodec.readBand(2, 9), GaiaCodec.readPreamp(2))) {
            assertEquals(READ, classify(readOnly, frame))
            assertEquals(FORBIDDEN, classify(readOnly, frame, 7))
            for (d in devices.values.filter { it.bt == null }) assertEquals(FORBIDDEN, classify(d, frame))
        }
        assertEquals(FORBIDDEN, classify(readOnly, GaiaCodec.writePreset(160)))
        assertEquals(WRITE_PERSISTENT, readOnly.classify(FiioCodec(readOnly.config).selectUserSlot(160)))
    }

    @Test fun slotNames() {
        assertEquals("ZAZOLCGESLAJAZN", FiioCodec.slotName("Zażółć gęślą jaźń", 20))
        assertEquals("LAAEOKSS", FiioCodec.slotName("ŁâÅệỗKß", 8))
        assertEquals("A1BC", FiioCodec.slotName("a\u0301-1🎵bç"))
        assertTrue(FiioCodec.nameFitsSlot("é Łódź – 22 🎧"))
        for (word in listOf("你好", "Русский", "α", "ع", "한", "𠀀", "א"))
            assertFalse(FiioCodec.nameFitsSlot("Rock $word"))
    }
}
