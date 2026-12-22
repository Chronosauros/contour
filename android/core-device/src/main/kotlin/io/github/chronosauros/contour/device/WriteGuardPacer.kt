package io.github.chronosauros.contour.device

/** Count completed link pauses only. Reads do not consume the outstanding write delay.
 * The adapter supplies the suspend function, so replay can advance virtual time. */
internal class WriteGuardPacer(private val minimum: Int) {
    private var remaining = 0
    private var gap = 0L

    suspend fun pause(ms: Int, wait: suspend (Int) -> Unit) {
        require(ms >= 0)
        wait(ms)
        remaining = (remaining - ms).coerceAtLeast(0)
        gap += ms
    }

    suspend fun beforeWrite(wait: suspend (Int) -> Unit) {
        if (remaining > 0) pause(remaining, wait)
        remaining = minimum
    }

    /** Guaranteed quiet time since the preceding log entry, independent of host I/O latency. */
    fun takeGap(): Long = gap.also { gap = 0 }
}
