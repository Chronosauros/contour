package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.walkplay.WalkPlayFrameAllowList as Allow

object WalkPlayGuard {
    enum class Context { NORMAL, RESET, MIC_SAVE, VOLUME_SAVE }

    fun refusal(payload: ByteArray, profile: WalkPlayProfile, context: Context) =
        Allow.refusal(payload, profile.spec(), Allow.Context.valueOf(context.name))

    fun classRefusal(profile: WalkPlayProfile, toDevice: Boolean, request: Int, value: Int, entity: Int, data: ByteArray) =
        Allow.classRefusal(profile.spec(), toDevice, request, value, entity, data)
}
