package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.DacState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class ReadFlow(private val hub: DeviceHub) {
    suspend fun read(expectedEpoch: Long): DacState = hub.run(expectedEpoch) { read(it, cold = false) }

    /** Preserve the driver's exact state object. Several drivers use its identity when planning. */
    internal suspend fun read(connection: Connection, cold: Boolean): DacState {
        try {
            if (cold) hub.slots.prepareColdRead(connection)
            // The settings can follow later, except when an interrupted write has to be compared with them.
            val state = if (cold && hub.background != null && !hub.journal.open)
                hub.slots.finishVisit(connection, connection.guard.readPlaying())
            else connection.guard.session.readState()
            currentCoroutineContext().ensureActive()
            check(state.unit == connection.unit)
            val result = if (cold) {
                val observed = if (state.slotInferred) state.copy(activeSlot = null) else state
                hub.journal.reconcileOnColdRead(observed, connection.candidate.endpoint, connection.guard.readbackEvidence)
            } else null
            hub.publish(connection, state, result)
            return state
        } catch (failure: Exception) {
            if (!cold) hub.forgetRead(connection)
            throw failure
        }
    }
}
