package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.device.*

object WalkPlayFamilyDriver : FamilyDriver {
    override val id = FamilyId.WALKPLAY
    override val transports = setOf(TransportKind.USB_HID)

    override fun bind(record: DeviceRecord) = bindWalkPlay(record)

    override fun bind(record: DeviceRecord, enabledFeatures: Set<String>) =
        bindWalkPlay(record, octaveShelves = "octave-shelf" in enabledFeatures)

    override fun classifyFrame(device: BoundDevice, frame: WireFrame) =
        if (device is WalkPlayBoundDevice) WalkPlayFrameAllowList.classify(device.model, frame)
        else FrameClass.FORBIDDEN

    // A report ID alone does not distinguish WalkPlay from other 0x4B protocols.
    override suspend fun probe(link: ReportLink): ProbeResult? = null

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        require(device is WalkPlayBoundDevice && link is DeviceLink.UsbHid)
        return WalkPlayDeviceSession(device, link.link)
    }
}
