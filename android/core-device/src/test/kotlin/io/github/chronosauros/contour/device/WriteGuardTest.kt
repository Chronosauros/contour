package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.device.FrameClass.*
import io.github.chronosauros.contour.device.GuardedWriteOutcome.*
import io.github.chronosauros.contour.device.VerificationPolicy.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WriteGuardTest {
    @Test fun controlGetLogsOnlySetupAndReturnedBytesAndSetNeedsASetting() = runSync {
        with(GuardFixture()) {
            val get = ClassRequest(0xa1, 1, 0x0201, 0x0a00, 2)
            assertEquals(2, hid.classRequest(get))
            assertEquals("80ff", get.data.toHexString())
            assertEquals(listOf("A1010102000A0200", "80FF"), guard.log.snapshot().map { it.hex })
            assertEquals(WireDirection.RX, guard.log.snapshot().last().direction)
            val set = ClassRequest(0x21, 1, 0x0201, 0x0a00, get.data)
            assertFailsWith<IllegalArgumentException> { hid.classRequest(set.copy(length = 1)) }
            assertEquals(READ_ONLY_TRANSPORT, assertFailsWith<WriteRefusedException> { hid.classRequest(set) }.code)
            control = set
            assertEquals(SETTING_NOT_WRITABLE, assertFailsWith<WriteRefusedException> { apply() }.code)
            setting("gain")
            assertEquals("21010102000A020080FF", guard.log.snapshot().last().hex)
            assertEquals(listOf("control", "control"), events)
        }
    }

    @Test fun appliesWithGapAndComparesAReadOnlyReadback() = runSync {
        with(GuardFixture()) {
            val result = assertIs<Completed>(apply())
            assertEquals(VerificationResult.Verified(readBack), result.verification)
            assertEquals(1, reads)
            assertEquals(2, framesSent)
            assertEquals(listOf("WRITE", "pause 10", "SAVE"), events)
            assertEquals(listOf("01", "03"), guard.log.snapshot().map { it.hex })
            assertEquals(READ_ONLY_TRANSPORT, assertFailsWith<WriteRefusedException> { emit(SAVE) }.code)
            assertEquals(2, framesSent)
        }
    }

    @Test fun skipRequiresBothTheQuantizedProfileAndTheActiveSlot() = runSync {
        with(GuardFixture()) {
            assertEquals(SkippedIdentical, apply(current = readBack))
            assertEquals(0, framesSent)
            assertTrue(events.isEmpty())
            assertIs<Completed>(apply(current = readBack.copy(activeSlot = null)))
            assertEquals(2, framesSent)
        }
    }

    @Test fun cannotReportVerifiedOnMismatchOrUnitChange() = runSync {
        with(GuardFixture()) {
            readBack = before
            assertIs<VerificationResult.Mismatch>(assertIs<Completed>(apply()).verification)
            readBack = before.copy(unit = unit.copy(serial = "other"))
            assertIs<VerificationResult.NotConfirmed>(assertIs<Completed>(apply()).verification)
        }
    }

    @Test fun driverCannotSubstituteAStateOrWaivePersistentVerification() = runSync {
        with(GuardFixture()) {
            verification = VerificationResult.Verified(before)
            assertIs<VerificationResult.NotConfirmed>(assertIs<Completed>(apply()).verification)
            verification = VerificationResult.UnverifiedTempRam
            assertIs<VerificationResult.NotConfirmed>(assertIs<Completed>(apply()).verification)
        }
    }

    @Test fun rejectsStaleEpochEvenOnAnIdenticalPlan() = runSync {
        with(GuardFixture()) {
            refused(EPOCH_MISMATCH) { apply(approval = token().copy(epoch = 6), current = readBack) }
            refused(EPOCH_MISMATCH) {
                guard.applyWrite(token().copy(epoch = 8), 8, unit, transport, platform, plan, before, session)
            }
        }
    }

    @Test fun rejectsAnotherUnitRouteOrSession() = runSync {
        with(GuardFixture()) {
            refused(UNIT_MISMATCH) { apply(approval = token().copy(unit = unit.copy(serial = "other"))) }
            refused(UNIT_MISMATCH) { apply(current = before.copy(unit = unit.copy(routeId = "other"))) }
            refused(UNIT_MISMATCH) { apply(via = GuardFixture().session) }
        }
    }

    @Test fun rejectsDifferentTargetOrFingerprintAndReuse() = runSync {
        with(GuardFixture()) {
            refused(SLOT_MISMATCH) { apply(approval = token(slot = 4)) }
            refused(FINGERPRINT_MISMATCH) { apply(approval = token("other")) }
            val approval = token()
            assertEquals(SkippedIdentical, apply(approval = approval, current = readBack))
            refused(TOKEN_USED) { apply(approval = approval) }
        }
    }

    @Test fun protectsStockBypassAndFakeUserSlotsForWritesAndSelection() = runSync {
        with(GuardFixture()) {
            for (target in listOf(SlotRef(1, SlotKind.STOCK), SlotRef(0, SlotKind.BYPASS),
                SlotRef(1, SlotKind.USER), SlotRef(8, SlotKind.USER), SlotRef(3, SlotKind.STOCK))) {
                refused(SLOT_NOT_USER) { apply(plan.copy(slot = target)) }
                refused(SLOT_NOT_USER) { select(target) }
            }
        }
    }

    @Test fun aDeclaredPresetCanOnlyBeSelectedNeverWritten() = runSync {
        val preset = SlotRef(1, SlotKind.STOCK)
        with(GuardFixture(presets = setOf(1))) {
            refused(SLOT_NOT_USER) { apply(plan.copy(slot = preset)) }
            // Not declared, or not named as a factory bank: still refused.
            for (target in listOf(SlotRef(2, SlotKind.STOCK), SlotRef(1, SlotKind.USER), SlotRef(0, SlotKind.BYPASS))) {
                refused(SLOT_NOT_USER) { select(target) }
            }
            readBack = before.copy(activeSlot = preset)
            assertIs<VerificationResult.Verified>(select(preset))
            val actual = session.readState()
            val sent = framesSent
            for (write in listOf<suspend () -> Unit>({ apply(plan.copy(slot = preset), current = actual) },
                { ram(token(WriteGuard.tempFingerprint(emptyList()), 1)) })) {
                assertEquals(SLOT_NOT_USER, assertFailsWith<WriteRefusedException> { write() }.code)
            }
            assertEquals(sent, framesSent)
        }
    }

    @Test fun onlyAnActualFactoryReadCanAuthorizeADeviceSettingOnAPreset() = runSync {
        with(GuardFixture()) {
            val stock = SlotRef(1, SlotKind.STOCK)
            val fp = WriteGuard.settingFingerprint("gain", 1)
            suspend fun change(state: DacState, approval: ActionToken = token(fp, state.activeSlot?.index)) =
                guard.writeSetting(approval, 7, unit, transport, platform, "gain", 1, state, session,
                    quietAudioConfirmed = true)
            for (invalid in listOf(SlotRef(0, SlotKind.BYPASS), SlotRef(0, SlotKind.STOCK),
                SlotRef(3, SlotKind.STOCK), SlotRef(8, SlotKind.STOCK), SlotRef(1, SlotKind.USER))) {
                readBack = before.copy(activeSlot = invalid)
                refused(SLOT_NOT_USER) { change(session.readState()) }
            }
            readBack = before.copy(activeSlot = stock)
            val actual = session.readState()
            refused(SLOT_NOT_USER) { change(actual.copy()) }
            refused(SLOT_MISMATCH) { change(before) }
            refused(SLOT_MISMATCH) { change(actual, token(fp, 2)) }
            refused(FINGERPRINT_MISMATCH) { change(actual, token("different", 1)) }
            refused(SLOT_NOT_USER) { apply(plan.copy(slot = stock), current = actual) }
            refused(SLOT_NOT_USER) { select(stock) }
            refused(PLATFORM_BLOCKED) {
                guard.writeSetting(token(fp, 1), 7, unit, transport, platform, "gain", 1, actual, session)
            }
            val approval = token(fp, 1)
            readBack = actual.copy(settings = mapOf("gain" to 1))
            assertIs<VerificationResult.Verified>(assertIs<Completed>(change(actual, approval)).verification)
            assertEquals(TOKEN_USED, assertFailsWith<WriteRefusedException> { change(readBack, approval) }.code)
            assertEquals(listOf("SETTING"), events)
        }
    }

    @Test fun rejectsForbiddenTxOnBothLinksAndRestoresReadOnlyAfterFailure() = runSync {
        for (packet in listOf(false, true)) with(GuardFixture(packet = packet)) {
            writes = listOf(FORBIDDEN)
            refused(FRAME_FORBIDDEN) { apply() }
            for (type in listOf(WRITE, TEMP_RAM, SAVE, SETTING)) {
                refused(READ_ONLY_TRANSPORT) { emit(type) }
            }
        }
    }

    @Test fun requestsAndClassRequestsCannotBypassClassification() = runSync {
        with(GuardFixture()) {
            refused(FRAME_FORBIDDEN) { hid.request(1, bytes(FORBIDDEN), 10) { true } }
            refused(READ_ONLY_TRANSPORT) { hid.request(1, bytes(SETTING), 10) { true } }
            refused(FRAME_FORBIDDEN) { hid.classRequest(ClassRequest(0x21, 1, 0x0201, 0x0A00, 2)) }
        }
    }

    @Test fun probeAlwaysReceivesAReadOnlyLink() = runSync {
        with(GuardFixture()) {
            val driver = object : FamilyDriver by this {
                override suspend fun probe(link: ReportLink): ProbeResult? {
                    link.send(1, ReportKind.OUTPUT, bytes(WRITE))
                    return null
                }
            }
            refused(READ_ONLY_TRANSPORT) { WriteGuard.probe(driver, bind(record), this, guard.log) }
        }
    }

    @Test fun refusesUnprovenOrDisabledRamBeforeCallingTheLink() = runSync {
        for (ab in listOf(AbSpec(RamWriteStatus.PROVEN, AbMode.SLOT_OPT_IN, "test"),
            AbSpec(RamWriteStatus.PROVEN, AbMode.RAM)) +
            RamWriteStatus.entries.filter { it != RamWriteStatus.PROVEN }.map { AbSpec(it, AbMode.RAM, "test") }) {
            with(GuardFixture { it.copy(ab = ab) }) {
                refused(RAM_AB_NOT_PROVEN) { ram() }
            }
        }
    }

    @Test fun tempRamRefusesAllPersistentClassesAndDifferentApproval() = runSync {
        for (packet in listOf(false, true)) with(GuardFixture(packet = packet)) {
            session.readState()
            refused(FINGERPRINT_MISMATCH) { ram(token("changed bands")) }
            refused(SLOT_MISMATCH) { ram(token(slot = 2)) }
            for (type in listOf(WRITE, SAVE, SETTING)) {
                temp = type
                refused(PERSISTENT_FRAME_IN_TEMP_RAM) { ram() }
            }
            temp = TEMP_RAM
            assertEquals(TempResult(1), ram())
            assertEquals(1, reads)
            assertEquals(listOf("TEMP_RAM"), events)
        }
    }

    @Test fun tempRamRequiresAnObservedUserSlotOnSlottedDevices() = runSync {
        with(GuardFixture()) {
            refused(SLOT_MISMATCH) { ram() }
            readBack = before.copy(activeSlot = null)
            session.readState()
            refused(SLOT_MISMATCH) { ram(token(WriteGuard.tempFingerprint(emptyList()), null)) }
            readBack = before.copy(activeSlot = SlotRef(1, SlotKind.STOCK))
            session.readState()
            refused(SLOT_NOT_USER) { ram(token(WriteGuard.tempFingerprint(emptyList()), 1)) }
        }
    }

    @Test fun readOnlyRoutesStateAndAlternateIdsBlockEveryMutation() = runSync {
        for (fixture in listOf(GuardFixture(readOnly = true), GuardFixture(alternate = true))) with(fixture) {
            session.readState()
            refused(READ_ONLY_TRANSPORT) { apply() }
            refused(READ_ONLY_TRANSPORT) { ram() }
            refused(READ_ONLY_TRANSPORT) { select(slot) }
            refused(READ_ONLY_TRANSPORT) { setting("gain") }
        }
        with(GuardFixture()) {
            refused(READ_ONLY_TRANSPORT) { apply(current = before.copy(readOnly = true)) }
        }
    }

    @Test fun platformLimitsCoverSettingsEqSlotAndRam() = runSync {
        val restrictions = mapOf("web" to setOf("ember-filter", "write", "no-select-slot", "temp-ram"))
        with(GuardFixture(platform = "web", limits = restrictions)) {
            session.readState()
            refused(PLATFORM_BLOCKED) { setting("ember-filter") }
            refused(PLATFORM_BLOCKED) { apply() }
            refused(PLATFORM_BLOCKED) { select(slot) }
            refused(PLATFORM_BLOCKED) { ram() }
            refused(PLATFORM_BLOCKED) { guard.applyWrite(token(), 7, unit, transport, "android", plan, before, session) }
        }
    }

    @Test fun settingsAndSelectionRequireTheirOwnApprovalAndReadback() = runSync {
        with(GuardFixture()) {
            refused(SETTING_NOT_WRITABLE) { setting("unknown") }
            refused(FINGERPRINT_MISMATCH) { setting("gain", token(WriteGuard.settingFingerprint("gain", 2))) }
            refused(EPOCH_MISMATCH) { select(slot, token().copy(epoch = 6)) }
            refused(EPOCH_MISMATCH) { setting("gain", token().copy(epoch = 6)) }
            refused(FINGERPRINT_MISMATCH) { select(slot, token()) }
            readBack = before.copy(settings = mapOf("gain" to 2))
            val different = assertIs<VerificationResult.Mismatch>(assertIs<Completed>(setting("gain")).verification)
            assertEquals(readBack, different.readBack)
            readBack = before.copy(settings = mapOf("gain" to 1))
            assertIs<VerificationResult.Verified>(assertIs<Completed>(setting("gain")).verification)
            assertIs<VerificationResult.Verified>(select(slot))
            assertEquals(3, reads)
            assertEquals(listOf("SETTING", "pause 10", "SETTING", "pause 10", "SETTING"), events)
        }
    }

    @Test fun persistentWriteRequiresAUsableVerificationPolicy() = runSync {
        with(GuardFixture()) {
            for (policy in listOf(PLATFORM_UNVERIFIABLE, RAM_TEMPORARY_NO_READ_BACK, RECONNECT_THEN_VERIFY)) {
                refused(UNVERIFIABLE_PLATFORM) { apply(plan.copy(verification = policy)) }
            }
        }
    }

    @Test fun plannedReturnIsRegisteredBeforeTxAndNeverImmediatelyVerified() = runSync {
        with(GuardFixture { it.copy(persistence = PersistenceSpec(WriteMode.SAVE_DISCONNECTS)) }) {
            refused(UNVERIFIABLE_PLATFORM) { apply() }
            val departure = Departure.Planned(setOf(RouteMatcher(record.id, setOf("usb", "alt"))),
                1000, ExpectedState(slot.index, plan.fingerprint))
            val reconnect = plan.copy(verification = RECONNECT_THEN_VERIFY, plannedDeparture = departure)
            refused(UNVERIFIABLE_PLATFORM) { apply(reconnect.copy(fingerprint = "different")) }
            assertEquals(departure, assertIs<AwaitingReturn>(apply(reconnect)).departure)
            assertEquals(listOf("expect return", "WRITE", "pause 10", "SAVE"), events)
            assertEquals(0, reads)
        }
    }

    @Test fun logKeepsEveryCandidateIncludingUnmatchedRxAndDropsIdentity() = runSync {
        with(GuardFixture()) {
            hid.request(2, bytes(READ), 100) { it.single() == 9.toByte() }
            hid.getReport(3, ReportKind.FEATURE)
            assertEquals(listOf("00", "08", "09", "0A"), guard.log.snapshot().map { it.hex })
            assertEquals(listOf(2, 2, 2, 3), guard.log.snapshot().map { it.reportId })
            assertEquals(listOf("TX", "RX", "RX", "RX"), guard.log.snapshot().map { it.direction.name })
            assertTrue(guard.log.export().startsWith("# contour-log v1\nTX 0200 # USB_HID\n"))
            assertFalse(guard.log.export().contains("synthetic"))
            assertFalse(unit.toString().contains("synthetic"))
            assertNull(unit.sanitizedForReport().serial)
        }
    }

    @Test fun packetLinkHonorsPartialPausesAndLogsBothDirections() = runSync {
        with(GuardFixture(packet = true)) {
            writes = listOf(WRITE)
            apply()
            bt.pause(4)
            bt.read(50)
            apply()
            assertEquals(listOf("WRITE", "pause 4", "read", "pause 6", "WRITE"), events)
            assertEquals(listOf("01", "0B", "01"), guard.log.snapshot().map { it.hex })
            assertTrue(guard.log.snapshot().all { it.reportId == null && it.transport == TransportKind.BT_RFCOMM })
        }
    }

    @Test fun replayKeepsWholeFramesAndOnlyCompletedPausesAcrossOperations() = runSync {
        for (packet in listOf(false, true)) with(GuardFixture(packet = packet)) {
            writes = listOf(WRITE, SAVE)
            apply()
            if (packet) bt.pause(4) else hid.pause(4)
            apply()
            val replay = guard.log.replay()
            val parsed = kotlinx.serialization.json.Json.parseToJsonElement(replay.toString())
            assertEquals(guard.log.snapshot(), WireReplayFormat.decode(parsed as kotlinx.serialization.json.JsonObject))
            assertEquals(listOf(0L, 10L, 10L, 10L), guard.log.snapshot().map { it.gapMs })
            assertTrue(guard.log.snapshot().all { it.mode == WireMode.PERSISTENT })
            assertEquals(listOf(WRITE, SAVE, WRITE, SAVE), guard.log.snapshot().map { it.op })
            assertFalse("synthetic" in replay.toString())
        }
        val log = WireRingLog(120)
        repeat(121) { log.record(WireDirection.RX, WireFrame(TransportKind.USB_HID, it, ByteArray(64) { -1 })) }
        val entries = WireReplayFormat.decode(log.replay())
        assertEquals(120, entries.size)
        assertEquals(1, entries.first().reportId)
        assertTrue(entries.all { it.hex == "FF".repeat(64) })
    }

    @Test fun diagnosticRedactionPreservesLocalCaptureAndPayloadLength() {
        val log = WireRingLog()
        val frame = WireFrame(TransportKind.USB_HID, 1, "xPRIVATEy".encodeToByteArray())
        log.record(WireDirection.TX, frame, privateBytes = 1..7)
        assertEquals(frame.toHexString(), log.snapshot().single().hex)
        assertEquals("78" + "00".repeat(7) + "79", WireReplayFormat.decode(log.replay()).single().hex)
        assertFalse(frame.toHexString() in log.export())
    }

    @Test fun ringSnapshotsCopyHexAndPreserveChronologicalOrder() {
        val log = WireRingLog(2)
        val frame = WireFrame(TransportKind.USB_HID, 1, byteArrayOf(0, -1))
        val copy = frame.copy(bytes = frame.bytes.copyOf())
        assertEquals(frame, copy)
        assertEquals(frame.hashCode(), copy.hashCode())
        log.record(WireDirection.TX, frame)
        val first = log.snapshot()
        frame.bytes[0] = 1
        log.record(WireDirection.RX, frame)
        log.record(WireDirection.TX, copy)
        assertEquals("00FF", first.single().hex)
        assertEquals(listOf("01FF", "00FF"), log.snapshot().map { it.hex })
        assertFailsWith<IllegalArgumentException> { WireRingLog(0) }
    }
}
