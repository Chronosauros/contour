package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.device.*

internal object MoondropFrameAllowList {
    fun classify(device: MoondropBoundDevice, frame: WireFrame): FrameClass {
        if (frame.transport != TransportKind.USB_HID || frame.reportId != device.reportId)
            return FrameClass.FORBIDDEN
        val p = frame.bytes
        val allowed = if (device.freedspMini) FreeDspMiniCodec.isAllowed(p) else dawn(p)
        return when {
            !allowed -> FrameClass.FORBIDDEN
            p[0] == 0x80.toByte() -> FrameClass.READ
            device.writesBlocked -> FrameClass.FORBIDDEN
            else -> FrameClass.WRITE_PERSISTENT
        }
    }

    private fun dawn(p: ByteArray): Boolean = with(MoondropCodec) {
        if (p.size < 2) return false
        fun u(i: Int) = p[i].toInt() and 255
        when (u(0)) {
            0x80 -> when (u(1)) {
                CMD_EQ_ACTIVE -> p.contentEquals(slotQuery().payload)
                CMD_EQ_UPDATE -> p.size == 6 && u(4) in 0..7 && p.contentEquals(bandQuery(u(4)).payload)
                CMD_GLOBAL_GAIN -> p.contentEquals(globalGainQuery().payload)
                CMD_PRE_GAIN -> p.contentEquals(preGainQuery().payload)
                CMD_VERSION -> p.contentEquals(versionQuery().payload)
                else -> false
            }
            0x01 -> when (u(1)) {
                CMD_EQ_UPDATE -> p.size == BAND_PAYLOAD_BYTES && u(2) == 33 && u(3) == 0 && u(4) in 0..7 &&
                    u(5) == 0 && u(6) == 0 && u(33) in TYPES && u(34) == 0 && u(35) == 7 && u(36) == 0
                CMD_EQ_COEFF -> p.contentEquals(commitPayload())
                CMD_EQ_ACTIVE -> p.size == 4 && u(2) == 1 && (u(3) == 7 || u(3) == 9)
                CMD_PRE_GAIN -> p.size == 5 && u(2) == 2 && (u(4) >= 128 || (u(4) == 0 && u(3) == 0))
                CMD_GLOBAL_GAIN -> p.size == 5 && u(2) == 2 // Echo the raw register unchanged.
                CMD_EQ_SAVE -> p.contentEquals(savePayload())
                else -> false
            }
            else -> false
        }
    }
}
