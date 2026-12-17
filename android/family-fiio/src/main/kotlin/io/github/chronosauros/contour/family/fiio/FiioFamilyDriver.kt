package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.device.*

object FiioFamilyDriver : FamilyDriver {
    override val id = FamilyId.FIIO
    override val transports = setOf(TransportKind.USB_HID, TransportKind.BT_RFCOMM)
    override fun bind(record: DeviceRecord) = bindFiio(record)

    override fun privateBytes(frame: WireFrame): IntRange? =
        if (frame.transport == TransportKind.USB_HID && frame.bytes.getOrNull(4)?.toInt() == FiioCodec.NAME &&
            (frame.bytes.getOrNull(5)?.toInt() ?: 0) > 1)
            7..15 else null

    override fun classifyFrame(device: BoundDevice, frame: WireFrame): FrameClass {
        if (device !is FiioBoundDevice) return FrameClass.FORBIDDEN
        return when (frame.transport) {
            TransportKind.USB_HID -> classifyUsb(device, frame)
            TransportKind.BT_RFCOMM -> classifyGaia(device, frame)
            else -> FrameClass.FORBIDDEN
        }
    }

    override suspend fun probe(link: ReportLink): ProbeResult? = null

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        require(device is FiioBoundDevice)
        return when (link) {
            is DeviceLink.UsbHid -> FiioUsbDeviceSession(device, link.link)
            is DeviceLink.BtRfcomm -> {
                require(device.bt != null && device.config.bluetooth != null)
                FiioGaiaDeviceSession(device, link.link)
            }
            is DeviceLink.BleGatt -> throw UnsupportedOperationException("No FiiO GATT transport")
        }
    }
}
