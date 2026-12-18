package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*

class FosiFamilyDriverTest {
    private val driver = FosiFamilyDriver
    private val device = ds3()
    private val alt = device.alternateBank()
    private val record = device.record
    private val route = record.transports.single()
    private val slot = SlotRef(7, SlotKind.USER)
    private val profile = Profile("p", "Peak", bands = listOf(Band("b", FilterType.PEAK, 1000.0, 3.0, 1.0)),
        preampDb = -3.2, createdAt = 0, updatedAt = 0)

    @Test fun exactIdentityAndRecordParameters() {
        assertEquals(32, device.forUsb(0x152a, 0x889b, "Fosi Audio DS3").bandCount)
        assertEquals(8, alt.bandCount)
        assertNotEquals(device.unit, alt.unit)
        for (bank in listOf(device, alt)) {
            for (name in listOf(null, "Fosi Audio ZH3", "fosi audio ds3", "Fosi Audio DS3 ")) {
                assertFailsWith<IllegalArgumentException> { device.forUsb(bank.usb.vid, bank.usb.pid, name) }
            }
        }
        assertFailsWith<IllegalArgumentException> { device.forUsb(0x152a, 0x80d5, "Fosi Audio DS3") }
        val invalid = listOf(
            record.copy(family = FamilyId.FIIO),
            record.copy(driver = JsonObject(record.driver + ("payloadBytes" to JsonPrimitive(64)))),
            record.copy(transports = listOf(route.copy(altIds = emptyList()))),
            record.copy(slots = record.slots.copy(user = setOf(6, 7, 8, 9))),
        )
        for (candidate in invalid) assertFailsWith<IllegalArgumentException> { driver.bind(candidate) }
    }

    private fun classify(bank: FosiBoundDevice, payload: ByteArray, id: Int? = 1, kind: TransportKind = TransportKind.USB_HID) =
        driver.classifyFrame(bank, WireFrame(kind, id, payload))

    @Test fun allowListRejectsFactoryContentUnknownCommandsAndMalformedReports() {
        val read = FosiCodec.firmwareQuery().payload
        assertEquals(READ, classify(device, read))
        assertEquals(FORBIDDEN, classify(device, read, 2))
        assertEquals(FORBIDDEN, classify(device, read, null))
        assertEquals(FORBIDDEN, classify(device, read, 1, TransportKind.BT_RFCOMM))
        for (bad in listOf(read.copyOf(64), read.copyOf(1), read.copyOf().apply { this[0] = 0 },
            read.copyOf().apply { this[62] = 1 }, FosiCodec.payload(0xfe), FosiCodec.payload(0x9b, 2))) {
            assertEquals(FORBIDDEN, classify(device, bad))
        }
        for (bank in listOf(device, alt)) {
            for (s in 0..9) {
                val expected = if (s < 7) FORBIDDEN else WRITE_PERSISTENT
                assertEquals(expected, classify(bank, FosiCodec.slotWritePayload(s, -3, ByteArray(16))))
                assertEquals(expected, classify(bank, FosiCodec.bandWritePayload(FosiCodec.unusedBand(bank, s, 0))))
                assertEquals(READ, classify(bank, FosiCodec.bandQuery(s, 7).payload))
                assertEquals(WRITE_PERSISTENT, classify(bank, FosiCodec.selectSlot(s).payload))
            }
        }
    }

    @Test fun bankAndWritePermissionsApplyAtFrameBoundary() {
        val ninth = FosiCodec.bandWritePayload(FosiCodec.unusedBand(device, 7, 8))
        for (p in listOf(ninth, FosiCodec.digitalFilter(2).payload, FosiCodec.payload(0x80, 1))) {
            assertEquals(WRITE_PERSISTENT, classify(device, p))
            assertEquals(FORBIDDEN, classify(alt, p))
        }
        assertEquals(FORBIDDEN, classify(device, FosiCodec.payload(0xa4, 1)))
        assertEquals(WRITE_PERSISTENT, classify(alt, FosiCodec.payload(0xa4, 1)))
        val locked = driver.bind(record.copy(transports = listOf(route.copy(readOnly = true))))
        assertEquals(READ, classify(locked, FosiCodec.layoutQuery().payload))
        assertEquals(FORBIDDEN, classify(locked, ninth))
        assertFailsWith<IllegalStateException> { FosiCodec.requireSendable(locked, ninth) }
    }

    private fun guard(bank: FosiBoundDevice, link: FosiTestLink, register: ((Departure.Planned) -> Unit)? = null) =
        WriteGuard(driver, bank, DeviceLink.UsbHid(link), 1, bank.unit, route, "android", bank.usb,
            registerDeparture = register)

    @Test fun localLabelMatchesThe1912RegisterKeyInBothModes() = runSync {
        for (bank in listOf(device, alt)) {
            val link = FosiTestLink(if (bank.uac1) 1 else 0)
            val band = FosiCodec.RawBand(7, 0, 2, 1148846080, 1060437492, 0, -1073741824)
            link.hold(band)
            val legacy = "v1:0|0,2,1148846080,1060437492,0,-1073741824" +
                (1 until bank.bandCount).joinToString("") { ";$it,0,0,0,0,0" }
            val session = guard(bank, link).session
            val read = session.readState()
            assertEquals(legacy, read.localNameKey)
            link.rate = 44100
            val otherRate = session.readState()
            assertEquals(legacy, otherRate.localNameKey)
            assertNotEquals(read.fingerprint, otherRate.fingerprint)
            link.hold(band.copy(gainBits = 0))
            assertNotEquals(legacy, session.readState().localNameKey)
        }
    }

    @Test fun invalidOctaveWidthSurvivesAsAnImportIssue() = runSync {
        val mailbox = FosiTestLink()
        val raw = FosiCodec.unusedBand(device, 7, 0).copy(
            nativeType = device.typeCodes.getValue(FilterType.BAND_PASS), bandwidthBits = 0)
        val faulty = object : ReportLink by mailbox {
            override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                         matches: (ByteArray) -> Boolean): ByteArray {
                val reply = mailbox.request(reportId, payload, timeoutMs, matches)
                if (reply[1] == 0x8e.toByte() && reply[3].toInt() == 0)
                    FosiCodec.bandWritePayload(raw).copyInto(reply, 4, 4)
                return reply
            }
        }
        val read = WriteGuard(driver, device, DeviceLink.UsbHid(faulty), 1, device.unit, route,
            "android", device.usb).session.readState()
        assertEquals(FosiCodec.importIssue(device, raw, mailbox.rate), read.importIssues.single())
        assertTrue(read.importIssues.single().startsWith("Band 1: bandwidth"))
    }

    @Test fun guardedPlanWritesEveryBandAndSkipsIdenticalRepeatOnBothBanks() = runSync {
        for (bank in listOf(device, alt)) {
            val link = FosiTestLink(if (bank.uac1) 1 else 0)
            val guard = guard(bank, link)
            val session = guard.session
            val state = session.readState()
            assertIs<WritePlan.Rejected>(session.planWrite(profile, SlotRef(2, SlotKind.USER), state))
            val plan = assertIs<WritePlan.Ready>(session.planWrite(profile, slot, state))
            assertEquals(1, session.asPlayed(plan, 48000).size)
            suspend fun apply(ready: WritePlan.Ready, current: DacState) =
                guard.applyWrite(ActionToken(1, bank.unit, 7, ready.fingerprint), 1, bank.unit,
                    route, "android", ready, current, session)
            val result = assertIs<GuardedWriteOutcome.Completed>(apply(plan, state))
            val back = assertIs<VerificationResult.Verified>(result.verification).state
            assertEquals(-4.0, back.preampDb)
            assertEquals(bank.bandCount + 3, result.applied.framesSent)
            assertEquals(bank.bandCount, link.commands.count { it == 0x8d })
            val count = link.commands.size
            val again = assertIs<WritePlan.Ready>(session.planWrite(profile, slot, back))
            assertIs<GuardedWriteOutcome.SkippedIdentical>(apply(again, back))
            assertEquals(count, link.commands.size)
        }
    }

    @Test fun uac1Custom2MatchesPlaybackButNotAnExactRestore() = runSync {
        val link = FosiTestLink(1).apply { active = 8; eq = 1 }
        val custom = SlotRef(8, SlotKind.USER)
        val frequencies = listOf(32, 64, 125, 250, 500, 1000, 2000, 4000)
        val raw = frequencies.mapIndexed { i, hz ->
            FosiCodec.RawBand(8, i, 8, hz.toFloat().toRawBits(), 0.71f.toRawBits(),
                (if (i == 7) 1414f else 1f).toRawBits(), 0)
        }
        raw.forEach(link::hold)
        val session = guard(alt, link).session
        val read = session.readState()
        assertEquals(8, read.bands.size)
        assertEquals(raw.map { FosiCodec.toBand(alt, it, link.rate) }, read.bands)
        val saved = profile.copy(bands = read.bands, preampDb = read.preampDb)
        assertFalse(session.matchesRegisters(saved, custom, read))
        assertTrue(session.matchesPlayback(saved, custom, read))
        // Same register Q after float conversion, different from the three-decimal import.
        val encoded = saved.copy(bands = saved.bands.map { it.copy(q = 0.71f.toDouble()) }.reversed())
        assertTrue(session.matchesPlayback(encoded, custom, read))
        assertFalse(session.matchesPlayback(saved, slot, read))
        assertFalse(session.matchesPlayback(saved.copy(preampDb = -1.0), custom, read))
        val changed = saved.bands.toMutableList().apply { set(0, first().copy(gainDb = -1.0)) }
        assertFalse(session.matchesPlayback(saved.copy(bands = changed), custom, read))
        link.hold(raw.first().copy(qBits = 0.7101f.toRawBits()))
        assertTrue(session.matchesPlayback(saved, custom, session.readState()))
        link.eq = 0
        assertFalse(session.matchesPlayback(saved, custom, session.readState()))
        assertTrue(link.commands.none { it in FosiCodec.MUTATING })
    }

    @Test fun bothBanksRequireConfirmedUpsamplingOff() = runSync {
        for (bank in listOf(device, alt)) for (value in listOf(1, null)) {
            val link = FosiTestLink(if (bank.uac1) 1 else 0).apply { up = value }
            val session = guard(bank, link).session
            assertIs<WritePlan.Rejected>(session.planWrite(profile, slot, session.readState()))
            assertTrue(link.commands.none { it in FosiCodec.MUTATING })
        }
    }

    @Test fun uac1VerifyWriteRejectsOneInaudibleByte() = runSync {
        val link = FosiTestLink(1)
        val guard = guard(alt, link)
        val session = guard.session
        val state = session.readState()
        val plan = assertIs<WritePlan.Ready>(session.planWrite(profile, slot, state))
        val result = guard.applyWrite(ActionToken(1, alt.unit, 7, plan.fingerprint), 1, alt.unit,
            route, "android", plan, state, session)
        val back = assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification)
        assertIs<VerificationResult.Verified>(session.verifyWrite(plan, back.state))
        val first = FosiCodec.plan(alt, 7, profile.bands, link.rate).first()
        link.hold(first.copy(bandwidthBits = first.bandwidthBits xor 1))
        val altered = session.readState()
        assertIs<VerificationResult.Mismatch>(session.verifyWrite(plan, altered))
        assertTrue(session.matchesPlayback(profile, slot, altered))
    }

    @Test fun shelfToleranceKeepsSourceAndRegisterWordsDistinct() = runSync {
        val session = guard(device, FosiTestLink()).session
        val state = session.readState()
        fun plan(q: Double): WritePlan {
            val shelf = Band("b", FilterType.LOW_SHELF, 100.0, -6.0, q)
            return session.planWrite(profile.copy(bands = listOf(shelf)), slot, state).also { assertEquals(q, shelf.q) }
        }
        val targets = listOf(0.70, 0.707, 0.71, 0.72).map { assertIs<WritePlan.Ready>(plan(it)).fingerprint }
        assertEquals(1, targets.distinct().size)
        assertIs<WritePlan.Rejected>(plan(0.75))
    }

    @Test fun approvedRateCannotChangeBeforeFirstMutation() = runSync {
        val link = FosiTestLink()
        val guard = guard(device, link)
        val state = guard.session.readState()
        val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, slot, state))
        link.rate = 96000
        assertFailsWith<FosiWriteRefused> {
            guard.applyWrite(ActionToken(1, device.unit, 7, plan.fingerprint), 1, device.unit,
                route, "android", plan, state, guard.session)
        }
        assertTrue(link.commands.none { it in FosiCodec.MUTATING })
    }

    @Test fun departureRegisteredBeforeOneOutputAndNeverVerifiedLocally() = runSync {
        for ((bank, key, value) in listOf(Triple(device, "usb-mode", 1), Triple(alt, "usb-mode", 0), Triple(alt, "game", 2))) {
            val link = FosiTestLink(if (bank.uac1) 1 else 0)
            val expected = bank.settingDeparture(key, value, 7)
            val target = if (value == 0) device else alt
            assertEquals(setOf(target.usb.vid to target.usb.pid), expected.returnsAs.single().usbIds)
            var registered: Departure.Planned? = null
            val guard = guard(bank, link) { registered = it }
            val state = guard.session.readState()
            link.onLeave = { assertEquals(expected, registered); throw LinkClosedException("Detached") }
            val token = ActionToken(1, bank.unit, 7, WriteGuard.settingFingerprint(key, value))
            val result = guard.writeSetting(token, 1, bank.unit, route, "android", key, value, state, guard.session, expected)
            assertEquals(expected, assertIs<GuardedWriteOutcome.AwaitingReturn>(result).departure)
            assertFailsWith<LinkClosedException> { guard.session.readState() }
            assertEquals(1, link.commands.count { it in FosiCodec.MUTATING })
        }
    }
}
