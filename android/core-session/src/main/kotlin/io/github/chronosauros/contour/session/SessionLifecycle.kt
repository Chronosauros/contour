package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow

internal class Connection(
    val epoch: Long,
    val candidate: Candidate,
    val binding: Families.Binding,
    val guard: WriteGuard,
) {
    val unit get() = binding.unit
    var current: DacState? = null
    var setting: Pair<String, Int>? = null
    var receipt: Deferred<VerificationResult>? = null
}

/** Owned by the runner lane. The published state can lag a scheduled open, and an
 * ambiguous preview has a target but must never grant access to a connection. */
internal class SessionLifecycle {
    private sealed class Phase(
        val target: Candidate?, val connected: Connection?, val pending: PendingReturn?,
    ) {
        data object Idle : Phase(null, null, null)
        class Opening(next: Candidate, wait: PendingReturn?) : Phase(next, null, wait)
        class Linked(c: Connection, wait: PendingReturn? = null) : Phase(c.candidate, c, wait)
        class Away(wait: PendingReturn) : Phase(null, null, wait)
    }

    private var phase: Phase = Phase.Idle
    val target get() = phase.target
    val connected get() = phase.connected
    val pending get() = phase.pending
    val display = MutableStateFlow<HubState>(HubState.Disconnected)

    // The reset interlock outlives the receipt, even on timeout or close.
    var needsUnplug: PhysicalEndpointId? = null
        private set

    fun observe(snapshot: List<AttachedEndpoint>) {
        if (snapshot.none { it.id == needsUnplug }) needsUnplug = null
    }

    fun opening(next: Candidate) {
        // The last published ambiguity can still be selected until a queued open starts.
        phase = Phase.Opening(next, pending)
    }

    fun opened(connection: Connection) {
        check(phase is Phase.Opening && target === connection.candidate)
        phase = Phase.Linked(connection, pending)
    }

    fun expect(wait: PendingReturn) {
        check(pending == null && connected === wait.previous)
        if (wait.reset?.sendingReset == true) needsUnplug = wait.previous.candidate.endpoint.id
        wait.previous.receipt = wait.result
        phase = Phase.Linked(wait.previous, wait)
    }

    fun departed(wait: PendingReturn) {
        check(pending === wait && wait.transmitted)
        phase = Phase.Away(wait)
    }

    /** Keep any handle until the caller retires it or publishes the verified connection. */
    fun settled(wait: PendingReturn) {
        check(pending === wait)
        val current = phase
        phase = when {
            current.connected != null -> Phase.Linked(current.connected)
            current.target != null -> Phase.Opening(current.target, null)
            else -> Phase.Idle
        }
    }

    fun release() {
        check(pending == null)
        phase = Phase.Idle
    }
}
