package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.family.ktmicro.KtCodec as KtMicroCodec
import io.github.chronosauros.contour.family.walkplay.CayinRu3
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import io.github.chronosauros.contour.core.Discovery

/**
 * The WRITE allow-list of the unknown-DAC test (`UnknownTest`): the second table, separate from the read table of [UnknownProbe]. Every frame of the test (the one test band, its RAM apply, the put-back of the
 * backup, the FiiO slot select) is checked against it frame by frame right before it is sent ([UnknownRead.Link.write] and the port's gate), and a frame it does not list is refused. It is the JavaScript's
 * `checkWalkPlayWrite`, `checkKtWrite` and `checkFiioWrite` (`docs/shared/webhid-probe.js`, mode "write-test") and one frame more: the FiiO active-slot select, for a model that [FiioUserSlots] lists.
 * Moondrop gen 1 and Synaptics CAPE have no write at all. Nothing here is reachable without the tap of the ADD sheet: [UnknownTest] takes a [UnknownTest.Consent] that only that tap makes. `research/protocol/PROTOCOL.md`,
 * "Unknown-device check (report flow)", has the same table in words.
 *
 * Never: a WalkPlay frame other than the band-0 write and the apply (no `01 05`, `01 17`, `01 01`, `01 04`, `01 03`, `01 FF`, no preamp, no flash), a Moondrop (VID 0x35D8) write to a slot below 7 (factory
 * presets), a KT write other than op 0x57 on the two registers of band 0 ([Context.ktBand0]: 0x26 and 0x27, the S-Link's 0x37 and 0x38, the PJ3's 0x35 and 0x36) (no `0x53` save, no `0x43` clear, no 0x24 switch, no 0x66 or 0x3B gain), a FiiO command other than the band-0 write 0x15 and the slot
 * select 0x16, FiiO 0x21 (factory reset), a FiiO write to a stock preset or to Close EQ, report 0x54, anything on a row without a write test.
 */
object UnknownWriteTable {
    /**
     * Where the test stands: [vid] the device's, [slot] the slot the band-0 write goes to (the backup's slot; a Moondrop and a FiiO write is refused unless it is writable), [selectable] the slots a FiiO select
     * frame may name (the model's first USER slot and the slot the DAC was on, nothing else). [slot] may be changed as the FiiO test moves to its USER slot.
     */
    class Context(val vid: Int, var slot: Int, val selectable: Set<Int> = emptySet(), val ktBand0: Pair<Int, Int> = 0x26 to 0x27,
        /** Cayin RU3 only: the band 0 body of the backup, the one other band frame the test may send. */
        val ru3Band0: ByteArray? = null)

    private fun u(b: Byte) = b.toInt() and 255
    private fun g(d: ByteArray, i: Int): Int = if (i < d.size) u(d[i]) else 0
    private fun zerosFrom(d: ByteArray, from: Int): Boolean { for (i in from until d.size) if (d[i] != 0.toByte()) return false; return true }

    private fun crc8Maxim(d: ByteArray, to: Int): Int {
        var crc = 0
        for (i in 0 until to) { crc = crc xor u(d[i]); repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 } }
        return crc
    }

    /** A FiiO slot the band write may go to: USER1 of the KA15 family (7) or USER1-USER10 (160-169); never a stock preset or Close EQ. */
    fun fiioSlotWritable(slot: Int): Boolean = slot == 7 || slot in 160..169

    /** The WalkPlay frame the apply of a band write ends with: `01 0A 04 00 00 FF FF 00`. */
    private val WP_APPLY = intArrayOf(0x01, 0x0A, 0x04, 0x00, 0x00, 0xFF, 0xFF, 0x00)

    private fun checkWalkPlay(d: ByteArray, ctx: Context): String? {
        val op = g(d, 0); val cmd = g(d, 1)
        if (op != WalkPlay.WRITE) return "WalkPlay: only the band-0 write and the RAM apply are write-test frames"
        val moondrop = ctx.vid == UnknownProbe.VID_MOONDROP
        when (cmd) {
            WalkPlay.CMD_PEQ -> {
                if (d.size < 37) return "WalkPlay band write is 37 bytes"
                if (g(d, 3) != 0 || g(d, 4) != 0 || g(d, 5) != 0 || g(d, 6) != 0) return "WalkPlay: the test writes band 0 only"
                val len = if (moondrop) 0x21 else WalkPlay.BAND_LEN
                if (g(d, 2) != len) return "WalkPlay: band length byte is ${hexWord(len)}, got ${hexWord(g(d, 2))}"
                if (g(d, 33) !in 1..5) return "WalkPlay: filter type code ${g(d, 33)}"
                if (g(d, 34) != 0 || g(d, 36) != 0 || !zerosFrom(d, 37)) return "WalkPlay: band write bytes 34, 36 and the padding are 0"
                if (moondrop && (g(d, 35) < 7 || ctx.slot < 7)) return "Moondrop (VID 35D8): slot ${g(d, 35)} is a factory preset, never written (only slot 7 and above)"
                if (g(d, 35) != ctx.slot || ctx.slot !in 0..255) return "WalkPlay: the write names slot ${g(d, 35)}, the backup is of slot ${ctx.slot}"
                return null
            }
            0x0A -> {
                if (moondrop && ctx.slot < 7) return "Moondrop (VID 35D8): slot ${ctx.slot} is a factory preset, never written"
                for (i in WP_APPLY.indices) if (g(d, i) != WP_APPLY[i]) return "WalkPlay: the only apply is 01 0A 04 00 00 FF FF 00"
                return if (zerosFrom(d, 8)) null else "WalkPlay apply padding"
            }
            else -> return "WalkPlay: 01 ${hexWord(cmd)} is not a write-test frame"
        }
    }

    private fun checkKt(d: ByteArray, ctx: Context): String? {
        if (d.size < KtMicroCodec.PAYLOAD_BYTES) return "KT Micro frames are ${KtMicroCodec.PAYLOAD_BYTES} bytes"
        if (g(d, 1) != 0 || g(d, 2) != 0 || g(d, 3) != 0 || g(d, 5) != 0) return "KT Micro: bytes 1-3 and 5 are 0"
        val op = g(d, 4); val reg = g(d, 0)
        if (op != KtMicroCodec.WRITE) return "KT Micro: only the 0x57 band write is a write-test frame (op ${hexWord(op)})"
        if (reg != ctx.ktBand0.first && reg != ctx.ktBand0.second) return "KT Micro: the test writes registers ${hexWord(ctx.ktBand0.first)} and ${hexWord(ctx.ktBand0.second)} (band 0) only (register ${hexWord(reg)})"
        return if (zerosFrom(d, KtMicroCodec.PAYLOAD_BYTES)) null else "KT Micro write padding"
    }

    private fun checkFiio(d: ByteArray, ctx: Context): String? {
        if (d.size < 8) return "FiiO frame shorter than 8 bytes"
        if (g(d, 0) != 0xAA || g(d, 1) != 0x0A || g(d, 2) != 0) return "FiiO: a write frame starts AA 0A 00"
        val len = g(d, 5)
        val end = 6 + len + 1
        if (end >= d.size) return "FiiO: frame shorter than its length byte says"
        if (g(d, end) != 0xEE) return "FiiO: the frame ends in EE"
        if (g(d, 6 + len) != crc8Maxim(d, 6 + len)) return "FiiO: CRC-8/MAXIM mismatch"
        if (!zerosFrom(d, end + 1)) return "FiiO frame padding"
        return when (g(d, 4)) {
            FiioCodec.BAND -> when {
                len != 8 -> "FiiO band write: LEN 8"
                g(d, 6) != 0 -> "FiiO: the test writes band 0 only"
                g(d, 11) == 0 && g(d, 12) == 0 -> "FiiO: zero Q"
                g(d, 13) > 6 -> "FiiO: filter type byte ${g(d, 13)}"
                !fiioSlotWritable(ctx.slot) -> "FiiO: slot ${ctx.slot} is a factory preset or the bypass, never written"
                else -> null
            }
            FiioCodec.SLOT -> when {
                len != 1 -> "FiiO slot select: LEN 1"
                g(d, 6) in 7..9 -> "FiiO: slot ${g(d, 6)} does not exist on the SnowSky family and is never selected (whatever a slot query said)"
                g(d, 6) !in ctx.selectable -> "FiiO: slot ${g(d, 6)} is not one the test may select"
                else -> null
            }
            else -> "FiiO: command ${hexWord(g(d, 4))} is not the band write (0x15) or the slot select (0x16)"
        }
    }

    /**
     * The check every write-test frame passes before it can leave: the row has a write test (not gen 1), the report id is the row's and never 0x54, and the bytes are one of the frames above for [ctx]. Throws
     * [IllegalArgumentException] otherwise. [wire] is the whole report with its ID.
     */
    fun validate(row: UnknownProbe.Row, wire: ByteArray, ctx: Context): ByteArray {
        require(UnknownProbe.isProbeRow(row)) { "Not a row of the allow-list" }
        require(row !== UnknownProbe.cm991) { "UGREEN CM991 is read only" }
        require(row.family != UnknownProbe.Family.MOONDROP_GEN1) { "Moondrop gen 1: no write is ever sent (its coefficients cannot be read back)" }
        require(row.family != UnknownProbe.Family.SYNAPTICS_CAPE) { "Synaptics CAPE: no write is ever sent (nobody knows yet whether the DAC has an EQ)" }
        require(row.family != UnknownProbe.Family.MOONDROP_GEN2_READ) { "Moondrop Echo-BP: no write is ever sent (its write frames are not decoded: the read is the whole of it)" }
        require(wire.isNotEmpty() && u(wire[0]) == row.reportId && row.reportId != UnknownProbe.NEVER_REPORT) { "Report id is not the row's" }
        require(ctx.vid in row.vids && ctx.vid != UnknownProbe.VID_SHARED_BLUETOOTH) { "VID ${hexWord(ctx.vid, 4)} is not a VID of ${row.family}" }
        val data = wire.copyOfRange(1, wire.size)
        val why = when (row.family) {
            UnknownProbe.Family.WALKPLAY -> if (row === UnknownProbe.ru3) CayinRu3.checkTestWrite(data, ctx.ru3Band0) else checkWalkPlay(data, ctx)
            UnknownProbe.Family.KT_MICRO -> checkKt(data, ctx)
            UnknownProbe.Family.FIIO -> checkFiio(data, ctx)
            UnknownProbe.Family.MOONDROP_GEN1, UnknownProbe.Family.SYNAPTICS_CAPE, UnknownProbe.Family.MOONDROP_GEN2_READ -> "no write"
        }
        require(why == null) { why!! }
        return wire
    }
}

/**
 * The FiiO models the test may move from a stock preset or Close EQ to a USER slot (most people sit on a stock preset, where the page refuses the test): a model is listed only when devicePEQ and FreeDSP-Studio agree
 * on its USER slots. Matched by the USB product name, as Contour matches FiiO. A model that is not listed stays report only, with a note in the report. The first slot of a row is the one the test selects.
 * Each row cites both sources (the files are in `research/protocol/devicepeq-ref/` and the FreeDSP-Studio checkout `tools/app/src/`):
 *  - SNOWSKY TINY B, USER1-USER3 = 160-162: devicePEQ `usbDeviceConfig.js`, "SNOWSKY TINY B" (`firstWritableEQSlot: 160`, `maxWritableEQSlots: 3`, `availableSlots` 160 USER1, 161 USER2, 162 USER3, 240 Close EQ);
 *    FreeDSP-Studio `dsp_fiio.rs` `MODELS`, `m("SNOWSKY TINY B", ... USER3, CLOSE ...)` with `USER3 = [(160, "USER1"), (161, "USER2"), (162, "USER3")]`, off slot 240.
 */
object FiioUserSlots {
    /**
     * [snowsky]: the model runs the SnowSky exchange (the Tiny A's and Melody's: [FiioMelodyExchange]'s timing, and a slot query that is stale on a USER slot), so [UnknownTest] finds the slot by reading the banks and never trusts
     * the query after a band read. A select frame may name only a slot of the row's own list: [stock] 0-6, [userSlots], [closeEq] 240.
     */
    class Row(val productName: String, val userSlots: List<Int>, val snowsky: Boolean = true) {
        val stock: List<Int> = (0..6).toList()
        val closeEq: Int = 240
        val allSlots: Set<Int> get() = (stock + userSlots + closeEq).toSet()
    }

    val TABLE: List<Row> = listOf(
        Row("SNOWSKY TINY B", listOf(160, 161, 162)),
    )

    private fun norm(s: String) = s.trim().replace(Regex("\\s+"), " ").uppercase()

    /** The row of the USB product name [name], or null (the model stays report only). */
    fun find(name: String?): Row? = name?.let { n -> TABLE.firstOrNull { norm(it.productName) == norm(n) } ?: reviewRow(n) }

    /** The review hook (`unknown-real`, [io.github.chronosauros.contour.core.AddedDacs.recordsIgnored]): the SnowSky Tiny A counts as a row of the table, standing in for the Tiny B (the same USER slots 160-162). */
    private fun reviewRow(n: String): Row? =
        if (io.github.chronosauros.contour.core.AddedDacs.recordsIgnored && norm(n) == norm(requireNotNull(Discovery.usb("snowsky-tiny-a").productName))) Row(n, listOf(160, 161, 162)) else null
}

/** [FiioUserSlots] for the code outside the `native` package ([AddedDacs]). */
object FiioUserSlotsLookup {
    fun has(name: String?): Boolean = FiioUserSlots.find(name) != null
}
