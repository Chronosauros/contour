package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.device.*

object KtFamilyDriver : FamilyDriver {
    override val id = FamilyId.KTMICRO
    override val transports = setOf(TransportKind.USB_HID)

    override fun bind(record: DeviceRecord) = bind(record, emptySet())

    override fun bind(record: DeviceRecord, enabledFeatures: Set<String>): KtBoundDevice {
        require(record.family == id) { "Expected $id, got ${record.family}" }
        val report = RecordV2Validator.validate(record)
        require(report.isValid) { report.errors.joinToString() }
        return KtBoundDevice(record, type8 = "kt-type8-read" in enabledFeatures)
    }

    override fun classifyFrame(device: BoundDevice, frame: WireFrame) = KtFrameAllowList.classifyFrame(device, frame)

    // KT shares USB IDs. Never initiate a blind probe on an unidentified endpoint.
    override suspend fun probe(link: ReportLink): ProbeResult? = null

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        require(device is KtBoundDevice && link is DeviceLink.UsbHid)
        return KtDeviceSession(device, link.link)
    }
}

typealias KtMicroFamilyDriver = KtFamilyDriver

object KtFrameAllowList {
    fun classifyFrame(device: BoundDevice, frame: WireFrame): FrameClass {
        val p = frame.bytes
        if (device !is KtBoundDevice || frame.transport != TransportKind.USB_HID ||
            frame.reportId != KtCodec.REPORT_ID || p.size != KtCodec.PAYLOAD_BYTES ||
            listOf(1, 2, 3, 5).any { p[it].toInt() != 0 }
        ) return FrameClass.FORBIDDEN
        val reg = p[0].toInt() and 255
        val op = p[4].toInt() and 255
        val eq = device.registers.enableRegister
        val band = device.registers.bands.any { reg == it.gainFrequency || reg == it.qType }
        if (op == KtCodec.READ) {
            // The snapshot needs 0x66 for verification. It is never a mutation target.
            val readable = band || reg == eq || reg == KtCodec.DIGITAL_GAIN_REGISTER ||
                reg == KtCodec.CHANNEL_FLAGS_REGISTER || reg == KtCodec.GLOBAL_GAIN_REGISTER
            return if (readable && p.contentEquals(KtCodec.readRegister(reg).payload)) FrameClass.READ
                else FrameClass.FORBIDDEN
        }
        if (!device.qualified || reg == KtCodec.DIGITAL_GAIN_REGISTER) return FrameClass.FORBIDDEN
        if (op == KtReset.COMMAND && device.resetOffered && reg == 0 && (6..9).all { p[it].toInt() == 0 }) {
            return FrameClass.RESET_FACTORY
        }
        if (KtCodec.isSave(p)) return if (device.saveOnSend) FrameClass.WRITE_PERSISTENT else FrameClass.FORBIDDEN
        if (op != KtCodec.WRITE) return FrameClass.FORBIDDEN
        val value = (6..9).map { p[it].toInt() and 255 }
        val allowed = when {
            band -> true
            reg == eq -> (device.writable("eq-switch") || device.added && device.sendTurnsEqOn && value[0] % 2 == 1) &&
                value[0] in 0..3 &&
                (!device.eqEnableStatusBytes || value.drop(1).all { it == 0 })
            reg == KtCodec.GLOBAL_GAIN_REGISTER -> device.writable("global-gain") &&
                KtCodec.globalGainStep(KtRegisterValue(reg, value)) != null
            else -> false
        }
        return if (allowed) FrameClass.WRITE_PERSISTENT else FrameClass.FORBIDDEN
    }
}
