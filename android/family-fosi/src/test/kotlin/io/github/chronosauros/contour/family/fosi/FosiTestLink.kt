package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.device.*
import kotlin.coroutines.*
import kotlin.test.*

internal fun ds3() = FosiFamilyDriver.bind(RecordV2Loader.load(
    requireNotNull(FosiFamilyDriver::class.java.getResource("/fosi-audio-ds3.json")).readText(),
))

internal fun FosiBoundDevice.alternateBank() = forUsb(0x20b1, 0x80d5, "Fosi Audio DS3")

internal fun runSync(block: suspend () -> Unit) {
    var completed: Result<Unit>? = null
    block.startCoroutine(object : Continuation<Unit> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) { completed = result }
    })
    checkNotNull(completed).getOrThrow()
}
