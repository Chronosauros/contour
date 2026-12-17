package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.device.*

class WriteRefused(message: String) : IllegalStateException(message)

data class MoondropOutcome<T>(val verified: Boolean, val pending: Boolean, val reason: String?, val readback: T)

internal class MoondropIo(
    private val model: MoondropModelSpec,
    private val link: ReportLink,
    val deviceKey: String,
    val guard: () -> Unit,
    val log: (String) -> Unit,
) {
    suspend fun <T> guarded(op: suspend () -> T): T {
        guard()
        return op().also { guard() }
    }

    fun payloadSize(id: Int, kind: ReportKind) = link.capabilities.payloadSize(id, kind) ?: 0

    var sent = 0
        private set

    suspend fun send(id: Int, bytes: ByteArray) {
        check(!model.writesBlocked) { FreeDspMiniCodec.READ_ONLY_TEXT }
        if (model.freedspMini) check(FreeDspMiniCodec.isAllowed(bytes))
        link.send(id, ReportKind.OUTPUT, bytes)
        sent++
    }

    suspend fun request(id: Int, bytes: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
        if (model.freedspMini) check(FreeDspMiniCodec.isAllowed(bytes))
        return link.request(id, bytes, 200, matches)
    }

    suspend fun pause(ms: Long) = link.pause(ms.toInt())

    /** Only idempotent reads may be retried. */
    suspend fun <T> retryTimeouts(attempts: Int = 8, gapMs: Long = 400, op: suspend () -> T): T {
        repeat(attempts - 1) {
            try {
                return op()
            } catch (_: LinkTimeoutException) {
                pause(gapMs)
            }
        }
        return op()
    }
}
