package io.github.chronosauros.contour.core.native

/**
 * One Qualcomm GAIA v1 frame as the SnowSky RETRO NANO speaks it over RFCOMM:
 *
 *     FF 01 00 LEN 00 0A CMD_HI CMD_LO DATA...      (LEN = number of DATA bytes, vendor 0x000A)
 *
 * [command] is the 16-bit command; a reply has bit 0x8000 set, and its first data byte is the status (00 = OK). Nothing here knows what a command means: [GaiaCodec] builds and reads the
 * ones the app uses and [FiioGaiaSession] sends only those. Pure bytes, no I/O.
 */
class GaiaFrame(val command: Int, val data: ByteArray = ByteArray(0), val vendor: Int = VENDOR_QUALCOMM) {
    init {
        require(command in 0..0xFFFF) { "GAIA command out of range: $command" }
        require(vendor in 0..0xFFFF) { "GAIA vendor out of range: $vendor" }
        require(data.size <= MAX_DATA) { "GAIA data of ${data.size} bytes does not fit the one-byte length" }
    }

    /** The frame on the wire (flags 00: no checksum). */
    fun encode(): ByteArray = byteArrayOf(START, VERSION, 0, data.size.toByte(), (vendor ushr 8).toByte(), vendor.toByte(), (command ushr 8).toByte(), command.toByte()) + data

    /** Space-separated lower-case hex of [encode], the form the logs use. */
    fun hex(): String = encode().joinToString(" ") { "%02x".format(it.toInt() and 255) }

    /** The data byte at [i] as 0..255. */
    fun u(i: Int): Int = data[i].toInt() and 255

    override fun equals(other: Any?): Boolean = other is GaiaFrame && command == other.command && vendor == other.vendor && data.contentEquals(other.data)
    override fun hashCode(): Int = 31 * (31 * command + vendor) + data.contentHashCode()
    override fun toString(): String = "GaiaFrame(${hex()})"

    companion object {
        const val START: Byte = 0xFF.toByte()
        const val VERSION: Byte = 1
        /** Qualcomm's GAIA vendor id, the one every frame of the RETRO NANO carries. */
        const val VENDOR_QUALCOMM = 0x000A
        const val MAX_DATA = 255
        /** The bit a reply sets in the command of its request. */
        const val REPLY_BIT = 0x8000
        /** Bytes before the data: start, version, flags, length, vendor (2), command (2). */
        const val HEADER = 8
    }
}

/**
 * Incremental GAIA v1 parser over a byte stream. RFCOMM does not keep message boundaries: [feed] takes whatever a read returned (half a frame, one frame, several frames and the start of the next)
 * and returns the frames that are complete. Bytes before a `FF 01` start are garbage and are dropped (counted in [discarded]); so is a start whose flags or vendor are not those of a frame of this
 * device, which is how the parser finds the next real frame after noise. The tail of an incomplete frame stays buffered for the next [feed]. One instance per connection; not thread safe.
 *
 * Flags: 00 (no checksum) is all the unit sends. Flag bit 0 (a checksum byte after the data) is skipped over, not verified; any other flag value is not a frame of this device and is resynchronised past.
 * [vendor] null accepts any vendor id (a generic GAIA v1 parser).
 */
class GaiaFramer(private val vendor: Int? = GaiaFrame.VENDOR_QUALCOMM) {
    private var buffer = ByteArray(0)

    /** Bytes dropped so far as garbage (before a start, or a false start). */
    var discarded: Int = 0
        private set

    /** Bytes of a frame still waiting for the rest of it. */
    val pending: Int get() = buffer.size

    fun feed(chunk: ByteArray): List<GaiaFrame> {
        if (chunk.isNotEmpty()) buffer += chunk
        val frames = ArrayList<GaiaFrame>()
        var at = 0
        while (true) {
            // drop everything up to the next 0xFF
            while (at < buffer.size && buffer[at] != GaiaFrame.START) { at++; discarded++ }
            if (buffer.size - at < 4) break // the length byte is not here yet
            val flags = buffer[at + 2].toInt() and 255
            // not the start of a frame of this device: the 0xFF was noise, look at the next byte
            if (buffer[at + 1] != GaiaFrame.VERSION || flags > 1) { at++; discarded++; continue }
            val total = GaiaFrame.HEADER + (buffer[at + 3].toInt() and 255) + flags
            if (buffer.size - at >= 6) {
                val v = ((buffer[at + 4].toInt() and 255) shl 8) or (buffer[at + 5].toInt() and 255)
                if (vendor != null && v != vendor) { at++; discarded++; continue }
            }
            if (buffer.size - at < total) break // the rest of the frame is still on its way
            val len = buffer[at + 3].toInt() and 255
            val v = ((buffer[at + 4].toInt() and 255) shl 8) or (buffer[at + 5].toInt() and 255)
            val command = ((buffer[at + 6].toInt() and 255) shl 8) or (buffer[at + 7].toInt() and 255)
            frames += GaiaFrame(command, buffer.copyOfRange(at + GaiaFrame.HEADER, at + GaiaFrame.HEADER + len), v)
            at += total
        }
        buffer = buffer.copyOfRange(at, buffer.size)
        return frames
    }
}
