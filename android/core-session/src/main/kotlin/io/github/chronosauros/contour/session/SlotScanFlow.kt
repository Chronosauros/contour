package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable

@Serializable
data class SlotLedger(
    val recordId: String,
    val routeId: String,
    val names: Map<Int, String> = emptyMap(),
    val fingerprints: Map<Int, String> = emptyMap(),
    val localUnitKey: String? = null,
    val usbPid: Int? = null,
    val visit: SlotVisit? = null,
)

/** Written before the DAC leaves its bank and removed when it is back, so an unplug in between can be put right. */
@Serializable
data class SlotVisit(val returnTo: Int, val slots: Set<Int>, val localUnitKey: String? = null, val usbPid: Int? = null)

/** A unique match in complete USER history may indicate playback, never refresh itself.
 * Never authorize a write from a stored fingerprint. */
interface LedgerStore {
    fun read(recordId: String, routeId: String): SlotLedger?
    fun write(ledger: SlotLedger)
}

class MemoryLedgerStore : LedgerStore {
    private val saved = mutableMapOf<Pair<String, String>, SlotLedger>()
    override fun read(recordId: String, routeId: String) = saved[recordId to routeId]
    override fun write(ledger: SlotLedger) { saved[ledger.recordId to ledger.routeId] = ledger }
}

sealed interface SlotScanState {
    data object Idle : SlotScanState
    /** [away]: the DAC plays another bank than the one it returns to. Unplugging now would leave it there. */
    data class Reading(val slot: Int?, val away: Boolean = true) : SlotScanState
    data class Complete(val refreshed: Set<Int>, val ledger: SlotLedger) : SlotScanState
}

class SlotScanFlow internal constructor(private val hub: DeviceHub, private val store: LedgerStore) {
    private fun ledger(c: Connection): SlotLedger = with(c.unit) {
        val old = store.read(recordId, routeId)?.takeIf { it.recordId == recordId && it.routeId == routeId }
        val endpoint = c.candidate.endpoint
        // Labels from an older version carry no unit. They stay until a bank of a known unit is recorded.
        if (!Families.usesSlotHistory(c.binding.device) && (!remembers(c) || old != null && old.localUnitKey == null))
            return@with old ?: SlotLedger(recordId, routeId)
        old?.takeIf { it.localUnitKey == endpoint.localUnitKey && it.usbPid == endpoint.pid }
            ?: SlotLedger(recordId, routeId, localUnitKey = endpoint.localUnitKey, usbPid = endpoint.pid)
    }

    internal fun prepareColdRead(c: Connection) {
        if (!Families.usesSlotHistory(c.binding.device)) return
        if (c.unit.serial != null && c.candidate.endpoint.localUnitKey == null) return
        val history = runCatching { ledger(c).fingerprints }.getOrNull() ?: return
        c.guard.session.useColdSlotHistory(history)
    }

    internal fun recordVerifiedSend(c: Connection, read: DacState) {
        if (read.slotReadback == null && !remembers(c)) return
        // Local history is optional. A storage failure cannot undo a verified SAVE.
        runCatching { record(c, listOf(read)) }
    }

    suspend fun renameLocal(slot: Int, name: String, expectedEpoch: Long): SlotLedger =
        hub.run(expectedEpoch) { c ->
            if (slot !in c.binding.device.record.slots.user) refuse(SLOT_NOT_USER)
            val old = ledger(c)
            val names = if (name.isBlank()) old.names - slot else old.names + (slot to name)
            old.copy(names = names).also { save(c, it, emptySet()) }
        }

    private fun save(c: Connection, ledger: SlotLedger, refreshed: Set<Int>) {
        store.write(ledger)
        hub.ui.value = hub.ui.value.copy(scan = SlotScanState.Complete(refreshed, ledger), slotMemory = memory(c, ledger))
    }

    private fun remembers(c: Connection) = hub.background != null && c.guard.backgroundSlots.isNotEmpty()

    private fun memory(c: Connection, ledger: SlotLedger): Map<Int, DacState> = if (!remembers(c)) emptyMap() else
        ledger.fingerprints.mapNotNull { (slot, stamp) -> c.guard.remembered(slot, stamp)?.let { slot to it } }.toMap()

    /** The first read is out. Show what this DAC held before and keep the bank that plays now. */
    internal fun connected(c: Connection) {
        if (!remembers(c)) return
        // Memory is optional. A storage failure must not take the DAC away from the person.
        runCatching {
            val ledger = ledger(c)
            hub.ui.value = hub.ui.value.copy(slotMemory = memory(c, ledger))
            c.current?.takeIf { it.activeSlot?.kind == SlotKind.USER && !it.slotInferred }?.let { record(c, listOf(it)) }
        }
    }

    /** Banks the background may still read. A DAC on a factory bank could not be returned to it. */
    internal fun unread(c: Connection, state: DacState): List<Int> {
        if (!remembers(c)) return emptyList()
        val all = c.guard.backgroundSlots
        val active = state.activeSlot
        if (c.guard.switchesSlot) {
            if (active == null) {
                // A bank without a number. One that looks the same is likely it, so a known DAC is not swept again.
                fun shape(s: DacState) = s.preampDb to s.bands.map { Triple(it.type, it.freqHz, it.gainDb) }
                val known = hub.ui.value.slotMemory
                return ((all - known.keys).sorted() + known.filterValues { shape(it) == shape(state) }.keys.sorted().take(1))
                    .ifEmpty { all.sorted() }
            }
            if (active.kind != SlotKind.USER) return emptyList()
        }
        return (all - hub.ui.value.slotMemory.keys - setOfNotNull(active?.index)).sorted()
    }

    /** One visit under one lock, which is released only with the DAC back on its bank. Returns the banks it read. */
    internal suspend fun visitUnread(c: Connection, state: DacState, slots: List<Int>, stop: () -> Boolean): Set<Int> {
        val start = state.activeSlot?.index
        val away = c.guard.switchesSlot
        val done = mutableSetOf<Int>()
        fun show(slot: Int?) { hub.ui.value = hub.ui.value.copy(scan = SlotScanState.Reading(slot, away)) }
        if (away && start != null) markVisit(c, SlotVisit(start, slots.toSet(),
            c.candidate.endpoint.localUnitKey, c.candidate.endpoint.pid))
        show(slots.first())
        try {
            val played = try {
                c.guard.visitSlots(state, slots, stop) { read ->
                    record(c, listOf(read))
                    val slot = requireNotNull(read.activeSlot).index
                    done += slot
                    show(slots.getOrNull(slots.indexOf(slot) + 1))
                }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (hub.runner.epoch != c.epoch || !away) throw failure
                val now = recover(c, start)
                if (now != null && now.activeSlot?.index == start) markVisit(c, null)
                hub.publish(c, now)
                throw failure
            }
            if (away) markVisit(c, null)
            if (played !== state) {
                hub.complete(c, played)
                if (played.activeSlot?.kind == SlotKind.USER) record(c, listOf(played))
            }
            return done
        } finally {
            if (hub.runner.epoch == c.epoch) {
                val ledger = runCatching { ledger(c) }.getOrNull()
                hub.ui.value = hub.ui.value.copy(scan = if (ledger == null) SlotScanState.Idle
                    else SlotScanState.Complete(done, ledger))
            }
        }
    }

    /** The DAC did not confirm its return. Find out where it is and try once more. */
    private suspend fun recover(c: Connection, start: Int?): DacState? = try {
        val read = c.guard.session.readState()
        if (start == null || read.activeSlot?.index == start) read else c.guard.returnToSlot(read, start)
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    private fun markVisit(c: Connection, visit: SlotVisit?) {
        val old = ledger(c)
        if (old.visit != visit) store.write(old.copy(visit = visit))
    }

    /** An unplug in the middle of a visit left the DAC on a bank nobody chose. Asked once, only of the same DAC. */
    internal suspend fun finishVisit(c: Connection, read: DacState): DacState {
        val left = runCatching { ledger(c).visit?.also { markVisit(c, null) } }.getOrNull() ?: return read
        val endpoint = c.candidate.endpoint
        val active = read.activeSlot?.index
        if (left.localUnitKey != endpoint.localUnitKey || left.usbPid != endpoint.pid || left.returnTo == active ||
            active != null && active !in left.slots) return read
        return try {
            c.guard.returnToSlot(read, left.returnTo)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            c.guard.readPlaying()
        }
    }

    /** Which [profiles] a remembered bank holds. Needs no connection turn, so a long read never delays it. */
    suspend fun matchesRemembered(slot: Int, profiles: List<Profile>, expectedEpoch: Long): List<Boolean> =
        hub.runner.observe {
            hub.runner.checkEpoch(expectedEpoch)
            val bank = hub.ui.value.slotMemory[slot]
            val guard = hub.connection?.guard
            profiles.map { bank != null && guard != null && guard.matchesRemembered(it, bank) }
        }

    private fun record(c: Connection, reads: List<DacState>): SlotLedger {
        val known = reads.mapNotNull { state ->
            state.activeSlot?.takeIf { it.kind == SlotKind.USER && !state.slotInferred }?.let {
                it.index to (state.slotReadback?.fingerprint ?: state.fingerprint)
            }
        }.toMap()
        val old = ledger(c)
        val names = old.names.filterKeys { index ->
            val previous = old.fingerprints[index]
            index !in known || previous == null || previous == known[index] ||
                reads.any { it.activeSlot?.index == index && it.localNameKey == previous }
        }
        return old.copy(names = names, fingerprints = old.fingerprints + known,
            localUnitKey = if (remembers(c)) c.candidate.endpoint.localUnitKey else old.localUnitKey,
            usbPid = if (remembers(c)) c.candidate.endpoint.pid else old.usbPid).also { save(c, it, known.keys) }
    }

    /** Record a local label only for the exact verified bank, even if another tap was queued. */
    suspend fun rememberName(read: DacState, name: String, expectedEpoch: Long) =
        hub.run(expectedEpoch) { c ->
            if (c.current?.sameEq(read) != true || read.slotInferred) refuse(FINGERPRINT_MISMATCH)
            val slot = read.activeSlot?.takeIf { it.kind == SlotKind.USER } ?: refuse(SLOT_NOT_USER)
            val old = ledger(c)
            val stamp = read.slotReadback?.fingerprint ?: read.fingerprint
            old.copy(names = old.names + (slot.index to name),
                fingerprints = old.fingerprints + (slot.index to stamp)).also { save(c, it, setOf(slot.index)) }
        }

    suspend fun rename(slot: SlotRef, name: String, expectedEpoch: Long, explicitUserAction: Boolean) =
        hub.run(expectedEpoch, BusyKind.RENAME) { c ->
            val current = c.current ?: refuse(SLOT_MISMATCH)
            val token = hub.token(c, ExpectedState(slot.index, WriteGuard.nameFingerprint(slot, name)), explicitUserAction)
            try {
                val result = c.guard.renameSlot(token, c.epoch, c.unit, slot, name, current)
                currentCoroutineContext().ensureActive()
                hub.publish(c, result.readBack())
                hub.ui.verdict(result, BusyKind.RENAME)
                result
            } catch (error: Exception) {
                if (c.guard.lastReadTarget == null) hub.forgetRead(c)
                throw error
            }
        }

    suspend fun selectSlot(slot: SlotRef, expectedEpoch: Long, explicitUserAction: Boolean): VerificationResult =
        hub.run(expectedEpoch, BusyKind.SELECT) { c ->
            val result = select(c, slot, explicitUserAction)
            result.readBack()?.let { record(c, listOf(it)) }
            result
        }

    internal suspend fun select(c: Connection, slot: SlotRef, explicit: Boolean): VerificationResult {
        val current = c.current ?: refuse(SLOT_MISMATCH)
        val token = hub.token(c, ExpectedState(slot.index, WriteGuard.slotFingerprint(slot)), explicit)
        if (!Families.canSelect(c.binding.device)) refuse(FRAME_FORBIDDEN)
        try {
            val result = c.guard.selectSlot(token, c.epoch, c.unit, c.candidate.route, hub.platform,
                slot, current, c.guard.session)
            currentCoroutineContext().ensureActive()
            hub.publish(c, result.readBack())
            hub.ui.verdict(result, BusyKind.SELECT, slot.index)
            return result
        } catch (error: Exception) {
            if (c.guard.lastReadTarget == null) hub.forgetRead(c)
            throw error
        }
    }

    internal suspend fun visit(c: Connection, slot: SlotRef, explicit: Boolean): DacState =
        (select(c, slot, explicit) as? VerificationResult.Verified)?.state ?: refuse(SLOT_MISMATCH)

    /** Default scan is read-only. Only a separate consent to visit USB USER slots
     * includes the return selection. Never select a persistent preset during a scan. */
    suspend fun scan(expectedEpoch: Long, explicitUserAction: Boolean = false): SlotLedger =
        hub.run(expectedEpoch, BusyKind.SCAN) { c ->
            val reads = mutableListOf<DacState>()
            try {
                reading(c.current?.activeSlot?.index)
                val approved = c.current?.activeSlot
                val first = ReadFlow(hub).read(c, cold = false)
                if (explicitUserAction && approved != first.activeSlot) refuse(SLOT_MISMATCH)
                reads += first
                val start = first.activeSlot
                if (explicitUserAction && start?.kind == SlotKind.USER && Families.canVisit(c) &&
                    hub.ui.value.capabilities?.canSelect == true) {
                    try {
                        for (index in c.binding.device.record.slots.user.sorted() - start.index) {
                            reading(index)
                            reads += visit(c, SlotRef(index, SlotKind.USER), explicitUserAction)
                        }
                    } finally {
                        if (hub.runner.epoch == c.epoch && c.current?.activeSlot != start) {
                            if (c.current == null) ReadFlow(hub).read(c, cold = false)
                            if (c.current?.activeSlot != start) reads += visit(c, start, explicitUserAction)
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                record(c, reads)
            } catch (error: Exception) {
                if (c.epoch == hub.runner.epoch) hub.ui.value = hub.ui.value.copy(scan = SlotScanState.Idle)
                throw error
            }
        }

    private fun reading(index: Int?) {
        hub.ui.value = hub.ui.value.copy(scan = SlotScanState.Reading(index))
    }
}
