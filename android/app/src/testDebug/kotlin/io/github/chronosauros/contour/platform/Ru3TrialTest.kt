@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.BuildConfig
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.DacRead
import io.github.chronosauros.contour.platform.storage.SessionStores
import io.github.chronosauros.contour.platform.usb.HidLayout
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.*
import io.github.chronosauros.contour.usb.sim.*
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

/** Issue #114 in Contour Beta: NEW DAC, TEST EQ, ADD, HOLD TO SEND, unplug and REPORT on a simulated Cayin RU3. */
class Ru3TrialTest {
    private val name = "Cayin RU3 (U2)"
    private val vid = 0x2D87
    private val pid = 0x003B
    private val key = nameDigest("simulated-ru3")
    private fun band(type: FilterType = FilterType.PEAK, hz: Double = 1000.0, gain: Double = 1.0, q: Double = 1.0) = Band("x", type, hz, gain, q)
    private fun profile(bands: List<Band>) = Profile("p", "p", bands = bands, preampDb = null, createdAt = 0, updatedAt = 0)
    private val curve = profile(listOf(band(gain = 3.0)))
    private fun added() = AddedDac(AddedDac.Kind.CAYIN_RU3, vid, pid, name, 10)

    private class Rig(val app: ContourAppContainer, val unit: SimCayinRu3, val ep: AttachedEndpoint, val scope: TestScope) {
        private var plug = 0
        fun attach() { app.simulate(ep.transport, listOf(ep.copy(id = PhysicalEndpointId("plug-${++plug}")))); scope.runCurrent() }
        fun detach() { app.simulate(ep.transport, emptyList()); scope.runCurrent() }
        fun connected() = assertIs<HubState.Connected>(app.hub.state.value, "${app.hub.uiState.value}")
    }

    private fun rig(unit: SimCayinRu3, uac2: Boolean = true, block: suspend Rig.() -> Unit) = runTest {
        val previous = Proven.releaseChannel
        val before = AddedDacs.list()
        val root = Files.createTempDirectory("ru3").toFile()
        val cat = realCatalog()
        Proven.releaseChannel = ReleaseChannel.BETA
        Discovery.install(cat)
        TestWatch.useMemory()
        val app = ContourAppContainer(cat, ReleaseChannel.BETA, SessionStores(root), Clock { testScheduler.currentTime },
            LinkOpener { object : OpenedLink {
                private var closed = false
                override val link = DeviceLink.UsbHid(SimIo(unit) { check(!closed) })
                override fun close() { closed = true }
                override fun onOperationFinished() {}
            } }, scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))
        try {
            Rig(app, unit, AttachedEndpoint(PhysicalEndpointId("sim"), TransportKind.USB_HID, true, vid, pid,
                name, localUnitKey = key, uac2Audio = uac2), this).block()
            assertTrue(unit.refused.isEmpty(), "${unit.refused}")
        } finally {
            app.dispose()
            TestWatch.useMemory()
            AddedDacs.set(before)
            Proven.releaseChannel = previous
            root.deleteRecursively()
        }
    }

    private suspend fun Rig.plugIn() {
        app.start()
        app.replaceAdded(listOf(added()))
        attach()
    }

    @Test fun oneAttemptCarriesEveryStepToTheReport() = rig(SimCayinRu3()) {
        val attempt = "0123456789abcdef0123456789abcdef"
        val backups = object : UnknownTest.BackupStore {
            val data = mutableMapOf<String, String>()
            override fun save(key: String, json: String) { data[key] = json }
            override fun load(key: String) = data[key]
            override fun delete(key: String) { data.remove(key) }
        }
        val hids = listOf(UnknownProbe.Hid(0, SimCayinRu3.DESCRIPTOR))
        val plan = assertNotNull(UnknownProbe.plan(vid, hids, false, pid, productName = name))
        val read = UnknownRead.read(plan, unit)
        assertNull(UnknownTest.offer(read, plan, name, pid))
        val test = UnknownTest.run(UnknownTest.Consent.fromTap(), plan, unit, backups, name, pid)
        assertTrue(test.passed, "${test.status} ${test.reason}")
        assertTrue(backups.data.isEmpty())
        assertEquals(0, unit.saves)
        val added = assertNotNull(AddedDacs.templateFor(read, plan, name, pid))
        assertEquals(added(), added)
        test.attempt = attempt
        test.unitTag = DeviceReport.tag(attempt, key)
        val dac = UnknownDac("sim", vid, pid, name, "Cayin", "1.00", listOf(UsbInterfaceInfo(0, 0, 3, 0, 0,
            listOf(UsbEndpointInfo(0x86, 3, true, 64), UsbEndpointInfo(5, 3, false, 64)))))
        val ver = BuildConfig.VERSION_NAME
        val env = DeviceReport.Env("test", "17", 37, ver, "perf", ver)
        TestWatch.onAdded(null, added, DeviceReport.payloadJson(dac, env, UnknownProbe.Outcome(hids, plan, read), test))

        plugIn()
        assertEquals(UsbResolution.NotFound, app.hub.overlay.resolveUsb(ep.copy(productName = "Cayin RU3")))
        val c = connected()
        val editor = assertNotNull(app.editors[c.unit.recordId])
        assertEquals(10, c.dacState!!.bands.size)
        assertFalse(c.dacState!!.readOnly)
        assertEquals(SlotRef(9, SlotKind.USER), c.dacState!!.activeSlot)
        assertFalse(editor.hasPreamp)
        assertEquals(emptyList(), editor.issues(curve))
        assertTrue(editor.issues(profile(listOf(band(gain = 9.1)))).isNotEmpty())
        val slot = c.dacState!!.activeSlot!!

        unit.writes.clear()
        val sent = assertIs<SendResult.Completed>(app.send.send(curve, slot, c.epoch, true))
        val back = assertIs<VerificationResult.Verified>(sent.verification).state
        // ten bands, the apply of all of them, and the save last
        assertEquals(12, unit.writes.size, "${unit.writes}")
        unit.writes.take(10).forEachIndexed { i, w -> assertTrue(w.startsWith("01 09 21 09 %02X 00 00 ".format(i)), w) }
        assertEquals(listOf("01 0A 04 09 00 00 00", "01 01 00"), unit.writes.drop(10))
        assertEquals(1, unit.saves)
        assertEquals("V1.0.3", back.settingNotes[FIRMWARE_NOTE])
        assertEquals(listOf(3.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), back.bands.map { it.gainDb })

        val who = TestWatch.Id(vid, pid, name)
        TestWatch.onVerifiedSend(null, who, "sim", DacRead(back, editor, 0), app.hub.uiState.value.testerFrames, key)
        detach()
        TestWatch.onDetached(null, vid, pid, name)
        unit.boot()
        attach()
        val cold = connected()
        assertEquals(back.fingerprint, cold.dacState!!.fingerprint)
        assertEquals(TesterWatchState.ConfirmedAfterReplug, app.hub.uiState.value.testerWatch)
        TestWatch.onConnectRead(null, who, DacRead(cold.dacState!!, editor, 0), true, key)

        val report = Json.parseToJsonElement(assertIs<TesterReport.Delivery.File>(TestWatch.deliveryFor("", vid, pid, name,
            UnknownReport.Env(env.phone, env.android, env.sdk, ver, "perf", ver))).sanitizedJson).jsonObject
        val trial = report.getValue("trial").jsonObject
        assertTrue(setOf("before", "test", "back", "restore", "restored", "sendUnit", "coldUnit", "coldBuild").all { it in trial }, "$trial")
        assertEquals(trial["before"], trial["restored"])
        assertNotEquals(trial["before"], trial["back"])
        val probe = report.getValue("probe").jsonObject
        assertEquals("WalkPlay", probe.getValue("family").jsonPrimitive.content)
        assertEquals("V1.0.3", probe.getValue("firmware").jsonPrimitive.content)
        assertEquals(10, probe.getValue("bands").jsonArray.size)
        assertEquals("true", report.getValue("verify").jsonObject.getValue("persistedAfterReplug").toString())
        assertEquals("true", report.getValue("replug").jsonObject.getValue("kept").toString())
        println("RU3 REPORT $report")

        // the same EQ again is not written, an empty one is ten fillers
        unit.writes.clear()
        assertIs<SendResult.SkippedIdentical>(app.send.send(curve, slot, cold.epoch, true))
        assertTrue(unit.writes.isEmpty())
        val flat = assertIs<SendResult.Completed>(app.send.send(profile(emptyList()), slot, cold.epoch, true))
        assertTrue(assertIs<VerificationResult.Verified>(flat.verification).state.bands.all { it.gainDb == 0.0 && it.type == FilterType.PEAK })
    }

    @Test fun anotherModeIsReadOnly() = rig(SimCayinRu3(mode = 1)) {
        plugIn()
        val c = connected()
        val state = c.dacState!!
        assertTrue(state.readOnly)
        assertTrue(state.bands.isEmpty(), "bank 9 is not what plays")
        assertEquals(SlotRef(1, SlotKind.STOCK), state.activeSlot)
        assertEquals(listOf("Custom PEQ is off on this DAC. Turn it on in Cayin Control, then connect again."), state.notices)
        val refused = runCatching { app.send.send(curve, state.activeSlot!!, c.epoch, true) }.getOrNull()
        assertTrue(refused == null || refused is SendResult.Rejected, "$refused")
        assertTrue(unit.writes.isEmpty())
    }

    @Test fun modeOffIsReadOnly() = rig(SimCayinRu3(mode = 0)) {
        plugIn()
        val state = connected().dacState!!
        assertTrue(state.readOnly && state.bands.isEmpty())
        assertEquals(SlotRef(0, SlotKind.BYPASS), state.activeSlot)
        assertTrue(unit.writes.isEmpty())
    }

    @Test fun anotherFirmwareIsReadOnly() = rig(SimCayinRu3(firmware = "V1.0.4")) {
        plugIn()
        val c = connected()
        val state = c.dacState!!
        assertTrue(state.readOnly)
        assertEquals(listOf("Firmware V1.0.4: Contour writes this DAC only on V1.0.3."), state.notices)
        val refused = runCatching { app.send.send(curve, state.activeSlot!!, c.epoch, true) }.getOrNull()
        assertTrue(refused == null || refused is SendResult.Rejected, "$refused")
        assertTrue(unit.writes.isEmpty())
    }

    @Test fun aBandTheDacDidNotStoreIsNeverSaved() = rig(SimCayinRu3().apply { drop = 1 }) {
        plugIn()
        val c = connected()
        val flash = unit.flash.map { it.toList() }
        val sent = assertIs<SendResult.Completed>(app.send.send(curve, c.dacState!!.activeSlot!!, c.epoch, true))
        assertIsNot<VerificationResult.Verified>(sent.verification)
        assertTrue(unit.writes.none { it == "01 01 00" }, "${unit.writes}")
        assertEquals(0, unit.saves)
        assertEquals(flash, unit.flash.map { it.toList() })
    }

    @Test fun aLostReadBackIsAskedAgainBeforeTheSave() = rig(SimCayinRu3()) {
        plugIn()
        val c = connected()
        // the next three replies are lost, whatever asks for them
        unit.lose = (unit.reads + 1..unit.reads + 3).toSet()
        val sent = assertIs<SendResult.Completed>(app.send.send(curve, c.dacState!!.activeSlot!!, c.epoch, true))
        assertIs<VerificationResult.Verified>(sent.verification)
        assertEquals(1, unit.saves)
    }

    @Test fun noReadBackMeansNoSave() = rig(SimCayinRu3()) {
        plugIn()
        val c = connected()
        unit.lose = (unit.reads + 1..unit.reads + 200).toSet()
        val sent = runCatching { app.send.send(curve, c.dacState!!.activeSlot!!, c.epoch, true) }.getOrNull()
        assertFalse((sent as? SendResult.Completed)?.verification is VerificationResult.Verified, "$sent")
        assertEquals(0, unit.saves)
    }

    @Test fun everythingOutOfRangeIsRejectedWithNoFrame() = rig(SimCayinRu3()) {
        plugIn()
        val c = connected()
        val slot = c.dacState!!.activeSlot!!
        for (bad in listOf(band(FilterType.LOW_SHELF), band(FilterType.HIGH_SHELF), band(FilterType.LOW_PASS), band(gain = 9.1), band(gain = -6.1),
            band(q = 0.34), band(q = 2.01), band(hz = 29.0), band(hz = 16001.0)).map(::listOf) + listOf(List(11) { band() }))
            assertIs<SendResult.Rejected>(app.send.send(profile(bad), slot, c.epoch, true), "$bad")
        assertTrue(unit.writes.isEmpty())
    }

    @Test fun theUacRuleOfTheWalkPlayDacsDoesNotApply() = rig(SimCayinRu3(), uac2 = false) {
        plugIn()
        assertFalse(connected().dacState!!.readOnly)
    }

    @Test fun aReleaseHasNoRu3() {
        val previous = Proven.releaseChannel
        try {
            Proven.releaseChannel = ReleaseChannel.RELEASE
            assertNull(added().runtimeRecord(realCatalog().enabledFeatures(ReleaseChannel.RELEASE), nameDigest(name)))
            assertNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(0, SimCayinRu3.DESCRIPTOR)), false, pid, productName = name))
        } finally { Proven.releaseChannel = previous }
    }

    @Test fun oneDescriptorPassesTheProbeAndTheSessionLink() {
        val previous = Proven.releaseChannel
        try {
            Proven.releaseChannel = ReleaseChannel.BETA
            val plan = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(0, SimCayinRu3.DESCRIPTOR)), false, pid, productName = name))
            assertEquals(64, plan.outputRawBytes)
            val record = assertNotNull(added().runtimeRecord(realCatalog().enabledFeatures(ReleaseChannel.BETA), nameDigest(name)))
            val layout = HidLayout.parse(SimCayinRu3.DESCRIPTOR, record, false)
            assertEquals(listOf(0x4B, 64, 64), listOf(layout.id, layout.output, layout.input))
            assertEquals(setOf(0x4B), layout.inputs)
        } finally { Proven.releaseChannel = previous }
    }
}
