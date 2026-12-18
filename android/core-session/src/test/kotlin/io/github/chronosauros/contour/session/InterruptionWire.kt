@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestScope

internal enum class Failure {
    CLOSED, TIMEOUT, LATE, PAST_RETURN, PREVIOUS, SAME, TWIN, DEATH, DEATH_TWIN;

    val silent get() = this == TIMEOUT || this == LATE || this == PREVIOUS
    val death get() = this == DEATH || this == DEATH_TWIN
    val twin get() = this == TWIN || this == DEATH_TWIN
    val detach get() = this == SAME || this == TWIN
}

internal enum class Edge { BEFORE, SENT, REPLIED }

internal data class Cut(val index: Int, val edge: Edge, val failure: Failure)

internal class Transfer(val frame: WireFrame, val type: FrameClass) {
    var replied = false
    var delivered = false
    val mutation get() = type != FrameClass.READ
}

/**
 * Below WriteGuard, above the driver's register double. Keep attempts even on a dead
 * handle: counting only successful calls would hide a retry of the terminal SAVE.
 * The initial read supplies a real preceding answer even at the first request.
 */
internal class InterruptionWire(
    private val scope: TestScope,
    private val device: BoundDevice,
    private val interrupt: suspend (Failure) -> Unit,
) {
    private val driver = Families[device.record.family]
    val attempts = mutableListOf<Transfer>()
    var advanceMs = 0L
        private set
    var returnWindow: Int? = null
    var hit = false
        private set
    var lateArrived = false
        private set
    private var previous: ByteArray? = null
    private var cut: Cut? = null
    private var failed: Failure? = null

    fun arm(next: Cut?) {
        attempts.clear()
        cut = next
    }

    fun reopen() {
        failed = null
    }

    private suspend fun begin(frame: WireFrame) {
        val type = driver.classifyFrame(device, frame)
        assertNotEquals(FrameClass.FORBIDDEN, type)
        attempts += Transfer(frame, type)
        // A silent receiver does not close the TX path. A driver that sends
        // again really changes the double and the extra frame must be counted.
        failed?.takeUnless { it.silent }?.let { failTransfer(it) }
        at(Edge.BEFORE)
        attempts.last().delivered = true
    }

    private fun failTransfer(failure: Failure): Nothing = when (failure) {
        Failure.TIMEOUT, Failure.LATE, Failure.PREVIOUS -> throw LinkTimeoutException("No reply")
        else -> throw LinkClosedException("Handle closed")
    }

    private suspend fun at(edge: Edge, rx: ByteArray? = null, timeoutMs: Int = 0): ByteArray? {
        if (edge == Edge.SENT && rx != null) failed?.let { failTransfer(it) }
        val point = cut ?: return rx
        if (hit || attempts.lastIndex != point.index || edge != point.edge) return rx
        hit = true
        failed = point.failure
        interrupt(point.failure)
        when (point.failure) {
            Failure.PREVIOUS -> return assertNotNull(previous).copyOf()
            Failure.PAST_RETURN -> {
                // A slow adapter can complete despite cancellation. Actually deliver
                // the correlated reply after the hub deadline, even for the final RX.
                advanceMs = requireNotNull(returnWindow).toLong() + 1
                withContext(NonCancellable) { delay(advanceMs) }
                lateArrived = true
                return rx
            }
            Failure.LATE -> {
                // A real answer exists, but its waiter expires before delivery. Advance
                // virtual time only. Never feed an on-time answer to the driver's matcher.
                advanceMs = timeoutMs.toLong() + 1
                val answer = CompletableDeferred<ByteArray>()
                scope.backgroundScope.launch {
                    delay(advanceMs)
                    lateArrived = answer.complete(requireNotNull(rx))
                }
                check(withTimeoutOrNull(timeoutMs.toLong()) { answer.await() } == null)
            }
            else -> Unit
        }
        failTransfer(point.failure)
    }

    private suspend fun response(bytes: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
        val candidate = requireNotNull(at(Edge.SENT, bytes, timeoutMs))
        if (!matches(candidate)) throw LinkTimeoutException("Unrelated response, then silence")
        previous = candidate.copyOf()
        attempts.last().replied = true
        // The adapter accepted RX but has not resumed its caller with the result yet.
        at(Edge.REPLIED)
        return candidate
    }

    fun wrap(raw: ReportLink) = DeviceLink.UsbHid(object : ReportLink by raw {
        override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
            begin(WireFrame(TransportKind.USB_HID, reportId, payload.copyOf()))
            raw.send(reportId, kind, payload)
            at(Edge.SENT)
        }

        override suspend fun request(
            reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
        ): ByteArray {
            begin(WireFrame(TransportKind.USB_HID, reportId, payload.copyOf()))
            // The doubles check their synthetic responses (KT also offers a zero
            // report). Let the real matcher see only what actually reaches the host.
            val bytes = try {
                raw.request(reportId, payload, timeoutMs) { it.any { b -> b != 0.toByte() } }
            } catch (e: LinkTimeoutException) {
                // The KA15 reset double deliberately supplies no echo.
                at(Edge.SENT)
                throw e
            }
            return response(bytes, timeoutMs, matches)
        }

        override suspend fun classRequest(req: ClassRequest): Int = error("Unexpected class transfer")
    })

    fun wrap(raw: PacketLink) = DeviceLink.BtRfcomm(object : PacketLink by raw {
        override suspend fun write(bytes: ByteArray) {
            begin(WireFrame(TransportKind.BT_RFCOMM, null, bytes.copyOf()))
            raw.write(bytes)
        }

        override suspend fun read(timeoutMs: Int): ByteArray? {
            // The quiet-input drains have no matching TX. GAIA itself correlates
            // packets, including an old answer offered instead of the current one.
            val bytes = raw.read(timeoutMs) ?: return null
            return response(bytes, timeoutMs) { true }
        }
    })
}
