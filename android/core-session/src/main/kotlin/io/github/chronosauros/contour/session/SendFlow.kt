package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

sealed interface SendResult {
    data class Rejected(val issues: List<String>) : SendResult
    data object SkippedIdentical : SendResult
    data class Completed(val verification: VerificationResult) : SendResult

    /** Receipt for this specific gesture. It stays valid if the display changes to another DAC. */
    class AwaitingReturn internal constructor(
        val departure: Departure.Planned,
        private val result: Deferred<VerificationResult>,
    ) : SendResult {
        suspend fun awaitVerification(): VerificationResult = result.await()
    }
}

/** All profile and setting writes use a fresh, one-use guard token and one durable intent. */
class SendFlow(private val hub: DeviceHub) {
    suspend fun send(
        profile: Profile, slot: SlotRef, expectedEpoch: Long, explicitUserAction: Boolean,
    ): SendResult {
        requireGesture(explicitUserAction)
        val source = profile.forDeviceWrite()
        return mutate(expectedEpoch, BusyKind.SEND) { connection ->
            if (source == null) return@mutate SendResult.Rejected(listOf("Non-finite profile"))
            send(connection, source, slot, explicitUserAction)
        }
    }

    internal suspend fun send(
        connection: Connection, source: Profile, slot: SlotRef, explicitUserAction: Boolean,
    ): SendResult {
        val current = connection.current ?: return SendResult.Rejected(listOf("Fresh read required"))
        val guard = connection.guard
        if (connection.unit.recordId.startsWith("user-added:")) guard.requireWritableTransport()
        val plan = guard.session.planWrite(source, slot, current)
        if (plan is WritePlan.Rejected) return SendResult.Rejected(plan.issues)
        check(plan is WritePlan.Ready && plan.slot == slot)
        val expected = ExpectedState(slot.index, plan.fingerprint)
        val token = hub.token(connection, expected, explicitUserAction)
        connection.setting = null
        hub.journal.begin(connection, expected, plan.plannedDeparture)
        return persist(connection, plan) {
            guard.applyWrite(token, connection.epoch, connection.unit, connection.candidate.route,
                hub.platform, plan, current, guard.session)
        }
    }

    suspend fun writeSetting(
        id: String, value: Int, expectedEpoch: Long, explicitUserAction: Boolean,
        quietAudioConfirmed: Boolean = false,
    ): SendResult {
        requireGesture(explicitUserAction)
        return mutate(expectedEpoch, BusyKind.SETTING) { connection ->
            writeSetting(connection, id, value, explicitUserAction, quietAudioConfirmed)
        }
    }

    internal suspend fun writeSetting(
        connection: Connection, id: String, value: Int, explicitUserAction: Boolean, quietAudioConfirmed: Boolean,
    ): SendResult {
        val current = connection.current ?: return SendResult.Rejected(listOf("Fresh read required"))
        val guard = connection.guard
        val expected = ExpectedState(current.activeSlot?.index, WriteGuard.settingFingerprint(id, value))
        val token = hub.token(connection, expected, explicitUserAction)
        val leave = connection.binding.settingDeparture(guard.session, id, value, expected.slot)
        connection.setting = id to value
        hub.journal.begin(connection, expected, leave, id, value)
        return persist(connection, null) {
            guard.writeSetting(token, connection.epoch, connection.unit, connection.candidate.route,
                hub.platform, id, value, current, guard.session, leave, quietAudioConfirmed)
        }
    }

    private suspend fun mutate(epoch: Long, kind: BusyKind, action: suspend (Connection) -> SendResult): SendResult {
        val approved = hub.state.value as? HubState.Connected ?: stale()
        if (approved.epoch != epoch) stale()
        var owner: Connection? = null
        return try {
            hub.run(epoch, kind) { connection ->
                if (connection.unit != approved.unit) stale()
                if (connection.current?.activeSlot != approved.dacState?.activeSlot) {
                    throw WriteRefusedException(WriteRefusalCode.SLOT_MISMATCH, "Active slot changed while queued")
                }
                owner = connection
                action(connection).also {
                    if (it is SendResult.Rejected) hub.ui.value = hub.ui.value.copy(
                        failure = SessionFailure(FailureCode.INVALID_PROFILE, kind))
                }
            }
        } catch (cancelled: CancellationException) {
            // A conflicting snapshot can settle a planned return before the terminal TX
            // resumes. Surface its verdict, but always propagate cancellation by the caller.
            currentCoroutineContext().ensureActive()
            val receipt = owner?.receipt ?: throw cancelled
            SendResult.Completed(receipt.await())
        }
    }

    private fun requireGesture(explicit: Boolean) {
        if (!explicit) throw WriteRefusedException(WriteRefusalCode.PLATFORM_BLOCKED, "Gesture required")
    }

    private suspend fun persist(
        connection: Connection,
        plan: WritePlan.Ready?,
        write: suspend () -> GuardedWriteOutcome,
    ): SendResult {
        val outcome = try {
            write().also { currentCoroutineContext().ensureActive() }
        } catch (failure: Exception) {
            hub.failedWrite(connection)
            throw failure
        }
        return when (outcome) {
            GuardedWriteOutcome.SkippedIdentical -> {
                hub.journal.finish()
                SendResult.SkippedIdentical
            }
            is GuardedWriteOutcome.Completed -> {
                if (connection.receipt != null) hub.failedWrite(connection) else {
                    hub.journal.finish()
                    hub.publish(connection, outcome.verification.readBack())
                    hub.ui.verdict(outcome.verification, if (plan == null) BusyKind.SETTING else BusyKind.SEND, plan?.slot?.index)
                    val verified = outcome.verification as? VerificationResult.Verified
                    if (verified != null) hub.testerWatch.verified(connection, verified.state, connection.setting)
                    else hub.testerWatch.invalidate()
                }
                SendResult.Completed(outcome.verification)
            }
            is GuardedWriteOutcome.AwaitingReturn ->
                SendResult.AwaitingReturn(outcome.departure, hub.transmitted(connection, plan))
        }
    }
}
