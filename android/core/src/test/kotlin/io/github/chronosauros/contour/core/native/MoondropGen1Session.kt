package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.moondropgen1.Gen1ModelSpec
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec
import io.github.chronosauros.contour.family.moondropgen1.Gen1Outcome
import io.github.chronosauros.contour.family.moondropgen1.Gen1SuspendSession

/** Synchronous app and rig facade. Gen1 NativePort.request uses GET_REPORT(Input). */
class MoondropGen1Session(
    val model: Gen1ModelSpec,
    port: NativePort,
    afterCommit: (Long) -> Unit = port::pause,
) {
    private val link = NativePortReportLink(port, Gen1Codec::isRestartingCommit,
        controlInput = true, afterDeparture = afterCommit)
    private val session = Gen1SuspendSession(model, link, link::guard, port::log)
    val lastPlanned get() = session.lastPlanned
    val lastBefore get() = session.lastBefore

    private fun Gen1Outcome.native() = WriteOutcome(verified, pending, reason, readback)

    fun read() = runNative { session.read() }
    fun selectPreset(index: Int, explicitUserAction: Boolean) =
        runNative { session.selectPreset(index, explicitUserAction) }
    fun write(bands: List<Band>, explicitHold: Boolean) =
        runNative { session.write(bands, explicitHold) }.native()
    fun verifyAfterReturn(planned: List<Gen1Codec.BandWrite>) =
        runNative { session.verifyAfterReturn(planned) }.native()
    fun writeAndVerify(bands: List<Band>, explicitHold: Boolean) =
        runNative { session.writeAndVerify(bands, explicitHold) }.native()
}
