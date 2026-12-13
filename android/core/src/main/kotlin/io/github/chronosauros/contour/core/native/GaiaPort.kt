package io.github.chronosauros.contour.core.native

/**
 * The byte pipe under [FiioGaiaSession]: the Android RFCOMM socket in the app, a scripted fake in the tests. RFCOMM keeps no message boundaries, so [read] returns whatever bytes arrived, which
 * can be half a frame, one frame or several; [GaiaFramer] puts the frames together. IOException = the link is gone.
 */
interface GaiaPort {
    /** Writes [bytes] (one whole frame) to the channel. */
    fun write(bytes: ByteArray)

    /** The next chunk of bytes that arrives within [timeoutMs] (0 = only what is already there), or null when none did. Never an empty array for "nothing": that is null. */
    fun read(timeoutMs: Long): ByteArray?

    fun pause(ms: Long)

    /** Throws when the session must stop (the user left the screen, the link dropped); called before and after every exchange. */
    fun guard()

    /** A note for the operator (the bench prints it, the app keeps it in its log). */
    fun log(message: String) {}
}

/**
 * No reply arrived in time. The message starts with "Native request timed out", the text the USB session's timeouts have, so the code that already handles an unanswered DAC request handles this one too.
 */
class GaiaTimeoutException(message: String) : java.io.IOException(message)

/** The unit answered a request with a status other than 0 ([status]). */
class GaiaStatusException(message: String, val status: Int) : java.io.IOException(message)

/** The unit said something the session cannot take (a preset or a filter type nobody knows). */
class GaiaProtocolException(message: String) : java.io.IOException(message)
