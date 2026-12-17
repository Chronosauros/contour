package io.github.chronosauros.contour.core.oracle

import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.fosi.FosiBoundDevice
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.*

/** Collect bytes at the port boundary, before a fake can decode or re-encode them. */
private class Trace {
    val frames = mutableListOf<Tx>()

    fun pause(ms: Long) {
        val last = frames.last()
        frames[frames.lastIndex] = last.copy(delayAfterMs = last.delayAfterMs + ms)
    }

    fun hid(unit: NativePort) = object : NativePort by unit {
        override fun pause(ms: Long) {
            this@Trace.pause(ms)
            unit.pause(ms)
        }

        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
            frames += Tx(id, payload)
            unit.send(id, kind, payload)
        }

        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            frames += Tx(id, payload)
            return unit.request(id, payload, matches)
        }
    }
}

internal fun miniFrames(model: MoondropBoundDevice, profile: Profile): List<Tx> {
    val trace = Trace()
    val session = MoondropSession(model, trace.hid(FreeDspMiniWriteTest.MiniUnit()))
    val result = session.writeMini(profile.bands, explicitHold = true, preGainDb = profile.effectivePreampDb(model.shelfForm))
    check(result.verified) { "FreeDSP Mini: ${result.reason}" }
    return trace.frames
}

internal fun fosiFrames(model: FosiBoundDevice, profile: Profile): List<Tx> {
    val trace = Trace()
    val session = FosiSession(model, trace.hid(SimDs3()))
    val result = session.write(model.defaultUserSlot, profile.bands, profile.effectivePreampDb(ShelfForm.Q), explicitHold = true)
    check(result.verified) { "DS3: ${result.reason}" }
    return trace.frames
}
