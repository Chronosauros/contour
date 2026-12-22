package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*

sealed interface TesterWatchState {
    data object Idle : TesterWatchState
    data class AwaitingReplugCheck(val detached: Boolean) : TesterWatchState
    data object ConfirmedAfterReplug : TesterWatchState
    data object MismatchAfterReplug : TesterWatchState
    data object Cancelled : TesterWatchState
}

/** A SAVE reboot is part of verification. Only a subsequent physical replug counts here. */
class TesterWatchFlow internal constructor(private val hub: DeviceHub) {
    private class Watch(
        val candidate: Candidate, val expected: ExpectedState, val setting: Pair<String, Int>?,
    ) {
        var detached = false
        var returning: PhysicalEndpointId? = null
    }
    private var watch: Watch? = null

    private fun publish(next: TesterWatchState, frames: List<LogEntry> = emptyList()) {
        hub.ui.value = hub.ui.value.copy(testerWatch = next, testerFrames = frames)
        if (next !is TesterWatchState.AwaitingReplugCheck) watch = null
    }

    suspend fun cancel() = hub.runner.observe { invalidate() }

    internal fun invalidate() {
        if (watch != null) publish(TesterWatchState.Cancelled)
    }

    internal fun verified(c: Connection, state: DacState, setting: Pair<String, Int>?, previous: Connection? = null) {
        if (hub.ui.value.capabilities?.requiresTesterWatch != true) return
        watch = Watch(c.candidate, ExpectedState(state.activeSlot?.index, state.fingerprint), setting)
        val frames = previous?.guard?.log?.snapshot().orEmpty() + c.guard.log.snapshot()
        publish(TesterWatchState.AwaitingReplugCheck(false), frames.map { it.forReport() })
    }

    internal fun observe(next: Selection, endpoints: List<AttachedEndpoint>) {
        val w = watch ?: return
        val old = w.candidate.endpoint
        if (next is Selection.Ambiguous) return invalidate()
        if (!w.detached) {
            if (next == w.candidate) return
            if (endpoints.any { it.id == old.id } || next !is Selection.None) return invalidate()
            w.detached = true
            publish(TesterWatchState.AwaitingReplugCheck(true))
            return
        }
        if (next is Selection.None) {
            if (w.returning != null) invalidate()
            return
        }
        val e = when (next) {
            is Selection.Permission -> next.endpoint
            is Candidate -> next.endpoint
        }
        if (e.vid != old.vid || e.pid != old.pid || e.transport != old.transport ||
            w.returning?.let { it != e.id } == true) return invalidate()
        w.returning = e.id
        if (e.permitted && (next !is Candidate || next.entry.id != w.candidate.entry.id ||
                e.serial != old.serial || e.localUnitKey != old.localUnitKey)) invalidate()
    }

    internal fun coldRead(c: Connection, state: DacState) {
        val w = watch ?: return
        if (!w.detached || c.candidate.endpoint.id != w.returning) return invalidate()
        val settingMatches = w.setting?.let { (id, value) -> state.settings[id] == value } ?: true
        publish(if (!state.slotInferred && settingMatches && state.activeSlot?.index == w.expected.slot &&
            state.fingerprint == w.expected.fingerprint)
            TesterWatchState.ConfirmedAfterReplug else TesterWatchState.MismatchAfterReplug)
    }
}
