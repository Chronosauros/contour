package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.moondrop.FreeDspMiniCodec
/**
 * The Moondrop Echo-BP (USB 35D8:0F05, https://github.com/Chronosauros/contour/issues/63), READ ONLY: the frames and the reply fields of its class in the MOONDROP Hub (https://hub.moondroplab.com, script `assets/index-CWAwIwfA.js` read 07.12.2026; its class `Bi` =
 * Echo-BP, productId 3845, reportId 75 (0x4B), peqCount 32, `peqPayloadOffset` 20, over the class `_a` and the base `Mm` of the Dawn family). Nothing else is built here: the whole read is three queries, and [isRead] is the allow-list of the frames the unknown-DAC read may send.
 * There is no write of any kind in this object: no OP 0x01 frame (no band write, no 0x60 "enable all PEQ", no EQ or offset save to flash 01 01 / 01 04, no flash clear 01 05, no firmware 01 FF).
 *
 * The Hub builds a command as `OP, CMD, LEN, payload` (class `Uo`, `buildCommand`) and the transport pads the report with zeros to the descriptor's size (63 bytes behind the report ID, interface 2, page 0xFF02):
 *  - firmware: `80 0C 00` (`readFirmwareVersion`, the reply's bytes from index 3 as text);
 *  - one band: `80 09 02 00 i` (`readSinglePEQ`: LEN 2, payload `00 i`), i = 0..31 (`readPEQData`: `peqCount` bands, 50 ms between them: `timing.opMs`);
 *  - pre-gain: `80 23 00` (`readPreGain`: signed Q8.8 at index 3).
 * The band reply is read at `READ_PAYLOAD + peqPayloadOffset` = 7 + 20 = 27 (every offset here counts the report WITHOUT its ID, as the Hub's DataView and [UnknownRead]'s frames do): frequency u16 little-endian at 27, Q signed Q8.8 at 29, gain signed Q8.8 at 31, the
 * type code at 33 (`Ka`: 0 DISABLED, 1 LOW_SHELF, 2 PEAK, 3 HIGH_SHELF, 4 LOW_PASS, 5 HIGH_PASS); the band index is at 4 (the payload `00 i` of the query). The Hub does not check that index; [UnknownRead] does, and says so in a note when a reply is for another band.
 * Why the numbers are the Hub's and not the FreeDSP Mini's or the Dawn Pro 2's: the Mini asks `80 0C 01 00` and `80 09 03 00 i 00`, the Dawn Pro 2 `80 09 18 00 i 00`; the Echo-BP class sets its own `peqPayloadOffset`, and the Hub sends the base class's query (LEN 2) to it.
 */
object EchoBpCodec {
    const val REPORT_ID = 0x4B
    const val READ = 0x80
    const val CMD_VERSION = 0x0C
    const val CMD_BAND = 0x09
    const val CMD_PRE_GAIN = 0x23
    /** The Hub's `peqCount`. */
    const val BAND_COUNT = 32
    /** The Hub's `timing.opMs`: the pause between two reads of `readPEQData`. The read waits at least this, or the gap of the FreeDSP Mini's route ([FreeDspMiniCodec.DELAY_COMMIT_MS]), whichever is longer. */
    val GAP_MS: Long = maxOf(50L, FreeDspMiniCodec.DELAY_COMMIT_MS)

    /** Reply field offsets, report ID excluded: the Hub's `READ_PAYLOAD` (7) + `peqPayloadOffset` (20) and the three fields behind it. */
    const val OFF_INDEX = 4
    const val OFF_FREQ = 27
    const val OFF_Q = 29
    const val OFF_GAIN = 31
    const val OFF_TYPE = 33
    /** The least a band reply holds: everything up to and including the type byte. */
    const val MINIMUM_BAND_BYTES = OFF_TYPE + 1
    /** The pre-gain value sits at the Hub's `He` (3). */
    const val OFF_PRE_GAIN = 3

    /** The type names of the Hub's table `za` (as Contour names them); a code it does not list is `TYPE_n` in the report (the Hub reads it as PEAKING, Contour does not guess). */
    val TYPES: Map<Int, String> = mapOf(0 to "DISABLED", 1 to "LOW_SHELF", 2 to "PEAK", 3 to "HIGH_SHELF", 4 to "LOW_PASS", 5 to "HIGH_PASS")

    /** The commands the read may send; nothing else is a frame of this family. */
    val READ_COMMANDS: Set<Int> = setOf(CMD_VERSION, CMD_BAND, CMD_PRE_GAIN)

    /** `80 0C 00`. */
    fun versionQuery(): ByteArray = byteArrayOf(READ.toByte(), CMD_VERSION.toByte(), 0x00)
    /** `80 09 02 00 i`, [index] 0..31. */
    fun bandQuery(index: Int): ByteArray {
        require(index in 0 until BAND_COUNT) { "band index $index" }
        return byteArrayOf(READ.toByte(), CMD_BAND.toByte(), 0x02, 0x00, index.toByte())
    }
    /** `80 23 00`. */
    fun preGainQuery(): ByteArray = byteArrayOf(READ.toByte(), CMD_PRE_GAIN.toByte(), 0x00)

    private fun g(d: ByteArray, i: Int): Int = if (i < d.size) d[i].toInt() and 255 else 0
    private fun zerosFrom(d: ByteArray, from: Int): Boolean { for (i in from until d.size) if (d[i] != 0.toByte()) return false; return true }

    /**
     * Whether [d] (the bytes after the report ID, zero padded) is one of the three queries above, exactly: OP 0x80 and CMD 0x0C, 0x09 or 0x23 with the LEN and the payload the Hub sends, and zeros after them. Any other first byte (above all 0x01, the write opcode),
     * any other command and any other length is no frame of this family.
     */
    fun isRead(d: ByteArray): Boolean {
        if (g(d, 0) != READ) return false
        return when (g(d, 1)) {
            CMD_VERSION, CMD_PRE_GAIN -> g(d, 2) == 0 && zerosFrom(d, 3)
            CMD_BAND -> g(d, 2) == 2 && g(d, 3) == 0 && g(d, 4) < BAND_COUNT && zerosFrom(d, 5)
            else -> false
        }
    }

    private fun isAnswer(d: ByteArray, cmd: Int, least: Int) = d.size >= least && g(d, 0) == READ && g(d, 1) == cmd
    fun isVersionReply(d: ByteArray) = isAnswer(d, CMD_VERSION, 4)
    fun isBandReply(d: ByteArray) = isAnswer(d, CMD_BAND, MINIMUM_BAND_BYTES)
    fun isPreGainReply(d: ByteArray) = isAnswer(d, CMD_PRE_GAIN, OFF_PRE_GAIN + 2)

    /** One band reply as the unit said it, the registers as they are: [frequencyHz] u16, [qQ8] and [gainQ8] signed Q8.8, [type] the code, [echoedIndex] the index the reply carries. */
    class Band(val echoedIndex: Int, val frequencyHz: Int, val qQ8: Int, val gainQ8: Int, val type: Int) {
        val q: Double get() = qQ8 / 256.0
        val gainDb: Double get() = gainQ8 / 256.0
    }

    private fun u16(d: ByteArray, i: Int) = g(d, i) or (g(d, i + 1) shl 8)
    private fun s16(d: ByteArray, i: Int) = u16(d, i).toShort().toInt()

    fun parseBand(d: ByteArray): Band {
        require(isBandReply(d)) { "not a band reply" }
        return Band(g(d, OFF_INDEX), u16(d, OFF_FREQ), s16(d, OFF_Q), s16(d, OFF_GAIN), g(d, OFF_TYPE))
    }

    /** The pre-gain register, signed Q8.8 (the Hub's `Ct(Tt(n, He))`). */
    fun parsePreGainQ8(d: ByteArray): Int {
        require(isPreGainReply(d)) { "not a pre-gain reply" }
        return s16(d, OFF_PRE_GAIN)
    }
}
