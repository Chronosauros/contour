package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.native.SettingRead
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*

internal fun classifyGaia(device: FiioBoundDevice, frame: WireFrame): FrameClass {
    val route = device.bt ?: return FORBIDDEN
    val b = frame.bytes
    fun u(i: Int) = b[i].toInt() and 255
    if (frame.reportId != null || device.config.bluetooth == null || b.size < 8 ||
        u(0) != 255 || u(1) != 1 || u(2) != 0 || b.size != 8 + u(3) ||
        u(4) != 0 || u(5) != 10) return FORBIDDEN
    val packet = GaiaFrame(u(6) * 256 + u(7), b.copyOfRange(8, b.size))
    try {
        GaiaCodec.check(packet)
    } catch (_: GaiaRefusedException) {
        return FORBIDDEN
    }
    return when {
        packet.command != GaiaCodec.WRITE -> READ
        route.readOnly -> FORBIDDEN
        else -> WRITE_PERSISTENT
    }
}

internal fun classifyUsb(device: FiioBoundDevice, frame: WireFrame): FrameClass {
    val c = device.config
    val b = frame.bytes.map { it.toInt() and 255 }
    if (frame.reportId != c.reportId || b.size < 8 || b[2] != 0 || b.last() != 0xee || b.size != 8 + b[5])
        return FORBIDDEN
    val read = b[0] == 0xbb && b[1] == 0x0b
    if (!read && (b[0] != 0xaa || b[1] != 0x0a || device.readOnly)) return FORBIDDEN
    val cmd = b[4]
    val data = b.subList(6, b.size - 2)
    val crc = b[b.size - 2]
    val plain = !c.checksumFrames && b[3] == 0 && crc == 0
    if (!plain && crc != crc8Maxim(b.dropLast(2))) return FORBIDDEN
    val nameIndex = c.userSlotNames && data.isNotEmpty() &&
        (if (c.nameBySlotId) data.first() in c.userSlots else data.first() in c.userSlots.indices)
    if (read) {
        val valid = when (cmd) {
            FiioCodec.BAND -> data.size == 1 && data.first() < c.maxFilters
            FiioCodec.COUNT, FiioCodec.SLOT, FiioCodec.PREAMP -> data.isEmpty()
            FiioCodec.NAME -> nameIndex && data.size == 1
            FiioCodec.EQ_SWITCH -> c.eqSwitch && data.isEmpty()
            // beyond the probe's GETs, a model reads the commands of its own settings rows (the Air Link's codec modes 0x45 and 0x46)
            else -> data.isEmpty() && cmd !in DacWrite.NEVER_SEND &&
                (cmd in setOf(9, 11) || cmd in FiioProbe.FIIO_COMMANDS && c.probeGapMs != null ||
                    c.settings.any { (it.read as? SettingRead.FiioGet)?.command == cmd })
        }
        return if (valid) READ else FORBIDDEN
    }
    if (cmd == FiioReset.COMMAND) {
        return if (FiioReset.inApp(c) && data == FiioReset.DATA && crc == crc8Maxim(b.dropLast(2)))
            RESET_FACTORY else FORBIDDEN
    }
    fun word(i: Int) = data[i] * 256 + data[i + 1]
    val valid = when (cmd) {
        FiioCodec.BAND -> data.size == 8 && c.writeTypes?.none { c.typeCodes[it] == data[7] } != true && try {
            FiioRegistersCodec(c).validateRegisters(FiioRegisters(data[0], word(3), word(1).toShort().toInt(), word(5), data[7]))
            true
        } catch (_: IllegalArgumentException) { false }
        FiioCodec.SLOT -> data.size == 1 && (data[0] in c.userSlots || data[0] == c.bypassSlot)
        FiioCodec.PREAMP -> data.size == 2 && word(0).toShort().toInt().let {
            it / 10.0 in c.registerPreampMinDb..c.registerPreampMaxDb && (!c.preampWholeDb || it % 10 == 0) || c.mutedSend && it == FiioCodec.MUTE_TENTHS
        }
        FiioCodec.COUNT -> data.size == 1 && data[0] == c.maxFilters
        FiioCodec.EQ_SWITCH -> c.eqSwitch && data == listOf(1)
        0x19 -> data.size == 1 && data.first() in c.userSlots
        FiioCodec.NAME -> nameIndex && data.size == 1 + c.nameLength && data[1] != 0 &&
            data.drop(1).takeWhile { it != 0 }.all { it in 65..90 || it in 48..57 } &&
            data.drop(1).dropWhile { it != 0 }.all { it == 0 }
        else -> cmd !in DacWrite.NEVER_SEND && crc == crc8Maxim(b.dropLast(2)) &&
            device.settingAllowed(cmd, data)
    }
    return if (valid) WRITE_PERSISTENT else FORBIDDEN
}

internal fun FiioBoundDevice.settingAllowed(cmd: Int, data: List<Int>): Boolean {
    if (readOnly || data.isEmpty()) return false
    val row = config.settings.singleOrNull { it.writeCommand == cmd } ?: return false
    if (!row.writeVerified || (cmd == 0x20 && (record.id != "fiio-ka15" ||
            !row.reconnectsAfterWrite || usb.altIds.isEmpty()))) return false
    val value = if (row.kind == SettingKind.BALANCE && data.size == 2) {
        if (row.rightChannelFirst) data[1] - data[0] else data[0] - data[1]
    } else data[0] - row.wireBase
    return try {
        DacWrite.check(config, row, value) == cmd && DacWrite.payload(row, value) == data
    } catch (_: IllegalArgumentException) { false }
}
