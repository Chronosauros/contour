@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.storage.*
import io.github.chronosauros.contour.session.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class ContainerSessionIntegrationTest {
    @get:Rule val folder = TemporaryFolder()
    private val catalog = realCatalog()
    private val id = "crinear-protocol-micro"
    private val micro = Micro()
    private val endpoint get() = catalog.record(id).transports.single().usb!!.let {
        AttachedEndpoint(PhysicalEndpointId(HANDLE), TransportKind.USB_HID, true, it.vid, it.pid,
            it.productName, SERIAL, localUnitKey = LocalUnitKeys(folder.root).digest(SERIAL))
    }
    private var closes = 0
    private var finishes = 0

    private fun TestScope.container(channel: ReleaseChannel, devices: DeviceCatalog = catalog) = ContourAppContainer(
        devices, channel,SessionStores(folder.root), Clock { testScheduler.currentTime },
        LinkOpener { e ->
            check(e.transport == TransportKind.USB_HID)
            object : OpenedLink {
                override val link = DeviceLink.UsbHid(micro)
                override fun onOperationFinished() { finishes++ }
                override fun close() { closes++ }
            }
        }, scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
    )

    @Test fun compiledCatalogKeepsBetaOutOfRelease() = runTest {
        // The PJ3 is put back in the Beta, so the gate has a record to hold whatever the catalogue ships.
        val staged = betaCatalog()
        val stable = container(ReleaseChannel.RELEASE, staged)
        val beta = container(ReleaseChannel.BETA, staged)
        val releaseIds = stable.visibleEntries.map { it.id }
        val betaIds = beta.visibleEntries.map { it.id }
        fun ids(vararg stages: Stage) = staged.entries.filter { it.stage in stages }.map { it.id }.sorted()
        assertEquals(ids(Stage.STABLE), releaseIds.sorted())
        assertEquals(ids(Stage.STABLE, Stage.BETA), betaIds.sorted())
        assertTrue("jcally-pj3" in betaIds)
        assertFalse("jcally-pj3" in releaseIds)
        assertEquals(0, micro.reads)
        stable.dispose()
        beta.dispose()
    }

    @Test fun sendAbResetScanAndRestartUseRealFilesAndNoHardware() = runTest {
        val root = folder.root
        val app = container(ReleaseChannel.BETA)
        val hub = app.hub
        app.start()
        app.start()
        val usb = endpoint
        app.simulate(usb.transport, listOf(usb))
        runCurrent()
        val first = assertIs<HubState.Connected>(hub.state.value)
        assertEquals(1, finishes)
        val slot = assertNotNull(first.dacState?.activeSlot)
        val epoch = first.epoch
        // A second transport appearing must not drop the USB session.
        app.simulate(TransportKind.BT_RFCOMM, listOf(AttachedEndpoint(PhysicalEndpointId("paired"),
            TransportKind.BT_RFCOMM, true, name = "RETRO NANO")))
        runCurrent()
        assertEquals(first, hub.state.value)
        val curve = Profile("p", "Jazz", bands = listOf(Band("peak", FilterType.PEAK, 1000.0, -3.0, 1.0)),
            preampDb = -3.0, createdAt = 0, updatedAt = 0)
        micro.beforeWrite = {
            assertNotNull(AndroidJournalStore(root).read())
            privateFiles(root)
        }
        val sent = assertIs<SendResult.Completed>(app.send.send(curve, slot, epoch, true))
        assertEquals(2, finishes)
        val expected = assertIs<VerificationResult.Verified>(sent.verification).state
        assertNull(app.stores.journal.read())
        assertIs<VerificationResult.UnverifiedTempRam>(hub.ab.switchRam(true, epoch, true))
        hub.ab.exit(epoch, true)
        val backup = hub.reset.captureBackup(epoch, true)
        assertContentEquals(backup.bytes(), AndroidBackupStore(root).read(id))
        assertIs<ResetState.ReadyToRestore>(hub.reset.factoryClear(backup, epoch, true))
        assertTrue(hub.reset.restore(backup, epoch, true).ok)
        assertEquals(expected.fingerprint, assertIs<HubState.Connected>(hub.state.value).dacState?.fingerprint)
        hub.slots.renameLocal(slot.index, "Jazz", epoch)
        val scan = hub.slots.scan(epoch)
        assertEquals(expected.fingerprint, scan.fingerprints[slot.index])
        app.stores.optIn.set(id, true)
        privateFiles(root)
        app.dispose()
        assertEquals(1, closes)

        // Simulate process loss with the previous target still on disk, before journal.finish().
        AndroidJournalStore(root).write(PendingWriteRecord(id, "usb-hid", slot.index, expected.fingerprint,
            PendingKind.PROFILE, testScheduler.currentTime, 500, localUnitKey = usb.localUnitKey, requiresKey = true))
        val count = micro.writes
        val next = container(ReleaseChannel.BETA)
        next.start()
        next.simulate(usb.transport, listOf(endpoint.copy(id = PhysicalEndpointId("fresh"))))
        runCurrent()
        val cold = assertIs<HubState.Connected>(next.hub.state.value)
        assertIs<VerificationResult.Verified>(cold.reconciled)
        assertEquals(expected, cold.dacState)
        assertEquals(count, micro.writes)
        assertNull(next.stores.journal.read())
        assertEquals(scan, next.stores.ledger.read(id, "usb-hid"))
        assertTrue(next.stores.optIn.enabled(id))
        assertContentEquals(backup.bytes(), next.stores.backups.read(id))
        assertIs<ResetState.Idle>(next.hub.uiState.value.reset)
        privateFiles(root)
        next.simulate(usb.transport, emptyList())
        next.simulate(usb.transport, listOf(usb))
        runCurrent()
        assertTrue(assertIs<HubState.Connected>(next.hub.state.value).epoch > cold.epoch)
        next.dispose()
        assertEquals(3, closes)
    }

    /** Stateful device-side register bank. All protocol and authorization decisions stay in the hub. */
    private class Micro : ReportLink {
        override val capabilities = LinkCapabilities(false, true)
        private val bank = io.github.chronosauros.contour.core.native.microBank(realCatalog().bind("crinear-protocol-micro", ReleaseChannel.RELEASE))
        private var gain = 0
        var reads = 0
        var writes = 0
        var beforeWrite: (() -> Unit)? = null
        override suspend fun pause(ms: Int) {}
        override suspend fun getReport(reportId: Int, kind: ReportKind) = error("No GET_REPORT")
        override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
            assertEquals(75, reportId)
            assertEquals(ReportKind.OUTPUT, kind)
            if (writes++ == 0) beforeWrite?.invoke()
            when (payload[1].toInt()) {
                9 -> bank[payload[4].toInt()] = payload.copyOf()
                3 -> gain = payload[4].toInt()
            }
        }
        override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                     matches: (ByteArray) -> Boolean): ByteArray {
            reads++
            val cmd = payload[1].toInt() and 255
            fun reply(vararg args: Int) = ByteArray(63).also { b ->
                listOf(128, cmd, *args.toTypedArray()).forEachIndexed { i, v -> b[i] = v.toByte() }
            }
            val result = when (cmd) {
                12 -> reply(0, 48, 46, 49)
                3 -> reply(2, 0, gain)
                9 -> bank[payload[4].toInt()].copyOf().also { it[0] = 128.toByte(); it[2] = 0 }
                17 -> reply(1, 1)
                22 -> reply(4, payload[3].toInt(), 0, 0)
                else -> reply(2, 0, 0)
            }
            assertTrue(matches(result), "command $cmd")
            return result
        }
    }
}
