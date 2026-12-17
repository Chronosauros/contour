package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*
import kotlin.test.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class MoondropGen1FamilyDriverTest {
    private val driver = MoondropGen1FamilyDriver
    private val dusk = loadDevice()
    private val may = loadDevice("moondrop-may")
    private val custom = SlotRef(0, SlotKind.USER)
    private val profile = Profile("p", "edge", bands = listOf(edge), createdAt = 0, updatedAt = 0)
    private val route = dusk.record.transports.single()
    private val mayRoute = may.record.transports.single()
    private val readOnlyMay = may.readOnlyCopy()

    @Test fun bindBothIdentitiesAndKeepSeparateEvidence() {
        assertTrue(dusk.forUsb(0x35D8, 0x1499, "DUSK-SP").writeOn)
        assertTrue(may.forUsb(0x35D8, 0x1497, "MAY").writeOn)
        assertFailsWith<IllegalArgumentException> { may.forUsb(0x35D8, 0x1497, "DUSK-SP") }
        assertEquals(Stage.STABLE, may.record.stage)
        assertTrue(ChannelPolicy.allows(may.record.stage, ReleaseChannel.RELEASE))
        assertTrue(ChannelPolicy.allows(may.record.stage, ReleaseChannel.BETA))
        assertEquals(Stage.STABLE, mayRoute.stage)
        assertFalse(mayRoute.readOnly)
        assertEquals(JsonPrimitive(true), may.record.driver["hardwareVerified"])
        assertFalse(ChannelPolicy.requiresTesterWatch(may.record.stage, ReleaseChannel.BETA, hardwareVerified = true))
        assertFalse(readOnlyMay.writeOn)
        assertEquals(300.0, Gen1Codec.neutralBand(dusk, 0).freqHz)
        assertEquals(500.0, Gen1Codec.neutralBand(may, 0).freqHz)
        assertEquals(FilterType.LOW_SHELF, Gen1Codec.neutralBand(may, 0).type)
        assertEquals(FilterType.PEAK, Gen1Codec.neutralBand(dusk, 0).type)
    }

    @Test fun rejectForeignOrIncompatibleRecords() {
        val record = dusk.record
        for (invalid in listOf(
            record.copy(family = FamilyId.MOONDROP),
            record.copy(driver = JsonObject(record.driver + ("reportBytes" to JsonPrimitive(61)))),
            record.copy(driver = JsonObject(record.driver + ("customIndex" to JsonPrimitive(1)))),
            record.copy(slots = record.slots.copy(user = setOf(0, 1))),
            record.copy(timing = record.timing.copy(minWriteGapMs = 5)),
            may.record.copy(transports = listOf(mayRoute.copy(platformLimits = emptyMap()))),
            may.record.copy(driver = record.driver),
            may.record.copy(driver = JsonObject(may.record.driver + ("presetBands" to record.driver.getValue("presetBands")))),
            may.record.copy(peq = record.peq),
            may.record.copy(stage = Stage.BETA),
            may.record.copy(stage = Stage.BETA, transports = listOf(mayRoute.copy(stage = Stage.BETA))),
            may.record.copy(driver = JsonObject(may.record.driver + ("hardwareVerified" to JsonPrimitive(false)))),
        )) assertFailsWith<IllegalArgumentException> { driver.bind(invalid) }
    }

    private fun classify(bytes: ByteArray, device: BoundDevice = dusk, id: Int? = 1,
                         transport: TransportKind = TransportKind.USB_HID) =
        driver.classifyFrame(device, WireFrame(transport, id, bytes))

    @Test fun classifyEveryRequestAndBlockAllMutationsOnReadOnlyMay() {
        for (frame in Gen1Codec.readQueries(9)) {
            assertEquals(READ, classify(frame.payload))
            assertEquals(READ, classify(frame.payload, may))
            assertEquals(READ, classify(frame.payload, readOnlyMay))
        }
        val steps = Gen1Codec.writeSteps(may, Gen1Codec.plan(may, profile.bands))
        assertEquals(56, steps.size)
        for (frame in steps + (0..5).flatMap { Gen1Codec.selectSteps(it, 12) }) {
            assertEquals(WRITE_PERSISTENT, classify(frame.payload), frame.what)
            assertEquals(WRITE_PERSISTENT, classify(frame.payload, may), frame.what)
            assertEquals(FORBIDDEN, classify(frame.payload, readOnlyMay), frame.what)
        }
    }

    @Test fun onlyRamSelectCanAddressFactoryPresets() {
        for (slot in 1..5) {
            assertEquals(WRITE_PERSISTENT, classify(Gen1Codec.payload(0x5a, 0, 0x5a, slot)))
            // A factory number in place of Custom's metadata code is not a rate frame either.
            assertEquals(FORBIDDEN, classify(Gen1Codec.payload(0xdc, 0, slot, 1, 1000, 256, 0, 3)))
            assertEquals(FORBIDDEN, classify(Gen1Codec.payload(0xdc, 0, 0xff, slot)))
            assertEquals(FORBIDDEN, classify(Gen1Codec.payload(0x5a, 0, 0x5a, slot, 1)))
        }
    }

    @Test fun unknownCommandsBadPaddingAndWrongPipesAreForbidden() {
        val read = Gen1Codec.presetQuery().payload
        assertEquals(FORBIDDEN, classify(read, id = null))
        assertEquals(FORBIDDEN, classify(read, id = 2))
        assertEquals(FORBIDDEN, classify(read, transport = TransportKind.BT_RFCOMM))
        for (bad in listOf(
            read.copyOf(60), read.copyOf(62), read.copyOf().apply { this[8] = 0 },
            read.copyOf().apply { this[60] = 1 }, Gen1Codec.payload(0x4b, 1, 1),
            Gen1Codec.payload(0xdd, 1, 10), Gen1Codec.payload(0xdd, 0, 1),
            Gen1Codec.payload(0x5a, 0, 0x5a, 6), Gen1Codec.payload(0xdc, 0, 4, 1, 2),
            Gen1Codec.payload(0xdc, 0, 0, 1, 1000, 50, 0, 1),
            Gen1Codec.payload(0xdc, 0, 0, 1, 1000, 256, 0, 13),
        )) assertEquals(FORBIDDEN, classify(bad))
    }

    private fun guard(link: Gen1TestLink, epoch: Long, device: Gen1BoundDevice = dusk,
                      register: ((Departure.Planned) -> Unit)? = null) =
        WriteGuard(driver, device, DeviceLink.UsbHid(link), epoch, device.unit, device.record.transports.single(),
            "android", registerDeparture = register)

    private suspend fun send(guard: WriteGuard, current: DacState, plan: WritePlan.Ready) =
        guard.applyWrite(ActionToken(1, dusk.unit, 0, plan.fingerprint), 1, dusk.unit,
            route, "android", plan, current, guard.session)

    @Test fun departureBeforeCommitAndOnlyOneFreshGuardCanFinishTheApprovedPlan() = runSync {
        val link = Gen1TestLink()
        var registered: Departure.Planned? = null
        val old = guard(link, 1) { registered = it }
        val current = old.session.readState()
        assertEquals(SlotRef(1, SlotKind.STOCK), current.activeSlot)
        assertTrue(current.bands.isEmpty())
        assertNull(current.preampDb)
        val ready = assertIs<WritePlan.Ready>(old.session.planWrite(profile, custom, current))
        val expected = assertNotNull(ready.plannedDeparture)
        assertEquals(ExpectedState(0, ready.fingerprint), expected.expected)
        assertEquals(15000, expected.withinMs)
        assertEquals(setOf(0x35D8 to 0x1499), expected.returnsAs.single().usbIds)
        assertEquals(9, old.session.asPlayed(ready, 48000).size)
        assertFailsWith<IllegalArgumentException> { old.session.asPlayed(ready, 32000) }
        link.beforeCommit = { assertEquals(expected, registered) }
        val pending = assertIs<GuardedWriteOutcome.AwaitingReturn>(send(old, current, ready))
        assertEquals(56, pending.applied.framesSent)
        assertEquals(expected, pending.departure)
        assertFailsWith<LinkClosedException> { old.session.readState() }
        assertFailsWith<WriteRefusedException> { old.verifyAfterReturn(old, ready) }
        val fresh = guard(link, 2)
        assertFailsWith<WriteRefusedException> { fresh.verifyAfterReturn(old, ready.copy()) }
        val other = guard(link, 2, dusk.forUsb(0x35D8, 0x1499, "DUSK-SP", "different"))
        assertFailsWith<WriteRefusedException> { other.verifyAfterReturn(old, ready) }
        assertEquals(76, link.tx.size)
        val ok = assertIs<VerificationResult.Verified>(fresh.verifyAfterReturn(old, ready))
        assertEquals(custom, ok.state.activeSlot)
        assertEquals(51 / 256.0, ok.state.bands.first().q)
        assertEquals(ok, fresh.session.verifyWrite(ready, ok.state))
        assertFailsWith<WriteRefusedException> { fresh.verifyAfterReturn(old, ready) }
        assertEquals(87, link.tx.size)
        assertEquals(1, link.tx.count(Gen1Codec::isRestartingCommit))
        val reread = fresh.session.readState()
        assertIs<VerificationResult.NotConfirmed>(fresh.session.verifyWrite(ready, reread))
    }

    @Test fun displayComparisonRequiresTheCurrentReadAndDoesNotReplaceAHeldPlan() = runSync {
        val link = Gen1TestLink().apply { active = 0 }
        val g = guard(link, 1) {}
        val old = g.session.readState()
        val current = g.session.readState()
        val planned = assertIs<WritePlan.Ready>(g.session.planWrite(profile, custom, current))
        val matching = profile.copy(bands = current.bands)
        assertFalse(g.session.matchesPlayback(matching, custom, old))
        assertFalse(g.session.matchesPlayback(matching, SlotRef(1, SlotKind.STOCK), current))
        assertTrue(g.session.matchesPlayback(matching, custom, current))
        assertFalse(g.session.matchesPlayback(profile, custom, current))
        assertIs<VerificationResult.NotConfirmed>(g.session.verifyWrite(planned, current))
        assertIs<GuardedWriteOutcome.AwaitingReturn>(send(g, current, planned))
    }

    @Test fun readbackMismatchDoesNotRetryCommit() = runSync {
        val link = Gen1TestLink().apply { dropBand = 1 }
        val old = guard(link, 1) {}
        val current = old.session.readState()
        val ready = assertIs<WritePlan.Ready>(old.session.planWrite(profile, custom, current))
        send(old, current, ready)
        val result = assertIs<VerificationResult.Mismatch>(guard(link, 2).verifyAfterReturn(old, ready))
        assertContains(result.reason, "band 1")
        assertEquals(1, link.tx.count(Gen1Codec::isRestartingCommit))
    }

    @Test fun rejectFactoryTargetsAndPreventApprovalFromCoveringOtherCoefficients() = runSync {
        val link = Gen1TestLink()
        val g = guard(link, 1)
        val read = g.session.readState()
        for (i in 1..5) for (kind in SlotKind.entries)
            assertIs<WritePlan.Rejected>(g.session.planWrite(profile, SlotRef(i, kind), read))
        fun plan(gain: Double) = assertIs<WritePlan.Ready>(
            g.session.planWrite(profile.copy(bands = listOf(edge.copy(gainDb = gain))), custom, read))
        val a = plan(3.1)
        val b = plan(3.2)
        assertNotEquals(a.fingerprint, b.fingerprint)
        // No departure callback installed.
        assertEquals(WriteRefusalCode.UNVERIFIABLE_PLATFORM, assertFailsWith<WriteRefusedException> {
            send(g, read, b)
        }.code)
        assertEquals(10, link.tx.size)
    }

    @Test fun mayCustomWriteRequiresReturnAndDoesNotGrantPresetPermission() = runSync {
        val link = Gen1TestLink().apply { active = 0 }
        val g = guard(link, 1, may) {}
        val read = g.session.readState()
        assertFalse(read.readOnly)
        val preset = ActionToken(1, may.unit, 0, WriteGuard.settingFingerprint("preset", 4))
        assertEquals(WriteRefusalCode.SETTING_NOT_WRITABLE, assertFailsWith<WriteRefusedException> {
            g.writeSetting(preset, 1, may.unit, mayRoute, "android", "preset", 4, read, g.session)
        }.code)
        assertEquals(10, link.tx.size)
        val plan = assertIs<WritePlan.Ready>(g.session.planWrite(profile, custom, read))
        val token = ActionToken(1, may.unit, 0, plan.fingerprint)
        val pending = assertIs<GuardedWriteOutcome.AwaitingReturn>(
            g.applyWrite(token, 1, may.unit, mayRoute, "android", plan, read, g.session))
        assertEquals(setOf(0x35D8 to 0x1497), pending.departure.returnsAs.single().usbIds)
        assertEquals(56, pending.applied.framesSent)
        val back = assertIs<VerificationResult.Verified>(guard(link, 2, may).verifyAfterReturn(g, plan))
        assertEquals(custom, back.state.activeSlot)
        assertEquals(1, link.tx.count(Gen1Codec::isRestartingCommit))
    }

    @Test fun readOnlyMayBlocksEqSelectionAndSettingsBeforeAnyWrite() = runSync {
        val link = Gen1TestLink().apply { active = 0 }
        val g = guard(link, 1, readOnlyMay)
        val route = readOnlyMay.record.transports.single()
        val read = g.session.readState()
        assertTrue(read.readOnly)
        assertIs<WritePlan.Rejected>(g.session.planWrite(profile, custom, read))
        val plan = WritePlan.Ready(custom, "blocked", VerificationPolicy.RECONNECT_THEN_VERIFY)
        assertEquals(WriteRefusalCode.READ_ONLY_TRANSPORT, assertFailsWith<WriteRefusedException> {
            g.applyWrite(ActionToken(1, may.unit, 0, plan.fingerprint), 1, may.unit,
                route, "android", plan, read, g.session)
        }.code)
        assertEquals(WriteRefusalCode.READ_ONLY_TRANSPORT, assertFailsWith<WriteRefusedException> {
            g.selectSlot(ActionToken(1, may.unit, 0, WriteGuard.slotFingerprint(custom)), 1, may.unit,
                route, "android", custom, read, g.session)
        }.code)
        assertEquals(WriteRefusalCode.READ_ONLY_TRANSPORT, assertFailsWith<WriteRefusedException> {
            g.writeSetting(ActionToken(1, may.unit, 0, WriteGuard.settingFingerprint("preset", 4)), 1, may.unit,
                route, "android", "preset", 4, read, g.session)
        }.code)
        assertEquals(10, link.tx.size)
        assertTrue(link.tx.all { classify(it, readOnlyMay) == READ })
    }

    @Test fun returningWithoutGetInputCannotSelectOrVerify() = runSync {
        val link = Gen1TestLink()
        val old = guard(link, 1) {}
        val current = old.session.readState()
        val ready = assertIs<WritePlan.Ready>(old.session.planWrite(profile, custom, current))
        send(old, current, ready)
        val unsupported = Gen1TestLink(getInput = false)
        val fresh = guard(unsupported, 2)
        assertFailsWith<IllegalStateException> { fresh.verifyAfterReturn(old, ready) }
        assertFailsWith<WriteRefusedException> { fresh.verifyAfterReturn(old, ready) }
        assertTrue(unsupported.tx.isEmpty())
    }

    @Test fun webPolicyBlocksEvenWithValidDescriptorAndReadback() = runSync {
        for (device in listOf(dusk, may)) {
            val link = Gen1TestLink()
            val route = device.record.transports.single()
            val g = WriteGuard(driver, device, DeviceLink.UsbHid(link), 1, device.unit, route, "web",
                registerDeparture = { fail("Unexpected departure") })
            val current = g.session.readState()
            val ready = assertIs<WritePlan.Ready>(g.session.planWrite(profile, custom, current))
            assertEquals(WriteRefusalCode.PLATFORM_BLOCKED, assertFailsWith<WriteRefusedException> {
                g.applyWrite(ActionToken(1, device.unit, 0, ready.fingerprint), 1, device.unit, route,
                    "web", ready, current, g.session)
            }.code)
            assertEquals(10, link.tx.size)
        }
    }

    @Test fun presetSettingChangesRamOnlyAndChecksTheIndex() = runSync {
        val link = Gen1TestLink().apply { active = 0 }
        val g = guard(link, 1)
        val read = g.session.readState()
        val token = ActionToken(1, dusk.unit, 0, WriteGuard.settingFingerprint("preset", 4))
        val result = g.writeSetting(token, 1, dusk.unit, route, "android", "preset", 4, read, g.session)
        val back = assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification)
        assertEquals(4, back.state.settings["preset"])
        assertFalse(link.committed)
        assertEquals(1, link.tx.count { it[4].toInt() == 0 })
    }
}
