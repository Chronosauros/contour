package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*

/** A capture is an identity, even when two devices happened to return identical bytes. */
class DeviceBackup internal constructor(
    val unit: UnitIdentity,
    val epoch: Long,
    val state: ExpectedState,
    bytes: ByteArray,
) {
    // Observed from the app lane even if a disconnect cancels the suspended operation.
    @kotlin.concurrent.Volatile
    var comparisonStarted = false
        internal set
    @kotlin.concurrent.Volatile
    var resetSent = false
        internal set
    private val saved = bytes.copyOf()
    fun bytes(): ByteArray = saved.copyOf()
    val resetFingerprint get() = WriteGuard.resetFingerprint(saved)
    val restoreFingerprint get() = WriteGuard.restoreFingerprint(saved)
}

/**
 * One reset cycle, serialized by SessionRunner. Each gesture has its own token. The guard owns
 * the actual backup and authorizes every operation. The reset driver verifies the restored bytes.
 * After clear or comparison, read the current slot before requesting restore consent.
 */
class BackupFlow {
    private enum class Step { START, CAPTURED, AWAITING_REPLUG, COMPARED, RESTORED }

    private var step = Step.START
    private var owner: WriteGuard? = null
    private var captured: DeviceBackup? = null

    suspend fun captureBackup(
        guard: WriteGuard, token: ActionToken, epoch: Long, unit: UnitIdentity,
        onUnconfirmed: (ByteArray) -> Unit = {},
    ): DeviceBackup {
        if (guard.session.reset == null) refuse(FRAME_FORBIDDEN)
        if (step != Step.START) refuse(TOKEN_USED)
        val state = guard.lastReadTarget ?: refuse(SLOT_MISMATCH)
        val bytes = guard.captureBackup(token, epoch, unit, onUnconfirmed)
        val backup = DeviceBackup(unit, epoch, state, bytes)
        owner = guard
        captured = backup
        step = Step.CAPTURED
        return backup
    }

    suspend fun clearWithoutReplug(guard: WriteGuard, token: ActionToken, epoch: Long, unit: UnitIdentity): List<String> {
        return clear(guard, token, epoch, unit, replug = false)
    }

    suspend fun clearAwaitingReplug(guard: WriteGuard, token: ActionToken, epoch: Long, unit: UnitIdentity) {
        clear(guard, token, epoch, unit, replug = true)
    }

    private suspend fun clear(
        guard: WriteGuard, token: ActionToken, epoch: Long, unit: UnitIdentity, replug: Boolean,
    ): List<String> {
        val reset = guard.session.reset ?: refuse(FRAME_FORBIDDEN)
        if ((reset is ReplugResetDriver) != replug) refuse(FRAME_FORBIDDEN)
        checkOwner(guard, Step.CAPTURED)
        if (guard.lastReadTarget != captured?.state || token.approvedFingerprint != captured?.resetFingerprint)
            refuse(FINGERPRINT_MISMATCH)
        val backup = checkNotNull(captured)
        val changes = guard.factoryClear(token, epoch, unit) { backup.resetSent = true }
        step = if (replug) Step.AWAITING_REPLUG else Step.COMPARED
        return changes
    }

    /** The hub must first establish a unique return. The driver validates the bus observations. */
    suspend fun compareAfterReplug(
        returnedGuard: WriteGuard, previousGuard: WriteGuard, evidence: ReplugEvidence,
    ): List<String> {
        checkOwner(previousGuard, Step.AWAITING_REPLUG)
        val changes = returnedGuard.compareResetAfterReturn(previousGuard, evidence)
        owner = returnedGuard
        step = Step.COMPARED
        return changes
    }

    internal suspend fun compareSaved(
        returnedGuard: WriteGuard, previousGuard: WriteGuard, evidence: ReplugEvidence, backup: DeviceBackup,
    ): List<String> {
        if (step != Step.START) {
            checkOwner(previousGuard, Step.AWAITING_REPLUG)
            if (captured !== backup) refuse(FINGERPRINT_MISMATCH)
        }
        val changes = returnedGuard.compareSavedReset(previousGuard, evidence, backup.bytes())
        owner = returnedGuard
        captured = backup
        step = Step.COMPARED
        return changes
    }

    suspend fun restore(
        guard: WriteGuard, token: ActionToken, epoch: Long, unit: UnitIdentity, backup: DeviceBackup,
    ): ResetRestoreResult {
        checkOwner(guard, Step.COMPARED)
        if (backup !== captured) refuse(FINGERPRINT_MISMATCH)
        val result = guard.restore(token, epoch, unit, backup.bytes())
        captured = null
        owner = null
        step = Step.RESTORED
        return result
    }

    private fun checkOwner(guard: WriteGuard, expected: Step) {
        if (step != expected) refuse(TOKEN_USED)
        if (guard !== owner) refuse(UNIT_MISMATCH)
    }

    private fun refuse(code: WriteRefusalCode): Nothing =
        throw WriteRefusedException(code, "Reset refused: $code")
}
