package io.github.chronosauros.contour.core.native

/** A frame the whitelist ([GaiaCodec.check]) refuses: nothing was sent. */
class GaiaRefusedException(message: String) : IllegalArgumentException(message)

/** One filter band as the unit holds it, in its own registers: [slotIndex] the USER slot byte (0-2), [band] 0-9, gain in 0.1 dB, frequency in Hz, Q in 0.01, [typeCode] the Bluetooth type byte. */
data class GaiaBand(val slotIndex: Int, val band: Int, val gainTenths: Int, val frequencyHz: Int, val qHundredths: Int, val typeCode: Int)

/** What a reply frame of the RETRO NANO says, for the replies the app asks for. A frame whose command or shape is anything else has no [GaiaReply]: [GaiaCodec.parse] gives null for it. */
sealed interface GaiaReply {
    /** `83 00`: the stock GET_API_VERSION answer, the bytes after the status. */
    data class ApiVersion(val bytes: List<Int>) : GaiaReply
    /** `84 00 00 02 MAJOR MINOR`: the firmware version (`06 07` = v6.7). */
    data class Version(val major: Int, val minor: Int) : GaiaReply
    data class EqSwitch(val on: Boolean) : GaiaReply
    /** The active preset id: 0xA0-0xA2 a USER preset, 0x00-0x0A a factory voicing. */
    data class Preset(val id: Int) : GaiaReply
    data class Band(val band: GaiaBand) : GaiaReply
    data class Preamp(val slotIndex: Int, val tenths: Int) : GaiaReply
    /** `84 13 00 SUB`: a write was taken; the ack carries the subcommand and nothing else (no slot, no band). */
    data class WriteAck(val sub: Int) : GaiaReply
    /** The unit answered a request with a status other than 0; [sub] is the echoed subcommand when the frame has one. */
    data class Rejected(val request: Int, val status: Int, val sub: Int?) : GaiaReply
}

/**
 * The GAIA v1 commands of the SnowSky RETRO NANO that Contour uses, and nothing else: the builders of the requests, the parser of the replies, and [check], the whitelist every outgoing frame passes
 * before it reaches the port. Proven on the unit (firmware 6.3 and 6.7, devices/snowsky-retro-nano.json `bluetooth.notes`):
 *
 *     0x0300 (no data)            stock GET_API_VERSION
 *     0x0400 sub 02               firmware version
 *     0x0403 sub 01 | 02 | 04 | 08  read: EQ switch | band `SS NN` | active preset | preamp `SS`
 *     0x0413 sub 01 | 02 | 04 | 08  write: EQ switch `00|01` | band `SS NN GG GG FF FF QQ QQ TT` | preset `A0..A2` | preamp `SS PP PP`
 *
 * Never sent, and refused by [check]: any 0x02xx command (stock GAIA 0x0202 is a reset), 0x0411, 0x0413 sub 09 and 0B, 0x0418 (names), a preset id outside A0..A2, a slot byte outside 00..02,
 * a band outside 0..9. Pure bytes, no I/O.
 */
object GaiaCodec {
    const val GET_API_VERSION = 0x0300
    const val VERSION = 0x0400
    const val READ = 0x0403
    const val WRITE = 0x0413
    const val SUB_VERSION = 0x02
    const val SUB_EQ_SWITCH = 0x01
    const val SUB_BAND = 0x02
    const val SUB_PRESET = 0x04
    const val SUB_PREAMP = 0x08
    /** Bands per USER slot. */
    const val BANDS = 10
    /** USER slots: slot bytes 0-2. */
    const val SLOTS = 3
    const val PRESET_USER1 = 0xA0
    /** The factory voicings answer 0x00..0x0A (Jazz = 0x00). */
    const val PRESET_STOCK_MAX = 0x0A

    // ---- requests -------------------------------------------------------------------------------------------------------------------------

    fun apiVersionRequest() = GaiaFrame(GET_API_VERSION)
    fun versionRequest() = GaiaFrame(VERSION, byteArrayOf(SUB_VERSION.toByte()))
    fun readEqSwitch() = read(SUB_EQ_SWITCH)
    fun readPreset() = read(SUB_PRESET)
    fun readBand(slotIndex: Int, band: Int) = read(SUB_BAND, slotIndex, band)
    fun readPreamp(slotIndex: Int) = read(SUB_PREAMP, slotIndex)
    fun writeEqSwitch(on: Boolean) = write(SUB_EQ_SWITCH, if (on) 1 else 0)
    fun writePreset(id: Int) = write(SUB_PRESET, id)
    fun writeBand(b: GaiaBand): GaiaFrame {
        require(b.gainTenths in Short.MIN_VALUE..Short.MAX_VALUE) { "Gain register out of range: ${b.gainTenths}" }
        require(b.frequencyHz in 0..0xFFFF && b.qHundredths in 0..0xFFFF) { "Frequency or Q register out of range" }
        return write(SUB_BAND, b.slotIndex, b.band, b.gainTenths ushr 8, b.gainTenths, b.frequencyHz ushr 8, b.frequencyHz, b.qHundredths ushr 8, b.qHundredths, b.typeCode)
    }
    fun writePreamp(slotIndex: Int, tenths: Int): GaiaFrame {
        require(tenths in Short.MIN_VALUE..Short.MAX_VALUE) { "Preamp register out of range: $tenths" }
        return write(SUB_PREAMP, slotIndex, tenths ushr 8, tenths)
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun read(vararg data: Int) = GaiaFrame(READ, bytes(*data))
    private fun write(vararg data: Int) = GaiaFrame(WRITE, bytes(*data))

    // ---- whitelist ------------------------------------------------------------------------------------------------------------------------

    /**
     * Throws [GaiaRefusedException] unless [frame] is exactly one of the requests above: the vendor, the command, the subcommand, the length of the data and every slot, band and preset byte are checked.
     * [FiioGaiaSession] runs it on every frame right before the port sees it, so no caller (and no bug in a builder) can put another command on the wire. A frame the unit would answer for a type byte
     * it does not know is the session's concern (the record's type map), not this check's.
     */
    fun check(frame: GaiaFrame) {
        fun refuse(why: String): Nothing = throw GaiaRefusedException("GAIA frame refused (${frame.hex()}): $why")
        if (frame.vendor != GaiaFrame.VENDOR_QUALCOMM) refuse("vendor ${"0x%04X".format(frame.vendor)}")
        val d = frame.data
        when (frame.command) {
            GET_API_VERSION -> if (d.isNotEmpty()) refuse("GET_API_VERSION carries no data")
            VERSION -> if (d.size != 1 || frame.u(0) != SUB_VERSION) refuse("only subcommand 02 of 0x0400")
            READ, WRITE -> {
                if (d.isEmpty()) refuse("no subcommand")
                val write = frame.command == WRITE
                val sub = frame.u(0)
                fun len(n: Int) { if (d.size != n) refuse("subcommand ${"%02X".format(sub)} takes $n data bytes, not ${d.size}") }
                fun slot(i: Int) { if (frame.u(i) !in 0 until SLOTS) refuse("slot byte ${frame.u(i)} outside 0..${SLOTS - 1}") }
                when (sub) {
                    SUB_EQ_SWITCH -> if (write) { len(2); if (frame.u(1) !in 0..1) refuse("EQ switch value ${frame.u(1)}") } else len(1)
                    SUB_BAND -> if (write) {
                        len(10); slot(1)
                        if (frame.u(2) !in 0 until BANDS) refuse("band ${frame.u(2)} outside 0..${BANDS - 1}")
                    } else {
                        len(3); slot(1)
                        if (frame.u(2) !in 0 until BANDS) refuse("band ${frame.u(2)} outside 0..${BANDS - 1}")
                    }
                    SUB_PRESET -> if (write) { len(2); if (frame.u(1) !in PRESET_USER1 until PRESET_USER1 + SLOTS) refuse("preset ${"%02X".format(frame.u(1))} is not USER1-3 (A0..A2)") } else len(1)
                    SUB_PREAMP -> if (write) { len(4); slot(1) } else { len(2); slot(1) }
                    else -> refuse("subcommand ${"%02X".format(sub)} of ${"0x%04X".format(frame.command)} is not on the list")
                }
            }
            else -> refuse("command ${"0x%04X".format(frame.command)} is not on the list")
        }
    }

    // ---- replies --------------------------------------------------------------------------------------------------------------------------

    /**
     * The meaning of a reply frame, or null when it is not one of the replies listed on [GaiaReply] in the shape the unit answers them: another command, a request, or a length that is not the reply's
     * (the unit also sends band frames without the type byte and preamp frames without the slot byte on its own when its state changes; those are not replies and give null).
     */
    fun parse(frame: GaiaFrame): GaiaReply? {
        if (frame.vendor != GaiaFrame.VENDOR_QUALCOMM || (frame.command and GaiaFrame.REPLY_BIT) == 0) return null
        val request = frame.command and GaiaFrame.REPLY_BIT.inv()
        if (request !in setOf(GET_API_VERSION, VERSION, READ, WRITE)) return null
        val d = frame.data
        if (d.isEmpty()) return null
        if (frame.u(0) != 0) return GaiaReply.Rejected(request, frame.u(0), if (d.size > 1) frame.u(1) else null)
        return when (request) {
            GET_API_VERSION -> GaiaReply.ApiVersion(d.drop(1).map { it.toInt() and 255 })
            VERSION -> if (d.size == 4 && frame.u(1) == SUB_VERSION) GaiaReply.Version(frame.u(2), frame.u(3)) else null
            WRITE -> if (d.size == 2) GaiaReply.WriteAck(frame.u(1)) else null
            else -> if (d.size < 2) null else when (frame.u(1)) {
                SUB_EQ_SWITCH -> if (d.size == 3 && frame.u(2) in 0..1) GaiaReply.EqSwitch(frame.u(2) == 1) else null
                SUB_PRESET -> if (d.size == 3) GaiaReply.Preset(frame.u(2)) else null
                SUB_BAND -> if (d.size == 11) GaiaReply.Band(GaiaBand(frame.u(2), frame.u(3), (frame.u(4) shl 8 or frame.u(5)).toShort().toInt(), frame.u(6) shl 8 or frame.u(7), frame.u(8) shl 8 or frame.u(9), frame.u(10))) else null
                SUB_PREAMP -> if (d.size == 5) GaiaReply.Preamp(frame.u(2), (frame.u(3) shl 8 or frame.u(4)).toShort().toInt()) else null
                else -> null
            }
        }
    }
}
