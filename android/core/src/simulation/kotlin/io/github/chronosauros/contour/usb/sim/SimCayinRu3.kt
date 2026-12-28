package io.github.chronosauros.contour.usb.sim

import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.ProbePort
import java.io.IOException
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * SIMULATED Cayin RU3, written from the protocol notes of issue #114. Nothing was recorded from a unit.
 * Two states: the RAM bank and the flash. A band write changes the RAM, SAVE copies it to the flash, [boot] loads the flash.
 * A write is not acknowledged. A read reply echoes byte 2 of its request.
 * ASSUMPTION, nobody has shown it: a read returns the staged RAM bank before the save, and before the apply too.
 * Any frame outside the list of the driver is a failure: it is kept in [refused] and thrown.
 */
class SimCayinRu3(var mode: Int = 9, private val firmware: String = "V1.0.3") : NativePort, ProbePort {
    var ram: Array<ByteArray> = Array(10) { factory(it) }
        private set
    var flash: Array<ByteArray> = copy(ram)
        private set
    /** Every frame that is not a read, as hex without the zero padding. */
    val writes = mutableListOf<String>()
    /** Every frame, reads too. */
    val sent = mutableListOf<String>()
    val refused = mutableListOf<String>()
    /** The read requests whose reply is lost, counted from 1. */
    var lose = emptySet<Int>()
    /** The band write, counted from 1, that the unit does not store. */
    var drop: Int? = null
    var saves = 0
        private set
    var reads = 0
        private set
    private var bandWrites = 0

    /** A band as another tool left it, in RAM and flash. [body] is the 33 bytes from byte 3 of its frame. */
    fun hold(band: Int, body: ByteArray) {
        ram[band] = body.copyOf()
        flash[band] = body.copyOf()
    }

    fun boot() { ram = copy(flash) }

    private fun handle(p: ByteArray): ByteArray? {
        fun hex(n: Int) = p.copyOf(n).joinToString(" ") { "%02X".format(it.toInt() and 255) }
        fun zerosFrom(at: Int) = (at until p.size).all { p[it].toInt() == 0 }
        fun starts(vararg bytes: Int) = p.size == 63 && bytes.indices.all { (p[it].toInt() and 255) == bytes[it] } && zerosFrom(bytes.size)
        val band = if (p.size > 4) p[4].toInt() and 255 else -1
        val bandRead = band in 0..9 && starts(0x80, 0x09, 0x21, 0x09, band)
        val version = starts(0x80, 0x0C, 0x00)
        val modeRead = starts(0x80, 0x1A, 0x00)
        if (bandRead || version || modeRead) {
            sent += hex(if (bandRead) 6 else 3)
            if (++reads in lose) return null
            val reply = ByteArray(63)
            p.copyInto(reply, 0, 0, 3)
            when {
                version -> firmware.encodeToByteArray().copyInto(reply, 3)
                modeRead -> reply[3] = mode.toByte()
                else -> ram[band].copyInto(reply, 3)
            }
            return reply
        }
        val bandWrite = p.size == 63 && band in 0..9 && (0..3).all { (p[it].toInt() and 255) == intArrayOf(0x01, 0x09, 0x21, 0x09)[it] } &&
            zerosFrom(36)
        val length = when {
            bandWrite -> 36
            starts(0x01, 0x0A, 0x04, 0x09, 0x00, 0x00, 0x00) || starts(0x01, 0x0A, 0x04, 0x09, 0x00, 0xFF, 0xFF) -> 7
            starts(0x01, 0x01, 0x00) -> 3
            else -> {
                refused += hex(p.size)
                throw IllegalStateException("SimCayinRu3: a frame outside the list: ${hex(p.size)}")
            }
        }
        sent += hex(length)
        writes += hex(length)
        if (bandWrite && ++bandWrites != drop) ram[band] = p.copyOfRange(3, 36)
        if (length == 3) {
            flash = copy(ram)
            saves++
        }
        return null
    }

    override val deviceKey = "simulated:cayin-ru3"
    override fun guard() {}
    override fun pause(ms: Long) {}
    override fun payloadSize(id: Int, kind: NativeHidReports.Kind) = 63
    override fun send(wire: ByteArray) { handle(wire.copyOfRange(1, wire.size)) }
    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) { handle(payload) }
    override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean) =
        handle(wire.copyOfRange(1, wire.size))?.takeIf(match)
    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean) =
        handle(payload)?.takeIf(matches) ?: throw IOException("no reply")

    companion object {
        /**
         * The shape of issue #114: one collection on page 000C, reports 1 and 0x4B with 63 bytes each way on page FF01, and input report 3
         * on page 000C. Nobody has the raw descriptor, so this is not its bytes.
         */
        val DESCRIPTOR = ("050c0901a101" +
            "85010601ff150026ff007508953f0901810209029102" +
            "8503050c09018102" +
            "854b0601ff0901810209029102" + "c0").hexToByteArray()

        private fun copy(bank: Array<ByteArray>) = Array(bank.size) { bank[it].copyOf() }

        /**
         * A flat band as the maker's app stores it: the words of the exact centre (31.5, 63, 125 Hz and up) with Q 0.71, the fields
         * rounded to 32 Hz and Q 182/256.
         */
        private fun factory(band: Int): ByteArray {
            val centre = doubleArrayOf(31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)[band]
            val field = intArrayOf(32, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)[band]
            val w0 = 2 * PI * centre / 96000
            val alpha = sin(w0) / (2 * 0.71)
            val a1 = -2 * cos(w0) / (1 + alpha)
            val a2 = (1 - alpha) / (1 + alpha)
            val words = longArrayOf(0x7FFFFFFF, (a1 * 2147483648.0).roundToLong(), (a2 * 2147483648.0).roundToLong(),
                (a1 * 2147483648.0).roundToLong(), (a2 * 2147483648.0).roundToLong())
            val body = ByteArray(33)
            body[0] = 9
            body[1] = band.toByte()
            words.forEachIndexed { i, word -> for (k in 0..3) body[4 + 4 * i + k] = (word shr (8 * k)).toByte() }
            body[24] = field.toByte(); body[25] = (field shr 8).toByte()
            body[26] = 182.toByte()
            body[30] = 2
            body[32] = 1
            return body
        }
    }
}
