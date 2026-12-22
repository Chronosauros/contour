package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.device.*
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** P3 adapter. NativePort owns the native request deadline and correlates input reports. */
internal class NativePortReportLink(
    private val port: NativePort,
    private val departs: (ByteArray) -> Boolean,
    private val controlInput: Boolean,
    supportsUacClassRequest: Boolean = false,
    private val terminalRequest: Boolean = controlInput,
    private val afterDeparture: (Long) -> Unit = port::pause,
) : ReportLink {
    constructor(port: NativePort, departs: (ByteArray) -> Boolean = { false }) : this(port, departs, false)

    private val io = NativeIo(port)
    private var terminalPause = false
    override val capabilities = LinkCapabilities(controlInput, supportsUacClassRequest) { id, kind ->
        transfer { port.payloadSize(id, NativeHidReports.Kind.valueOf(kind.name)) }
    }

    private inline fun <T> transfer(block: () -> T): T = try {
        block()
    } catch (e: java.io.IOException) {
        if (io.isReplyTimeout(e)) throw LinkTimeoutException(e.message.orEmpty(), e)
        throw LinkClosedException(e.message.orEmpty(), e)
    }

    fun guard() = transfer { port.guard() }
    override suspend fun pause(ms: Int) = transfer {
        if (terminalPause) {
            terminalPause = false
            afterDeparture(ms.toLong())
        } else io.pause(ms.toLong())
    }
    override suspend fun getReport(reportId: Int, kind: ReportKind): ByteArray? = null

    override suspend fun classRequest(req: ClassRequest): Int {
        if (!capabilities.supportsUacClassRequest) return CLASS_REQUEST_UNSUPPORTED
        req.frame()
        require(req.requestType == 0x21 || req.requestType == 0xa1)
        require(req.index and 255 == 0)
        return transfer {
            io.guarded { port.classRequest(!req.input, req.request, req.value, req.index shr 8, req.data) }
        }
    }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean) =
        transfer {
            if (terminalRequest && departs(payload)) {
                // Gen1 commit or terminal FiiO SET/reset. No post-transfer guard on a departing endpoint.
                port.guard()
                port.request(reportId, payload, matches).also {
                    require(matches(it)) { "Uncorrelated native reply" }
                    terminalPause = controlInput
                }
            } else io.request(reportId, payload, matches)
        }

    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) = transfer {
        val departure = departs(payload)
        port.guard()
        port.send(reportId, NativeHidReports.Kind.valueOf(kind.name), payload)
        if (!departure) port.guard()
    }
}

/** Only for synchronous adapters. Never block waiting for a real suspension. */
internal fun <T> runNative(block: suspend () -> T): T {
    var completed: Result<T>? = null
    block.startCoroutine(object : Continuation<T> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<T>) { completed = result }
    })
    try {
        return checkNotNull(completed) { "NativePort operation suspended" }.getOrThrow()
    } catch (e: LinkClosedException) {
        throw e.cause as? java.io.IOException ?: java.io.IOException(e.message, e)
    } catch (e: LinkTimeoutException) {
        // Preserve the original exception, or add the family's more specific missing-ACK message.
        val cause = e.cause
        if (cause is java.io.IOException) throw cause
        throw java.io.IOException(e.message, (cause as? LinkTimeoutException)?.cause ?: cause)
    }
}
