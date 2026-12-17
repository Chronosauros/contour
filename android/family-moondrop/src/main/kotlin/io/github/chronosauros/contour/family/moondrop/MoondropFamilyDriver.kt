package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.device.*

object MoondropFamilyDriver : FamilyDriver {
    override val id = FamilyId.MOONDROP
    override val transports = setOf(TransportKind.USB_HID)

    override fun bind(record: DeviceRecord): MoondropBoundDevice {
        require(record.family == id)
        return MoondropBoundDevice(record)
    }

    override fun classifyFrame(device: BoundDevice, frame: WireFrame) =
        if (device is MoondropBoundDevice) MoondropFrameAllowList.classify(device, frame) else FrameClass.FORBIDDEN

    // There is no common, documented probe for unknown devices on report 0x4B.
    override suspend fun probe(link: ReportLink): ProbeResult? = null

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        require(device is MoondropBoundDevice && link is DeviceLink.UsbHid)
        return MoondropDeviceSession(device, link.link)
    }
}
