package io.github.chronosauros.contour.core.oracle

import kotlin.coroutines.*

/** The replay links have no real I/O or clock. An actual suspension is an error. */
internal fun <T> oracleRun(block: suspend () -> T): T {
    var done: Result<T>? = null
    block.startCoroutine(object : Continuation<T> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<T>) { done = result }
    })
    return checkNotNull(done).getOrThrow()
}
