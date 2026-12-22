package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.device.*

object FosiFamilyDriver : FamilyDriver {
    override val id = FamilyId.FOSI
    override val transports = setOf(TransportKind.USB_HID)

    override fun bind(record: DeviceRecord): FosiBoundDevice {
        require(record.family == id) { "Expected $id, got ${record.family}" }
        val report = RecordV2Validator.validate(record)
        require(report.isValid) { report.errors.joinToString() }
        return FosiBoundDevice(record)
    }

    override fun privateBytes(frame: WireFrame): IntRange? =
        when (frame.bytes.getOrNull(1)?.toInt()?.and(255)) {
            FosiCodec.CMD_SLOT_INFO, FosiCodec.CMD_SLOT_WRITE -> 7..22
            else -> null
        }

    override fun classifyFrame(device: BoundDevice, frame: WireFrame) =
        FosiFrameAllowList.classifyFrame(device, frame)

    // Shared VID/PID. Never probe an unidentified endpoint.
    override suspend fun probe(link: ReportLink): ProbeResult? = null

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        require(device is FosiBoundDevice && link is DeviceLink.UsbHid)
        return FosiDeviceSession(device, link.link)
    }
}
