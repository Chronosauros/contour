package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.device.*

object MoondropGen1FamilyDriver : FamilyDriver {
    override val id = FamilyId.MOONDROP_GEN1
    override val transports = setOf(TransportKind.USB_HID)

    override fun bind(record: DeviceRecord): Gen1BoundDevice {
        require(record.family == id) { "Expected $id, got ${record.family}" }
        val report = RecordV2Validator.validate(record)
        require(report.isValid) { report.errors.joinToString() }
        return Gen1BoundDevice(record)
    }

    override fun classifyFrame(device: BoundDevice, frame: WireFrame) =
        Gen1FrameAllowList.classifyFrame(device, frame)

    override suspend fun probe(link: ReportLink): ProbeResult? = null

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        require(device is Gen1BoundDevice && link is DeviceLink.UsbHid)
        return Gen1DeviceSession(device, link.link)
    }
}
