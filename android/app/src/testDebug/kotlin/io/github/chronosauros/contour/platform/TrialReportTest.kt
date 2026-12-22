@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.ReportLink
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.storage.SessionStores
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.*
import io.github.chronosauros.contour.usb.sim.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

/** TEST EQ, ADD, HOLD TO SEND and the replug on one simulated DAC, up to the report file. Every trace carries the simulation mark. */
internal class TrialReportTest : AppSessionFixture() {
    private val walk = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4317, "Kart Aura Pro", 10)
    private val kt = AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0117, "Allegro Nano", 5, 24000)
    private val tiny = AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0199, "SNOWSKY TINY B", 10)
    private val descriptors = mapOf(
        walk to "050c0901a101850309e909ea09cd09cf150025017501950481027504950181038" + "54b0601ff0901150025037508953f810385540903150025037508953f8103" +
            "854b0902150025037508953f910285540904150025037508953f9102c0",
        kt to "050c0901a1018501150025017501950209e909ea8102950209cd09cf8102950481010601ff854b7508950a09018103950a09029102855475" +
            "08950a09038103950a09049102c0",
        tiny to "0600ff0901a1018507150026ff007508953f0901810209029102c0",
    )
    // The peak-single plan every KT plans.lock holds.
    private val peak = Profile("p", "Peak", bands = listOf(Band("b", FilterType.PEAK, 1000.0, 3.0, 1.0)),
        preampDb = 0.0, createdAt = 0, updatedAt = 0)
    private val nonce = "d263dead" + "0".repeat(24)
    private var plug = 0
    /** The unit on the cable: a serial number, "" for a DAC without one, null when Android refuses the question. */
    private var serial: String? = null
    private lateinit var dac: ReportLink

    private fun key(serial: String?) = serial?.let { if (it.isEmpty()) "" else "key-of-$it" }

    private fun TestScope.attach(a: AddedDac, unit: String?) {
        serial = unit
        app.simulate(TransportKind.USB_HID, listOf(AttachedEndpoint(PhysicalEndpointId("plug-${++plug}"), TransportKind.USB_HID, true,
            a.vid, a.pid, a.name, unit?.ifEmpty { null }, localUnitKey = key(unit)?.ifEmpty { null }, uac2Audio = true)))
        flush()
    }

    private fun TestScope.detach() {
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
    }

    /** One trial. [tested], [sent] and [back] are the unit at each stage. [replug] null = the cable is never pulled. [spoil] changes the DAC while it is away. */
    private fun trial(a: AddedDac, tested: String?, sent: String?, back: String?, replug: Boolean = true,
                      spoil: Boolean = false, check: (report: JsonObject, trial: JsonObject) -> Unit) = wiring {
        val saved = AddedDacs.list()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val folder = folder.newFolder()
            fun port(): ReportLink {
                val record = requireNotNull(a.runtimeRecord(catalog.enabledFeatures(ReleaseChannel.REVIEW), nameDigest(a.name)))
                val bound = RuntimeDeviceOverlay(catalog, ReleaseChannel.REVIEW, listOf(record)).bind(record.id, false)
                return when (a.kind) {
                    AddedDac.Kind.KT_MICRO -> Registers()
                    AddedDac.Kind.FIIO_TINY -> SimIo(SimFiio(bound, emptyMap())) {}
                    else -> SimIo(SimWalkPlay(bound, peakOnly = true)) {}
                }
            }
            dac = port()
            app = ContourAppContainer(catalog, ReleaseChannel.REVIEW, SessionStores(folder), Clock { testScheduler.currentTime }, LinkOpener {
                val port = dac
                object : OpenedLink {
                    override val link = DeviceLink.UsbHid(port)
                    override fun close() {}
                }
            }, scope = scope)
            app.unitKey = { vid, pid, name -> key(serial).takeIf { vid == a.vid && pid == a.pid && name == a.name } }
            AddedDacs.set(listOf(a))
            app.replaceAdded(listOf(a))
            model = AppModel(ProfileStore(folder), scope, ProfileNames(listOf("Low", "Mid", "Top"), { "Profile $it" }, "FROM DAC"),
                app.editors, dispatcher)
            TestWatch.useMemory()
            device = AppSession(app, model, scope, isSimulated = true, planner = dispatcher)
            model.load()
            app.start()
            flush()

            val plan = assertNotNull(UnknownProbe.plan(a.vid, listOf(UnknownProbe.Hid(3, descriptors.getValue(a).hexToByteArray())),
                false, a.pid, productName = a.name, audioProtocols = listOf(0x20)))
            val read = UnknownRead.read(plan, Probe(dac), a == tiny)
            val test = UnknownTest.run(UnknownTest.Consent.fromTap(), plan, Probe(dac), Backups(), a.name, a.pid)
            assertTrue(test.passed, "${test.status} ${test.reason}")
            assertEquals(5, test.comparison.size)
            // As ChipCheck does after a test with compared bytes.
            test.attempt = nonce
            test.unitTag = DeviceReport.tag(nonce, key(tested))
            test.noSerial = key(tested) == ""
            TestWatch.onAdded(null, a, DeviceReport.payloadJson(UnknownDac("simulated:trial", a.vid, a.pid, a.name, null, null, emptyList()),
                DeviceReport.Env("SIMULATION", "15", 35, "2.0.0", "perf", "2.0.0"), UnknownProbe.Outcome(emptyList(), plan, read), test))

            attach(a, sent)
            val state = assertNotNull(device.snapshot, "${device.state.hub}").raw
            val result = app.send.send(peak, state.activeSlot!!, device.connectionEpoch, true)
            if (result is SendResult.AwaitingReturn) {
                detach()
                attach(a, sent)
                assertIs<VerificationResult.Verified>(result.awaitVerification())
            } else assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(result).verification)
            flush()
            if (replug) {
                detach()
                if (spoil) dac = port()
                attach(a, back)
            }
            val delivery = TestWatch.deliveryFor("https://example.test/", a.vid, a.pid, a.name,
                UnknownReport.Env("SIMULATION", "15", 35, "2.0.0", "perf", "2.0.0"))
            val text = assertIs<TesterReport.Delivery.File>(delivery).sanitizedJson
            for (unit in listOf(tested, sent, back)) if (!unit.isNullOrEmpty()) assertFalse(unit in text, "a serial number or its key left the phone")
            val report = Json.parseToJsonElement(text).jsonObject
            val trial = report.getValue("trial").jsonObject
            for ((step, bytes) in test.comparison) assertEquals(bytes, trial.text(step))
            check(report, trial)
            println("TRIAL ${a.kind} $tested $sent $back $replug $spoil $text")
        } finally {
            TestWatch.useMemory()
            AddedDacs.set(saved)
        }
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.content
    private fun JsonObject.assertCold(tag: String?) {
        assertEquals(text("build"), text("coldBuild"))
        for (stage in listOf("unit", "sendUnit", "coldUnit")) assertEquals(tag, text(stage), stage)
    }
    private fun JsonObject.assertNoCold() = assertTrue(listOf("coldBuild", "coldUnit", "coldFw").none { it in this }, "$this")

    @Test fun walkPlayWithASerialNumber() = trial(walk, "SN-A", "SN-A", "SN-A") { _, t ->
        t.assertCold(DeviceReport.tag(nonce, "key-of-SN-A"))
        assertEquals("same", t.text("unitCheck"))
        assertEquals("0", t.text("slot"))
        assertNotNull(t.text("sendFw"))
        assertEquals(t.text("sendFw"), t.text("coldFw"))
    }

    @Test fun walkPlayWithoutASerialNumber() = trial(walk, "", "", "") { _, t ->
        t.assertCold(null)
        assertEquals("none", t.text("unitCheck"))
    }

    @Test fun ktWithASerialNumber() = trial(kt, "SN-A", "SN-A", "SN-A") { report, t ->
        t.assertCold(DeviceReport.tag(nonce, "key-of-SN-A"))
        assertEquals("same", t.text("unitCheck"))
        // A KT session reads no firmware and the DAC has no slot. Absent must stay absent.
        assertTrue(listOf("sendFw", "coldFw", "slot").none { it in t }, "$t")
        val saves = report.getValue("replay").jsonObject.getValue("frames").jsonArray.count { it.jsonObject.text("tx") == "00000000530000000000" }
        assertEquals(1, saves)
    }

    @Test fun ktWithoutASerialNumber() = trial(kt, "", "", "") { _, t ->
        t.assertCold(null)
        assertEquals("none", t.text("unitCheck"))
    }

    @Test fun fiioThroughSendAndReplug() = trial(tiny, "", "", "") { _, t ->
        t.assertCold(null)
        assertEquals("none", t.text("unitCheck"))
    }

    // The hub ends the watch when another unit comes back, so there is no cold read to report.
    @Test fun aNumberThatChangedDuringTheReplug() = trial(walk, "SN-A", "SN-A", "SN-B") { _, t ->
        t.assertNoCold()
        assertEquals("changed", t.text("unitCheck"))
    }

    @Test fun aNumberThatWentAwayDuringTheReplug() = trial(kt, "SN-A", "SN-A", "") { _, t ->
        t.assertNoCold()
        assertEquals("changed", t.text("unitCheck"))
    }

    @Test fun aNumberThatAppearedDuringTheReplug() = trial(kt, "", "", "SN-B") { _, t ->
        t.assertNoCold()
        assertEquals("changed", t.text("unitCheck"))
    }

    // The replug itself is sound here. Only TEST EQ ran on something else.
    @Test fun aNumberThatChangedBetweenTestAndSend() = trial(walk, "SN-A", "SN-B", "SN-B") { _, t ->
        assertEquals("changed", t.text("unitCheck"))
        assertNotEquals(t.text("unit"), t.text("coldUnit"))
    }

    @Test fun aNumberThatAppearedBetweenTestAndSend() = trial(walk, "", "SN-B", "SN-B") { _, t ->
        assertEquals("changed", t.text("unitCheck"))
    }

    @Test fun aNumberThatCouldNotBeReadIsNotCalledMissing() = trial(kt, null, "", "") { _, t ->
        t.assertCold(null)
        assertFalse("unitCheck" in t)
    }

    @Test fun aNumberNobodyCouldReadAfterTheReplug() = trial(walk, "", "", null) { _, t ->
        t.assertCold(null)
        assertFalse("unitCheck" in t)
    }

    @Test fun noReplugNoColdRead() = trial(kt, "", "", "", replug = false) { report, t ->
        t.assertNoCold()
        assertFalse("replug" in report)
    }

    @Test fun anotherEqAfterTheReplug() = trial(walk, "", "", "", spoil = true) { report, t ->
        t.assertNoCold()
        assertEquals("false", report.getValue("replug").jsonObject.text("kept"))
    }

    /** TEST EQ over the same simulated DAC the session opens later. */
    private class Probe(private val link: ReportLink) : ProbePort {
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? = runBlocking {
            val payload = wire.copyOfRange(1, wire.size)
            // A WalkPlay write has no answer.
            if (wire[0].toInt() == 0x4B && payload[0].toInt() == 1 && payload.size == 63) {
                link.send(wire[0].toInt(), ReportKind.OUTPUT, payload)
                null
            } else runCatching { link.request(wire[0].toInt(), payload, timeoutMs, match) }.getOrNull()
        }
        override fun pause(ms: Long) {}
    }

    private class Backups : UnknownTest.BackupStore {
        private val saved = HashMap<String, String>()
        override fun save(key: String, json: String) { saved[key] = json }
        override fun load(key: String) = saved[key]
        override fun delete(key: String) { saved.remove(key) }
    }

    private class Registers : ReportLink {
        private val regs = mutableMapOf(1 to ByteArray(4), 4 to "V01.".encodeToByteArray(), 0x24 to byteArrayOf(2, 0, 0, 0), 0x66 to ByteArray(4))
        init {
            for (r in 0x26..0x2F step 2) {
                regs[r] = byteArrayOf(0, 0, 0xE8.toByte(), 3)
                regs[r + 1] = byteArrayOf(0xE8.toByte(), 3, 0, 0)
            }
        }
        override val capabilities = LinkCapabilities(false, false)
        override suspend fun pause(ms: Int) {}
        override suspend fun getReport(reportId: Int, kind: ReportKind) = error("Unexpected GET")
        override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) = assertEquals(0x53, payload[4].toInt())
        override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
            val reg = payload[0].toInt()
            var value = regs.getValue(reg)
            if (payload[4].toInt() == 0x57) {
                regs[reg] = payload.copyOfRange(6, 10)
                value = byteArrayOf(3, 0, 0, 0)
            }
            return (payload.copyOf(6) + value).also { assertTrue(matches(it)) }
        }
    }
}
