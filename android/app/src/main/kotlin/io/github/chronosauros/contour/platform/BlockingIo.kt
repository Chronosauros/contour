package io.github.chronosauros.contour.platform

import java.util.concurrent.Executor
import kotlinx.coroutines.suspendCancellableCoroutine

/** Closing the resource interrupts a blocked system call even before its worker returns.
 * The caller also owns cleanup of resources acquired after a concurrent cancellation. */
internal suspend fun <T> Executor.blockingIo(abort: () -> Unit, work: () -> T): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { abort() }
        execute {
            if (continuation.isActive) continuation.resumeWith(runCatching(work))
        }
    }
