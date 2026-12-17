package io.github.chronosauros.contour.device

enum class FrameClass { READ, WRITE, TEMP_RAM, SAVE, SETTING, FORBIDDEN, WRITE_PERSISTENT, RESET_FACTORY }

/** HID payload without its ID, USB setup plus OUT data or IN response (null ID), or an RFCOMM packet. */
data class WireFrame(val transport: TransportKind, val reportId: Int?, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is WireFrame &&
        transport == other.transport && reportId == other.reportId && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * (31 * transport.hashCode() + reportId.hashCode()) + bytes.contentHashCode()

    fun toHexString(): String = bytes.toHexString(HexFormat.UpperCase)
}

enum class WireDirection { TX, RX }

data class LogEntry(
    val direction: WireDirection, val transport: TransportKind, val reportId: Int?, val hex: String,
    val op: FrameClass = FrameClass.READ, val mode: WireMode = WireMode.READ_ONLY, val gapMs: Long = 0,
    private val privateBytes: IntRange? = null,
) {
    /** Preserve byte offsets and length. Only the local snapshot can be used to verify a CRC. */
    fun forReport(): LogEntry {
        val range = privateBytes ?: return this
        val bytes = hex.hexToByteArray()
        for (i in range) if (i in bytes.indices) bytes[i] = 0
        return copy(hex = bytes.toHexString(HexFormat.UpperCase), privateBytes = null)
    }
}

/** One bounded log per endpoint. No unit, serial, absolute time or platform handle in the format. */
class WireRingLog(val capacity: Int = 512) {
    init { require(capacity > 0) }

    private val entries = ArrayDeque<LogEntry>()

    internal fun record(direction: WireDirection, frame: WireFrame,
                        op: FrameClass = FrameClass.READ, mode: WireMode = WireMode.READ_ONLY, gapMs: Long = 0,
                        privateBytes: IntRange? = null) {
        if (entries.size == capacity) entries.removeFirst()
        entries.addLast(LogEntry(direction, frame.transport, frame.reportId, frame.toHexString(), op, mode, gapMs, privateBytes))
    }

    fun snapshot(): List<LogEntry> = entries.toList()

    fun replay() = WireReplayFormat.encode(snapshot())

    fun export(): String = buildString {
        appendLine("# contour-log v1")
        for (raw in entries) {
            val entry = raw.forReport()
            // Keep the HID ID on the wire for readers of grouped TX/RX logs.
            val id = entry.reportId?.toUByte()?.toHexString(HexFormat.UpperCase).orEmpty()
            appendLine("${entry.direction} $id${entry.hex} # ${entry.transport}")
        }
    }
}
