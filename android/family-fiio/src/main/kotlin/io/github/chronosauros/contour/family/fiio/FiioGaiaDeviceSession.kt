package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*

internal class FiioGaiaDeviceSession(device: FiioBoundDevice, link: PacketLink) : FiioDeviceSession(
    device, device.config.forBluetooth().copy(stockSlots = (0..GaiaCodec.PRESET_STOCK_MAX).toSet()),
    device.bluetoothUnit, requireNotNull(device.bt).readOnly,
), SlotReader {
    private val wire = FiioGaiaSuspendSession(config, link)
    override val mutations get() = wire.mutations
    override val reset: ResetDriver? = null
    override suspend fun readDevice(beforeSetting: FiioSnapshot?) = state(wire.read())
    override suspend fun send(profile: Profile, slot: Int) = wire.write(profile, true, slot)

    override val backgroundSlots get() = config.userSlots
    override val switchesSlot get() = false

    /** A band query names its bank, so the unit stays on the one it plays. */
    @GuardedWrite
    override suspend fun visitSlots(slots: List<Int>, stop: () -> Boolean, onRead: (DacState) -> Unit): DacState {
        val playing = requireNotNull(latest)
        for (slot in slots) {
            if (stop()) break
            try { onRead(describe(wire.readSlot(slot, stop))) }
            catch (_: VisitStopped) { break }
            catch (_: GaiaProtocolFailure) { continue }
        }
        return playing
    }

    @GuardedWrite
    override suspend fun returnToSlot(slot: Int): DacState = error("A Bluetooth read never leaves the bank that plays")

    @GuardedWrite
    override suspend fun selectSlot(slot: SlotRef): DacState {
        require(!readOnly && latest != null && slot.kind == SlotKind.USER && slot.index in config.userSlots)
        invalidate()
        val reported = wire.selectSlot(slot.index)
        if (reported != slot.index) throw SlotMismatchException(reported, slot.index, "GAIA preset or EQ switch differs")
        val read = readDevice()
        val actual = read.activeSlot?.index
        if (actual != null && actual != slot.index) throw SlotMismatchException(actual, slot.index)
        require(read.activeSlot == slot)
        return selected(read)
    }

    @GuardedWrite
    override suspend fun writeSetting(id: String, value: Int): AppliedWrite =
        throw WriteRefusedException(WriteRefusalCode.SETTING_NOT_WRITABLE, "No GAIA settings")
}

fun FiioConfig.forBluetooth(): FiioConfig {
    val bt = requireNotNull(bluetooth)
    return copy(typeCodes = typeCodes.filterKeys { it in bt.types }, preampWholeDb = false)
}
