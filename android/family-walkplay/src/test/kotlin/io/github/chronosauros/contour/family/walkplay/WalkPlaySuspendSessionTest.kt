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

    @Test fun blackPearlRewritesLegacyTrimOnceEvenWhenTheDisplayedEQIsIdentical() = run {
        val d = bind("trn-black-pearl")
        val link = WalkPlayTestLink(d)
        val g = link.guard()
        suspend fun send(): GuardedWriteOutcome {
            val state = g.session.readState()
            val plan = assertIs<WritePlan.Ready>(g.session.planWrite(profile(), requireNotNull(state.activeSlot), state))
            return g.applyWrite(link.token(plan.fingerprint), 1, d.unit, link.route, "android", plan, state, g.session)
        }
        assertIs<GuardedWriteOutcome.Completed>(send())
        for (old in listOf(0, -6, -7)) {
            link.gain = old
            assertEquals(0.0, g.session.readState().preampDb)
            assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(send()).verification)
            assertEquals(-8, link.gain)
            link.sent.clear()
            assertIs<GuardedWriteOutcome.SkippedIdentical>(send())
            assertTrue(link.sent.isEmpty())
        }
    }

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
            link.gain = -3 + d.model.trimReference // -3 dB of played preamp on each model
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
            assertEquals((if (trn) listOf(0, 9) else emptyList()) + (0 until if (trn) 10 else 8), bands.map { it[4].toInt() })
            assertTrue(bands.all { it[2].toInt() == if (trn) 33 else 24 })
            assertEquals(trn, link.sent.any { it[1].toInt() == 4 })
            assertEquals(state.fingerprint, g.session.readState().fingerprint)
            assertFailsWith<WriteRefusedException> { g.restore(restore, 1, d.unit, saved) }
        }
    }

    @Test fun octaveFilterNeedsQuietPlaybackAndRetainsItsFiveOptions() = run {
        val d = bind("nicehck-octave")
        val key = "ember-filter" // Existing record key for WalkPlay filters requiring quiet audio.
        for (platform in listOf("web", "android")) {
            val link = WalkPlayTestLink(d)
            link.filter = 3
            val g = link.guard(platform)
            val state = g.session.readState()
            assertEquals(2, state.settings[key])
            suspend fun change(quiet: Boolean) =
                g.writeSetting(link.token(WriteGuard.settingFingerprint(key, 3)), 1, d.unit, link.route, platform,
                    key, 3, state, g.session, quietAudioConfirmed = quiet)
            assertEquals(WriteRefusalCode.PLATFORM_BLOCKED,
                assertFailsWith<WriteRefusedException> { change(platform == "web") }.code)
            assertTrue(link.sent.isEmpty())
            if (platform == "android") {
                val write = assertIs<GuardedWriteOutcome.Completed>(change(true))
                assertIs<VerificationResult.Verified>(write.verification)
                assertEquals(4, link.filter)
            }
        }
        assertEquals(5, WalkPlaySettingsCodec.of(d.model).single { it.quietWrite }.options.size)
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

    /** A frame the app sent: a band by its index, a preamp by its register, the two commit frames by their command. */
    private fun names(frames: List<ByteArray>) = frames.joinToString(" ") {
        when (it[1].toInt()) { 9 -> "b${it[4]}"; 3 -> "p${it[4]}"; else -> "c${it[1]}" }
    }

    @Test fun keyxMutesEverySendAndReadsEachFrameBack() = run {
        val keyx = WalkPlayTestLink(bind("truthear-keyx"))
        val session = WalkPlaySuspendSession(keyx.d, keyx)
        val plan = assertIs<WalkPlayPlan.Ready>(session.plan(profile(-7.0)))
        assertEquals(-8, plan.preampDb) // even dB only, down
        keyx.drop = 3 // the mute is lost once: it is read back and sent again
        assertTrue(session.writePlan(plan, true).verified) // from 0 dB: the preamp goes down
        assertEquals("p-40 p-40 b0 b1 b2 b3 b4 b5 b6 b7 p-4 b0 c10 c1", names(keyx.sent))
        keyx.sent.clear()
        keyx.gain = -6 // the register: it plays -12 dB, so -8 goes up, in the same order
        assertTrue(session.writePlan(plan, true).verified)
        assertEquals("p-40 b0 b1 b2 b3 b4 b5 b6 b7 p-4 b0 c10 c1", names(keyx.sent))
        // a value that never reads back stops the send without a band after it and without the save
        val other = profile(-7.0).copy(bands = listOf(Band("a", FilterType.PEAK, 120.0, -2.0, 1.0), Band("b", FilterType.PEAK, 900.0, -1.0, 1.0)))
        for ((lost, gain, sent) in listOf(Triple(3, 0, "p-40 p-40 p-40 p-40"), Triple(9, -6, "p-40 b0 b0 b0 b0"))) {
            keyx.sent.clear()
            keyx.gain = gain
            val stuck = object : ReportLink by keyx {
                override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
                    if (payload[1].toInt() == lost) keyx.sent.add(payload) else keyx.send(reportId, kind, payload)
                }
            }
            val wanted = assertIs<WalkPlayPlan.Ready>(session.plan(if (lost == 9) other else profile(-7.0)))
            assertFalse(WalkPlaySuspendSession(keyx.d, stuck).writePlan(wanted, true).verified)
            assertEquals(sent, names(keyx.sent))
        }
    }

    /**
     * The KEYX as measured (run 2026-12-23-truthear-keyx): a write of band 1 takes the preamp register into the filters, replacing what was there, and so does a write of band 8 while the EQ has a boost;
     * a positive register plays 0 dB. What plays is the register, what was taken in and the bands.
     */
    private class PlayingKeyx(val unit: WalkPlayTestLink) : ReportLink by unit {
        private val grid = Dsp.FreqGrid(Dsp.logFreqs(160))
        private val bands = arrayOfNulls<Wire.DeviceBand>(8)
        private var taken = unit.gain
        var sample: (DoubleArray) -> Unit = {}
        var lose = -1 // the band whose next write never arrives
        override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
            if (payload[1].toInt() == 9 && payload[4].toInt() == lose) { lose = -1; unit.sent.add(payload); return }
            unit.send(reportId, kind, payload)
            if (payload[1].toInt() == 9) {
                val i = payload[4].toInt()
                bands[i] = Wire.parseBand(byteArrayOf(75) + payload)
                if (i == 0 || i == 7 && bands.any { it != null && it.gainDb > 0 }) taken = unit.gain
            }
            sample(level())
        }

        fun level(): DoubleArray {
            val out = DoubleArray(grid.size) { (minOf(unit.gain, 0) + minOf(taken, 0)).toDouble() }
            for (b in bands.filterNotNull()) {
                val q = if (b.type.isShelf) b.q / kotlin.math.sqrt(2.0) else b.q
                val db = Dsp.bandDb(Band("x", b.type, b.freqHz, b.gainDb, q), DacDsp(ShelfForm.Q, 48000.0), grid)
                for (k in out.indices) out[k] += db[k]
            }
            return out
        }
    }

    @Test fun keyxNeverPlaysAboveTheLouderOfTheOldAndTheNewEqWhileASendGoesOut() = run {
        fun peak(hz: Double, db: Double) = Band("p$hz$db", FilterType.PEAK, hz, db, 1.0)
        fun eq(preamp: Double?, vararg bands: Band) = Profile("e", "e", bands = bands.toList(), preampDb = preamp, createdAt = 0, updatedAt = 0)
        val autoEq = eq(-6.0, Band("ls", FilterType.LOW_SHELF, 105.0, 5.5, 0.7), peak(2000.0, -2.3), peak(500.0, 2.0),
            Band("hs", FilterType.HIGH_SHELF, 10000.0, -1.2, 0.7))
        val boosted = listOf(eq(null, peak(100.0, 0.0), peak(1000.0, 12.0)), eq(-30.0, peak(1000.0, 12.0), peak(1000.0, 12.0)), autoEq,
            eq(null, peak(1000.0, 12.0)))
        for ((old, new) in boosted.flatMap { listOf(it to eq(0.0), eq(0.0) to it) }) for (lost in listOf(-1, 0)) { // 0: the stand-in on band 1 is lost once
            val playing = PlayingKeyx(WalkPlayTestLink(bind("truthear-keyx")))
            val session = WalkPlaySuspendSession(playing.unit.d, playing)
            assertTrue(session.writePlan(assertIs<WalkPlayPlan.Ready>(session.plan(old)), true).verified)
            val before = playing.level()
            val steps = ArrayList<DoubleArray>()
            playing.sample = { steps.add(it) }
            playing.lose = lost
            assertTrue(session.writePlan(assertIs<WalkPlayPlan.Ready>(session.plan(new)), true).verified)
            val after = playing.level()
            steps.forEachIndexed { n, level ->
                val over = level.indices.maxOf { level[it] - maxOf(before[it], after[it]) }
                assertTrue(over <= 1.0, "frame $n of ${old.preampDb} to ${new.preampDb} dB, lost band $lost: plays $over dB above both")
            }
        }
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
