package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.device.*

object FosiFrameAllowList {
    fun classifyFrame(device: BoundDevice, frame: WireFrame): FrameClass {
        if (device !is FosiBoundDevice || frame.transport != TransportKind.USB_HID ||
            frame.reportId != FosiCodec.REPORT_ID || !isAllowed(device, frame.bytes)
        ) return FrameClass.FORBIDDEN
        if (u(frame.bytes, 1) !in mutations) return FrameClass.READ
        return if (device.writesBlocked) FrameClass.FORBIDDEN else FrameClass.WRITE_PERSISTENT
    }

    private val mutations = setOf(
        FosiCodec.CMD_BAND_WRITE, FosiCodec.CMD_SLOT_WRITE, FosiCodec.CMD_SELECT,
        FosiCodec.CMD_SWITCH_WRITE, FosiCodec.CMD_FILTER_WRITE, FosiCodec.CMD_LED_WRITE,
        FosiCodec.CMD_GAIN_WRITE, FosiCodec.CMD_VOLUME_WRITE, FosiCodec.CMD_UPSAMPLING_WRITE,
        FosiCodec.CMD_USB_MODE_WRITE, FosiCodec.CMD_GAME_WRITE,
    )
    internal val mutatingCommands get() = mutations.toSet()
    private val plainReads = setOf(
        FosiCodec.CMD_FIRMWARE, FosiCodec.CMD_LAYOUT, FosiCodec.CMD_SWITCH_READ, FosiCodec.CMD_USB_MODE,
        FosiCodec.CMD_VOLUME, FosiCodec.CMD_GAIN, FosiCodec.CMD_FILTER_READ, FosiCodec.CMD_UPSAMPLING,
        FosiCodec.CMD_FORMAT, FosiCodec.CMD_GAME,
    )

    private fun zeroFrom(p: ByteArray, from: Int) = (from until p.size).all { p[it] == 0.toByte() }

    /** Presets allow eight reads and selection. Only user slots accept band, gain or name writes. */
    fun isAllowed(model: FosiModelSpec, payload: ByteArray): Boolean {
        if (payload.size != FosiCodec.PAYLOAD_BYTES || u(payload, 0) != FosiCodec.MAGIC) return false
        val cmd = u(payload, 1)
        val slot = u(payload, 2)
        val userSlot = slot in 7..9 && slot in model.userSlots
        fun setting(id: String, max: Int = 1) =
            model.allowsSetting(id) && slot in 0..max && zeroFrom(payload, 3)
        val preset = slot < model.slotsPredefined
        return when (cmd) {
            in plainReads -> zeroFrom(payload, 2)
            FosiCodec.CMD_SLOT_INFO -> (userSlot || preset || slot == FosiCodec.ACTIVE_SLOT) && zeroFrom(payload, 3)
            FosiCodec.CMD_BAND_READ -> zeroFrom(payload, 4) && when {
                userSlot -> u(payload, 3) < model.bandCount
                preset -> u(payload, 3) < FosiCodec.PRESET_BANDS
                else -> false
            }
            FosiCodec.CMD_LED_READ, FosiCodec.CMD_LED_COLOUR -> slot == FosiCodec.LED && zeroFrom(payload, 3)
            FosiCodec.CMD_BAND_WRITE -> userSlot && model.eqWrites && u(payload, 3) < model.bandCount &&
                (u(payload, 4) == FosiCodec.TYPE_OFF || u(payload, 4) in model.typeCodes.values) &&
                zeroFrom(payload, 21) && floatsFinite(payload)
            FosiCodec.CMD_SLOT_WRITE -> userSlot && model.eqWrites &&
                int32(payload, 3) in FosiCodec.gainFloor(model)..model.preampMaxDb && zeroFrom(payload, 23)
            FosiCodec.CMD_SELECT -> slot < model.slotsTotal && zeroFrom(payload, 3)
            FosiCodec.CMD_SWITCH_WRITE -> setting(FosiSettings.EQ_SWITCH)
            FosiCodec.CMD_FILTER_WRITE -> setting(FosiSettings.FILTER, FosiCodec.FILTER_COUNT - 1)
            FosiCodec.CMD_LED_WRITE -> model.allowsSetting(FosiSettings.LIGHT) && slot == FosiCodec.LED &&
                u(payload, 3) in 0..1 && zeroFrom(payload, 4)
            FosiCodec.CMD_GAIN_WRITE -> setting(FosiSettings.GAIN)
            FosiCodec.CMD_VOLUME_WRITE -> setting(FosiSettings.VOLUME, FosiCodec.VOLUME_MAX)
            FosiCodec.CMD_UPSAMPLING_WRITE -> setting(FosiSettings.UPSAMPLING)
            FosiCodec.CMD_USB_MODE_WRITE -> setting(FosiSettings.USB_MODE)
            FosiCodec.CMD_GAME_WRITE -> setting(FosiSettings.GAME, 2)
            else -> false
        }
    }

    private fun floatsFinite(p: ByteArray): Boolean = (0 until 4).all { Float.fromBits(int32(p, 5 + 4 * it)).isFinite() }

    fun requireSendable(model: FosiModelSpec, payload: ByteArray) {
        require(isAllowed(model, payload)) {
            val prefix = payload.take(8).joinToString(" ") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            "Not a frame this driver sends to a Fosi Audio DS3: $prefix"
        }
        check(!(u(payload, 1) in mutations && model.writesBlocked)) { FosiModelSpec.READ_ONLY_TEXT }
    }
}
