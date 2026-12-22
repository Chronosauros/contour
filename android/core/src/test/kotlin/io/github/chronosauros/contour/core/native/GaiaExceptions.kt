package io.github.chronosauros.contour.core.native

/**
 * No reply arrived in time. The message starts with "Native request timed out", the text the USB session's timeouts have, so the code that already handles an unanswered DAC request handles this one too.
 */
class GaiaTimeoutException(message: String) : java.io.IOException(message)

/** The unit answered a request with a status other than 0 ([status]). */
class GaiaStatusException(message: String, val status: Int) : java.io.IOException(message)

/** The unit said something the session cannot take (a preset or a filter type nobody knows). */
class GaiaProtocolException(message: String) : java.io.IOException(message)
