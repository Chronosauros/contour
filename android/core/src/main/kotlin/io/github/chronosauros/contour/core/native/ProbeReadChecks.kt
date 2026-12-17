package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.native.UnknownProbe.CAPE_VERSION
import io.github.chronosauros.contour.core.native.UnknownProbe.FIIO_MAX_BANDS
import io.github.chronosauros.contour.core.native.UnknownProbe.Plan
import io.github.chronosauros.contour.core.native.UnknownProbe.VID_MOONDROP
import io.github.chronosauros.contour.core.native.UnknownProbe.u
import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec as MoondropGen1Codec
import io.github.chronosauros.contour.family.moondrop.MoondropCodec
import io.github.chronosauros.contour.family.ktmicro.KtReset as KtMicroReset
import io.github.chronosauros.contour.family.ktmicro.KtCodec as KtMicroCodec
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay

internal object ProbeReadChecks {
    /**
     * The Echo-BP reads, exactly the three of [EchoBpCodec]: the version `80 0C 00`, a band `80 09 02 00 i` (i 0-31) and the pre-gain `80 23 00`, zero padded. OP 0x01 (every write) and any other command is refused.
     */
    fun checkEchoBp(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int): String? {
        if (g(d, 0) == WalkPlay.WRITE) return "Echo-BP: 01 xx is a write opcode, never sent"
        return if (EchoBpCodec.isRead(d)) null else "Echo-BP: ${hexWord(g(d, 0))} ${hexWord(g(d, 1))} is not a listed read"
    }

    private fun g(d: ByteArray, i: Int): Int = if (i < d.size) u(d[i]) else 0
    private fun zerosFrom(d: ByteArray, from: Int): Boolean { for (i in from until d.size) if (d[i] != 0.toByte()) return false; return true }
    private fun zerosAt(d: ByteArray, vararg at: Int): Boolean = at.all { g(d, it) == 0 }

    /** CRC-8/MAXIM (poly 0x31 reflected, init 0) over `d[0, to)`: written out here again, so the check on a FiiO frame is not the builder's own arithmetic. */
    private fun crc8Maxim(d: ByteArray, to: Int): Int {
        var crc = 0
        for (i in 0 until to) { crc = crc xor u(d[i]); repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 } }
        return crc
    }

    /**
     * WalkPlay and Moondrop 0x4B reads, the ones `walkplay.readEq` sends: VERSION `80 0C 00`, preamp `80 03 00`; on a Moondrop VID also the EQ index `80 0F 00`, the pre-gain `80 23 00` and the band
     * query `80 09 18 00 i 00` (i 0-9); on any other VID the bulk PEQ read `80 09 00` (the slot) and the band query `80 09 00 00 i 00` (i 0-9). Anything after the frame is zero.
     */
    fun checkWalkPlay(d: ByteArray, vid: Int): String? {
        val moondrop = vid == VID_MOONDROP
        val op = g(d, 0); val cmd = g(d, 1)
        if (op == WalkPlay.WRITE) return "WalkPlay/Moondrop: 01 xx is a write opcode"
        if (op != WalkPlay.READ) return "WalkPlay/Moondrop: opcode ${hexWord(op)} is not a listed read"
        val ok = when (cmd) {
            WalkPlay.CMD_VERSION, WalkPlay.CMD_GLOBAL_GAIN -> g(d, 2) == 0 && zerosFrom(d, 3)
            MoondropCodec.CMD_EQ_ACTIVE, MoondropCodec.CMD_PRE_GAIN -> moondrop && g(d, 2) == 0 && zerosFrom(d, 3)
            WalkPlay.CMD_PEQ ->
                if (moondrop) g(d, 2) == MOONDROP_BAND_LEN && g(d, 3) == 0 && g(d, 4) < 10 && g(d, 5) == 0 && zerosFrom(d, 6)
                else g(d, 2) == 0 && g(d, 3) == 0 && g(d, 4) < 10 && g(d, 5) == 0 && zerosFrom(d, 6)
            else -> false
        }
        return if (ok) null else "WalkPlay/Moondrop: 80 ${hexWord(cmd)} is not a listed read"
    }

    /** The length byte of the Moondrop band query (`80 09 18 00 i 00`): 24, what [MoondropCodec.bandQuery] sends. */
    private const val MOONDROP_BAND_LEN = 0x18

    /** The KT registers the read asks: the EQ switch 0x24, the five bands' 0x26-0x2F, the firmware 0x04, the digital gain 0x66 and the channel flags 0x01 (read, never written). */
    private val KT_READ_REGISTERS: Set<Int> = setOf(0x24, 0x04, 0x66, 0x01) + (0x26..0x2F)

    /** The reads of 0x34-0x3F (the S-Link's switch and bands, and what a text unit holds there): allowed only for a plan that [Plan.ktReadExtended]. Register 0x34 is read with plain zeros, as every register but 0x24. */
    val KT_READ_REGISTERS_EXTENDED: Set<Int> = KT_READ_REGISTERS + (0x34..0x3F)

    fun checkKt(d: ByteArray, vid: Int): String? = checkKt(d, vid, KT_READ_REGISTERS)

    fun checkKtExtended(d: ByteArray, vid: Int): String? = checkKt(d, vid, KT_READ_REGISTERS_EXTENDED)

    fun checkKt(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int, registers: Set<Int>): String? {
        if (d.size < KtMicroCodec.PAYLOAD_BYTES) return "KT Micro: frames are ${KtMicroCodec.PAYLOAD_BYTES} bytes"
        if (!zerosAt(d, 1, 2, 3, 5)) return "KT Micro: bytes 1-3 and 5 are 0"
        val op = g(d, 4); val reg = g(d, 0)
        if (op == KtMicroCodec.WRITE || op == KtMicroCodec.SAVE || op == KtMicroReset.COMMAND) return "KT Micro: op ${hexWord(op)} is a write, never sent"
        if (op != KtMicroCodec.READ) return "KT Micro: op ${hexWord(op)} is not the read"
        if (reg !in registers) return "KT Micro: register ${hexWord(reg)} is not a listed read"
        val tail = if (reg == KtMicroCodec.EQ_ENABLE_REGISTER) g(d, 6) == 3 && zerosAt(d, 7, 8, 9) else zerosAt(d, 6, 7, 8, 9)
        return if (tail && zerosFrom(d, KtMicroCodec.PAYLOAD_BYTES)) null else "KT Micro read: value bytes and padding"
    }

    /** The FiiO GET frames: slot 0x16, count 0x18, preamp 0x17 (no data) and band 0x15 (one data byte, the index below 20), `BB 0B 00 SEQ CMD LEN data CRC EE`, CRC-8/MAXIM, then zero padding. */
    fun checkFiio(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int): String? {
        if (d.size < 8) return "FiiO: frame shorter than 8 bytes"
        if (g(d, 0) == 0xAA && g(d, 1) == 0x0A) return "FiiO: AA 0A is a write header"
        if (g(d, 0) != 0xBB || g(d, 1) != 0x0B || g(d, 2) != 0) return "FiiO: header is BB 0B 00"
        val len = g(d, 5)
        val end = 6 + len + 1
        if (end >= d.size) return "FiiO: frame shorter than its length byte says"
        if (g(d, end) != 0xEE) return "FiiO: the frame ends in EE"
        if (g(d, 6 + len) != crc8Maxim(d, 6 + len)) return "FiiO: CRC-8/MAXIM mismatch"
        if (!zerosFrom(d, end + 1)) return "FiiO: frame padding"
        val cmd = g(d, 4)
        return when (cmd) {
            FiioCodec.SLOT, FiioCodec.COUNT, FiioCodec.PREAMP -> if (len == 0) null else "FiiO read: no data bytes"
            FiioCodec.BAND -> if (len == 1 && g(d, 6) < FIIO_MAX_BANDS) null else "FiiO band read: LEN 1 and an index below $FIIO_MAX_BANDS"
            else -> "FiiO: command ${hexWord(cmd)} is not a listed read"
        }
    }

    /** The Moondrop gen-1 reads: the active preset (CMD 0x5a FLAG 1 [0x5a]) and band n (CMD 0xdd FLAG 1 [n], n 1-9), `00 0D 00 CMD 01 00 23 2D B3` and one dword. */
    fun checkGen1(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int): String? = checkGen1Read(d, "Moondrop gen 1", version = false)


    /**
     * The Synaptics CAPE reads: the version and the two gen-1 reads. The same channel carries the firmware update (0xC8, 0xC9, 0xCA), the reset (0xAF) and the gen-1 write (0xDC): none of them is one of the three commands, with
     * either flag, so none can be built.
     */
    fun checkCape(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int): String? = checkGen1Read(d, "Synaptics CAPE", version = true)

    private fun checkGen1Read(d: ByteArray, name: String, version: Boolean): String? {
        if (d.size < 13) return "$name: a read is at least 13 bytes"
        val head = intArrayOf(0x00, 0x0D, 0x00)
        for (i in head.indices) if (g(d, i) != head[i]) return "$name: 00 0D 00"
        if (g(d, 6) != 0x23 || g(d, 7) != 0x2D || g(d, 8) != 0xB3 || g(d, 5) != 0) return "$name: 00 23 2D B3"
        if (g(d, 4) != MoondropGen1Codec.FLAG_READ) return "$name: FLAG 0 is a write, never sent"
        val cmd = g(d, 3)
        val arg = g(d, 9) or (g(d, 10) shl 8) or (g(d, 11) shl 16) or (g(d, 12) shl 24)
        when {
            version && cmd == CAPE_VERSION -> if (arg != 0) return "$name version read: no argument"
            cmd == MoondropGen1Codec.CMD_PRESET -> if (arg != MoondropGen1Codec.CMD_PRESET) return "$name preset read: argument 5A"
            cmd == MoondropGen1Codec.CMD_BAND_READ -> if (arg !in 1..9) return "$name band read: band 1-9"
            else -> return "$name: command ${hexWord(cmd)} is not a listed read"
        }
        return if (zerosFrom(d, 13)) null else "$name read padding"
    }
}
