package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Commit atomically or throw. Only opaque driver bytes and the public record ID
 * leave the hub. Stored bytes alone do not confer permission to restore. */
interface BackupStore {
    fun save(recordId: String, bytes: ByteArray)
    fun read(recordId: String): ByteArray?
    fun saveKeepingPrevious(recordId: String, bytes: ByteArray) {
        check(read(recordId) == null) { "Cannot retain previous backup" }
        save(recordId, bytes)
    }

    /** One separate image per record. These bytes cannot participate in a reset cycle. */
    fun saveUnconfirmed(recordId: String, bytes: ByteArray): Unit = error("Separate storage unavailable")
    fun readUnconfirmed(recordId: String): ByteArray? = null
}

class MemoryBackupStore : BackupStore {
    private val saved = mutableMapOf<String, MutableList<ByteArray>>()
    override fun save(recordId: String, bytes: ByteArray) { saved[recordId] = mutableListOf(bytes.copyOf()) }
    override fun saveKeepingPrevious(recordId: String, bytes: ByteArray) {
        saved.getOrPut(recordId) { mutableListOf() }.add(bytes.copyOf())
    }
    override fun read(recordId: String) = saved[recordId]?.last()?.copyOf()

    private val unconfirmed = mutableMapOf<String, ByteArray>()
    override fun saveUnconfirmed(recordId: String, bytes: ByteArray) { unconfirmed[recordId] = bytes.copyOf() }
    override fun readUnconfirmed(recordId: String) = unconfirmed[recordId]?.copyOf()
}

/** Terminal COPY failure. A complete image was read back separately, without reset rights. */
class UnconfirmedBackupSavedException(cause: Exception) : RuntimeException("Preset return unconfirmed", cause)

class BackupSaveException(cause: Exception) : RuntimeException("Backup not saved", cause)

sealed interface ResetState {
    data object Idle : ResetState
    data object Captured : ResetState
    data object AwaitingReplug : ResetState
    data class ReadyToRestore(val changes: List<String>) : ResetState
    data object Restored : ResetState
    data object Invalidated : ResetState
}

class ResetFlow internal constructor(private val hub: DeviceHub, private val store: BackupStore) {
    private class Cycle(
        val flow: BackupFlow, val backup: DeviceBackup, var owner: Connection, var baseline: DacState,
    )

    private var cycle: Cycle? = null
    private var state: ResetState
        get() = hub.ui.value.reset
        set(value) { hub.ui.value = hub.ui.value.copy(reset = value) }

    internal fun disconnected() {
        if (cycle != null) state = ResetState.Invalidated
        cycle = null
    }

    internal fun changed(c: Connection, read: DacState?) {
        val active = cycle ?: return
        if (active.owner !== c || active.baseline != read) disconnected()
    }

    private fun validate(c: Connection, backup: DeviceBackup): Cycle {
        val active = cycle ?: refuse(FINGERPRINT_MISMATCH)
        if (active.owner !== c) stale()
        if (active.backup !== backup || !backup.bytes().contentEquals(store.read(c.unit.recordId))) {
            disconnected()
            refuse(FINGERPRINT_MISMATCH)
        }
        return active
    }

    private suspend fun refresh(c: Connection, backup: DeviceBackup): Cycle {
        validate(c, backup)
        ReadFlow(hub).read(c, cold = false)
        return validate(c, backup)
    }

    suspend fun captureBackup(expectedEpoch: Long, explicitUserAction: Boolean): DeviceBackup =
        hub.run(expectedEpoch, BusyKind.RESET) { c ->
            if (c.guard.session.reset == null) refuse(FRAME_FORBIDDEN)
            if (!explicitUserAction) refuse(PLATFORM_BLOCKED)
            disconnected()
            val approved = c.current ?: refuse(SLOT_MISMATCH)
            val read = ReadFlow(hub).read(c, cold = false)
            if (read != approved) refuse(FINGERPRINT_MISMATCH)
            val token = hub.token(c, ExpectedState(read.activeSlot?.index, WriteGuard.backupFingerprint(read)),
                explicitUserAction)
            val flow = BackupFlow()
            var unconfirmed: ByteArray? = null
            try {
                val backup = flow.captureBackup(c.guard, token, c.epoch, c.unit) { unconfirmed = it.copyOf() }
                currentCoroutineContext().ensureActive()
                try {
                    if (c.guard.session.reset is ReplugResetDriver) {
                        store.saveKeepingPrevious(c.unit.recordId, backup.bytes())
                    } else {
                        store.save(c.unit.recordId, backup.bytes())
                    }
                } catch (error: Exception) {
                    throw BackupSaveException(error)
                }
                cycle = Cycle(flow, backup, c, read)
                validate(c, backup)
                state = ResetState.Captured
                backup
            } catch (error: Exception) {
                disconnected()
                hub.forgetRead(c)
                unconfirmed?.let { saveUnconfirmed(c.unit.recordId, it, error) }
                throw error
            }
        }

    // Detach can cancel the last slot query after the complete image has arrived.
    // Finish local storage only. Never publish success into a retired session.
    private fun saveUnconfirmed(recordId: String, bytes: ByteArray, failure: Exception): Nothing {
        try {
            store.saveUnconfirmed(recordId, bytes.copyOf())
            check(bytes.contentEquals(store.readUnconfirmed(recordId)))
        } catch (error: Exception) {
            if (failure is CancellationException) {
                failure.addSuppressed(BackupSaveException(error))
                throw failure
            }
            if (error is CancellationException) throw error
            throw BackupSaveException(error)
        }
        if (failure is CancellationException) throw failure
        throw UnconfirmedBackupSavedException(failure)
    }

    suspend fun factoryClear(backup: DeviceBackup, expectedEpoch: Long, explicitUserAction: Boolean): ResetState =
        hub.run(expectedEpoch, BusyKind.RESET) { c ->
            if (!explicitUserAction) refuse(PLATFORM_BLOCKED)
            if (state != ResetState.Captured) refuse(TOKEN_USED)
            val active = refresh(c, backup)
            val token = hub.token(c, ExpectedState(backup.state.slot, backup.resetFingerprint), explicitUserAction)
            hub.testerWatch.invalidate()
            hub.ui.value = hub.ui.value.copy(verification = null)
            try {
                if (c.guard.session.reset is ReplugResetDriver) {
                    val usb = c.candidate.usb ?: refuse(UNVERIFIABLE_PLATFORM)
                    val route = RouteMatcher(c.unit.recordId, setOf(c.unit.routeId), setOf(usb.vid to usb.pid))
                    // Manual unplug window, independent of automatic SAVE reboot support.
                    val leave = Departure.Planned(setOf(route), 60_000, backup.state)
                    state = ResetState.AwaitingReplug
                    hub.expectReturn(c.epoch, leave, this)
                    active.flow.clearAwaitingReplug(c.guard, token, c.epoch, c.unit)
                    currentCoroutineContext().ensureActive()
                    hub.transmitted(c, null)
                } else {
                    val changes = active.flow.clearWithoutReplug(c.guard, token, c.epoch, c.unit)
                    val read = afterClear(active, c, changes)
                    hub.publish(c, read)
                }
                state
            } catch (error: Exception) {
                disconnected()
                if (c.receipt != null) hub.failedWrite(c) else hub.forgetRead(c)
                throw error
            }
        }

    internal suspend fun compare(wait: PendingReturn, returned: Connection): DacState {
        check(state == ResetState.AwaitingReplug && wait.sawMissing && wait.transmitted)
        check(returned.epoch == wait.previous.epoch + 1 && wait.matches(returned.candidate, returned.unit))
        val active = validate(wait.previous, cycle?.backup ?: refuse(FINGERPRINT_MISMATCH))
        // Counts relative to the registered departure. The hub observed absence, then
        // one matching permitted enumeration. Repeated permission snapshots do not count.
        active.backup.comparisonStarted = true
        val evidence = wait.evidence()
        val changes = active.flow.compareAfterReplug(returned.guard, wait.previous.guard, evidence)
        return afterClear(active, returned, changes)
    }

    private suspend fun afterClear(active: Cycle, c: Connection, changes: List<String>): DacState {
        val read = c.guard.session.readState()
        currentCoroutineContext().ensureActive()
        c.guard.requireCompletedReadback(active.owner.guard)
        check(read.unit == c.unit)
        validate(active.owner, active.backup)
        active.owner = c
        active.baseline = read
        state = ResetState.ReadyToRestore(changes)
        return read
    }

    suspend fun restore(backup: DeviceBackup, expectedEpoch: Long, explicitUserAction: Boolean): ResetRestoreResult =
        hub.run(expectedEpoch, BusyKind.RESET) { c ->
            if (!explicitUserAction) refuse(PLATFORM_BLOCKED)
            if (state !is ResetState.ReadyToRestore) refuse(TOKEN_USED)
            val active = refresh(c, backup)
            val token = hub.token(c, ExpectedState(active.baseline.activeSlot?.index, backup.restoreFingerprint),
                explicitUserAction)
            val result = try {
                active.flow.restore(c.guard, token, c.epoch, c.unit, backup)
            } catch (error: Exception) {
                // WriteGuard clears the read only after authorization, before entering the driver.
                // Keep consent available for a fresh gesture only if the armed state survived.
                if (c.guard.lastReadTarget == null) hub.forgetRead(c)
                throw error
            }
            disconnected()
            try {
                ReadFlow(hub).read(c, cold = false)
                c.guard.requireCompletedReadback()
                if (result.ok) state = ResetState.Restored
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                // A failed refresh must not erase the partial report or imply a successful restore.
                if (result.ok) throw error
            }
            result
        }
}
