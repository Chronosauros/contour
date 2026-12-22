package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One dispatcher lane orders bus observations, synchronous guard callbacks and publications.
 * Unlike the lane the I/O mutex stays held across suspensions. Detach never queues behind it.
 * The cancellable child owns the I/O, not the observer, application scope or next command.
 */
internal class SessionRunner(private val scope: CoroutineScope) {
    private val lane = (scope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        .limitedParallelism(1)
    private val io = Mutex()
    private var running: Job? = null
    private var opened: OpenedLink? = null
    var epoch: Long = 1
        private set

    fun launch(block: suspend () -> Unit): Job = scope.launch(lane) { block() }

    suspend fun <T> observe(block: () -> T): T = withContext(lane) { block() }

    /** A local comparison must not postpone Bluetooth idle-close or report any link activity. */
    suspend fun <T> plan(expectedEpoch: Long, block: () -> T): T = withContext(lane) {
        io.withLock {
            scope.coroutineContext.ensureActive()
            checkEpoch(expectedEpoch)
            block()
        }
    }

    suspend fun <T> run(expectedEpoch: Long, operation: suspend () -> T): T = withContext(lane) {
        io.withLock {
            scope.coroutineContext.ensureActive()
            checkEpoch(expectedEpoch)
            coroutineScope {
                running = coroutineContext.job
                try {
                    operation().also { ensureActive() }
                } finally {
                    running = null
                    opened?.onOperationFinished()
                }
            }
        }
    }

    fun checkEpoch(expectedEpoch: Long) {
        if (epoch != expectedEpoch) stale()
    }

    /** Called under the I/O mutex. A cancelled opener may still hand back a live link. */
    suspend fun open(opener: LinkOpener, endpoint: AttachedEndpoint): DeviceLink {
        check(opened == null)
        val acquired = opener.open(endpoint)
        try {
            currentCoroutineContext().ensureActive()
            return acquired.link.also { opened = acquired }
        } catch (failure: Throwable) {
            acquired.close()
            throw failure
        }
    }

    /** Called on the lane. A planned departure retires a completed writer without cancelling it. */
    fun retire(departure: Departure) {
        if (departure == Departure.Unplanned) running?.cancel()
        release()
    }

    fun release() {
        epoch++
        val handle = opened
        opened = null
        handle?.close()
    }
}

internal fun stale(): Nothing =
    throw WriteRefusedException(WriteRefusalCode.EPOCH_MISMATCH, "Connection changed")
