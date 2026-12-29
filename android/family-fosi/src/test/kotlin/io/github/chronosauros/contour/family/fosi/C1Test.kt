package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*
import kotlin.test.*

/** The C1 codec against frames read from a unit (28.12.2026), and its session on [C1TestLink]. */
class C1Test {
    private val record = RecordV2Loader.load(
        requireNotNull(FosiFamilyDriver::class.java.getResource("/fosi-audio-c1.json")).readText())
    private val device = FosiFamilyDriver.bind(record, emptySet()) as C1BoundDevice
    private val link = C1TestLink()
    private val session = C1SuspendSession(device, link)
    private val boost = listOf(Band("b", FilterType.PEAK, 1000.0, 6.0, 1.0), Band("a", FilterType.LOW_SHELF, 100.0, 3.0, 0.707))

    private fun reply(hex: String) = hex.replace(" ", "").hexToByteArray().copyOf(63)

    @Test fun readsTheUnitsOwnFrames() {
        val band = C1Codec.parseBand(reply("77 ba 00 00 01 00 00 00 0c 42 f4 fd 34 3f 00 00 00 00"), 0, 0)
        assertEquals(listOf(1.0, 35.0, 0.707, 0.0), listOf(band.enabled.toDouble(), band.frequencyHz, C1Codec.shown(band.qBits), band.gainDb))
        assertEquals("fps_eq_0", C1Codec.nameText(C1Codec.parseName(reply("77 bc 00 66 70 73 5f 65 71 5f 30"), 0)))
        assertEquals("1.2.15", FosiCodec.parseFirmware(reply("77 a6 01 02 0f")).text)
        assertFailsWith<IllegalArgumentException> { C1Codec.parseBand(reply("77 ba 00 01"), 0, 0) }
    }

    @Test fun onlyTheListedFramesLeave() {
        fun classify(vararg bytes: Int) = FosiFamilyDriver.classifyFrame(device, WireFrame(TransportKind.USB_HID, 1,
            FosiCodec.payload(bytes[0], *bytes.drop(1).toIntArray())))
        for (cmd in listOf(0x84, 0x90, 0x8a, 0x8b, 0x8d, 0x92, 0x80, 0x81, 0x96, 0xa2, 0xa7, 0xac, 0xae, 0xb1, 0xb3, 0xc1, 0xc3))
            assertEquals(FORBIDDEN, classify(cmd), cmd.toString(16))
        assertEquals(FORBIDDEN, classify(0x9d, 1))
        assertEquals(WRITE_PERSISTENT, classify(0x9d, 0))
        assertEquals(FORBIDDEN, classify(0xb7, 10))
        assertEquals(READ, classify(0x9b))
        assertEquals(READ, classify(0xba, 9, 34))
        assertEquals(FORBIDDEN, classify(0xba, 10, 0))
        assertEquals(FORBIDDEN, classify(0x93, 68))
        // C8: a working mode, the three flags 0 or 1, game and levels 0-4.
        assertEquals(WRITE_PERSISTENT, classify(0xc8, 9, 1, 4, 4, 1, 4, 1))
        assertEquals(FORBIDDEN, classify(0xc8, 10))
        assertEquals(FORBIDDEN, classify(0xc8, 0, 2))
        assertEquals(FORBIDDEN, classify(0xc8, 0, 0, 5))
        assertEquals(FORBIDDEN, classify(0xc8, 0, 0, 0, 0, 0, 0, 2))
        assertEquals(READ, classify(0xc9, 19))
        assertEquals(FORBIDDEN, classify(0xc9, 20))
        assertEquals(WRITE_PERSISTENT, classify(0xbf, 4, 4))
        assertEquals(FORBIDDEN, classify(0xbf, 5, 0))
        assertEquals(FORBIDDEN, classify(0xbf, 0, 5))
        assertEquals(WRITE_PERSISTENT, classify(0xbd, 4))
        assertEquals(FORBIDDEN, classify(0xbd, 5))
        val band = C1Codec.plan(device, 0, boost)[0]
        assertFalse(C1FrameAllowList.isAllowed(device, C1Codec.bandWritePayload(band.copy(type = 5))))
        assertFalse(C1FrameAllowList.isAllowed(device, C1Codec.bandWritePayload(band.copy(gainBits = 12.5f.toRawBits()))))
        assertFalse(C1FrameAllowList.isAllowed(device, C1Codec.preampPayload(10, 0f.toRawBits())))
        assertTrue(C1FrameAllowList.isAllowed(device, C1Codec.namePayload(device, 0, "My mode")))
    }

    private fun writes() = link.commands.filter { it in C1FrameAllowList.mutatingCommands }

    @Test fun aSendOpensTheGatesKeepsThemAndReadsEverythingBack() = runSync {
        link.switchLagMs = 1000
        link.peq8 = 1
        link.fps = 1
        link.footsteps = 1
        link.limiter = 1
        link.active = 3
        val result = session.write(2, boost, -6.0, true)
        assertTrue(result.verified, result.reason)
        assertEquals(listOf(2, 1, 1, 0), listOf(link.active, link.fps, link.eqModule, link.peq8))
        // Sending an EQ turns both effects off and keeps that in the mode.
        assertEquals(listOf(0, 0), listOf(link.limiter, link.footsteps))
        assertEquals(-6f, link.preamp(2))
        assertEquals(listOf(0, 0, 1), link.keptSwitches(2))
        // A lower Pre Gain goes before the first band, the gates after the last, without A4, and then the mode's record.
        // The switches read off for another second: the mode is left and taken again to store the EQ.
        assertEquals(listOf(0xb7, 0xc6) + List(10) { 0xb9 } + listOf(0x9d, 0xb5, 0xc8, 0x93, 0xb7, 0xb7, 0x93), writes())
        // Writes at 60 ms each, that second, the two changes of mode, and the volume down before and up after them.
        assertEquals(1920 + 120 + 60 + 100 + 600 + 60, link.clock)

        link.commands.clear()
        val before = link.clock
        assertTrue(session.write(2, boost, -2.0, true).verified)
        // B5 goes out after every send; the record already agrees, so no C8.
        assertEquals(listOf(0xb7) + List(10) { 0xb9 } + listOf(0xc6, 0xb5), writes())
        assertEquals(780, link.clock - before)
    }

    @Test fun aHeldUpSendLeavesTheModeAndComesBackBeforeTheLastRead() = runSync {
        assertTrue(session.write(0, boost, -6.0, true).verified)
        for ((heldUp, away) in listOf(0L to false, 90L to false, 330L to true, 2600L to true)) {
            link.commands.clear()
            link.onBand = { link.heldUpMs += heldUp; link.onBand = {} }
            val result = session.write(0, boost, -6.0, true)
            assertTrue(result.verified)
            assertEquals(0, link.active)
            assertEquals(if (away) 3 else 1, writes().count { it == 0xb7 }, "$heldUp ms")
            assertEquals(10, writes().count { it == 0xb9 }, "the bands go out once")
            // Everything is read after the unit is back in its mode.
            assertTrue(link.commands.lastIndexOf(0xba) > link.commands.lastIndexOf(0xb7))
        }
    }

    @Test fun aHeldUpSettingStoresTheModeToo() = runSync {
        assertTrue(session.write(3, boost, -6.0, true).verified)
        link.commands.clear()
        link.onVolume = { link.heldUpMs += 2600; link.onVolume = {} }
        assertEquals(40, session.writeSetting("volume", 40, true))
        // The volume just set is the one that comes back.
        assertEquals(listOf(0x93 to 40, 0x93 to 34, 0xb7 to 0, 0xb7 to 3, 0x93 to 40), link.changes.takeLast(5).map { it.second to it.third })
        assertEquals(listOf(0x93, 0x93, 0xb7, 0xb7, 0x93), writes())
        assertEquals(3 to 40, link.active to link.volume)
    }

    /** One held-up send into mode 1 at [preamp] dB; what went out for the change of mode, as command to value. */
    private suspend fun heldUpSend(preamp: Double): Pair<FosiOutcome<C1Codec.Snapshot>, List<Pair<Int, Int>>> {
        link.changes.clear()
        link.bandReads.clear()
        link.onBand = { link.heldUpMs += 2600; link.onBand = {} }
        val result = session.write(1, boost, preamp, true)
        return result to link.changes.drop(1).map { it.second to it.third }
    }

    @Test fun theOtherModeIsMadeQuietOnlyWhereItIsLouder() = runSync {
        for (m in 0..9) link.setPreamp(m, -6.0)
        // The same Pre Gain and no boost, then a lower one: the volume stays, and nothing but its bands is asked for.
        for (own in listOf(-6.0, -3.0)) {
            val (result, sent) = heldUpSend(own)
            assertTrue(result.verified, result.reason)
            assertEquals(listOf(0xb7 to 0, 0xb7 to 1), sent)
        }
        val (result, sent) = heldUpSend(-18.0)
        assertTrue(result.verified, result.reason)
        assertEquals(listOf(0x93 to 34, 0xb7 to 0, 0xb7 to 1, 0x93 to 46), sent)
        assertEquals(setOf(0, 1), link.bandReads.toSet(), "no third mode is read")
        // The volume answers 100 ms before the mode changes and goes back 600 ms after the way back.
        val at = link.changes.drop(1).map { it.first }
        assertEquals(listOf(160, 60, 660), at.zipWithNext { a, b -> b - a })
        // A boost counts on top of the Pre Gain, also one behind a lower Pre Gain.
        link.setBand(0, 2, 0, 1000.0, 0.707, 12.0)
        assertEquals(0x93 to 22, heldUpSend(-18.0).second.first())
        assertEquals(0x93 to 34, heldUpSend(-3.0).second.first())
        assertEquals(46, link.volume)
    }

    @Test fun anOrdinarySendNeitherReadsAnotherModeNorTouchesTheVolume() = runSync {
        assertTrue(session.write(1, boost, -18.0, true).verified)
        link.bandReads.clear()
        link.commands.clear()
        assertTrue(session.write(1, boost, -12.0, true).verified)
        assertEquals(setOf(1), link.bandReads.toSet())
        assertFalse(0x93 in link.commands)
    }

    @Test fun theVolumeGoesToZeroWhereItsStepsDoNotReach() {
        fun bits(db: Double) = db.toFloat().toRawBits()
        fun quiet(found: Int, own: Double, other: Double, vararg bands: C1Codec.RawBand) =
            C1QuietChange.volume(device, found, bits(own), bits(other), bands.toList())
        assertEquals(listOf(46, 34, 10, 0, 0, 0), listOf(quiet(46, 0.0, 0.0), quiet(46, -12.0, 0.0), quiet(22, -12.0, 0.0),
            quiet(21, -12.0, 0.0), quiet(5, -1.0, 0.0), quiet(0, -12.0, 0.0)))
        // Never short of the rise: 5.5 dB takes 6 steps.
        assertEquals(40, quiet(46, -5.5, 0.0))
        val band = C1Codec.unusedBand(device, 0, 0).copy(enabled = 1, gainBits = bits(6.0))
        assertEquals(46, quiet(46, 0.0, 0.0, band.copy(enabled = 0)))
        assertEquals(46, quiet(46, 0.0, 0.0, band.copy(gainBits = bits(-6.0))))
        assertEquals(40, quiet(46, 0.0, 0.0, band))
        // A filter Contour cannot draw: nobody knows how loud it is.
        assertEquals(0, quiet(46, 0.0, 0.0, band.copy(type = 6)))
    }

    @Test fun theVolumeComesBackAfterAnError() = runSync {
        assertTrue(session.write(1, boost, -12.0, true).verified)
        link.onBand = { link.heldUpMs += 2600; link.onBand = {} }
        var asked = 0
        // The unit falls silent in the other mode.
        link.before = { if (it == 0xb8 && link.active == 0 && asked++ < 6) throw LinkTimeoutException("silent") }
        assertFailsWith<LinkTimeoutException> { session.write(1, boost, -12.0, true) }
        assertEquals(1 to 46, link.active to link.volume)
        // It takes no mode at all any more: not verified, and the volume is back.
        link.before = {}
        link.onBand = { link.heldUpMs += 2600; link.stuckAfter = 1; link.onBand = {} }
        assertFalse(session.write(1, boost, -12.0, true).verified)
        assertEquals(46, link.volume)
    }

    @Test fun aVolumeThatDoesNotGoDownKeepsTheMode() = runSync {
        assertTrue(session.write(1, boost, -12.0, true).verified)
        link.onVolume = { link.volume = 46 }
        val (result, sent) = heldUpSend(-12.0)
        assertFalse(result.verified)
        assertFalse(sent.any { it.first == 0xb7 }, "the louder mode never plays")
    }

    @Test fun anotherVolumeAtTheLastReadIsNotVerified() = runSync {
        assertTrue(session.write(1, boost, -12.0, true).verified)
        link.before = { if (it == 0xa6 && link.changes.lastOrNull()?.second == 0x93) link.volume = 30 }
        val (result, _) = heldUpSend(-12.0)
        assertFalse(result.verified)
        assertTrue("volume" in result.reason.orEmpty(), result.reason)
    }

    @Test fun aHoldWhileTheVolumeGoesBackIsStoredOnceMoreAndNoMore() = runSync {
        assertTrue(session.write(1, boost, -12.0, true).verified)
        fun holds(vararg at: Int) { var n = 0; link.onVolume = { if (++n in at) link.heldUpMs += 2600 } }
        // Down: the change that follows stores it. Back up: once more. Every time: given up after the second.
        for ((holds, trips, verified) in listOf(Triple(intArrayOf(1), 1, true), Triple(intArrayOf(2), 2, true), Triple(intArrayOf(2, 4), 2, false))) {
            holds(*holds)
            val (result, sent) = heldUpSend(-12.0)
            assertEquals(verified, result.verified, result.reason)
            assertEquals(2 * trips, sent.count { it.first == 0xb7 })
            assertEquals(1 to 46, link.active to link.volume)
        }
    }

    @Test fun aUnitThatStaysAwayIsNotVerified() = runSync {
        assertTrue(session.write(0, boost, -6.0, true).verified)
        link.onBand = { link.heldUpMs += 2600; link.stuckAfter = 1; link.onBand = {} }
        assertFalse(session.write(0, boost, -6.0, true).verified)
    }

    @Test fun aLostRecordWriteIsNotVerifiedAndIsSentAgain() = runSync {
        link.dropSave = true
        assertFalse(session.write(0, boost, -6.0, true).verified)
        link.dropSave = false
        val guard = guard()
        val state = guard.session.readState()
        val profile = Profile("p", "P", bands = boost, preampDb = -6.0, createdAt = 0, updatedAt = 0)
        val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, SlotRef(0, SlotKind.USER), state))
        // The same EQ plays, but the record does not hold the switches: not taken for done.
        assertNotEquals(state.fingerprint, plan.fingerprint)
    }

    @Test fun aModeChangeDuringASendIsNotVerified() = runSync {
        link.onBand = { link.active = 4; link.onBand = {} }
        val result = session.write(1, boost, -6.0, true)
        assertFalse(result.verified)
        // The first band landed before the press. The second one shows it and nothing more goes out.
        assertEquals(2, link.commands.count { it == 0xb9 })
    }

    @Test fun oldFirmwareIsReadAndNeverWritten() = runSync {
        link.firmware = listOf(1, 3, 9)
        val refused = assertFailsWith<FosiWriteRefused> { session.write(0, boost, -6.0, true) }
        assertContains(requireNotNull(refused.message), "to 1.3.10 at cc.fosiaudio.com")
        assertFailsWith<FosiWriteRefused> { session.writeSetting("volume", 10, true) }
        assertTrue(writes().isEmpty())
    }

    @Test fun theEqRowUsesB5OrA4AndKeepsTheRecord() = runSync {
        assertEquals(1, session.writeSetting("eq-switch", 1, true))
        assertEquals(listOf(1, 1), listOf(link.fps, link.eqModule))
        assertEquals(listOf(0, 0, 1), link.keptSwitches(0))
        // With the FPS switch off the unit is asked what it remembers first, and the EQ joins it.
        assertEquals(listOf(0xa4, 0xb5, 0xc8), writes())
        link.commands.clear()
        // Nothing else on: A4 0, so the button on the unit brings the EQ back.
        assertEquals(0, session.writeSetting("eq-switch", 0, true))
        assertEquals(listOf(0xa4, 0xc8), writes())
        assertEquals(listOf(0, 1), listOf(link.fps, link.eqModule))
        assertEquals(listOf(0, 0, 0), link.keptSwitches(0))
        // StepSense remembered behind the switched-off FPS stays on: turning the EQ on by hand does not touch effects.
        link.eqModule = 0
        link.footsteps = 1
        link.commands.clear()
        assertEquals(1, session.writeSetting("eq-switch", 1, true))
        assertEquals(listOf(0xa4, 0xb5, 0xc8), writes())
        assertEquals(listOf(1, 1, 1), listOf(link.fps, link.footsteps, link.eqModule))
        // StepSense on: the EQ module alone goes off.
        link.commands.clear()
        assertEquals(0, session.writeSetting("eq-switch", 0, true))
        assertEquals(listOf(0xb5, 0xc8), writes())
        assertEquals(listOf(1, 1, 0), listOf(link.fps, link.footsteps, link.eqModule))
        assertEquals(listOf(1, 0, 0), link.keptSwitches(0))
    }

    @Test fun anEffectChangesAloneAndIsKeptWithItsLevels() = runSync {
        session.writeSetting("eq-switch", 1, true)
        link.commands.clear()
        // The unit may not have applied the record's game: it is sent before StepSense comes on.
        assertEquals(1, session.writeSetting("stepsense", 1, true))
        assertEquals(listOf(0xbf, 0xbf, 0xb5, 0xc8), writes())
        assertEquals(listOf(1, 0, 1), listOf(link.footsteps, link.limiter, link.eqModule))
        assertEquals(listOf(1, 0, 1), link.keptSwitches(0))
        link.commands.clear()
        // A new game with StepSense on: off, BF with another level and with its own, on again, then the record.
        assertEquals(3, session.writeSetting("stepsense-game", 3, true))
        assertEquals(listOf(0xb5, 0xbf, 0xbf, 0xb5, 0xc8), writes())
        assertEquals(listOf(3, 1), listOf(link.game, link.footsteps))
        assertEquals(listOf(3, 2, 1), link.keptLevels(0))
        assertEquals(3, session.read().game)
        link.commands.clear()
        assertEquals(4, session.writeSetting("stepsense-level", 4, true))
        assertEquals(listOf(0xbf, 0xc8), writes())
        assertEquals(4, link.stepLevels[3])
        link.commands.clear()
        assertEquals(1, session.writeSetting("blast-limiter", 1, true))
        assertEquals(2, session.writeSetting("limiter-level", 2, true))
        assertEquals(listOf(0xb5, 0xc8, 0xbd, 0xc8), writes())
        assertEquals(listOf(1, 1, 1), listOf(link.footsteps, link.limiter, link.eqModule))
        assertEquals(listOf(3, 4, 2), link.keptLevels(0))
    }

    @Test fun aLostGameIsSentAgainAndNeverTakenForDone() = runSync {
        link.dropSteps = 1
        assertEquals(3, session.writeSetting("stepsense-game", 3, true))
        assertEquals(listOf(3, 2), listOf(link.game, link.stepLevels[3]))
        link.dropSteps = 9
        assertFailsWith<LinkClosedException> { session.writeSetting("stepsense-game", 1, true) }
        assertEquals(listOf(3, 3), listOf(link.game, link.keptLevels(0)[0]))
    }

    @Test fun aGameNobodyCanNameIsUnknown() = runSync {
        link.active = 20
        val read = session.read()
        assertNull(read.game)
        assertNull(read.stepLevel)
        assertEquals(1, read.limiterLevel)
        assertFailsWith<FosiWriteRefused> { session.writeSetting("stepsense-level", 1, true) }
        assertTrue(writes().isEmpty())
    }

    @Test fun theFirstReadWaitsOutTheBootDefaults() = runSync {
        link.active = 3
        link.fps = 1
        link.eqModule = 1
        link.boot()
        val read = session.read(checkBoot = true)
        assertEquals(listOf(3, 46, 17), listOf(read.mode, read.volume, read.mic))
        assertTrue(read.eqOn)
        assertEquals(1500, link.clock)
        // Only the first read waits, and only when the EQ reads off.
        link.eqModule = 0
        session.read(checkBoot = true)
        assertEquals(1500, link.clock)
    }

    @Test fun factoryNamesShowTheRecordsLabel() = runSync {
        link.name(1, "ContourTry")
        link.name(2, "")
        val state = guard().session.readState()
        assertEquals(mapOf(1 to "ContourTry"), state.slotNames)
        assertEquals("Config 1", device.slotLabel(0))
    }

    private fun guard() = WriteGuard(FosiFamilyDriver, device, DeviceLink.UsbHid(link), 1, device.unit,
        record.transports.single(), "android", device.usb)

    /** -16.1 dB is not exact as a float32: the planned word has to go out unchanged, through the guard. */
    @Test fun theGuardedSendWritesThePlannedPreGain() = runSync {
        val guard = guard()
        val state = guard.session.readState()
        val slot = SlotRef(0, SlotKind.USER)
        val profile = Profile("p", "P", bands = boost, preampDb = -16.1, createdAt = 0, updatedAt = 0)
        val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile, slot, state))
        val outcome = guard.applyWrite(ActionToken(1, device.unit, 0, plan.fingerprint), 1, device.unit,
            record.transports.single(), "android", plan, state, guard.session)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(outcome).verification)
        assertEquals(-16.1f, link.preamp(0))
    }

    @Test fun factoryModesMoveWithTheFirmware() {
        assertEquals(10, device.slotOf(10, FosiCodec.Firmware(listOf(1, 2, 0x0f))))
        assertNull(device.slotOf(10, FosiCodec.Firmware(listOf(1, 3, 0x0a))))
        assertEquals(10, device.slotOf(20, FosiCodec.Firmware(listOf(1, 3, 0x0a))))
        assertEquals("Call of Duty", device.slotLabel(10))
    }
}
