package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.ReleaseChannel.*
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.walkplay.WalkPlayBoundDevice
import io.github.chronosauros.contour.family.walkplay.WalkPlayTestLink
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class TrackATest {
    @Test fun explicitOverlayAloneCanBindReportAndOneGestureWorksOnlyOnce() = runTest {
        val catalog = DeviceCatalog(::resourceText)
        val base = catalog.record("letshuoer-lc01")
        val usb = UsbIdSpec(0x3302, 0x4317, "Kart Aura Pro", matchByName = true)
        val route = TransportSpec(TransportKind.USB_HID, Stage.REPORT, false, usb)
        val row = base.copy(id = "user-added:test", name = usb.productName!!, stage = Stage.REPORT,
            transports = listOf(route), tested = TestedEvidence(),
            driver = JsonObject(base.driver + ("userAdded" to JsonPrimitive(true))))
        assertFailsWith<IllegalArgumentException> { catalog.bind(row, RELEASE) }
        fun overlay(r: DeviceRecord) = RuntimeDeviceOverlay(catalog, RELEASE, listOf(r))
        assertFails { overlay(base) }
        assertFails { overlay(row.copy(id = "jcally-pj3")) }
        assertFails { overlay(row.copy(tested = TestedEvidence(listOf("unsupported")))) }
        assertFails { overlay(row.copy(addedAt = "bad date")) }
        val added = overlay(row)
        val e = AttachedEndpoint(PhysicalEndpointId("a"), route.kind, true, usb.vid, usb.pid, usb.productName)
        assertTrue(assertIs<UsbResolution.Matched>(added.resolveUsb(e)).readOnly)
        assertEquals(UsbResolution.NotFound, added.resolveUsb(e.copy(productName = "Other")))
        val bound = assertIs<WalkPlayBoundDevice>(added.bind(row.id, false))
        val port = WalkPlayTestLink(bound)
        val guard = port.guard()
        val state = guard.session.readState()
        val p = Profile("p", "EQ", bands = listOf(Band("peak", FilterType.PEAK, 1000.0, -1.0, 1.0)),
            preampDb = -1.0, createdAt = 0, updatedAt = 0)
        val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(p, state.activeSlot!!, state))
        val token = port.token(plan.fingerprint)
        suspend fun apply() = guard.applyWrite(token, 1, bound.unit, route, "android", plan, state, guard.session)
        assertIs<GuardedWriteOutcome.Completed>(apply())
        val count = port.sent.size
        assertTrue(count > 0)
        assertEquals(WriteRefusalCode.TOKEN_USED, assertFailsWith<WriteRefusedException> { apply() }.code)
        assertEquals(count, port.sent.size)
    }

    @Test fun ktmicro() = runTest {
        exercise("ktmicro", 1) { KtTestLink().apply { regs[0x24] = byteArrayOf(3, 0, 0, 0) } }
    }

    @Test fun walkplay() = runTest {
        exercise("walkplay", 2) {
            val bound = assertIs<WalkPlayBoundDevice>(it)
            val model = bound.model
            assertFalse(model.canReset || model.ram || model.readOnly)
            assertEquals(10, model.flat.size)
            assertTrue(model.flat.all { row -> row.gainDb == 0.0 })
            assertEquals(14.0, model.caps.freqMinHz)
            assertEquals(11.0, model.caps.gainMaxDb)
            assertEquals(0.43..6.0, model.caps.qRange(FilterType.LOW_SHELF))
            assertEquals(-21, model.preampMin)
            WalkPlayTestLink(bound)
        }
    }

    private suspend fun exercise(family: String, pid: Int, link: (BoundDevice) -> ReportLink) {
        fun read(run: Int, path: String) = resourceText("trackA/$family/$run/$path")
        for (path in catalogPaths) {
            fun bytes(run: Int): ByteArray = requireNotNull(javaClass.getResource("/trackA/$family/$run/$path")).readBytes()
            val first = bytes(1)
            assertContentEquals(first, bytes(2), path)
            assertFalse('\r'.code.toByte() in first)
            assertEquals('\n'.code.toByte(), first.last())
        }
        val catalog = DeviceCatalog { read(1, it) }
        val resolver = DeviceResolver(catalog)
        val original = DeviceCatalog(::resourceText).entries
        assertEquals(original.size + 1, catalog.entries.size)
        println("Track A $family: ${catalog.entries.size} entries")
        val id = "test-$family"
        assertEquals(original, catalog.entries.filterNot { it.id == id })
        fun resolve(channel: ReleaseChannel) = resolver.resolveUsb(65534, pid, "Test $family", channel)
        assertEquals(UsbResolution.NotFound, resolve(RELEASE))
        assertFailsWith<IllegalArgumentException> { catalog.bind(id, RELEASE) }
        for (channel in listOf(BETA, REVIEW)) {
            val match = assertIs<UsbResolution.Matched>(resolve(channel))
            assertEquals(id, match.entry.id)
            assertFalse(match.readOnly)
            val device = catalog.bind(id, channel)
            assertFalse(device.requiresTesterWatch)
            val unit = UnitIdentity(id, "usb-hid")
            val guard = WriteGuard(Families[match.entry.family], device, DeviceLink.UsbHid(link(device)),
                1, unit, match.route, "android", match.usbId)
            val state = guard.session.readState()
            assertEquals(unit, state.unit)
            assertFalse(state.readOnly)
            assertEquals(SlotRef(0, SlotKind.USER), state.activeSlot)
        }
    }

    @Test fun addedCommitRefusesPositivePreampBeforeTheFirstBand() = runTest {
        val catalog = DeviceCatalog { resourceText("trackA/walkplay/1/$it") }
        val record = catalog.record("test-walkplay")
        val stored = record.peq.stored
        val extended = requireNotNull(stored.preamp).copy(value = RangeBounds(-21.0, 3.0))
        val row = record.copy(peq = record.peq.copy(stored = stored.copy(preamp = extended)))
        val bound = assertIs<WalkPlayBoundDevice>(catalog.bind(row, BETA))
        assertEquals(3, bound.model.preampMaxDb)
        val link = WalkPlayTestLink(bound)
        val session = link.guard().session
        val read = session.readState()
        val slot = assertNotNull(read.activeSlot)
        val profile = Profile("test", "EQ", bands = listOf(Band("peak", FilterType.PEAK, 1000.0, -1.0, 1.0)),
            preampDb = 1.0, createdAt = 0, updatedAt = 0)
        assertIs<WritePlan.Rejected>(session.planWrite(profile, slot, read))
        assertIs<WritePlan.Ready>(session.planWrite(profile.copy(preampDb = -1.0), slot, read))
        assertTrue(link.sent.isEmpty())
    }

    @Test fun templateRejectsUnsupportedDialectsAndUnsafeCapabilities() {
        val catalog = DeviceCatalog { resourceText("trackA/walkplay/1/$it") }
        val r = catalog.record("test-walkplay")
        fun bind(row: DeviceRecord) = assertIs<WalkPlayBoundDevice>(catalog.bind(row, BETA)).model
        fun driver(vararg values: Pair<String, JsonPrimitive>) = r.copy(driver = JsonObject(r.driver + values))
        val s = r.peq.stored
        val eight = driver("schemeNo" to JsonPrimitive(11), "strictParse" to JsonPrimitive(false),
            "importMode" to JsonPrimitive("micro")).copy(peq = r.peq.copy(stored = s.copy(bands = s.bands.copy(value = 8))))
        assertEquals(8, bind(eight).flat.size)
        assertTrue(bind(driver("writeSequence" to JsonPrimitive("devicepeq"))).readOnly)
        assertTrue(bind(driver("writeSequence" to JsonPrimitive("trn"), "importMode" to JsonPrimitive("trn"),
            "bandLen" to JsonPrimitive(33))).readOnly)
        val wrap = SourcedLimit(true, LimitOrigin.UNVERIFIED_TEMPLATE, "Negative control")
        for (bad in listOf(driver("ab" to JsonPrimitive(true)), driver("schemeNo" to JsonPrimitive(99)),
            driver("reportId" to JsonPrimitive(1)), driver("writeSequence" to JsonPrimitive("unknown")),
            driver("strictParse" to JsonPrimitive(false)), driver("bandLen" to JsonPrimitive(33)),
            driver("designRateHz" to JsonPrimitive(48000)), r.copy(variant = "special"),
            r.copy(settings = testRecord("fiio-jiezi").settings), r.copy(ab = r.ab.copy(mode = AbMode.SLOT_OPT_IN)),
            r.copy(persistence = PersistenceSpec(WriteMode.RAM_ONLY)),
            r.copy(peq = r.peq.copy(wireEncoding = r.peq.wireEncoding.copy(wrapQ30 = wrap))))) {
            assertFailsWith<IllegalArgumentException> { bind(bad) }
        }
    }
}
