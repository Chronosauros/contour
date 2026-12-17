package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec.at
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec.dword

object Gen1FrameAllowList {
    fun classifyFrame(device: BoundDevice, frame: WireFrame): FrameClass {
        if (device !is Gen1BoundDevice || frame.transport != TransportKind.USB_HID ||
            frame.reportId != Gen1Codec.REPORT_ID
        ) return FORBIDDEN
        return classify(frame.bytes, device)
    }

    internal fun isCanonical(bytes: ByteArray) = classify(bytes, null) != FORBIDDEN

    // Only 5a selects a preset. dc has no destination slot field. Its first dword
    // is a subcommand (0 for Custom metadata, 4..8 for rates), the next a band.
    private fun classify(p: ByteArray, model: Gen1ModelSpec?): FrameClass = with(Gen1Codec) {
        if (p.size != PAYLOAD_BYTES) return FORBIDDEN
        val cmd = at(p, 4)
        val flag = at(p, 5)
        val code = dword(p, 10)
        val index = dword(p, 14)
        fun canonical(vararg args: Int) = p.contentEquals(payload(cmd, flag, *args))
        if (flag == FLAG_READ) return when {
            cmd == CMD_PRESET && canonical(CMD_PRESET) -> READ
            cmd == CMD_BAND_READ && code in 1..9 && canonical(code) -> READ
            else -> FORBIDDEN
        }
        if (flag != FLAG_WRITE || model?.writeOn == false) return FORBIDDEN
        val valid = when {
            cmd == CMD_PRESET -> index in 0..5 && canonical(CMD_PRESET, index)
            cmd != CMD_WRITE -> false
            code == COMMIT -> canonical(COMMIT)
            index !in 1..9 -> false
            code == 0 -> {
                val hz = dword(p, 18)
                val q = dword(p, 22)
                val type = dword(p, 26)
                val raw = dword(p, 30)
                val gain = (raw shl 8) shr 8
                type in TYPES && raw in 0..0xFFFFFF && canonical(0, index, hz, q, type, raw) &&
                    (model == null || hz.toDouble() in model.minFrequencyHz..model.maxFrequencyHz &&
                        acceptsQ(model, q / 256.0) && gain.toDouble() in model.minGainDb..model.maxGainDb)
            }
            RATES.any { it.first == code } ->
                canonical(code, index, COEFFICIENT_MARKER, *IntArray(5) { dword(p, 22 + it * 4) })
            else -> false
        }
        if (valid) WRITE_PERSISTENT else FORBIDDEN
    }
}
