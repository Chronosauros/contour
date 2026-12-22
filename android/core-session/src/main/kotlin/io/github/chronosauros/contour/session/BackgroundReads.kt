package io.github.chronosauros.contour.session

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow

/**
 * What the first read left out, read while the DAC is already in use: the USER banks this host has never seen on it,
 * then its settings. On USB the DAC plays a bank to read it, so banks wait until nothing plays. Every gesture goes first:
 * the read ends between two exchanges, the DAC returns to its bank and only then the gesture gets the connection.
 */
internal class BackgroundReads(private val hub: DeviceHub, private val quiet: StateFlow<Boolean>) {
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null
    /** Banks without a readable answer on this connection. A tap still reads them. */
    private val skipped = mutableSetOf<Int>()

    fun wake() { signal.trySend(Unit) }

    fun connected(c: Connection) {
        job?.cancel()
        skipped.clear()
        wake()
        job = hub.runner.launch {
            coroutineScope {
                val playback = launch { quiet.collect { wake() } }
                for (next in signal) {
                    if (hub.runner.epoch != c.epoch) break
                    while (step(c)) Unit
                }
                playback.cancel()
            }
        }
    }

    fun disconnected() {
        job?.cancel()
        job = null
    }

    /** True when there may be more to do now. */
    private suspend fun step(c: Connection): Boolean {
        val state = c.current ?: return false
        if (!hub.idle(c)) return false
        fun mayVisit() = !c.guard.switchesSlot || quiet.value
        // Banks first: the slot row is on the screen. The settings page reads the DAC itself when somebody opens it.
        val slots = if (mayVisit()) hub.slots.unread(c, state) - skipped else emptyList()
        if (slots.isEmpty() && !state.settingsUnread) return false
        return try {
            hub.runner.background(c.epoch) {
                when {
                    c.current !== state || !hub.idle(c) -> hub.idle(c)
                    slots.isNotEmpty() -> {
                        val stop = { hub.runner.wanted || !mayVisit() }
                        val read = hub.slots.visitUnread(c, state, slots, stop)
                        if (!stop()) skipped += slots - read
                        !hub.runner.wanted
                    }
                    else -> {
                        val read = c.guard.readSettings(state) { hub.runner.wanted }
                        if (read != null) hub.complete(c, read)
                        read != null
                    }
                }
            } ?: false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            // Nobody asked for this read, so nobody is told. The next gesture meets the DAC as it is.
            skipped += slots
            false
        }
    }
}
