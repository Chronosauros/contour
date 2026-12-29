package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.device.*

object WalkPlayFamilyDriver : FamilyDriver {
    override val id = FamilyId.WALKPLAY
    override val transports = setOf(TransportKind.USB_HID)

    override fun bind(record: DeviceRecord) = bindWalkPlay(record)

    // The Cayin RU3 has its own codec, allow-list and session ([CayinRu3]); it never reaches the WalkPlay ones.
    override fun bind(record: DeviceRecord, enabledFeatures: Set<String>): BoundDevice =
        if (record.variant == CayinRu3.VARIANT) CayinRu3BoundDevice(record)
        else bindWalkPlay(record, octaveShelves = "octave-shelf" in enabledFeatures)

    override fun classifyFrame(device: BoundDevice, frame: WireFrame) = when (device) {
        is WalkPlayBoundDevice -> WalkPlayFrameAllowList.classify(device.model, frame)
        is CayinRu3BoundDevice -> CayinRu3.classify(device, frame)
        else -> FrameClass.FORBIDDEN
    }

    // A report ID alone does not distinguish WalkPlay from other 0x4B protocols.
    override suspend fun probe(link: ReportLink): ProbeResult? = null

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        require(link is DeviceLink.UsbHid)
        if (device is CayinRu3BoundDevice) return CayinRu3Session(device, link.link)
        require(device is WalkPlayBoundDevice)
        return WalkPlayDeviceSession(device, link.link)
    }
}
