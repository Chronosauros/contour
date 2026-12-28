package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.session.Clock

/** Before the first measured send to a DAC. Sends recorded on a phone took from 1.7 s (AFUL Ember) to 7.7 s (Fosi DS3). */
internal const val FIRST_SEND_MS = 4500L

private const val USUAL_MARK = 0.9f
private const val LIMIT = 0.98f

/**
 * The fill of a transfer that usually takes [usualMs]: even up to 90 %, then slower and slower towards 98 %.
 * A family writes the same frames with the same pauses for every EQ, so its time is a fair measure of its progress.
 * The rest belongs to the confirmation, which only the DAC can give.
 */
internal fun transferFill(elapsedMs: Long, usualMs: Long): Float {
    val t = elapsedMs.coerceAtLeast(0) / usualMs.toFloat()
    if (t <= 1f) return USUAL_MARK * t
    val rest = LIMIT - USUAL_MARK
    return LIMIT - rest * rest / (rest + USUAL_MARK * (t - 1f))
}

/** One send, from the gesture to the verdict. Neither its fill nor its measured time includes waiting for a person. */
internal class SendTimer(private val clock: Clock, private val usualMs: Long) {
    private val startedAt = clock.nowMs()
    private var askedAt: Long? = null
    private var waitedMs = 0L

    /** Android can ask for USB access again when the DAC returns from its restart. */
    fun waitForPerson(waiting: Boolean) {
        val now = clock.nowMs()
        askedAt?.let { waitedMs += now - it }
        askedAt = if (waiting) now else null
    }

    val elapsedMs get() = (askedAt ?: clock.nowMs()) - startedAt - waitedMs
    val fill get() = transferFill(elapsedMs, usualMs)
}
