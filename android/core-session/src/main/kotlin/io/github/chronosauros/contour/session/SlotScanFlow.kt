package io.github.chronosauros.contour.session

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
)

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
    data class Reading(val slot: Int?) : SlotScanState
    data class Complete(val refreshed: Set<Int>, val ledger: SlotLedger) : SlotScanState
}

class SlotScanFlow internal constructor(private val hub: DeviceHub, private val store: LedgerStore) {
    private fun ledger(c: Connection): SlotLedger = with(c.unit) {
        val old = store.read(recordId, routeId)?.takeIf { it.recordId == recordId && it.routeId == routeId }
        if (!Families.usesSlotHistory(c.binding.device)) return@with old ?: SlotLedger(recordId, routeId)
        val endpoint = c.candidate.endpoint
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
        if (read.slotReadback == null) return
        // Local history is optional. A storage failure cannot undo a verified SAVE.
        runCatching { record(c, listOf(read)) }
    }

    suspend fun renameLocal(slot: Int, name: String, expectedEpoch: Long): SlotLedger =
        hub.run(expectedEpoch) { c ->
            if (slot !in c.binding.device.record.slots.user) refuse(SLOT_NOT_USER)
            val old = ledger(c)
            val names = if (name.isBlank()) old.names - slot else old.names + (slot to name)
            old.copy(names = names).also { save(it, emptySet()) }
        }

    private fun save(ledger: SlotLedger, refreshed: Set<Int>) {
        store.write(ledger)
        hub.ui.value = hub.ui.value.copy(scan = SlotScanState.Complete(refreshed, ledger))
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
        return old.copy(names = names, fingerprints = old.fingerprints + known).also { save(it, known.keys) }
    }

    /** Record a local label only for the exact verified bank, even if another tap was queued. */
    suspend fun rememberName(read: DacState, name: String, expectedEpoch: Long) =
        hub.run(expectedEpoch) { c ->
            if (read != c.current || read.slotInferred) refuse(FINGERPRINT_MISMATCH)
            val slot = read.activeSlot?.takeIf { it.kind == SlotKind.USER } ?: refuse(SLOT_NOT_USER)
            val old = ledger(c)
            val stamp = read.slotReadback?.fingerprint ?: read.fingerprint
            old.copy(names = old.names + (slot.index to name),
                fingerprints = old.fingerprints + (slot.index to stamp)).also { save(it, setOf(slot.index)) }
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
