package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.device.WriteRefusalCode.*

enum class WireMode { READ_ONLY, PERSISTENT, TEMP_RAM, BACKUP }

/** Shared by all calls on one serialized endpoint, including reads between two writes. */
internal class FrameGate(
    private val driver: FamilyDriver,
    private val device: BoundDevice,
    private val log: WireRingLog,
) {
    private var mode = WireMode.READ_ONLY
    private val pacer = WriteGuardPacer(device.record.timing.minWriteGapMs)
    private var op = FrameClass.READ
    private var setting = false
    private var reset = false

    suspend fun <T> during(operation: WireMode, forSetting: Boolean = false, forReset: Boolean = false, block: suspend () -> T): T {
        check(mode == WireMode.READ_ONLY) { "Nested write operation" }
        mode = operation
        setting = forSetting
        reset = forReset
        try {
            return block()
        } finally {
            mode = WireMode.READ_ONLY
            setting = false
            reset = false
        }
    }

    suspend fun pause(ms: Int, wait: suspend (Int) -> Unit) = pacer.pause(ms, wait)

    private fun record(direction: WireDirection, frame: WireFrame) {
        log.record(direction, frame, op, mode, pacer.takeGap(), driver.privateBytes(frame))
    }

    suspend fun tx(frame: WireFrame, wait: suspend (Int) -> Unit) {
        val type = driver.classifyFrame(device, frame)
        if (type == FrameClass.FORBIDDEN) throw WriteRefusedException(FRAME_FORBIDDEN, "Unknown or forbidden frame")
        if (type != FrameClass.READ) {
            when (mode) {
                WireMode.READ_ONLY -> throw WriteRefusedException(READ_ONLY_TRANSPORT, "No active write")
                WireMode.BACKUP -> if (type != FrameClass.WRITE_PERSISTENT ||
                    (device as? BackupSlotSelector)?.isUserSelection(frame) != true
                ) throw WriteRefusedException(READ_ONLY_TRANSPORT, "Backup permits only USER selection")
                WireMode.TEMP_RAM -> if (type != FrameClass.TEMP_RAM) {
                    throw WriteRefusedException(PERSISTENT_FRAME_IN_TEMP_RAM, "Blocked $type in temporary RAM mode")
                }
                WireMode.PERSISTENT -> {
                    if (frame.transport == TransportKind.USB_HID && frame.reportId == null && !setting)
                        throw WriteRefusedException(SETTING_NOT_WRITABLE, "Control OUT requires a setting action")
                    if (type == FrameClass.RESET_FACTORY && !reset)
                        throw WriteRefusedException(FRAME_FORBIDDEN, "Factory reset requires confirmation")
                }
            }
            pacer.beforeWrite(wait)
        }
        op = type
        record(WireDirection.TX, frame)
    }

    fun rx(frame: WireFrame) = record(WireDirection.RX, frame)
}

internal class GuardedReportLink(private val raw: ReportLink, private val gate: FrameGate) : ReportLink {
    override val capabilities get() = raw.capabilities

    private fun report(id: Int, bytes: ByteArray): WireFrame {
        require(id in 0..255)
        return WireFrame(TransportKind.USB_HID, id, bytes)
    }

    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        val bytes = payload.copyOf()
        gate.tx(report(reportId, bytes), raw::pause)
        raw.send(reportId, kind, bytes)
    }

    override suspend fun request(
        reportId: Int,
        payload: ByteArray,
        timeoutMs: Int,
        matches: (ByteArray) -> Boolean,
    ): ByteArray {
        val bytes = payload.copyOf()
        gate.tx(report(reportId, bytes), raw::pause)
        return raw.request(reportId, bytes, timeoutMs) { candidate ->
            gate.rx(report(reportId, candidate))
            matches(candidate)
        }
    }

    override suspend fun getReport(reportId: Int, kind: ReportKind): ByteArray? {
        require(reportId in 0..255)
        return raw.getReport(reportId, kind)?.also { gate.rx(report(reportId, it)) }
    }

    override suspend fun classRequest(req: ClassRequest): Int {
        if (!capabilities.supportsUacClassRequest) return CLASS_REQUEST_UNSUPPORTED
        // A suspension (including pacing) must not change the bytes approved for OUT.
        val transfer = req.copy(data = req.data.copyOf())
        gate.tx(transfer.frame(), raw::pause)
        val count = raw.classRequest(transfer)
        require(count <= req.length)
        if (req.input && count >= 0) {
            transfer.data.copyInto(req.data, endIndex = count)
            gate.rx(WireFrame(TransportKind.USB_HID, null, transfer.data.copyOf(count)))
        }
        return count
    }

    override suspend fun pause(ms: Int) = gate.pause(ms, raw::pause)
}

internal class GuardedPacketLink(private val raw: PacketLink, private val gate: FrameGate) : PacketLink {
    override val maxPacket get() = raw.maxPacket
    override fun note(message: String) = raw.note(message)

    override suspend fun write(bytes: ByteArray) {
        val payload = bytes.copyOf()
        gate.tx(WireFrame(TransportKind.BT_RFCOMM, null, payload), raw::pause)
        raw.write(payload)
    }

    override suspend fun read(timeoutMs: Int): ByteArray? =
        raw.read(timeoutMs)?.also { gate.rx(WireFrame(TransportKind.BT_RFCOMM, null, it)) }

    override suspend fun pause(ms: Int) = gate.pause(ms, raw::pause)
}
