package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire
import kotlin.coroutines.*
import kotlin.test.*

class WalkPlaySuspendSessionTest {
    private fun run(block: suspend () -> Unit) {
        var done: Result<Unit>? = null
        block.startCoroutine(object : Continuation<Unit> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) { done = result }
        })
        requireNotNull(done).getOrThrow()
    }

    private fun profile(db: Double = 0.0) = Profile("test", "test",
        bands = listOf(Band("a", FilterType.PEAK, 120.0, -2.0, 1.0)), preampDb = db, createdAt = 0, updatedAt = 0)

    @Test fun tp65OnlyChangedBandThenApplyAndNoPreampOrReadOnlyWrite() = run {
        val d = bind("epz-tp65")
        val link = WalkPlayTestLink(d)
        val g = link.guard()
        val state = g.session.readState()
        val slot = requireNotNull(state.activeSlot)
        assertIs<WritePlan.Rejected>(g.session.planWrite(profile(-1.0), slot, state))
        val plan = assertIs<WritePlan.Ready>(g.session.planWrite(profile(), slot, state))
        assertTrue(g.session.asPlayed(plan, 48000).isEmpty())
        val outcome = g.applyWrite(link.token(plan.fingerprint), 1, d.unit, link.route, "android", plan, state, g.session)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(outcome).verification)
        assertEquals(listOf(9, 10), link.sent.map { it[1].toInt() })
        assertEquals(0, link.sent.first()[4].toInt())
        assertContentEquals("010a040000ffff".hexToByteArray().copyOf(63), link.sent.last())
        val ro = WalkPlayTestLink(WalkPlayFamilyDriver.bind(d.record.copy(transports = listOf(link.route.copy(readOnly = true)))))
        val guard = ro.guard()
        assertIs<WritePlan.Rejected>(guard.session.planWrite(profile(), slot, guard.session.readState()))
        assertFailsWith<IllegalArgumentException> {
            val session = WalkPlaySuspendSession(ro.d, ro)
            session.writePlan(assertIs<WalkPlayPlan.Ready>(session.plan(profile())), true)
        }
        assertTrue(ro.sent.isEmpty())
    }

    @Test fun ramInvalidatesPendingResetAndMatchingRamStillNeedsPersistentSave() = run {
        val d = bind("crinear-protocol-micro")
        val link = WalkPlayTestLink(d)
        val g = link.guard()
        val state = g.session.readState()
        val saved = g.captureBackup(link.token(WriteGuard.backupFingerprint(state)), 1, d.unit)
        val bands = profile().bands
        g.writeTempRam(link.token(WriteGuard.tempFingerprint(bands)), 1, d.unit, link.route, bands, g.session)
        assertFailsWith<WriteRefusedException> { g.factoryClear(link.token(WriteGuard.resetFingerprint(saved)), 1, d.unit) }
        val ram = g.session.readState()
        val p = assertIs<WritePlan.Ready>(g.session.planWrite(profile(), requireNotNull(ram.activeSlot), ram))
        assertEquals(ram.fingerprint, p.fingerprint)
        link.sent.clear()
        val outcome = g.applyWrite(link.token(p.fingerprint), 1, d.unit, link.route, "android", p, ram, g.session)
        assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(outcome).verification)
        assertTrue(link.sent.any { it[1].toInt() == 1 })
    }

    @Test fun resetRequiresBackupAndFreshConsentThenRestoresTheWholeBank() = run {
        for (d in records.map(::bind)) {
            val link = WalkPlayTestLink(d)
            val g = link.guard()
            if (d.model.id !in listOf("micro", "echo-a", "trn")) {
                assertNull(g.session.reset)
                continue
            }
            link.gain = -3
            val state = g.session.readState()
            if (d.model.id == "trn") assertEquals(0, state.settings["mic"])
            assertFailsWith<WriteRefusedException> { g.factoryClear(link.token("fake"), 1, d.unit) }
            val saved = g.captureBackup(link.token(WriteGuard.backupFingerprint(state)), 1, d.unit)
            assertTrue(link.sent.isEmpty())
            val clear = link.token(WriteGuard.resetFingerprint(saved))
            assertTrue(g.factoryClear(clear, 1, d.unit).isNotEmpty())
            assertEquals(0, link.gain)
            assertEquals(3000, link.pauses.last())
            assertEquals(16, link.sent.size)
            assertEquals((0..7).toList(), link.sent.filter { it[2].toInt() == 24 }.map { it[4].toInt() })
            assertEquals((1..4).toList(), link.sent.filter { it[1].toInt() == 5 }.map { it[2].toInt() })
            g.session.readState()
            assertFailsWith<WriteRefusedException> { g.factoryClear(clear, 1, d.unit) }
            val restore = link.token(WriteGuard.restoreFingerprint(saved))
            assertFailsWith<WriteRefusedException> { g.restore(restore, 1, d.unit, saved + 0) }
            link.sent.clear()
            assertTrue(g.restore(restore, 1, d.unit, saved).ok)
            val trn = d.model.id == "trn"
            val bands = link.sent.filter { it[1].toInt() == 9 }
            assertEquals((0 until if (trn) 10 else 8).toList(), bands.map { it[4].toInt() })
            assertTrue(bands.all { it[2].toInt() == if (trn) 33 else 24 })
            assertEquals(trn, link.sent.any { it[1].toInt() == 4 })
            assertEquals(state.fingerprint, g.session.readState().fingerprint)
            assertFailsWith<WriteRefusedException> { g.restore(restore, 1, d.unit, saved) }
        }
    }

    @Test fun emberQuietAudioAndPlatformAndStereoReadback() = run {
        val d = bind("aful-ember-01")
        for (platform in listOf("web", "android")) {
            val link = WalkPlayTestLink(d)
            val g = link.guard(platform)
            val state = g.session.readState()
            suspend fun change(id: String, value: Int, quiet: Boolean = false) =
                g.writeSetting(link.token(WriteGuard.settingFingerprint(id, value)), 1, d.unit, link.route, platform,
                    id, value, state, g.session, quietAudioConfirmed = quiet)
            assertEquals(WriteRefusalCode.PLATFORM_BLOCKED,
                assertFailsWith<WriteRefusedException> { change("ember-filter", 4, platform == "web") }.code)
            assertEquals(WriteRefusalCode.SETTING_NOT_WRITABLE,
                assertFailsWith<WriteRefusedException> { change("dac-filter", 4, true) }.code)
            assertTrue(link.sent.isEmpty())
            if (platform == "web") continue
            val volume = assertIs<GuardedWriteOutcome.Completed>(change("volume", -47))
            assertIs<VerificationResult.Verified>(volume.verification)
            val controls = g.log.snapshot().filter { it.reportId == null }
            assertEquals(2, controls.count { it.hex.startsWith("2101") && it.hex.endsWith("80E8") })
            assertEquals(2, controls.count { it.direction == WireDirection.RX && it.hex == "80E8" })
            link.drop = 17
            val filter = assertIs<GuardedWriteOutcome.Completed>(change("ember-filter", 4, true))
            assertIs<VerificationResult.Verified>(filter.verification)
            assertEquals(listOf(5, 5), link.sent.map { it[3].toInt() })
        }
    }

    @Test fun threeTimeoutsExtraTrnAttemptAndModelSpecificRetries() = run {
        for (id in listOf("trn-black-pearl", "crinear-protocol-max")) {
            val link = WalkPlayTestLink(bind(id))
            link.missing = 3
            val session = WalkPlaySuspendSession(link.d, link)
            if (id.startsWith("trn")) assertEquals(10, session.read().bands.size)
            else assertFailsWith<LinkTimeoutException> { session.read() }
            assertEquals(0, link.missing)
        }
        val space = WalkPlayTestLink(bind("tanchjim-space-ii"))
        space.drop = 17
        assertTrue(WalkPlaySuspendSession(space.d, space).writeSetting("dac-filter", 3, true).verified)
        assertEquals(2, space.sent.size)
        val ember = WalkPlayTestLink(bind("aful-ember-01"))
        ember.drop = 9
        val s = WalkPlaySuspendSession(ember.d, ember)
        assertTrue(s.writePlan(assertIs<WalkPlayPlan.Ready>(s.plan(profile())), true).verified)
        assertEquals(20, ember.sent.count { it[1].toInt() == 9 })
    }

    @Test fun emberDoesNotRetryWhenTheSlotByteDiffersEvenIfABandWasLost() = run {
        val ember = WalkPlayTestLink(bind("aful-ember-01"))
        ember.drop = 9 // Band 0 keeps its original slot byte (1).
        val s = WalkPlaySuspendSession(ember.d, ember)
        val result = s.writePlan(assertIs<WalkPlayPlan.Ready>(s.plan(profile())), true, slotByte = 0)
        assertFalse(result.verified)
        assertContains(requireNotNull(result.reason), "slot: wrote 0, read 1")
        assertEquals(10, ember.sent.count { it[1].toInt() == 9 })
        val flashEq = Wire.ADDED_COMMIT.last().copyOfRange(1, Wire.REPORT_SIZE)
        assertEquals(1, ember.sent.count { it.contentEquals(flashEq) })
    }

    @Test fun coefficientsAtDesignRateAndRegistersAtStreamRate() = run {
        for (id in listOf("crinear-protocol-micro", "crinear-protocol-max")) {
            val g = WalkPlayTestLink(bind(id)).guard()
            val state = g.session.readState()
            val p = assertIs<WritePlan.Ready>(g.session.planWrite(profile(), requireNotNull(state.activeSlot), state))
            val at48 = g.session.asPlayed(p, 48000)
            assertTrue(at48.isNotEmpty())
            assertEquals(id.endsWith("micro"), at48 == g.session.asPlayed(p, 96000))
        }
    }
}
