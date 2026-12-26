@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.storage.SessionStores
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.AddedStore
import io.github.chronosauros.contour.usb.DacSimulation
import io.github.chronosauros.contour.usb.DeviceReport
import io.github.chronosauros.contour.usb.TestWatch
import io.github.chronosauros.contour.usb.sim.*
import java.io.File
import io.github.chronosauros.contour.session.TesterReport
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

internal class AddedDacMigrationAndSessionTest : AppSessionFixture() {
    private val usb = TransportKind.USB_HID
    private val profile = Profile("p", "Jazz", bands = listOf(Band("b", FilterType.PEAK, 1000.0, -3.0, 1.0)),
        preampDb = 0.0, createdAt = 0, updatedAt = 0)
    private lateinit var file: File
    private lateinit var entries: List<AddedDac>
    private var count = 0
    private var ports = mutableMapOf<String, ReportLink>()
    private val writes = mutableListOf<ByteArray>()
    private var passRead = true

    private fun endpoint(a: AddedDac, uac2: Boolean = true) = AttachedEndpoint(
        PhysicalEndpointId("plug-${++count}"), usb, true, a.vid, a.pid, a.name, uac2Audio = uac2)

    private fun TestScope.attach(e: AttachedEndpoint?) {
        app.simulate(usb, listOfNotNull(e))
        flush()
    }

    private fun entry(name: String) = entries.single { it.name == name }

    private fun port(e: AttachedEndpoint): ReportLink {
        val hit = assertIs<UsbResolution.Matched>(app.hub.overlay.resolveUsb(e))
        val bound = app.hub.overlay.bind(hit.entry.id, hit.readOnly)
        val a = assertNotNull(app.addedDac(hit.entry.id))
        return when (a.kind) {
            AddedDac.Kind.KT_MICRO -> Registers(a.pid == 0x3016)
            AddedDac.Kind.FIIO_TINY -> SimIo(SimFiio(bound, emptyMap())) {}
            else -> SimIo(SimWalkPlay(bound, peakOnly = true)) {}
        }
    }

    private fun open(e: AttachedEndpoint): OpenedLink {
        opens++
        val p = ports.getOrPut(e.productName!!) { port(e) }
        return object : OpenedLink {
            override val link = DeviceLink.UsbHid(object : ReportLink by p {
                override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
                    tx++
                    writes += payload
                    p.send(reportId, kind, payload)
                }
                override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                             matches: (ByteArray) -> Boolean): ByteArray {
                    tx++
                    if (payload[0] == 0xaa.toByte() || payload[4].toInt() == 0x57) {
                        writes += payload
                        passRead = false
                    }
                    val back = p.request(reportId, payload, timeoutMs, matches)
                    if (passRead && reportId == 7 && payload[4].toInt() == 0x15) {
                        back[13] = (payload[6].toInt() % 7).toByte()
                    }
                    return back
                }
            })
            override fun close() {}
        }
    }

    private fun channels(test: suspend TestScope.(ReleaseChannel) -> Unit) = wiring {
        val old = AddedDacs.list()
        try {
            for (channel in ReleaseChannel.entries) {
                Proven.releaseChannel = channel
                val root = folder.newFolder()
                file = File(root, "added-dacs.json")
                file.writeText(requireNotNull(javaClass.getResource("/legacy-199/added-dacs.json")).readText())
                entries = AddedStore.load(file).entries
                val dispatcher = StandardTestDispatcher(testScheduler)
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                app = ContourAppContainer(catalog, channel, SessionStores(root), Clock { testScheduler.currentTime },
                    LinkOpener(::open), scope = scope)
                assertTrue(AddedStore.tryInit(file, app))
                assertTrue(AddedStore.canPrune)
                model = AppModel(ProfileStore(root), scope, ProfileNames(listOf("Low", "Mid", "Top"),
                    { "Profile $it" }, "FROM DAC"), app.editors, dispatcher)
                TestWatch.useMemory()
                device = AppSession(app, model, scope, isSimulated = true, planner = dispatcher)
                model.load()
                ports.clear()
                passRead = true
                app.start()
                flush()
                test(channel)
                app.dispose()
            }
        } finally {
            TestWatch.useMemory()
            AddedDacs.set(old)
        }
    }

    private fun checkConnected(a: AddedDac, ro: Boolean = false) {
        assertEquals(a, device.addedDac, "${app.channel} $a ${device.state.hub}")
        val r = assertNotNull(device.record)
        assertTrue(RecordV2Validator.validate(r).isValid)
        assertEquals(Stage.REPORT, r.stage)
        assertTrue(r.tested.hardwareProofs.isEmpty())
        assertEquals(LimitOrigin.UNVERIFIED_TEMPLATE, r.peq.stored.types.origin)
        assertEquals(a.bands, assertNotNull(device.snapshot, "${device.state}").bands.size)
        assertEquals(a.name, device.protocol.caps.name)
        assertEquals(ro, device.readOnly, a.name)
        assertTrue(device.requiresWatch)
        assertEquals(AbMode.NONE, device.caps?.abMode)
        assertEquals(ResetPolicy(), device.protocol.reset)
        assertFalse(device.protocol.takesVolumeTrim)
        assertNull(device.protocol.soundbloomsUrl)
        assertTrue(device.protocol.settings.isEmpty() && device.protocol.info.isEmpty())
        assertTrue(device.protocol.settingsPreview.isEmpty())
    }

    private suspend fun send(p: Profile = profile, explicit: Boolean = true) =
        app.send.send(p, device.snapshot!!.raw.activeSlot!!, device.connectionEpoch, explicit)

    private suspend fun reject(p: Profile) {
        val before = tx
        assertIs<SendResult.Rejected>(send(p))
        assertEquals(before, tx)
    }

    private suspend fun readOnly() {
        val before = tx
        assertEquals(WriteRefusalCode.READ_ONLY_TRANSPORT, assertFailsWith<WriteRefusedException> { send() }.code)
        assertEquals(before, tx)
    }

    @Test fun walkPlayLegacyAndUac() = channels {
        for (name in listOf("Eight", "Kart Aura Pro", "Litz", "Scheme 15")) {
            val a = entry(name)
            val e = endpoint(a)
            attach(e.copy(permitted = false, productName = null))
            assertIs<HubState.NeedsPermission>(device.state.hub)
            attach(e)
            checkConnected(a)
            assertEquals(if (name == "Litz") setOf(FilterType.PEAK) else AddedDac.OFFERED_TYPES, device.protocol.caps.types)
            val before = tx
            assertFailsWith<WriteRefusedException> { send(explicit = false) }
            assertEquals(before, tx)
            reject(profile.copy(preampDb = 1.0))
            reject(profile.copy(preampDb = 0.1))
            if (name == "Litz") assertIs<DeviceFit.Out.Refused>(DeviceFit.forSend(device.protocol,
                profile.copy(bands = listOf(profile.bands.single().copy(type = FilterType.HIGH_SHELF)))))
            for (type in FilterType.entries - device.protocol.caps.types)
                reject(profile.copy(bands = listOf(profile.bands.single().copy(type = type))))
            writes.clear()
            assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(send()).verification)
            assertTrue(writes.all { it[0].toInt() == 1 && it[1].toInt() in setOf(9, 3, 10, 1) })
            attach(endpoint(a, false))
            checkConnected(a, true)
            assertEquals(listOf("$name takes an EQ from Contour only in UAC 2.0"), device.sendIssues(profile))
            assertEquals("READ ONLY", DeviceFit.blockLabel(device.sendIssues(profile)))
            readOnly()
        }
    }

    @Test fun tinyReadsSevenCodesAndWritesOnlyThree() = channels {
        val a = entry("Tiny B")
        attach(endpoint(a, false))
        checkConnected(a)
        assertEquals(7, device.snapshot!!.bands.map { it.type }.toSet().size)
        assertEquals(AddedDac.OFFERED_TYPES, device.protocol.caps.types)
        assertEquals(160, device.playingSlot)
        assertEquals((160..162).toList(), device.pickerSlots)
        assertFalse(device.slotNames)
        for (type in FilterType.entries - AddedDac.OFFERED_TYPES)
            reject(profile.copy(bands = listOf(profile.bands.single().copy(type = type))))
        assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(send()).verification)
    }

    @Test fun ktRateAndSaveDeparture() = channels { channel ->
        for (name in listOf("Allegro Nano", "Other 48", "Assumed", "U3", "S-Link", "KiwiEars Allegro BAL")) {
            val a = entry(name)
            if (channel == ReleaseChannel.RELEASE && name in listOf("S-Link", "KiwiEars Allegro BAL")) continue
            val ro = channel == ReleaseChannel.RELEASE && name in listOf("Assumed", "U3")
            attach(endpoint(a))
            checkConnected(a, ro)
            assertEquals(if (a.designRateHz == 24000) 40.0 else 20.0, device.protocol.caps.freqMinHz)
            assertEquals(!ro, device.caps?.fixed48kStreamNote)
            assertEquals(0, device.snapshot!!.raw.settings["eq-switch"])
            if (ro) { readOnly(); continue }
            val id = device.record!!.id
            writes.clear()
            val receipt = assertIs<SendResult.AwaitingReturn>(send(profile.copy(preampDb = -3.0)))
            assertIs<HubState.AwaitingReturn>(app.hub.state.value)
            assertEquals(0x53, writes.last()[4].toInt())
            assertTrue(writes.any { it[0].toInt() == if (name == "S-Link") 0x34 else 0x24 })
            attach(null)
            val returned = endpoint(a)
            var permissions = 0
            device.onPermission = { permissions++ }
            attach(returned.copy(permitted = false, productName = null))
            assertEquals(1, permissions)
            attach(returned)
            assertIs<VerificationResult.Verified>(receipt.awaitVerification())
            assertEquals(id, device.record?.id)
            assertEquals(1, device.snapshot!!.raw.settings["eq-switch"])
            assertEquals(TesterWatchState.AwaitingReplugCheck(false), device.state.testerWatch)
        }
    }

    @Test fun unsupportedRowsSurviveAndPromotionsWin() = channels { channel ->
        val release = channel == ReleaseChannel.RELEASE
        val kept = AddedStore.load(file).entries
        assertFalse(entry("Truthear KEYX") in kept)
        // The stable PJ3 record replaces the entry its owner added.
        assertFalse(entry("KT0231H HIFI Audio") in kept)
        assertEquals("jcally-pj3", assertIs<UsbResolution.Matched>(
            app.hub.overlay.resolveUsb(endpoint(entry("KT0231H HIFI Audio")))).entry.id)
        for (name in listOf("No rate", "Bad rate", "CM991") +
            if (release) listOf("S-Link", "KiwiEars Allegro BAL") else emptyList()) {
            assertTrue(entry(name) in kept)
            attach(endpoint(entry(name)))
            assertEquals(Link.NO_DAC, device.link)
            assertEquals(0, opens)
            assertEquals(0, tx)
        }
        val e = endpoint(entry("Truthear KEYX"))
        app.replaceAdded(entries)
        flush()
        assertEquals("truthear-keyx", assertIs<UsbResolution.Matched>(app.hub.overlay.resolveUsb(e)).entry.id)
    }

    @Test fun verifiedSendReplugReportAndRemove() = channels {
        val a = entry("Kart Aura Pro")
        val who = TestWatch.Id(a.vid, a.pid, a.name)
        TestWatch.onAdded(null, a, """{"v":2,"src":"app","usb":{"vid":"1234","pid":"5678"},"probe":{"frames":[]},"verify":{}}""")
        attach(endpoint(a))
        val id = device.record!!.id
        assertEquals(2, TestWatch.pages[who]!!.steps.current)
        device.sender.send(profile)
        flush()
        assertIs<VerificationResult.Verified>(device.state.verification)
        assertEquals(3, TestWatch.pages[who]!!.steps.current)
        assertNotNull(TestWatch.guide)
        attach(null)
        assertTrue(TestWatch.awaitsReplug(who))
        val returned = endpoint(a)
        var requests = 0
        device.onPermission = { requests++ }
        attach(returned.copy(permitted = false, productName = null))
        device.requestReplugPermission()
        assertEquals(1, requests)
        attach(returned)
        assertTrue(TestWatch.cards.single().kept)
        val page = assertNotNull(TestWatch.pages[who])
        assertTrue(page.verdict)
        assertEquals(listOf(true, true, true, true, false), page.steps.done)
        assertEquals(4, page.steps.current)
        val delivery = TestWatch.deliveryFor("https://example.test/", a.vid, a.pid, a.name,
            UnknownReport.Env("test", "15", 35, "1.9.9", "perf"))!!
        val report = assertIs<TesterReport.Delivery.File>(delivery).sanitizedJson
        assertContains(report, "contour-replay-v1")
        assertContains(report, "\"dir\":\"TX\"")
        assertContains(report, "\"dir\":\"RX\"")
        assertContains(report, "\"replugTested\":true")
        assertContains(report, "\"persistedAfterReplug\":true")
        val before = tx
        assertTrue(AddedStore.update(file, a, false, app))
        TestWatch.forget(null, a)
        flush()
        assertNull(app.editors.find(id))
        assertNull(device.addedDac)
        assertNull(TestWatch.pages[who])
        assertFalse(a in AddedStore.load(file).entries)
        assertEquals(HubState.Disconnected, device.state.hub)
        assertEquals(before, tx)
        assertTrue(AddedStore.update(file, a, true, app))
        flush()
        checkConnected(a)
    }

    @Test fun replugWithChangedBankReportsLost() = channels {
        val a = entry("Kart Aura Pro")
        TestWatch.onAdded(null, a, """{"verify":{}}""")
        attach(endpoint(a))
        assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(send()).verification)
        flush()
        attach(null)
        ports.clear()
        attach(endpoint(a))
        assertFalse(TestWatch.cards.single().kept)
        assertEquals(TesterWatchState.MismatchAfterReplug, device.state.testerWatch)
    }

    @Test fun octaveSwitchAndCatalogPrecedence() = channels { channel ->
        val a = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x39c3, "Octave", 10)
        val features = catalog.enabledFeatures(channel)
        val r = assertNotNull(a.runtimeRecord(features, nameDigest(a.name)))
        val enabled = channel != ReleaseChannel.RELEASE
        assertEquals(if (enabled) AddedDac.OFFERED_TYPES else setOf(FilterType.PEAK), r.peq.stored.types.value)
        assertEquals(if (enabled) 0.5 else 1.0, r.peq.wireEncoding.shelfGainScale?.value)
        val overlay = RuntimeDeviceOverlay(catalog, channel, listOf(r))
        val e = endpoint(a)
        assertEquals("nicehck-octave", assertIs<UsbResolution.Matched>(overlay.resolveUsb(e)).entry.id)
        if (channel == ReleaseChannel.REVIEW) {
            val review = RuntimeDeviceOverlay(catalog, channel, listOf(r), ignoreRecords = true)
            assertEquals(r.id, assertIs<UsbResolution.Matched>(review.resolveUsb(e)).entry.id)
            val mini = catalog.record("moondrop-freedsp-mini").transports.single().usb!!
            assertEquals("moondrop-freedsp-mini", assertIs<UsbResolution.Matched>(review.resolveUsb(
                e.copy(vid = mini.vid, pid = mini.pid, productName = mini.productName))).entry.id)
        }
    }

    @Test fun reviewBusAndWizardUseIsolatedRegistry() = wiring {
        val old = AddedDacs.list()
        val root = folder.newFolder()
        val live = File(root, "added-dacs.json").apply { writeText("physical sentinel") }
        val host = ContourAppContainer(catalog, ReleaseChannel.REVIEW, SessionStores(root),
            Clock { testScheduler.currentTime }, LinkOpener { error("Physical host opened") })
        try {
            for (name in listOf("added-walkplay", "added-kt", "keyx")) {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val (review, bus) = DacSimulation.create(name, host, root, Clock { testScheduler.currentTime }, scope) {
                    DeviceReport.Env("test", "15", 35, "1.9.9", "perf")
                }
                app = review
                model = AppModel(ProfileStore(root), scope, ProfileNames(listOf("Low", "Mid", "Top"),
                    { "Profile $it" }, "FROM DAC"), host.editors, dispatcher)
                device = AppSession(app, model, scope, isSimulated = true, planner = dispatcher)
                model.load()
                app.start()
                assertNotNull(bus).attach(app)
                flush()
                if (name == "keyx") {
                    assertEquals(Link.NO_DAC, device.link)
                    val keyx = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Truthear KEYX", 10)
                    assertTrue(AddedStore.update(null, keyx, true, app))
                    TestWatch.onAdded(null, keyx, """{"verify":{}}""")
                    flush()
                }
                val a = AddedDacs.list().single()
                checkConnected(a)
                assertNotNull(TestWatch.payloadOf(a))
                val result = send()
                if (name == "added-kt") {
                    assertIs<SendResult.AwaitingReturn>(result)
                    advanceTimeBy(121)
                    flush()
                    assertIs<VerificationResult.Verified>(result.awaitVerification())
                } else assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(result).verification)
                assertTrue(AddedStore.update(null, a, false, app))
                TestWatch.forget(null, a)
                flush()
                assertEquals(Link.NO_DAC, device.link)
                assertEquals("physical sentinel", live.readText())
                app.dispose()
            }
        } finally {
            host.dispose()
            TestWatch.useMemory()
            AddedDacs.set(old)
        }
    }

    private class Registers(sLink: Boolean) : ReportLink {
        private val regs = mutableMapOf(1 to ByteArray(4), 0x66 to ByteArray(4))
        init {
            val layout = if (sLink) listOf(0x37,0x38,0x3b,0x3c,0x3d,0x3f,0x39,0x3a,0x35,0x36)
                else (0x26..0x2f).toList()
            regs[if (sLink) 0x34 else 0x24] = byteArrayOf(2,0,0,0)
            for ((f, q) in layout.chunked(2)) {
                regs[f] = byteArrayOf(0,0,-24,3)
                regs[q] = byteArrayOf(-24,3,0,0)
            }
        }
        override val capabilities = LinkCapabilities(false, false)
        override suspend fun pause(ms: Int) {}
        override suspend fun getReport(reportId: Int, kind: ReportKind) = error("Unexpected GET")
        override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
            assertEquals(0x53, payload[4].toInt())
        }
        override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                     matches: (ByteArray) -> Boolean): ByteArray {
            val reg = payload.first().toInt()
            val prior = regs.getValue(reg)
            val value = when (payload[4].toInt()) {
                0x52 -> prior
                0x57 -> {
                    assertTrue(reg !in setOf(0x66, 1))
                    regs[reg] = payload.copyOfRange(6,10)
                    byteArrayOf(3,0,0,0)
                }
                else -> error("Unexpected command")
            }
            return (payload.copyOf(6) + value).also { assertTrue(matches(it)) }
        }
    }
}
