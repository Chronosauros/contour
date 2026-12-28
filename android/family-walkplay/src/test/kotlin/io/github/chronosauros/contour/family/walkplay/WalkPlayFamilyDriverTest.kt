package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire
import kotlin.test.*

internal val records = listOf("crinear-protocol-micro", "moondrop-echo-a", "crinear-protocol-max", "trn-black-pearl",
    "tanchjim-space-ii", "epz-tp65", "aful-ember-01", "hi-max", "letshuoer-lc01", "nicehck-octave", "truthear-keyx")
internal fun bind(id: String): WalkPlayBoundDevice {
    val source = requireNotNull(WalkPlayFamilyDriver::class.java.getResource("/$id.json")).readText()
    return WalkPlayFamilyDriver.bind(RecordV2Loader.load(source, id))
}

class WalkPlayFamilyDriverTest {
    private val devices = records.map(::bind)
    private val driver = WalkPlayFamilyDriver
    private fun frame(hex: String) = WireFrame(TransportKind.USB_HID, 75, hex.hexToByteArray().copyOf(63))
    private fun WalkPlayBoundDevice.check(hex: String, expected: FrameClass) =
        assertEquals(expected, driver.classifyFrame(this, frame(hex)), "${record.id} $hex")

    @Test fun afterTestEqUsesOnlyTheShortCommitAndTheLegacyFlatBank() {
        for (ref in listOf("hi-max", "letshuoer-lc01")) {
            val original = bind(ref)
            val r = original.record
            val row = r.copy(id = "user-added:$ref", stage = Stage.REPORT, tested = TestedEvidence(),
                transports = r.transports.map { it.copy(stage = Stage.REPORT) },
                driver = kotlinx.serialization.json.JsonObject(r.driver +
                    ("designRateHz" to kotlinx.serialization.json.JsonPrimitive(if (ref == "hi-max") 93750 else 96000))))
            val added = driver.bind(row)
            assertTrue(added.requiresTesterWatch)
            assertFalse(added.model.canReset || added.model.ram)
            assertEquals(original.model.flat, added.model.flat)
            assertEquals(if (ref == "hi-max") 93750.0 else 96000.0, added.model.caps.coefficientRateHz)
            added.check("010501", FORBIDDEN)
            added.check("011700", FORBIDDEN)
            added.check("0103020001", FORBIDDEN)
        }
    }

    @Test fun onlyExactIdentitiesEvidenceAndDialectsBind() {
        assertEquals(11, devices.size)
        assertNull(devices.first().record.transports.single().usb!!.productName)
        assertEquals(setOf(0), devices[1].record.slots.user)
        val ember = devices[6].record
        for (device in devices) {
            val r = device.record
            assertSame(r, driver.bind(r).record)
            val route = r.transports.single()
            val usb = requireNotNull(route.usb)
            fun wrong(record: DeviceRecord) = assertFailsWith<IllegalArgumentException>(r.id) { driver.bind(record) }
            wrong(r.copy(family = FamilyId.FIIO))
            wrong(r.copy(transports = listOf(route.copy(usb = usb.copy(pid = 0)))))
            wrong(r.copy(transports = listOf(route.copy(usb = usb.copy(vid = 0)))))
            wrong(r.copy(transports = listOf(route.copy(usb = usb.copy(productName = "other")))))
            wrong(r.copy(name = "other"))
            val stored = r.peq.stored
            val swappedOrigin = if (stored.freqHz.origin == LimitOrigin.READBACK)
                LimitOrigin.UNVERIFIED_TEMPLATE else LimitOrigin.READBACK
            wrong(r.copy(peq = r.peq.copy(stored = stored.copy(freqHz = stored.freqHz.copy(origin = swappedOrigin)))))
            wrong(r.copy(ab = if (device.model.ram) ember.ab else devices.first().record.ab))
            wrong(r.copy(peq = r.peq.copy(wireEncoding = if (r == ember) devices.first().record.peq.wireEncoding else ember.peq.wireEncoding)))
            if (usb.matchByName) assertFailsWith<IllegalArgumentException> { device.forUsb(usb.vid, usb.pid, null) }
            if (device.model.added) {
                assertEquals(LimitOrigin.UNVERIFIED_TEMPLATE, r.peq.stored.types.origin)
                assertFalse(device.model.ram || device.model.canReset || device.model.caps.wrapQ30)
                assertTrue(r.settings.isEmpty())
            }
        }
        assertFailsWith<IllegalArgumentException> {
            driver.bind(ember.copy(transports = listOf(ember.transports.single().copy(platformLimits = emptyMap()))))
        }
    }

    @Test fun forbiddenCandidatesWrongTransportAndEveryReadOnlyRoute() {
        val forbidden = listOf("05010200ff", "05010100ff", "02000001ff", "80000000ff",
            "0160", "0122", "01d3", "0124", "80da", "8022", "80d3", "8024", "8026", "8025",
            "01ff", "011b", "010505", "011701", "010a040000fffe", "0103020100", "01ee", "80ee", "00")
        for (d in devices) {
            forbidden.forEach { d.check(it, FORBIDDEN) }
            val version = frame("800c")
            d.check("800c", READ)
            for (bad in listOf(version.copy(reportId = 0x54), version.copy(bytes = ByteArray(62)),
                version.copy(reportId = null), version.copy(transport = TransportKind.BT_RFCOMM))) {
                assertEquals(FORBIDDEN, driver.classifyFrame(d, bad))
            }
            val route = d.record.transports.single()
            val ro = driver.bind(d.record.copy(transports = listOf(route.copy(readOnly = true))))
            ro.check("800c", READ)
            for (step in d.model.writeSequence(WalkPlayPlan.Ready(d.model.flat, 0), 0)) {
                val f = WireFrame(TransportKind.USB_HID, 75, step.report.copyOfRange(1, 64))
                assertNotEquals(FORBIDDEN, driver.classifyFrame(d, f))
                assertEquals(FORBIDDEN, driver.classifyFrame(ro, f))
            }
            val get = ClassRequest(0xa1, 1, 0x201, 0xa00, 2).frame()
            val set = ClassRequest(0x21, 1, 0x202, 0xa00, 2).frame()
            val ember = d.model.id == "ember-01"
            assertEquals(if (ember) READ else FORBIDDEN, driver.classifyFrame(ro, get))
            assertEquals(if (ember) WRITE_PERSISTENT else FORBIDDEN, driver.classifyFrame(d, set))
            assertEquals(FORBIDDEN, driver.classifyFrame(ro, set))
        }
    }

    @Test fun contextsAndCommandsStaySeparate() {
        for (d in devices) {
            val key = d.model.id
            val bandClass = if (key in setOf("micro", "keyx")) TEMP_RAM else WRITE_PERSISTENT
            // the KEYX plays a band without the latch: its 01 0A is the saving write's alone, so RAM mode refuses it
            d.check("010a040000ffff", if (key == "micro") TEMP_RAM else WRITE_PERSISTENT)
            d.check(if (key == "trn") "0109210001" else "0109180001", bandClass)
            d.check("010918000a", FORBIDDEN)
            for (n in 1..4) d.check("01050$n", if (key in setOf("micro", "echo-a", "trn")) RESET_FACTORY else FORBIDDEN)
            for (cmd in listOf("010500", "011700")) d.check(cmd, when (key) {
                "trn" -> RESET_FACTORY
                "micro", "echo-a" -> WRITE_PERSISTENT
                else -> FORBIDDEN
            })
            fun write(hex: String, vararg allow: String) = d.check(hex, if (key in allow) WRITE_PERSISTENT else FORBIDDEN)
            write("01190101", "space-2", "trn", "keyx")
            write("01190102", "keyx")
            write("01320100", "space-2")
            write("0185013c", "space-2")
            write("010400", "space-2", "trn")
            write("0102020000", "max", "space-2", "ember-01", "keyx")
            write("01110106", "ember-01")
            write("01110107")
            write("0103020006", "micro")
            write("0103020007")
            write("010100", "micro", "echo-a", "trn", "max", "space-2", "ember-01", "keyx")
            if (d.model.added) {
                d.check("010101", WRITE_PERSISTENT)
                d.check("01030200ff", WRITE_PERSISTENT)
                d.check("01110101", FORBIDDEN)
            }
        }
    }

    @Test fun tp65HasExactlyItsOwnReadsAndApply() {
        val tp = bind("epz-tp65")
        for (ok in listOf("800c", "8009", "8009000009", "800301")) tp.check(ok, READ)
        for (bad in listOf("800300", "800900000a", "800901", "800900000901", "800c01", "8011", "8002",
            "0103020000", "010101", "010100", "0104", "0105", "0117", "010921", "010a040000ffff01")) tp.check(bad, FORBIDDEN)
    }

    @Test fun micAll31ValuesMatchTheIntegerRoundingOracle() {
        for (key in listOf("max", "space-2", "ember-01")) {
            val row = WalkPlaySettingsCodec.rows(key).single { it.id == "mic" }
            for (db in -15..15) {
                // 15 is odd, so nearest integer has no tie. Independent of floating point.
                val n = ((kotlin.math.abs(db) * 32767 + 7) / 15).coerceAtMost(0x7f00) * db.compareTo(0)
                val report = WalkPlaySettingsCodec.writeReports(row, db).single()
                assertContentEquals(Wire.report(1, 2, 2, n and 255, (n shr 8) and 255), report)
                assertEquals(db, WalkPlaySettingsCodec.decode(row, report))
            }
        }
    }

    @Test fun registersAloneDoNotAuthorizeOverflow() {
        val trn = bind("trn-black-pearl").record
        val micro = bind("crinear-protocol-micro").record
        val measured = requireNotNull(trn.peq.wireEncoding.wrapQ30)
        fun withWrap(record: DeviceRecord, wrap: Boolean?) = driver.bind(record.copy(peq = record.peq.copy(
            wireEncoding = record.peq.wireEncoding.copy(wrapQ30 = wrap?.let { measured.copy(value = it) }))))
        val shelf = Band("hs", FilterType.HIGH_SHELF, 1000.0, 3.0, 0.707)
        fun plan(device: WalkPlayBoundDevice) = WalkPlayPlanner(device.model).plan(listOf(shelf), -6.0)
        assertEquals(DspExecution.REGISTERS, trn.peq.acoustic.dspExecution.value)
        assertIs<WalkPlayPlan.Ready>(plan(driver.bind(trn)))
        for (wrap in listOf(false, null)) {
            val strict = withWrap(trn, wrap)
            assertFalse(strict.model.caps.wrapQ30)
            // Never the wrapped bytes: the same curve as a low shelf cut, 3 dB more preamp.
            val out = assertIs<WalkPlayPlan.Ready>(plan(strict))
            assertEquals(Wire.TYPE_LSQ, out.bands[0].typeCode)
            assertEquals(-3.0, out.bands[0].gainDb)
            assertEquals(-3, out.preampDb)
            assertFalse(out.bands.any { it.wrapQ30 })
        }
        assertEquals(DspExecution.COEFFICIENTS, micro.peq.acoustic.dspExecution.value)
        assertFailsWith<IllegalArgumentException> { withWrap(micro, true) }
    }

    @Test fun octaveSwitchDoesNotChangeOtherDevices() {
        for (d in devices.filter { it.record.id != "nicehck-octave" }) {
            val enabled = driver.bind(d.record, setOf("octave-shelf")) as WalkPlayBoundDevice
            assertEquals(d.model, enabled.model)
            assertFalse(enabled.requiresTesterWatch)
        }
    }
}
