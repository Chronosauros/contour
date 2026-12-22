package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.*
import kotlin.test.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.runTest

internal const val KA = "fiio-ka15"
internal const val ME = "snowsky-melody"
internal enum class ReturnCase { OK, V, W, R, T, U }

/** Observe the double's actual bank separately from the value seen by the driver.
 * The last SELECT is identified by the entire visit sequence, never by target alone. */
internal class CopyWire(val dac: FiioTestLink) : ReportLink by dac {
    private val users = dac.d.config.userSlots.sorted()
    val start = users.first()
    val last = users.last()
    val path = (if (start == 7) users.drop(1) else users) + start
    private var mode = ReturnCase.OK
    private var pending: Int? = null
    val picks = mutableListOf<Int>()
    var attempts = 0
    var delivered = 0
    var received = 0
    var expired = 0
    var resets = 0
    var saves = 0
    var backGets = 0
    var answer: Int? = null
    val pauses = mutableListOf<Int>()
    private val events = StringBuilder()

    @Suppress("UNCHECKED_CAST")
    private fun <K> registers(field: String) =
        dac.javaClass.getDeclaredField(field).apply { isAccessible = true }
            .get(dac) as MutableMap<K, List<Int>>

    private val bands = registers<Pair<Int, Int>>("bands")
    private val preamps = registers<Int>("preamps")
    private val values = registers<Int>("values")
    private val seen = mutableListOf<Pair<Int, Int>>()
    private var q100 = 0
    private var q101 = 0
    private var cleared = false

    init {
        assertEquals(if (start == 7) listOf(7, 8, 9) else listOf(160, 161, 162), users)
        assertEquals(10, dac.d.config.maxFilters)
        assertEquals(11, dac.d.config.settings.size)
        assertEquals(start, dac.active)
        assertTrue(dac.events.isEmpty())
        for ((n, slot) in users.withIndex()) {
            val k = n + 1
            preamps[slot] = listOf(0, 10 * k)
            for (i in 0 until 10) {
                val hz = 1000 * k + 10 * i
                bands[slot to i] = listOf(i, 255, 256 - 10 * k, hz / 256, hz % 256, 0, 100, 0)
            }
        }
        values[2] = listOf(27)
        values[7] = listOf(0, 3)
        assertEquals(30, bands.size)
    }

    private val original = bands.mapValues { it.value.toList() }
    private val originalPre = preamps.mapValues { it.value.toList() }
    private val originalValues = values.mapValues { it.value.toList() }

    // Derive the entire expected image independently of the capture and file.
    fun expected(q: Int, generation: Long): FiioResetBackup {
        val config = dac.d.config
        val slots = users.mapIndexed { n, slot ->
            val rows = List(10) { i -> FiioRegisters(i, (n + 1) * 1000 + i * 10, -10 * (n + 1), q, 0) }
            FiioSlotBackup(slot, "FLAT", FiioSnapshot(config.productName, slot, 10, 10 * (n + 1), rows))
        }
        val settings = config.settings.associate {
            it.id to when (it.id) {
                "volume" -> 27
                "balance" -> -3
                else -> 0
            }
        }
        return FiioResetBackup(config.productName, generation, start, slots, settings)
    }

    fun checkImage(bytes: ByteArray, q: Int, generation: Long) {
        val image = FiioResetBackup.parse(bytes.decodeToString())
        assertEquals(users, image.slots.map { it.slot })
        for ((slot, _, snapshot) in image.slots) {
            assertEquals(slot, snapshot.activeSlot)
            assertEquals(10, snapshot.count)
            assertEquals((0..9).toList(), snapshot.bands.map { it.index })
            assertEquals(List(10) { q }, snapshot.bands.map { it.qHundredths })
        }
        val target = expected(q, generation)
        assertEquals(target, image)
        assertContentEquals(target.toText().encodeToByteArray(), bytes)
    }

    private fun bandResponse(slot: Int, payload: ByteArray, rx: ByteArray) {
        val i = payload[6].toInt() and 255
        val data = rx.copyOfRange(6, 14).map { it.toInt() and 255 }
        assertEquals(i, data.first())
        val q = data[5] * 256 + data[6]
        if (cleared) {
            assertEquals(listOf(i, 0, 0, 0, 100, 0, 100, 0), data)
        } else {
            val row = original.getValue(slot to i)
            assertEquals(row.take(6) + (100 + dac.drift) + row.last(), data)
        }
        if (q == 100) q100++ else {
            assertEquals(101, q)
            q101++
        }
        seen += slot to i
    }

    private fun checkRegisters() {
        if (cleared) {
            assertTrue(bands.isEmpty() && preamps.isEmpty() && values.isEmpty())
        } else {
            assertEquals(original, bands)
            assertEquals(originalPre, preamps)
            assertEquals(originalValues, values)
        }
    }

    fun begin(fault: ReturnCase = ReturnCase.OK) {
        checkRegisters()
        seen.clear()
        q100 = 0
        q101 = 0
        mode = fault
        picks.clear()
        pauses.clear()
        pending = null
        answer = null
        backGets = 0
        attempts = 0
        delivered = 0
        received = 0
        expired = 0
        resets = 0
        saves = 0
        events.clear()
    }

    fun report(stage: String, result: String) {
        checkRegisters()
        println("BANDS $stage q100=$q100 q101=$q101 unique=${seen.distinct().size} cleared=$cleared")
        println("COPY $stage tx=$attempts delivered=$delivered rx=$received expired=$expired " +
            "select=${picks.size} reset=$resets save=$saves active=${dac.active} back=$backGets " +
            "answer=$answer $result")
        println("WIRE $stage $events")
    }

    override suspend fun pause(ms: Int) {
        events.append("p$ms ")
        if (pending == start && picks == path) pauses += ms
        dac.pause(ms)
        delay(ms.toLong())
    }

    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        attempts++
        error("Unexpected send")
    }

    override suspend fun getReport(reportId: Int, kind: ReportKind): ByteArray? {
        attempts++
        error("Unexpected getReport")
    }

    override suspend fun classRequest(req: ClassRequest): Int {
        attempts++
        error("Unexpected classRequest")
    }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                 matches: (ByteArray) -> Boolean): ByteArray {
        attempts++
        val old = dac.active
        events.append("$old>${payload.toHexString()}")
        val cmd = payload[4].toInt() and 255
        val write = payload[0] == 0xaa.toByte()
        val select = write && cmd == 22
        val getSlot = !write && cmd == 22
        if (write) when (cmd) {
            22 -> {
                assertNull(pending)
                val to = payload[6].toInt() and 255
                assertEquals(path[picks.size], to)
                picks += to
                pending = to
            }
            33 -> resets++
            25 -> saves++
            else -> error("Unexpected write")
        }
        val back = pending == start && picks == path
        if (back && select) assertEquals(last, old)
        if (!select && pending != null) assertTrue(getSlot)
        if (back && getSlot) backGets++
        val refuse = select && back && (mode == ReturnCase.R || mode == ReturnCase.U)
        val lose = getSlot && back && (mode == ReturnCase.T || mode == ReturnCase.U)
        val change = getSlot && (back && mode == ReturnCase.W || pending == users[1] && mode == ReturnCase.V)
        if (refuse) dac.refuse = start
        var reply: ByteArray? = null
        val count = dac.events.size
        try {
            dac.request(reportId, payload, timeoutMs) { generated ->
                assertNull(reply)
                events.append(":${dac.active}<${generated.toHexString()}")
                if (select) {
                    assertContentEquals(payload, generated)
                    assertEquals(if (refuse) old else pending, dac.active)
                }
                if (getSlot) assertEquals(dac.active, generated[6].toInt() and 255)
                if (lose) {
                    events.append("!drop ")
                    true // only the double sees this response
                } else {
                    val rx = if (change) generated.copyOf().also { it[6] = last.toByte() } else generated
                    if (change) events.append("~${rx.toHexString()}")
                    assertTrue(matches(rx))
                    if (!write && cmd == 21) bandResponse(old, payload, rx)
                    reply = rx
                    received++
                    events.append("+ ")
                    if (getSlot && pending != null) {
                        if (back) answer = rx[6].toInt() and 255
                        pending = null
                    }
                    true
                }
            }
        } catch (e: Exception) {
            events.append(":${dac.active}!${e.javaClass.simpleName} ")
            throw e
        } finally {
            dac.refuse = null
            if (write && cmd == 33 && dac.events.size > count) cleared = true
            delivered += dac.events.size - count
        }
        if (lose) {
            delay(timeoutMs.toLong())
            expired++
            throw LinkTimeoutException("No slot confirmation")
        }
        return checkNotNull(reply)
    }

    fun checkVisit(fault: ReturnCase) {
        val silent = fault == ReturnCase.T || fault == ReturnCase.U
        val incomplete = fault == ReturnCase.V
        if (!incomplete) assertEquals(original.keys, seen.toSet())
        assertTrue(seen.isNotEmpty())
        assertEquals(if (incomplete) path.takeWhile { it != last } else path, picks)
        assertEquals(if (silent) 8 else if (incomplete) 0 else 1, backGets)
        assertEquals(if (silent) 8 else 0, expired)
        assertEquals(if (incomplete) emptyList() else listOf(300) + List(if (silent) 7 else 0) { 400 }, pauses)
        assertEquals(when (fault) {
            ReturnCase.W, ReturnCase.R -> last
            ReturnCase.OK -> start
            else -> null
        }, answer)
        assertEquals(when (fault) {
            ReturnCase.R, ReturnCase.U -> last
            ReturnCase.V -> users[1]
            else -> start
        }, dac.active)
        assertEquals(attempts, delivered)
        assertEquals(delivered, received + expired)
        assertEquals(0, resets + saves)
    }
}

internal suspend fun HubFixture.openCopyWire(model: String, wire: CopyWire) {
    attach(usb(model), wire)
    delay(5000)
    assertTrue(hub.uiState.value.capabilities?.canReset == true)
    assertEquals(wire.start, slot.index)
    assertEquals(wire.attempts, wire.received)
    assertTrue(wire.picks.isEmpty())
}

class ResetCopySafetyTest {
    private fun exercise(model: String, fault: ReturnCase, checkFile: Boolean = false) = runTest {
        val f = HubFixture(this, channel = ReleaseChannel.REVIEW)
        val wire = CopyWire(f.fiio(model))
        val tag = "$model.$fault.${if (checkFile) "file" else "cycle"}"
        val reset = f.hub.reset
        try {
            f.openCopyWire(model, wire)
            wire.report("$tag.open", "slot=${f.slot.index}")
            wire.begin()
            val old = reset.captureBackup(f.epoch, true)
            val good = old.bytes()
            wire.report("$tag.good", "state=${f.hub.uiState.value.reset}")
            wire.checkVisit(ReturnCase.OK)
            assertContentEquals(good, f.backups.read(model))
            wire.checkImage(good, 100, 1)
            assertEquals(ResetState.Captured, f.hub.uiState.value.reset)
            wire.begin()
            wire.dac.drift = 1
            ReadFlow(f.hub).read(f.epoch)
            wire.report("$tag.refresh", "slot=${f.slot.index}")
            wire.begin(fault)
            val expected = wire.expected(101, 2).toText().encodeToByteArray()
            val result = runCatching { reset.captureBackup(f.epoch, true) }
            val copy = result.getOrNull()
            val ui = f.hub.uiState.value
            val stored = assertNotNull(f.backups.read(model))
            val error = result.exceptionOrNull()
            val published = f.connected.dacState?.activeSlot?.index
            wire.report("$tag.copy", "result=${error?.javaClass?.simpleName ?: "DeviceBackup"} " +
                "state=${ui.reset} hub=$published verified=${ui.verification != null} " +
                "previousKept=${good.contentEquals(stored)}")
            wire.checkVisit(fault)
            assertNull(ui.verification)
            assertNull(ui.busy)
            assertEquals(0, f.store.writes + f.store.clears)
            if (copy != null) {
                assertContentEquals(copy.bytes(), stored)
                assertFalse(good.contentEquals(stored))
                wire.checkImage(stored, 101, 2)
                assertContentEquals(expected, stored)
                val image = FiioResetBackup.parse(stored.decodeToString())
                assertEquals(wire.start, image.activeSlot)
                assertTrue(image.slots.flatMap { it.snapshot.bands }.all { it.qHundredths == 101 })
            }
            if (checkFile) {
                assertTrue(good.contentEquals(stored), "Previous good backup replaced")
                assertIs<UnconfirmedBackupSavedException>(error)
                assertContentEquals(expected, f.backups.readUnconfirmed(model))
                return@runTest
            }
            if (fault == ReturnCase.OK) {
                assertNull(f.backups.readUnconfirmed(model))
                assertEquals(ResetState.Captured, ui.reset)
                assertEquals(wire.start, published)
                assertNotNull(copy)
                wire.begin()
                refused(WriteRefusalCode.PLATFORM_BLOCKED) { reset.factoryClear(copy, f.epoch, false) }
                wire.report("$tag.denied", "noConsent")
                assertEquals(0, wire.attempts)
                val priorEpoch = f.epoch
                // Start slightly early. The guard registers departure after the fresh read.
                val deadline = f.clock.nowMs() + 60_000L
                assertEquals(ResetState.AwaitingReplug, reset.factoryClear(copy, f.epoch, true))
                wire.report("$tag.clear", "sent=${copy.resetSent}")
                assertTrue(copy.resetSent)
                assertEquals(1, wire.resets)
                assertEquals(0, wire.saves + wire.picks.size)
                wire.begin()
                f.show()
                val away = f.hub.uiState.value
                assertIs<HubState.AwaitingReturn>(away.hub)
                assertEquals(ResetState.AwaitingReplug, away.reset)
                assertNull(away.failure)
                val start = f.clock.nowMs()
                val remaining = deadline - start
                assertTrue(remaining in 1L..60_000L)
                // Subscribe before attach. Connecting can already carry ReadyToRestore
                // while the fresh read has yet to be published. Any rejection ends the wait.
                val observed = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeoutOrNull(remaining) {
                        f.hub.uiState.first { event ->
                            val current = event.hub
                            println("RETURN $tag ms=${f.clock.nowMs()} hub=${current.javaClass.simpleName} " +
                                "busy=${event.busy} reset=${event.reset.javaClass.simpleName} " +
                                "rev=${event.readRevision} failure=${event.failure?.code}")
                            event.failure != null || event.verification != null ||
                                event.reset == ResetState.Invalidated || when (current) {
                                    is HubState.AwaitingReturn -> current.needsPermission != null || current != away.hub
                                    is HubState.Connecting -> current.epoch != priorEpoch + 1
                                    else -> true
                                }
                        }
                    }
                }
                f.attach(f.usb(model, "return"), wire)
                val terminal = observed.await()
                val end = f.clock.nowMs()
                val compared = f.hub.uiState.value
                val linked = compared.hub as? HubState.Connected
                println("SETTLED $tag start=$start end=$end elapsed=${end - start} deadline=$deadline " +
                    "timeout=${terminal == null} oldEpoch=$priorEpoch epoch=${linked?.epoch} " +
                    "revBefore=${away.readRevision} rev=${compared.readRevision} " +
                    "slot=${linked?.dacState?.activeSlot?.index} active=${wire.dac.active} " +
                    "changes=${(compared.reset as? ResetState.ReadyToRestore)?.changes?.size} " +
                    "verification=${compared.verification != null}")
                wire.report("$tag.compare", "ready=${compared.reset is ResetState.ReadyToRestore}")
                assertNotNull(terminal)
                assertTrue(end in start until deadline)
                assertEquals(terminal, compared)
                assertNull(compared.busy)
                assertNull(compared.failure)
                assertNotNull(linked)
                assertEquals(priorEpoch + 1, linked.epoch)
                assertEquals(away.readRevision + 1, compared.readRevision)
                assertEquals(wire.start, assertNotNull(linked.dacState).activeSlot?.index)
                assertEquals(linked, f.state)
                assertTrue(copy.comparisonStarted)
                wire.checkVisit(ReturnCase.OK)
                assertIs<ResetState.ReadyToRestore>(compared.reset)
                assertTrue(compared.reset.changes.isNotEmpty())
                assertTrue(wire.attempts > 0)
                assertEquals(wire.attempts, wire.received)
                assertNull(compared.verification)
                assertEquals(0, wire.saves + wire.resets)
                return@runTest
            }
            if (fault == ReturnCase.V) {
                assertIs<SlotMismatchException>(error)
                assertNull(f.backups.readUnconfirmed(model))
                assertContentEquals(good, stored)
            }
            val epoch = f.epoch
            wire.begin()
            assertEquals(1, f.opens.size)
            assertTrue(f.closes.isEmpty())
            val invoked = f.clock.nowMs()
            val second = runCatching { reset.factoryClear(copy ?: old, epoch, true) }
            val refusal = second.exceptionOrNull() as? WriteRefusedException
            val finished = f.hub.uiState.value
            println("COMPLETED $tag start=$invoked end=${f.clock.nowMs()} returned=${second.isSuccess} " +
                "refused=${refusal?.code} busy=${finished.busy} revBefore=${ui.readRevision} " +
                "rev=${finished.readRevision}")
            assertTrue(second.isSuccess || refusal != null)
            assertNull(finished.busy)
            wire.report("$tag.second", "result=${refusal?.code ?: second.getOrNull()} sent=${copy?.resetSent == true}")
            println("GESTURE $tag old=${copy == null} state=${f.hub.uiState.value.reset} " +
                "published=${(f.state as? HubState.Connected)?.dacState?.activeSlot?.index} " +
                "verified=${f.hub.uiState.value.verification != null}")
            assertTrue(copy == null && ui.reset != ResetState.Captured, "Unconfirmed copy armed reset")
            assertEquals(WriteRefusalCode.TOKEN_USED, refusal?.code)
            assertEquals(0, wire.attempts)
            assertNotNull(error)
            assertNull(published)
            assertNull(ui.capabilities)
            assertFalse(ui.reset is ResetState.ReadyToRestore)
        } finally {
            f.hub.close()
        }
    }

    @Test fun kaNormal() = exercise(KA, ReturnCase.OK)
    @Test fun meNormal() = exercise(ME, ReturnCase.OK)
    @Test fun kaIncomplete() = exercise(KA, ReturnCase.V)
    @Test fun meIncomplete() = exercise(ME, ReturnCase.V)
    @Test fun kaWKeepsGood() = exercise(KA, ReturnCase.W, checkFile = true)
    @Test fun kaWBlocksReset() = exercise(KA, ReturnCase.W)
    @Test fun kaRKeepsGood() = exercise(KA, ReturnCase.R, checkFile = true)
    @Test fun kaRBlocksReset() = exercise(KA, ReturnCase.R)
    @Test fun kaTKeepsGood() = exercise(KA, ReturnCase.T, checkFile = true)
    @Test fun kaTBlocksReset() = exercise(KA, ReturnCase.T)
    @Test fun kaUKeepsGood() = exercise(KA, ReturnCase.U, checkFile = true)
    @Test fun kaUBlocksReset() = exercise(KA, ReturnCase.U)
    @Test fun meWKeepsGood() = exercise(ME, ReturnCase.W, checkFile = true)
    @Test fun meWBlocksReset() = exercise(ME, ReturnCase.W)
    @Test fun meRKeepsGood() = exercise(ME, ReturnCase.R, checkFile = true)
    @Test fun meRBlocksReset() = exercise(ME, ReturnCase.R)
    @Test fun meTKeepsGood() = exercise(ME, ReturnCase.T, checkFile = true)
    @Test fun meTBlocksReset() = exercise(ME, ReturnCase.T)
    @Test fun meUKeepsGood() = exercise(ME, ReturnCase.U, checkFile = true)
    @Test fun meUBlocksReset() = exercise(ME, ReturnCase.U)
}
