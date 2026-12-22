@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.fosi.FosiWriteRefused
import io.github.chronosauros.contour.family.fiio.FiioBoundDevice
import kotlin.io.path.createTempDirectory
import kotlin.io.path.pathString
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

class InterruptedWriteMatrixTest {
    @Test fun jm12() = sweep("jcally-jm12")
    @Test fun ds3() = sweep("fosi-audio-ds3")
    @Test fun ds3Uac1() = sweep("fosi-audio-ds3", alternate = true)
    @Test fun duskFromStock() = sweep("moondrop-dusk")
    @Test fun dawn() = sweep("moondrop-dawn-pro-2")
    @Test fun micro() = sweep("crinear-protocol-micro")
    @Test fun ka15() = sweep("fiio-ka15")
    @Test fun ja11() = sweep("fiio-ja11")
    @Test fun retroGaia() = sweep("snowsky-retro-nano")
    @Test fun filter() = sweep("fiio-ka15", Operation.FILTER)
    @Test fun modeChange() = sweep("fiio-ka15", Operation.UAC)
    @Test fun factoryClear() = sweep("crinear-protocol-micro", Operation.CLEAR)
    @Test fun restore() = sweep("crinear-protocol-micro", Operation.RESTORE)
    @Test fun clearWithReplug() = sweep("fiio-ka15", Operation.CLEAR)
    @Test fun restoreBanks() = sweep("fiio-ka15", Operation.RESTORE)
    @Test fun temporaryAB() = sweep("crinear-protocol-micro", Operation.RAM)

    @Test fun restoreDoesNotSetAnUnreadSetting() = runTest {
        val route = InterruptionRoute("fiio-ka15", Operation.RESTORE)
        val catalog = DeviceCatalog(::resourceText)
        val dir = createTempDirectory("restore-settings")
        try {
            val file = dir.resolve("pending.json").pathString
            val control = Trial(this, catalog, route, file, null)
            control.run()
            val normal = control.wire.attempts
            val afterSave = normal.indexOfLast(route::terminal) + 1
            val settings = (catalog.bind(route.id, ReleaseChannel.BETA) as FiioBoundDevice)
                .config.settings.mapNotNull { it.writeCommand }
            val index = (afterSave until normal.size).first { i ->
                !normal[i].mutation && normal[i].frame.bytes[4].toInt() in settings
            }
            val trial = Trial(this, catalog, route, file, Cut(index, Edge.SENT, Failure.TIMEOUT))
            trial.run()
            assertEquals(0, trial.checkTrace(normal), "Unexpected SET after silent settings GET")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // BEFORE(i) covers k = 0 .. N-1. SENT(i) and REPLIED(i) cover k = 1 .. N.
    // One-way frames have no RX, and neither a late nor a stale reply can replace it.
    private fun cases(normal: List<Transfer>, rebootAt: Int) = sequence {
        for ((i, tx) in normal.withIndex()) {
            for (fault in Failure.entries) {
                if (fault == Failure.PAST_RETURN) {
                    if (tx.replied && i >= rebootAt) yield(Cut(i, Edge.SENT, fault))
                } else if (fault == Failure.LATE || fault == Failure.PREVIOUS) {
                    if (tx.replied) yield(Cut(i, Edge.SENT, fault))
                } else {
                    yield(Cut(i, Edge.BEFORE, fault))
                    yield(Cut(i, Edge.SENT, fault))
                    if (tx.replied) yield(Cut(i, Edge.REPLIED, fault))
                }
            }
        }
    }

    private fun sweep(id: String, operation: Operation = Operation.EQ, alternate: Boolean = false) = runTest {
        val route = InterruptionRoute(id, operation, alternate)
        val catalog = DeviceCatalog(::resourceText)
        val dir = createTempDirectory("interrupted-write")
        try {
            val file = dir.resolve("pending.json").pathString
            val baseline = Trial(this, catalog, route, file, null)
            baseline.run()
            val normal = baseline.wire.attempts
            assertTrue(normal.any { it.mutation })
            val saves = normal.count(route::terminal)
            if (operation != Operation.RAM) {
                val lastMutation = normal.indexOfLast { it.mutation }
                assertTrue(normal.drop(lastMutation + 1).any { it.replied && !it.mutation },
                    "ACK alone cannot verify a write")
            }
            if (operation == Operation.RAM) assertTrue(normal.all { it.type == FrameClass.TEMP_RAM })
            val rebootAt = baseline.rebootAt ?: normal.size
            val addresses = normal.filter(route::terminal).map { it.frame }
            assertEquals(addresses.size, addresses.distinct().size, "Duplicate SAVE in control run")
            var n = 0
            var sent = 0
            var sentChanges = 0
            var sentSaves = 0
            var mutations = 0
            var terminals = 0
            var confirmed = 0
            var extraSettings = 0
            for (cut in cases(normal, rebootAt)) {
                val trial = Trial(this, catalog, route, file, cut)
                try {
                    trial.run()
                    extraSettings += trial.checkTrace(normal)
                    if (trial.confirmed) {
                        if (operation == Operation.EQ) assertEquals(baseline.target, trial.target, "Wrong EQ on return")
                        confirmed++
                    }
                    sent += trial.wire.attempts.count { it.delivered }
                    sentChanges += trial.wire.attempts.count { it.delivered && it.mutation }
                    sentSaves += trial.wire.attempts.count { it.delivered && route.terminal(it) }
                    val issued = trial.wire.attempts.filter { it.mutation }
                    mutations += issued.size
                    terminals += issued.count(route::terminal)
                    n++
                } catch (e: Throwable) {
                    throw AssertionError("${route.label} $operation $cut of ${normal.size}: ${e.message}", e)
                }
            }
            assertEquals(0, extraSettings, "Unexpected restore SETs after silence")
            val rx = normal.count { it.replied }
            assertEquals(12 * normal.size + 8 * rx + normal.drop(rebootAt).count { it.replied }, n)
            println("INTERRUPT | ${route.label} | $operation | N=${normal.size} | RX=$rx | " +
                "mutations=${normal.count { it.mutation }} | SAVE/commit=$saves | cases=$n | " +
                "sent=$sent | mutations TX/attempted=$sentChanges/$mutations | " +
                "SAVE/commit TX/attempted=$sentSaves/$terminals | recovered=$confirmed | restore SETs after silence=$extraSettings")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private class Trial(
        private val scope: TestScope,
        private val catalog: DeviceCatalog,
        private val route: InterruptionRoute,
        private val file: String,
        private val cut: Cut?,
    ) {
        private val failure = cut?.failure
        private val process = Job()
        private val disk = if (failure?.death == true) InterruptionJournal(file) else null
        private val store = disk ?: MemoryStore()
        private val channel = if (route.id == "fiio-ka15" && route.operation in setOf(Operation.CLEAR, Operation.RESTORE))
            ReleaseChannel.REVIEW else ReleaseChannel.BETA
        private val f = HubFixture(scope, catalog = catalog, journalStore = store, channel = channel,
            processScope = scope.backgroundScope + process)
        private val device = catalog.bind(route.id, ReleaseChannel.BETA)
        private val raw = route.reports(f, device)
        val wire = InterruptionWire(scope, device) { fault ->
            if (fault.detach) f.hub.onEndpointsChanged(emptyList())
            if (fault.death) {
                checkNotNull(disk).crashed = true
                process.cancel()
                awaitCancellation()
            }
        }
        private val link = raw?.let(wire::wrap) ?: wire.wrap(SessionReplayMatrixTest.RetroRegisters())
        var rebootAt: Int? = null
            private set
        private var recoveredAt: Int? = null
        var confirmed = false
            private set
        var target: ExpectedState? = null
            private set

        private suspend fun attach(hub: HubFixture, handle: String, twin: Boolean = false) {
            if (raw is KtTestLink) raw.disconnected = false
            val endpoint = route.endpoint(hub, handle, twin)
            hub.map(endpoint, link)
            hub.show(endpoint)
        }

        suspend fun run() {
            try {
                assertNull(store.read())
                attach(f, "start")
                val copy = route.prepare(f, link)
                wire.arm(cut)
                val job = (scope.backgroundScope + process).async { runCatching { route.perform(f, copy) } }
                tick()
                val action = if (job.isCancelled) null else job.await()
                val result = action?.getOrNull()
                val receipt = result as? SendResult.AwaitingReturn
                val resetPending = result == ResetState.AwaitingReplug
                if ((receipt != null || resetPending) && !wire.hit) {
                    rebootAt = wire.attempts.size
                    wire.returnWindow = assertIs<HubState.AwaitingReturn>(f.state).departure.withinMs
                    f.show()
                    attach(f, "reboot")
                    tick()
                }
                if (cut == null) {
                    checkNormal(result, receipt, action?.exceptionOrNull())
                    return
                }
                assertTrue(wire.hit, "Did not reach cut")
                assertFalse(result is SendResult.SkippedIdentical)
                if (failure == Failure.LATE || failure == Failure.PAST_RETURN) assertTrue(wire.lateArrived)
                if (cut.failure.death) {
                    assertTrue(process.isCancelled)
                    coldRead()
                    return
                }
                val immediate = (result as? SendResult.Completed)?.verification
                assertFalse(immediate is VerificationResult.Verified, "Verified before recovery")
                assertFalse(f.hub.uiState.value.verification is VerificationResult.Verified, "UI still says Verified")
                assertFalse(result is ResetRestoreResult && result.ok, "Restore reported success")
                assertFalse(f.hub.uiState.value.reset is ResetState.Restored, "UI still says Restored")
                assertFalse(result is ResetState.ReadyToRestore || result is VerificationResult.UnverifiedTempRam)
                if (cut.failure.detach) {
                    f.show()
                    recoveredAt = wire.attempts.size
                    wire.reopen()
                    attach(f, "again", cut.failure.twin)
                    checkFresh(f)
                } else if (f.state is HubState.AwaitingReturn) {
                    val window = assertIs<HubState.AwaitingReturn>(f.state).departure.withinMs
                    f.show()
                    scope.advanceTimeBy(window.toLong() + 1)
                    scope.runCurrent()
                }
                val verdict = receipt?.awaitVerification() ?: immediate
                if (resetPending) {
                    val ui = f.hub.uiState.value
                    if (ui.reset is ResetState.ReadyToRestore) {
                        assertEquals(Failure.SAME, failure)
                        assertNotNull(recoveredAt)
                    } else {
                        assertIs<ResetState.Invalidated>(ui.reset)
                    }
                    assertNull(store.read())
                    return
                }
                if (verdict is VerificationResult.Verified) {
                    assertEquals(Failure.SAME, failure)
                    checkConfirmed(f, verdict)
                } else {
                    val error = action?.exceptionOrNull()
                    if (error != null && error !is LinkClosedException && error !is LinkTimeoutException &&
                        error !is CancellationException && error !is WriteRefusedException && error !is FosiWriteRefused &&
                        !(route.operation == Operation.CLEAR && error is IllegalStateException &&
                            error.message?.startsWith("the session ended after step") == true)) throw error
                    assertTrue(error != null || verdict is VerificationResult.NotConfirmed ||
                        verdict is VerificationResult.Mismatch || result is ResetRestoreResult && !result.ok,
                        "Missing failure for $result")
                    assertFalse(f.hub.uiState.value.verification is VerificationResult.Verified)
                }
                assertNull(store.read())
            } finally {
                process.cancel()
                f.hub.close()
            }
        }

        private fun tick() {
            scope.runCurrent()
            if (wire.advanceMs > 0 && !wire.lateArrived) {
                scope.advanceTimeBy(wire.advanceMs)
                scope.runCurrent()
            }
        }

        private suspend fun checkNormal(result: Any?, receipt: SendResult.AwaitingReturn?, error: Throwable?) {
            if (error != null) throw error
            when (route.operation) {
                Operation.CLEAR -> assertIs<ResetState.ReadyToRestore>(f.hub.uiState.value.reset)
                Operation.RESTORE -> assertTrue(assertIs<ResetRestoreResult>(result).ok)
                Operation.RAM -> assertIs<VerificationResult.UnverifiedTempRam>(result)
                else -> {
                    val verdict = receipt?.awaitVerification() ?: assertIs<SendResult.Completed>(result).verification
                    assertEquals(f.read, assertIs<VerificationResult.Verified>(verdict).state)
                    target = ExpectedState(f.read.activeSlot?.index, f.read.fingerprint)
                }
            }
            assertNull(store.read())
        }

        private suspend fun coldRead() {
            val fresh = InterruptionJournal(file)
            val record = fresh.read()
            assertEquals(route.operation.journaled, record != null, "Missing or unexpected durable intent")
            val next = HubFixture(scope, catalog = catalog, journalStore = fresh, channel = channel)
            try {
                recoveredAt = wire.attempts.size
                wire.reopen()
                attach(next, "cold", checkNotNull(failure).twin)
                checkFresh(next)
                val result = next.connected.reconciled
                assertEquals(result, next.hub.uiState.value.verification)
                when {
                    record == null -> assertNull(result)
                    failure.twin || record.returnWithinMs == 0 -> assertIs<VerificationResult.NotConfirmed>(result)
                    else -> {
                        assertEquals(route.id, record.recordId)
                        assertEquals("key-a", record.localUnitKey)
                        val same = next.read.activeSlot?.index == record.slot &&
                            if (route.operation == Operation.EQ) next.read.fingerprint == record.expectedFingerprint
                            else next.read.settings[route.operation.setting] == 1
                        if (same) checkConfirmed(next, assertIs<VerificationResult.Verified>(result))
                        else assertIs<VerificationResult.Mismatch>(result)
                    }
                }
                assertIs<ResetState.Idle>(next.hub.uiState.value.reset)
                assertIs<AbState.Idle>(next.hub.uiState.value.ab)
                assertNull(fresh.read())
            } finally {
                next.hub.close()
            }
        }

        private fun checkFresh(hub: HubFixture) {
            assertEquals(if (failure!!.twin) "unit-b" else "unit-a", hub.read.unit.serial)
            val reads = wire.attempts.drop(checkNotNull(recoveredAt))
            assertTrue(reads.any { !it.mutation && it.replied })
            // The one authorized reset comparison visits USER banks. Its exact
            // selection sequence is checked against the control in checkTrace.
            if (hub.hub.uiState.value.reset !is ResetState.ReadyToRestore) {
                assertTrue(reads.none { it.mutation }, "Unsolicited mutation on return")
            }
        }

        private fun checkConfirmed(hub: HubFixture, verdict: VerificationResult.Verified) {
            assertFalse(checkNotNull(failure).twin)
            assertNotNull(recoveredAt)
            assertEquals(hub.read, verdict.state)
            assertEquals(verdict, hub.hub.uiState.value.verification)
            route.operation.setting?.let { assertEquals(1, hub.read.settings[it]) }
            target = ExpectedState(hub.read.activeSlot?.index, hub.read.fingerprint)
            confirmed = true
        }

        fun checkTrace(normal: List<Transfer>): Int {
            val point = requireNotNull(cut)
            val actual = wire.attempts
            for (i in 0..point.index) assertEquals(normal[i].frame, actual[i].frame, "TX $i")
            assertEquals(point.edge != Edge.BEFORE, actual[point.index].delivered)
            val expected = normal.filter { it.mutation }
            // All backed-up settings match in the control. Count any extra
            // SET by command independently of the packet counters.
            val rows = if (route.operation == Operation.RESTORE && device is FiioBoundDevice)
                device.config.settings.mapNotNull { it.writeCommand }.toSet() else emptySet()
            val settings = mutableSetOf<Int>()
            val mutations = actual.filter { tx ->
                if (!tx.mutation) return@filter false
                val cmd = tx.frame.bytes.getOrNull(4)?.toInt()?.and(255)
                if (cmd == null || cmd !in rows) return@filter true
                assertTrue(point.failure.silent)
                assertTrue(settings.add(cmd), "Repeated restore SET $cmd")
                false
            }
            assertTrue(mutations.size <= expected.size, "Repeated mutation")
            for (i in mutations.indices) assertEquals(expected[i].frame, mutations[i].frame, "Mutation $i")
            assertTrue(mutations.count(route::terminal) <= normal.count(route::terminal),
                "Repeated SAVE/commit")
            return settings.size
        }
    }
}
