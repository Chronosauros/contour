package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.device.*

/**
 * The only frames Contour sends a C1. The reads are the table of the protocol notes with their argument ranges, the writes the
 * writes table: working modes, the record's ranges. Everything else is refused, whoever built it: 84, 90, 8A-8D, 92, A7-AC,
 * AE, B1, B3, BD, BF, C1, C3, `9D 01` and every DS3 command that is not in the tables.
 */
object C1FrameAllowList {
    private val writes = setOf(
        C1Codec.CMD_SELECT, C1Codec.CMD_BAND_WRITE, C1Codec.CMD_PREAMP_WRITE, C1Codec.CMD_NAME_WRITE,
        C1Codec.CMD_MODULES_WRITE, C1Codec.CMD_FPS_WRITE, C1Codec.CMD_PEQ8_WRITE, C1Codec.CMD_MODE_SAVE,
        C1Codec.CMD_VOLUME_WRITE, C1Codec.CMD_GAIN_WRITE, C1Codec.CMD_MIC_WRITE, C1Codec.CMD_FOOTSTEP_WRITE,
        C1Codec.CMD_LIMITER_LEVEL_WRITE,
    )
    internal val mutatingCommands get() = writes.toSet()
    private val plainReads = setOf(
        C1Codec.CMD_FIRMWARE, C1Codec.CMD_MODE, C1Codec.CMD_FPS, C1Codec.CMD_MODULES, C1Codec.CMD_LIMITER_LEVEL,
        C1Codec.CMD_PEQ8, C1Codec.CMD_VOLUME, C1Codec.CMD_GAIN, C1Codec.CMD_MIC,
    )

    fun classifyFrame(device: C1BoundDevice, frame: WireFrame): FrameClass {
        if (frame.transport != TransportKind.USB_HID || frame.reportId != FosiCodec.REPORT_ID || !isAllowed(device, frame.bytes))
            return FrameClass.FORBIDDEN
        if (u(frame.bytes, 1) !in writes) return FrameClass.READ
        return if (device.writesBlocked) FrameClass.FORBIDDEN else FrameClass.WRITE_PERSISTENT
    }

    private fun zeroFrom(p: ByteArray, from: Int) = (from until p.size).all { p[it] == 0.toByte() }

    private fun within(p: ByteArray, at: Int, range: RangeBounds): Boolean {
        val x = Float.fromBits(int32(p, at))
        return x.isFinite() && x >= range.min.toFloat() && x <= range.max.toFloat()
    }

    fun isAllowed(model: C1BoundDevice, p: ByteArray): Boolean {
        if (p.size != FosiCodec.PAYLOAD_BYTES || u(p, 0) != FosiCodec.MAGIC) return false
        val cmd = u(p, 1)
        val a = u(p, 2)
        val userMode = a < model.userModes
        fun one(max: Int) = a <= max && zeroFrom(p, 3)
        return when (cmd) {
            in plainReads -> zeroFrom(p, 2)
            C1Codec.CMD_BAND_READ -> a < model.bandCount && u(p, 3) < model.wireModes && zeroFrom(p, 4)
            C1Codec.CMD_NAME_READ, C1Codec.CMD_PREAMP_READ -> one(model.wireModes - 1)
            C1Codec.CMD_FOOTSTEP_LEVEL -> one(C1Codec.FOOTSTEP_GAMES - 1)
            C1Codec.CMD_MODE_CONFIG -> one(C1Codec.CONFIG_MODES - 1)
            C1Codec.CMD_SELECT -> one(model.userModes - 1)
            C1Codec.CMD_BAND_WRITE -> a < model.bandCount && u(p, 3) <= 1 &&
                C1Codec.typeOf(u(p, 4))?.let(model::acceptsType) == true && within(p, 5, model.frequencyHz) &&
                within(p, 9, model.q) && within(p, 13, model.gainDb) && zeroFrom(p, 17)
            C1Codec.CMD_PREAMP_WRITE -> userMode && within(p, 3, RangeBounds(model.preampMinDb, model.preampMaxDb)) && zeroFrom(p, 7)
            C1Codec.CMD_NAME_WRITE -> userMode && nameAllowed(model, p)
            C1Codec.CMD_MODULES_WRITE -> a <= 1 && u(p, 3) <= 1 && u(p, 4) <= 1 && zeroFrom(p, 5)
            C1Codec.CMD_FPS_WRITE -> one(1)
            C1Codec.CMD_PEQ8_WRITE -> zeroFrom(p, 2)
            C1Codec.CMD_MODE_SAVE -> model.modeSave && userMode && keptAllowed(p)
            C1Codec.CMD_FOOTSTEP_WRITE -> a < C1Codec.FOOTSTEP_GAMES && u(p, 3) <= C1Codec.CONFIG_LEVEL_MAX && zeroFrom(p, 4)
            C1Codec.CMD_LIMITER_LEVEL_WRITE -> one(C1Codec.CONFIG_LEVEL_MAX)
            C1Codec.CMD_VOLUME_WRITE -> one(model.volumeMax)
            C1Codec.CMD_GAIN_WRITE -> one(1)
            C1Codec.CMD_MIC_WRITE -> one(model.micMax)
            else -> false
        }
    }

    /** Flags 0 or 1, game and levels 0-4; the tag and description are what `C9` returned. */
    private fun keptAllowed(p: ByteArray) = listOf(3, 6, 8).all { u(p, it) <= 1 } &&
        listOf(4, 5, 7).all { u(p, it) <= C1Codec.CONFIG_LEVEL_MAX } && zeroFrom(p, C1Codec.CONFIG_END)

    /** Text without a NUL inside, then zeros to the end: the 16th byte of the name is always zero. */
    private fun nameAllowed(model: C1BoundDevice, p: ByteArray): Boolean {
        val end = (3 until p.size).firstOrNull { p[it] == 0.toByte() } ?: return false
        return end - 3 in 1 until model.nameBytes && zeroFrom(p, end)
    }

    fun requireSendable(model: C1BoundDevice, payload: ByteArray) {
        require(isAllowed(model, payload)) {
            val prefix = payload.take(8).joinToString(" ") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            "Not a frame this driver sends to a ${model.name}: $prefix"
        }
        check(!(u(payload, 1) in writes && model.writesBlocked)) { "${model.name} is read only" }
    }
}
