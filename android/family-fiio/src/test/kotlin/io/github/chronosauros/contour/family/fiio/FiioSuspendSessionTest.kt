package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import kotlin.coroutines.*
import kotlin.test.*

private fun runSteps(body: suspend () -> Unit) {
    var completed: Result<Unit>? = null
    body.startCoroutine(object : Continuation<Unit> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) { completed = result }
    })
    checkNotNull(completed).getOrThrow()
}

class FiioSuspendSessionTest {
    private val profile = Profile("test", "FLAT", bands = listOf(Band("1", FilterType.PEAK, 1000.0, 2.0, 1.0)),
        preampDb = -3.0, createdAt = 0, updatedAt = 0)

    @Test fun onlyRetroNanoCanOpenBluetoothAndNoConcurrentExchange() = runSteps {
        lateinit var wire: FiioGaiaSuspendSession
        var sent = 0
        val packets = object : PacketLink {
            override val maxPacket = 263
            override suspend fun write(bytes: ByteArray) {
                sent++
                assertFailsWith<IllegalStateException> { wire.readActive() }
            }
            override suspend fun read(timeoutMs: Int) = when {
                timeoutMs == 0 -> null
                sent == 1 -> "ff010003000a8403000101".hexToByteArray()
                else -> "ff010003000a84030004a2".hexToByteArray()
            }
            override suspend fun pause(ms: Int) = error("Unexpected retry")
        }
        for (key in listOf("fiio-ka15", "fiio-k13-r2r", "snowsky-melody", "snowsky-tiny-a",
            "fiio-ja11", "fiio-jiezi", "fiio-air-link")) {
            assertFailsWith<IllegalArgumentException> {
                FiioFamilyDriver.openSession(bound(key), DeviceLink.BtRfcomm(packets))
            }
        }
        val retro = bound("snowsky-retro-nano")
        FiioFamilyDriver.openSession(retro, DeviceLink.BtRfcomm(packets))
        assertEquals(0, sent)
        wire = FiioGaiaSuspendSession(retro.config.forBluetooth(), packets)
        assertEquals(GaiaActive(true, 162), wire.readActive())
        assertEquals(2, sent)
    }

    @Test fun ka17MutesThroughSaveAndVerification() = runSteps {
        val d = bound("fiio-ka17")
        val link = FiioTestLink(d)
        val session = FiioSuspendSession(d.config, link)
        session.writeSetting("volume", 16)
        link.writes.clear()
        assertTrue(session.write(profile, true).verified)
        assertEquals(2 to 0, link.writes.first())
        assertEquals(25 to 4, link.writes[link.writes.lastIndex - 1])
        assertEquals(2 to 16, link.writes.last())
        assertEquals(16, session.readSetting("volume"))
    }

    @Test fun activeAirLinkFirmwareSlotsAndGuard() = runSteps {
        val d = bound("fiio-air-link")
        for (slot in 160..162) {
            val hid = FiioTestLink(d).apply { active = slot }
            val result = FiioSuspendSession(d.config, hid).write(profile, true)
            assertTrue(result.verified)
            assertEquals(slot, result.readback?.slot)
            assertFalse(hid.writes.any { it.first == 22 })
            assertEquals(25 to slot, hid.writes.last())
        }
        val h = FiioTestLink(d).apply { active = 162 }
        val g = h.guard()
        val state = g.session.readState()
        val p = assertIs<WritePlan.Ready>(g.session.planWrite(profile, requireNotNull(state.activeSlot), state))
        assertTrue(g.session.asPlayed(p, 48000).isNotEmpty())
        val result = g.applyWrite(h.token(p.fingerprint), 1, d.unit, d.usb, "android", p, state, g.session)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification)
    }

    @Test fun airLinkOnFactoryPresetGoesToUser1OrWritesNothing() = runSteps {
        val d = bound("fiio-air-link")
        val sent = FiioTestLink(d).apply { active = 0 }
        assertEquals(160, FiioSuspendSession(d.config, sent).write(profile, true).readback?.slot)
        assertEquals(22 to 160, sent.writes.first())
        val stuck = FiioTestLink(d).apply { active = 0; refuse = 160 }
        assertFailsWith<FiioSelectionRefused> { FiioSuspendSession(d.config, stuck).write(profile, true) }
        assertEquals(listOf(22 to 160), stuck.writes)
        assertEquals(6, stuck.events.dropWhile { it != "set 22" }.drop(1).takeWhile { it == "get 22" }.size)
    }

    @Test fun airLinkWithItsEqOffReadsAsBypassAndASendTurnsItOn() = runSteps {
        val d = bound("fiio-air-link")
        val h = FiioTestLink(d).apply { active = 161; eqOn = false }
        val g = h.guard()
        val off = g.session.readState()
        assertEquals(SlotRef(11, SlotKind.BYPASS), off.activeSlot)
        assertEquals(listOf("get 26", "get 6", "get 70", "get 69", "get 11"), h.events) // no band is asked for; the settings rows and the firmware are
        val p = assertIs<WritePlan.Ready>(g.session.planWrite(profile, SlotRef(161, SlotKind.USER), off))
        val result = g.applyWrite(h.token(p.fingerprint, 161), 1, d.unit, d.usb, "android", p, off, g.session)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification)
        assertTrue(h.eqOn)
        assertEquals(listOf(22 to 161, 26 to 1), h.writes.take(2))
        assertEquals(1, h.writes.count { it.first == 26 })
        // a tap on a slot has to be heard too
        h.eqOn = false
        g.session.readState()
        h.writes.clear()
        assertEquals(162, FiioSuspendSession(d.config, h).selectSlot(162, true))
        assertEquals(listOf(22 to 162, 26 to 1), h.writes)
    }

    @Test fun airLinkBandOfAnUnknownTypeReadsFlatAndTheSlotTakesASend() = runSteps {
        val d = bound("fiio-air-link")
        val h = FiioTestLink(d)
        h.send(7, ReportKind.OUTPUT, FiioCodec(d.config).rawBandWrite(6, -30, 1000, 140, 255).payload())
        val wire = FiioSuspendSession(d.config, h)
        val band = wire.read().raw.bands.single { it.index == 6 }
        assertEquals(FiioRegisters(6, 1000, 0, 140, 0), band)
        assertTrue(wire.write(profile, true).verified)
        val other = FiioTestLink(bound("fiio-k13-r2r"))
        other.send(7, ReportKind.OUTPUT, FiioCodec(other.d.config).rawBandWrite(6, 0, 1000, 140, 255).payload())
        assertFailsWith<IllegalArgumentException> { FiioSuspendSession(other.d.config, other).read() }
    }

    @Test fun airLinkFirmwareBeforeTheEqIsRefusedWithoutAFrame() = runSteps {
        val d = bound("fiio-air-link")
        val old = d.usb.altIds.single()
        val h = FiioTestLink(d.forUsb(old.vid, old.pid, old.productName))
        assertFailsWith<FirmwareWithoutEqException> {
            WriteGuard(FiioFamilyDriver, d, DeviceLink.UsbHid(h), 1, d.unit, d.usb, "android", old).session.readState()
        }
        assertTrue(h.events.isEmpty())
    }

    @Test fun usbSelectionChecksTheSlotAndReadOnlyIsEnforcedInsideTheGuard() = runSteps {
        val d = bound("snowsky-melody")
        val h = FiioTestLink(d)
        val g = h.guard()
        val user = SlotRef(161, SlotKind.USER)
        val selected = g.selectSlot(h.token(WriteGuard.slotFingerprint(user), 161), 1,
            d.unit, d.usb, "android", user, g.session.readState(), g.session)
        assertEquals(user, assertIs<VerificationResult.Verified>(selected).state.activeSlot)
        val alt = d.usb.altIds.single()
        val ro = WriteGuard(FiioFamilyDriver, d, DeviceLink.UsbHid(h), 1, d.unit, d.usb, "android", alt)
        val read = ro.session.readState()
        assertTrue(read.readOnly)
        assertNull(ro.session.reset)
        assertIs<WritePlan.Rejected>(ro.session.planWrite(profile, user, read))
        assertEquals(WriteRefusalCode.READ_ONLY_TRANSPORT, assertFailsWith<WriteRefusedException> {
            ro.selectSlot(h.token(WriteGuard.slotFingerprint(user)), 1, d.unit, d.usb, "android", user, read, ro.session)
        }.code)
        assertEquals(listOf(22 to 161), h.writes)
    }

    @Test fun coldMelodyReadAllowsQDriftOnlyForPlayback() = runSteps {
        val d = bound("snowsky-melody")
        val h = FiioTestLink(d).apply { drift = 1 }
        val g = h.guard()
        val state = g.session.readState()
        val slot = requireNotNull(state.activeSlot)
        val peak = profile.bands.single()
        val sent = profile.copy(bands = listOf(peak.copy(q = 3.66)))
        val plan = assertIs<WritePlan.Ready>(g.session.planWrite(sent, slot, state))
        val outcome = g.applyWrite(h.token(plan.fingerprint), 1, d.unit, d.usb, "android", plan, state, g.session)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(outcome).verification)

        val session = h.guard(2).session
        val read = session.readState()
        assertEquals(3.67, read.bands.first().q)
        assertTrue(session.matchesPlayback(sent, slot, read))
        assertFalse(session.matchesRegisters(sent, slot, read))
        assertFalse(session.matchesPlayback(profile.copy(bands = listOf(peak.copy(q = 3.63))), slot, read))
    }

    @Test fun qSlackIsBoundedAndRamForbidden() = runSteps {
        val d = bound("fiio-ka15")
        for (delta in listOf(1, 2)) {
            val h = FiioTestLink(d).apply { drift = delta }
            val g = h.guard()
            val state = g.session.readState()
            val plan = assertIs<WritePlan.Ready>(g.session.planWrite(profile, requireNotNull(state.activeSlot), state))
            val outcome = g.applyWrite(h.token(plan.fingerprint), 1, d.unit, d.usb, "android", plan, state, g.session)
            val back = assertIs<GuardedWriteOutcome.Completed>(outcome).verification
            if (delta == 1) assertIs<VerificationResult.Verified>(back) else assertIs<VerificationResult.Mismatch>(back)
            assertEquals(WriteRefusalCode.RAM_AB_NOT_PROVEN, assertFailsWith<WriteRefusedException> {
                g.writeTempRam(h.token("ram"), 1, d.unit, d.usb, profile.bands, g.session)
            }.code)
        }
    }

    @Test fun ja11SaveOnlyVerifiedInNewSession() = runSteps {
        val d = bound("fiio-ja11")
        val h = FiioTestLink(d)
        val g = h.guard()
        val state = g.session.readState()
        val p = assertIs<WritePlan.Ready>(g.session.planWrite(profile, requireNotNull(state.activeSlot), state))
        assertEquals(VerificationPolicy.RECONNECT_THEN_VERIFY, p.verification)
        assertIs<GuardedWriteOutcome.AwaitingReturn>(
            g.applyWrite(h.token(p.fingerprint), 1, d.unit, d.usb, "android", p, state, g.session))
        assertTrue(h.events.indexOf("departure") in 0 until h.events.indexOf("set 25"))
        assertEquals("set 25", h.events.last())
        assertIs<VerificationResult.Verified>(h.guard(2).verifyAfterReturn(g, p))
        assertFailsWith<WriteRefusedException> { h.guard(3).verifyAfterReturn(g, p) }
    }

    @Test fun departureBeforeTerminalSetAndKa15AlternateId() = runSteps {
        for ((key, id) in listOf("fiio-ka15" to "uac", "fiio-ja11" to "mic")) {
            val d = bound(key)
            val h = FiioTestLink(d)
            val g = h.guard()
            val state = g.session.readState()
            val leave = requireNotNull(g.session.settingDeparture(id, 1))
            val ids = if (id == "uac") setOf(0x104, 0x103) else setOf(0x102)
            assertEquals(ids, leave.returnsAs.single().usbIds.map { it.second }.toSet())
            suspend fun change(plan: Departure.Planned?) = g.writeSetting(h.token(WriteGuard.settingFingerprint(id, 1)),
                1, d.unit, d.usb, "android", id, 1, state, g.session, plan, quietAudioConfirmed = true)
            assertFailsWith<WriteRefusedException> { change(null) }
            assertTrue(h.writes.isEmpty())
            assertIs<GuardedWriteOutcome.AwaitingReturn>(change(leave))
            assertEquals(listOf("departure", if (id == "uac") "set 32" else "set 18"), h.events.takeLast(2))
            assertFailsWith<IllegalStateException> { g.session.readState() }
            val alt = if (id == "uac") d.usb.altIds.single() else d.usbId
            val returned = WriteGuard(FiioFamilyDriver, d, DeviceLink.UsbHid(h), 2, d.unit, d.usb, "android", alt)
            assertIs<VerificationResult.Verified>(returned.verifySettingAfterReturn(g))
            assertFailsWith<WriteRefusedException> { returned.verifySettingAfterReturn(g) }
        }
    }

    @Test fun legacyMelodyPreviewIsNotPermissionToSendUsbAudio() = runSteps {
        val d = bound("snowsky-melody")
        val h = FiioTestLink(d)
        val legacy = d.config.copy(settings = d.config.settings.map {
            if (it.id == "uac") it.copy(reconnectsAfterWrite = true) else it
        })
        assertFailsWith<IllegalArgumentException> { FiioSuspendSession(legacy, h).sendSettingThenLeave("uac", 0) }
        assertTrue(h.events.isEmpty())
    }

    @Test fun melodyKeepsTheKnownUserAndOtherSettingsAcrossLightAndScaleChanges() = runSteps {
        val d = bound("snowsky-melody")
        val h = FiioTestLink(d)
        val g = h.guard()
        val before = g.session.readState()
        val slot = requireNotNull(before.activeSlot)
        suspend fun change(id: String, state: DacState): DacState {
            val result = g.writeSetting(h.token(WriteGuard.settingFingerprint(id, 1), slot.index),
                1, d.unit, d.usb, "android", id, 1, state, g.session)
            return assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification).state
        }
        val light = change("light", before)
        assertEquals(before.copy(settings = before.settings + ("light" to 1)), light)
        assertEquals(listOf("set 6", "get 6"), h.events.takeLast(2))
        h.active = 9
        val read = g.session.readState()
        assertEquals(light, read)
        val scale = change("volume-steps", read)
        assertEquals(slot, scale.activeSlot)
        assertFalse("volume" in scale.settings)
        val refreshed = g.session.readState()
        assertEquals(slot, refreshed.activeSlot)
        assertEquals(light.settings + ("volume-steps" to 1), refreshed.settings)
        assertEquals(listOf(6 to 1, 12 to 1), h.writes)
        assertNull(h.guard(2).session.readState().activeSlot)
    }

    @Test fun melodyDoesNotCarryTheUserAcrossDifferentBandsAfterASetting() = runSteps {
        val d = bound("snowsky-melody")
        val h = FiioTestLink(d)
        val wire = FiioSuspendSession(d.config, h)
        assertTrue(wire.write(profile.copy(preampDb = -12.0), true, h.active).verified)
        val g = h.guard()
        val before = g.session.readState()
        val result = g.writeSetting(h.token(WriteGuard.settingFingerprint("light", 1)),
            1, d.unit, d.usb, "android", "light", 1, before, g.session)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification)
        h.active = 9
        val read = g.session.readState()
        assertEquals(before.preampDb, read.preampDb)
        assertNotEquals(before.bands, read.bands)
        assertNull(read.activeSlot)
    }

    @Test fun ka15FilterOnlyReadIsRepeated() = runSteps {
        val d = bound("fiio-ka15")
        val h = FiioTestLink(d)
        val g = h.guard()
        val state = g.session.readState()
        h.filterDelay = 2
        val result = g.writeSetting(h.token(WriteGuard.settingFingerprint("filter", 1)),
            1, d.unit, d.usb, "android", "filter", 1, state, g.session, quietAudioConfirmed = true)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification)
        assertEquals(listOf(3 to 1), h.writes)
        assertEquals(listOf(1000, 2500, 2500), h.pauses.filter { it >= 1000 })
    }

    @Test fun aNameThatCannotRoundTripStopsBeforeFactoryClear() = runSteps {
        val d = bound("fiio-ka15")
        val h = FiioTestLink(d)
        val spaced = object : ReportLink by h {
            override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                         matches: (ByteArray) -> Boolean): ByteArray {
                val reply = h.request(reportId, payload, timeoutMs, matches)
                if (reply[4].toInt() == 48) reply[8] = 32
                return reply
            }
        }
        val guard = WriteGuard(FiioFamilyDriver, d, DeviceLink.UsbHid(spaced), 1, d.unit, d.usb, "android", d.usbId)
        val state = guard.session.readState()
        assertFailsWith<InexactBackupException> {
            guard.captureBackup(h.token(WriteGuard.backupFingerprint(state)), 1, d.unit)
        }
        assertTrue(h.writes.all { it.first == 22 })
    }

    @Test fun ticketedBackupResetAndRestore() = runSteps {
        for (key in listOf("fiio-ka15", "snowsky-melody")) {
            val d = bound(key)
            val h = FiioTestLink(d)
            val g = h.guard()
            val state = g.session.readState()
            assertFailsWith<WriteRefusedException> { g.factoryClear(h.token("fake"), 1, d.unit) }
            val saved = g.captureBackup(h.token(WriteGuard.backupFingerprint(state)), 1, d.unit)
            assertTrue(h.writes.all { it.first == 22 })
            g.factoryClear(h.token(WriteGuard.resetFingerprint(saved)), 1, d.unit)
            assertEquals(1, h.writes.count { it.first == 33 })
            assertEquals("set 33", h.events.last())
            assertFailsWith<IllegalStateException> { g.session.readState() }
            val returned = h.guard(2)
            val detachOnly = ReplugEvidence(0, 1, 0, 0, false)
            assertFailsWith<IllegalArgumentException> { returned.compareResetAfterReturn(g, detachOnly) }
            assertEquals("set 33", h.events.last())
            returned.compareResetAfterReturn(g, detachOnly.copy(attachesNow = 1))
            returned.session.readState()
            val token = ActionToken(2, d.unit, h.active, WriteGuard.restoreFingerprint(saved))
            assertFailsWith<WriteRefusedException> { returned.restore(token, 2, d.unit, byteArrayOf()) }
            assertTrue(returned.restore(token, 2, d.unit, saved).ok)
            assertEquals(3, h.writes.count { it.first == 25 })
            assertEquals(1, h.writes.count { it.first == 33 })
        }
        val tiny = FiioTestLink(bound("snowsky-tiny-a"))
        assertTrue(FiioReset.offered(tiny.d.config))
        assertNull(tiny.guard().session.reset)
    }

    @Test fun tinyA0146CanWriteAndVerifyEq() = runSteps {
        val d = bound("snowsky-tiny-a")
        val alt = d.usb.altIds.single()
        assertEquals(0x146, alt.pid)
        val link = FiioTestLink(d.forUsb(alt.vid, alt.pid, alt.productName))
        assertFalse(link.d.readOnly)
        val g = link.guard()
        val state = g.session.readState()
        assertFalse(state.readOnly)
        val plan = assertIs<WritePlan.Ready>(g.session.planWrite(profile, requireNotNull(state.activeSlot), state))
        val result = g.applyWrite(link.token(plan.fingerprint), 1, d.unit, d.usb, "android", plan, state, g.session)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(result).verification)
        assertTrue(link.writes.any { it.first == 25 })
    }

    @Test fun jieziSettingsFollowMeasurementAndUsbRoute() = runSteps {
        val d = bound("fiio-jiezi")
        val values = mapOf("volume" to 59, "balance" to 2, "mic" to 1, "volume-steps" to 1, "uac" to 1)
        for (pid in listOf(0x151, 0x150)) {
            val link = FiioTestLink(d.forUsb(0x2972, pid, d.usbId.productName))
            val g = link.guard()
            for ((id, value) in values) {
                val state = g.session.readState()
                assertEquals(pid == 0x150, state.readOnly)
                assertTrue(state.settings.keys.containsAll(values.keys), state.settings.toString())
                val count = link.writes.size
                suspend fun write() = g.writeSetting(link.token(WriteGuard.settingFingerprint(id, value)),
                    1, d.unit, d.usb, "android", id, value, state, g.session)
                if (state.readOnly || id in setOf("volume-steps", "uac")) {
                    val code = if (state.readOnly) WriteRefusalCode.READ_ONLY_TRANSPORT else WriteRefusalCode.SETTING_NOT_WRITABLE
                    assertEquals(code, assertFailsWith<WriteRefusedException> { write() }.code)
                    assertEquals(count, link.writes.size)
                } else {
                    val result = assertIs<GuardedWriteOutcome.Completed>(write())
                    assertEquals(value, assertIs<VerificationResult.Verified>(result.verification).state.settings[id])
                    assertEquals(count + 1, link.writes.size)
                }
            }
        }
    }

    @Test fun melodyBandGainIsIndependentOfPreamp() {
        val c = bound("snowsky-melody").config
        assertEquals(-24.0..0.0, c.preampMinDb..c.preampMaxDb)
        assertEquals(-24.0..12.0, c.minGainDb..c.maxGainDb)
        val codec = FiioCodec(c)
        fun compile(gain: Double, preamp: Double) = codec.planOnExplicitSend(
            codec.padToDeviceCount(listOf(profile.bands.single().copy(gainDb = gain))), preamp, c.userSlots.min(), true)
        compile(12.0, -24.0)
        compile(-24.0, 0.0)
        assertFailsWith<IllegalArgumentException> { compile(12.0, 1.0) }
        assertFailsWith<IllegalArgumentException> { compile(13.0, 0.0) }
        // Changing the intended preamp bounds need not change either band limit.
        FiioCodec(c.copy(preampMinDb = -18.0))
    }

    @Test fun k13PreampBelongsToTheSlotThatWasRead() = runSteps {
        val d = bound("fiio-k13-r2r")
        val h = FiioTestLink(d).apply { preampLagMs = 620; preamp(160, -40); preamp(163, -60); preamp(165, -50) }
        val wire = FiioSuspendSession(d.config, h)
        assertEquals(-40, wire.read().raw.preampTenths)
        assertEquals(-60, wire.visitSlot(163) { false }.raw.preampTenths)
        wire.returnToSlot(160)
        assertEquals(-40, wire.read().raw.preampTenths)
        assertEquals(-50, wire.readSlot(165, true).raw.preampTenths)
        // Nothing switched since, so nothing to wait for.
        h.pauses.clear()
        wire.read()
        assertEquals(emptyList(), h.pauses)
        // A gesture does not wait for the preamp.
        assertFailsWith<VisitStopped> { wire.visitSlot(163) { h.pauses.sum() >= 400 } }
        assertEquals(400, h.pauses.sum())
        wire.returnToSlot(165)
        assertEquals(-50, wire.read().raw.preampTenths)
    }

    @Test fun ka15BackgroundReadAsksForThePreampNoSoonerThanATapDid() = runSteps {
        val d = bound("fiio-ka15")
        val h = FiioTestLink(d)
        FiioSuspendSession(d.config, h).visitSlot(8) { false }
        assertEquals(500, h.pauses.sum())
    }
}
