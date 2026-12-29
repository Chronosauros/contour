package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.device.*

/**
 * The `fosi` family holds two models that share only the report envelope: the DS3 and the C1, each with its own bound device,
 * frames and session. Every call here picks by the record or the bound device.
 */
object FosiFamilyDriver : FamilyDriver {
    override val id = FamilyId.FOSI
    override val transports = setOf(TransportKind.USB_HID)

    /** The DS3. It refuses the C1: the catalogue and the sessions bind through the overload below. */
    override fun bind(record: DeviceRecord): FosiBoundDevice {
        validate(record)
        return FosiBoundDevice(record)
    }

    override fun bind(record: DeviceRecord, enabledFeatures: Set<String>): BoundDevice {
        if (record.id != C1BoundDevice.RECORD_ID) return bind(record)
        validate(record)
        return C1BoundDevice(record)
    }

    private fun validate(record: DeviceRecord) {
        require(record.family == id) { "Expected $id, got ${record.family}" }
        val report = RecordV2Validator.validate(record)
        require(report.isValid) { report.errors.joinToString() }
    }

    /** DS3 slot names (`8B`, `8C`), C1 mode names (`BB`, `BC`) and the C1 mode tag and description (`C8`, `C9`): no number means both. */
    override fun privateBytes(frame: WireFrame): IntRange? =
        when (frame.bytes.getOrNull(1)?.toInt()?.and(255)) {
            FosiCodec.CMD_SLOT_INFO, FosiCodec.CMD_SLOT_WRITE -> 7..22
            C1Codec.CMD_NAME_READ, C1Codec.CMD_NAME_WRITE -> 3..18
            C1Codec.CMD_MODE_CONFIG, C1Codec.CMD_MODE_SAVE -> 9 until C1Codec.CONFIG_END
            else -> null
        }

    override fun classifyFrame(device: BoundDevice, frame: WireFrame) =
        if (device is C1BoundDevice) C1FrameAllowList.classifyFrame(device, frame)
        else FosiFrameAllowList.classifyFrame(device, frame)

    // Shared VID/PID. Never probe an unidentified endpoint.
    override suspend fun probe(link: ReportLink): ProbeResult? = null

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        require(link is DeviceLink.UsbHid)
        if (device is C1BoundDevice) return C1DeviceSession(device, link.link)
        require(device is FosiBoundDevice)
        return FosiDeviceSession(device, link.link)
    }
}
