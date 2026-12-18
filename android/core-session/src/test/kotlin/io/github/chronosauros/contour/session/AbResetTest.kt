package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

class AbResetTest {
    @Test fun microOnlyTemporaryFramesAndRestoresAWithoutVerified() = runTest {
        val f = HubFixture(this)
        val link = f.walk()
        f.attach(f.usb("crinear-protocol-micro"), link)
        assertIs<SendResult.Completed>(f.send.send(curve, f.slot, f.epoch, true))
        val before = f.read.fingerprint
        val ab = f.hub.ab
        link.sent.clear()
        refused(PLATFORM_BLOCKED) { ab.switchRam(true, f.epoch, false) }
        assertTrue(link.sent.isEmpty())
        assertIs<VerificationResult.UnverifiedTempRam>(ab.switchRam(true, f.epoch, true))
        assertEquals(AbState.Active(AbMode.RAM, true), f.hub.uiState.value.ab)
        assertIs<VerificationResult.UnverifiedTempRam>(f.hub.uiState.value.verification)
        val count = link.sent.size
        assertTrue(count > 0)
        ab.exit(f.epoch, true)
        assertIs<AbState.Idle>(f.hub.uiState.value.ab)
        assertIs<VerificationResult.UnverifiedTempRam>(f.hub.uiState.value.verification)
        assertEquals(count * 2, link.sent.size)
        link.sent.forEach {
            val frame = WireFrame(TransportKind.USB_HID, 75, it)
            assertEquals(FrameClass.TEMP_RAM, Families[FamilyId.WALKPLAY].classifyFrame(link.d, frame))
        }
        assertTrue(link.sent.none { it[1].toInt() == 1 })
        assertEquals(before, ReadFlow(f.hub).read(f.epoch).fingerprint)
    }

    @Test fun passFiltersAndUnprovenDevicesRefusedBeforeTemporaryTx() = runTest {
        for (type in listOf(FilterType.LOW_PASS, FilterType.HIGH_PASS)) {
            val f = HubFixture(this)
            val link = f.walk()
            f.attach(f.usb("crinear-protocol-micro"), link)
            val pass = curve.copy(bands = listOf(curve.bands.single().copy(type = type, gainDb = 0.0)))
            assertIs<SendResult.Completed>(f.send.send(pass, f.slot, f.epoch, true))
            assertTrue(f.read.bands.any { it.type == type })
            link.sent.clear()
            assertEquals(AbMode.NONE, f.hub.uiState.value.capabilities?.abMode)
            refused(RAM_AB_NOT_PROVEN) { f.hub.ab.switchRam(true, f.epoch, true) }
            assertTrue(link.sent.isEmpty())
        }
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb("fiio-ka15"), link)
        refused(RAM_AB_NOT_PROVEN) { f.hub.ab.switchRam(true, f.epoch, true) }
        refused(PLATFORM_BLOCKED) { f.hub.ab.setSlotOptIn(true, f.epoch, true) }
        refused(PLATFORM_BLOCKED) { f.hub.ab.prepareSlots(f.epoch, true, true) }
        assertTrue(link.writes.isEmpty())
    }

    @Test fun futureOptInPolicyUsesOneSaveThenOnlyUserSelectsAndNeverOverwritesOccupiedB() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb("fiio-ka15"), link)
        val a = f.slot
        val b = SlotRef(9, SlotKind.USER)
        val store = MemoryAbOptInStore()
        // The shipping binder requires NONE. Exercise the future policy separately
        // with real KA15 I/O and guard, leaving both the catalogue and binder intact.
        val record = f.catalog.record("fiio-ka15")
        val future = record.copy(ab = record.ab.copy(mode = AbMode.SLOT_OPT_IN))
        suspend fun prepare(policy: DeviceRecord = future) = f.hub.run(f.epoch) {
            SlotComparison.prepare(f.hub, it, policy, store, true, true)
        }
        refused(PLATFORM_BLOCKED) { prepare() }
        store.set(record.id, true)
        refused(PLATFORM_BLOCKED) { prepare(record) }
        assertTrue(link.writes.isEmpty())
        suspend fun send(slot: SlotRef, db: Double, gain: Double) {
            val profile = fullCurve.copy(preampDb = db, bands = fullCurve.bands.map { it.copy(gainDb = gain) })
            val result = assertIs<SendResult.Completed>(f.send.send(profile, slot, f.epoch, true))
            assertIs<VerificationResult.Verified>(result.verification)
        }
        send(b, 0.0, -2.0)
        send(a, -2.0, -3.0)
        link.writes.clear()
        refused(FINGERPRINT_MISMATCH) { prepare() }
        assertEquals(a, f.slot)
        assertTrue(link.writes.all { it.first == 22 })
        send(b, 0.0, 0.0)
        f.hub.slots.selectSlot(a, f.epoch, true)
        link.writes.clear()
        val pair = prepare()
        assertEquals(b, f.slot)
        assertEquals(-2.0, f.read.preampDb)
        assertTrue(f.read.bands.all { it.gainDb == 0.0 })
        assertEquals(1, link.writes.count { it.first == 25 })
        link.writes.clear()
        f.hub.run(f.epoch) { c ->
            refused(PLATFORM_BLOCKED) { pair.switch(f.hub, c, false, false) }
            pair.switch(f.hub, c, false, true)
            pair.switch(f.hub, c, true, true)
            pair.switch(f.hub, c, false, true)
        }
        prepare()
        assertEquals(listOf(7, 9, 7, 9).map { 22 to it }, link.writes)
    }

    @Test fun microStoresBeforeClearAndRestoresWithANewGesture() = runTest {
        val f = HubFixture(this)
        val link = f.walk().apply { gain = -3 }
        f.attach(f.usb("crinear-protocol-micro").copy(serial = "private-id"), link)
        val flow = f.hub.reset
        val start = f.read
        assertTrue(f.hub.uiState.value.capabilities!!.canReset)
        refused(PLATFORM_BLOCKED) { flow.captureBackup(f.epoch, false) }
        val copy = flow.captureBackup(f.epoch, true)
        assertContentEquals(copy.bytes(), f.backups.read(start.unit.recordId))
        assertFalse("private-id" in copy.bytes().decodeToString())
        refused(PLATFORM_BLOCKED) { flow.factoryClear(copy, f.epoch, false) }
        assertTrue(link.sent.isEmpty())
        assertTrue(assertIs<ResetState.ReadyToRestore>(flow.factoryClear(copy, f.epoch, true)).changes.isNotEmpty())
        assertEquals(0, link.gain)
        refused(PLATFORM_BLOCKED) { flow.restore(copy, f.epoch, false) }
        val report = flow.restore(copy, f.epoch, true)
        assertTrue(report.ok)
        assertTrue(report.lines.isNotEmpty())
        assertEquals(start.fingerprint, f.read.fingerprint)
        assertIs<ResetState.Restored>(f.hub.uiState.value.reset)
        refused(TOKEN_USED) { flow.restore(copy, f.epoch, true) }
    }

    @Test fun ka15AndMelodyOfferResetInReleaseButRequireConsentBeforeAnyTransfer() = runTest {
        for (id in listOf("fiio-ka15", "snowsky-melody")) {
            val f = HubFixture(this, channel = ReleaseChannel.RELEASE)
            val link = f.fiio(id)
            f.attach(f.usb(id), link)
            link.events.clear()
            val caps = assertNotNull(f.hub.uiState.value.capabilities)
            assertTrue(caps.canReset && caps.resetPolicy.enabled && caps.resetPolicy.proven, id)
            refused(PLATFORM_BLOCKED) { f.hub.reset.captureBackup(f.epoch, false) }
            assertTrue(link.events.isEmpty(), id)
        }
    }

    // Owner decision D241: beta 2 ships without FACTORY RESET on KA15 and Melody, as beta 1 did.
    @Test fun ka15AndMelodyResetHiddenAndBlockedBeforeAnyTransferInBeta() = runTest {
        for (id in listOf("fiio-ka15", "snowsky-melody")) {
            val f = HubFixture(this, channel = ReleaseChannel.BETA)
            val link = f.fiio(id)
            f.attach(f.usb(id), link)
            link.events.clear()
            val caps = assertNotNull(f.hub.uiState.value.capabilities)
            assertFalse(caps.canReset || caps.resetPolicy.offered || caps.resetPolicy.enabled, id)
            refused(PLATFORM_BLOCKED) { f.hub.reset.captureBackup(f.epoch, true) }
            assertTrue(link.events.isEmpty(), id)
        }
    }

    @Test fun ka15RequiresAnObservedReplugAndFreshRestoreGesture() = runTest {
        val f = HubFixture(this, channel = ReleaseChannel.REVIEW)
        val link = f.fiio()
        val e = f.usb("fiio-ka15")
        f.attach(e, link)
        val start = f.read
        val epoch = f.epoch
        val flow = f.hub.reset
        val copy = flow.captureBackup(epoch, true)
        assertIs<ResetState.AwaitingReplug>(flow.factoryClear(copy, epoch, true))
        assertEquals("set 33", link.events.last())
        f.show(e)
        assertIs<HubState.AwaitingReturn>(f.state)
        f.show()
        f.attach(f.usb("fiio-ka15", "return"), link)
        assertIs<ResetState.ReadyToRestore>(f.hub.uiState.value.reset)
        assertEquals(epoch + 1, f.epoch)
        refused(EPOCH_MISMATCH) { flow.restore(copy, epoch, true) }
        val report = flow.restore(copy, f.epoch, true)
        assertTrue(report.ok)
        assertTrue(report.lines.isNotEmpty())
        assertEquals(start.fingerprint, f.read.fingerprint)
        assertEquals(1, link.writes.count { it.first == 33 })
        assertEquals(3, link.writes.count { it.first == 25 })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun expiredManualReplugCannotReadOldHandleOrRestoreOnReplacement() = runTest {
        val f = HubFixture(this, channel = ReleaseChannel.REVIEW)
        val link = f.fiio()
        val e = f.usb("fiio-ka15")
        f.attach(e, link)
        val flow = f.hub.reset
        val copy = flow.captureBackup(f.epoch, true)
        flow.factoryClear(copy, f.epoch, true)
        advanceTimeBy(60_001)
        runCurrent()
        f.show(e)
        assertIs<ResetState.Invalidated>(f.hub.uiState.value.reset)
        assertEquals(FailureCode.TIMEOUT, f.hub.uiState.value.failure?.code)
        assertEquals("set 33", link.events.last())
        assertEquals(1, f.opens.size)
        f.show()
        val replacement = f.fiio()
        f.attach(f.usb("fiio-ka15", "replacement"), replacement)
        refused(TOKEN_USED) { flow.restore(copy, f.epoch, true) }
        assertTrue(replacement.writes.isEmpty())
    }

    @Test fun ka15AmbiguityOrSerialLossInvalidatesResetBeforeComparison() = runTest {
        for (ambiguous in listOf(false, true)) {
            val f = HubFixture(this, channel = ReleaseChannel.REVIEW)
            val e = f.usb("fiio-ka15").copy(serial = "known")
            f.attach(e, f.fiio())
            val flow = f.hub.reset
            val copy = flow.captureBackup(f.epoch, true)
            flow.factoryClear(copy, f.epoch, true)
            f.show()
            val back = f.usb("fiio-ka15", "other")
            val fresh = f.fiio()
            if (ambiguous) f.show(e, back) else f.attach(back, fresh)
            assertIs<ResetState.Invalidated>(f.hub.uiState.value.reset)
            assertTrue(fresh.writes.isEmpty())
        }
    }

    @Test fun ktUnsupportedAndChangedCopyOrStateBlocksClear() = runTest {
        val f = HubFixture(this)
        val kt = KtTestLink()
        f.attach(f.usb("jcally-jm12"), kt)
        refused(FRAME_FORBIDDEN) { f.hub.reset.captureBackup(f.epoch, true) }
        assertTrue(kt.tx.all { it.second == 0x52 })
        val link = f.walk()
        f.attach(f.usb("crinear-protocol-micro"), link)
        val flow = f.hub.reset
        val copy = flow.captureBackup(f.epoch, true)
        f.backups.save(copy.unit.recordId, copy.bytes() + 0)
        refused(FINGERPRINT_MISMATCH) { flow.factoryClear(copy, f.epoch, true) }
        val next = flow.captureBackup(f.epoch, true)
        link.gain = -4
        refused(FINGERPRINT_MISMATCH) { flow.factoryClear(next, f.epoch, true) }
        assertIs<ResetState.Invalidated>(f.hub.uiState.value.reset)
        assertTrue(link.sent.isEmpty())
    }
}
