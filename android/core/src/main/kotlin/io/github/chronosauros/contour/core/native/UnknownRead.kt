package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.WalkPlay
import io.github.chronosauros.contour.core.devices.GeneratedDevices
import java.io.IOException

/**
 * The transport of [UnknownRead], one report out and one in; no Android types. The app's [ProbePort] is the HID interface [UnknownProbe.plan] matched.
 */
interface ProbePort {
    /**
     * Sends [wire] (the report with its ID first, zero padded to the descriptor's Output size, already checked by [UnknownProbe.validate]) ONCE and waits up to [timeoutMs] for the first input report
     * of the same report ID that [match] accepts ([match] sees the bytes after the ID). Returns those bytes, or null for silence. A transport failure is an [IOException].
     */
    @Throws(IOException::class)
    fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray?

    /**
     * Waits until the input has been quiet for [quietMs] (anything that arrives meanwhile is dropped, at most one second in all). The SnowSky exchange rules ([FiioMelodyExchange]) quarantine input a failed or earlier session
     * left behind before the first request of a new connection; the default does nothing.
     */
    @Throws(IOException::class)
    fun settle(quietMs: Long) {}

    /** Sends [wire] ONCE and waits for nothing (a write without an acknowledgement). */
    @Throws(IOException::class)
    fun send(wire: ByteArray) { exchange(wire, 1) { false } }

    /** The pause after a write ([ms]); a test port may skip it. */
    fun pause(ms: Long) { if (ms > 0) Thread.sleep(ms) }
}

/**
 * The full read of a device the check matched to a family: firmware, active slot, preamp and every EQ band, the way the JavaScript twin reads it (`docs/shared/webhid-probe.js`, `readEq` of the
 * five drivers; the report flow of the page contoureq.app/add), so a report from the app carries what a report from the page does. Read only: every frame is built from the codec of its family
 * ([WalkPlay], [KtMicroCodec], [FiioCodec], [MoondropGen1Codec]), passes [UnknownProbe.validate] when [UnknownProbe.Plan.wire] makes it and again where the transport sends it, and is asked at most
 * [UnknownProbe.MAX_ATTEMPTS] times for [UnknownProbe.REPLY_TIMEOUT_MS]. No frame is invented: the order, the retries and the stop conditions are the JavaScript's.
 *
 * The replies are decoded by the JavaScript's rules, not by the codecs' parsers: those check a known device's ranges (a band at 0 Hz, a type byte that no shipped record uses, a preamp outside the
 * record's range) and throw, while a device that is not supported yet is exactly where such values turn up. [read] never throws: silence, a refused frame, a transport error or a reply that cannot
 * be read ends the read there with what was found ([Result.notes] say why), and [Result.complete] false.
 */
object UnknownRead {
    /** One band as the report carries it (`probe.bands`): [type] the name the family gives its type code (`TYPE_n` for a code it does not know), [f] in Hz, [g] in dB, [q]. */
    class Band(val i: Int, val type: String, val f: Long, val g: Double, val q: Double, val enabled: Boolean)

    /** One frame exchanged (`probe.frames`): [op] the name, [tx] the bytes sent after the report ID, [rx] the reply after its ID (null = silence; a CAPE frame without an answer keeps what came instead, see [Link.ask]); [txHex] and [rxHex] are what the report shows. */
    class Frame(val op: String, val tx: ByteArray, val rx: ByteArray?) {
        val txHex: String get() = hex(tx)
        val rxHex: String get() = rx?.let { hex(it) } ?: ""
    }

    /**
     * What a later restore needs, as the JavaScript's `backup` holds it: the values exactly as the device gave them (WalkPlay: the 37 bytes of each band reply; KT: the registers; FiiO: the
     * raw band registers; gen 1: the meta records, which cannot be restored, see the page: no write to a gen-1 cable).
     */
    sealed interface Backup { val vid: Int }
    class WalkPlayBackup(override val vid: Int, val slot: Int?, val firmware: String?, val preampDb: Double?, val bands: List<Pair<Int, ByteArray>>) : Backup
    class KtBackup(override val vid: Int, val firmware: String?, val registers: List<Pair<Int, List<Int>>>) : Backup
    class FiioBackup(override val vid: Int, val slot: Int, val count: Int, val preampTenths: Int?, val bands: List<FiioRawBand>) : Backup
    class FiioRawBand(val i: Int, val gainTenths: Int, val freq: Int, val qHundredths: Int, val type: Int)
    class Gen1Backup(override val vid: Int, val slot: Int?, val bands: List<Gen1RawBand>) : Backup
    class Gen1RawBand(val i: Int, val freq: Long, val qRaw: Long, val type: Long, val gainDb: Int)

    /**
     * The read. [answered]: the device answered at least one frame of its family. [slot] and [slotLabel] (null = no label for that index) are the active slot; [bandCount] null = not read;
     * [complete]: the JavaScript's rule (a slot, at least one band, the preamp and a consistent slot for WalkPlay; all five bands for KT; the count, the bands, the preamp and an equal closing slot for
     * FiiO; all nine bands for gen 1), the condition of a safe write test in the next stage. [backup] is null while nothing answered. [frames] every frame exchanged (at most 64).
     */
    class Result(
        val family: UnknownProbe.Family,
        val vid: Int,
        val answered: Boolean,
        val firmware: String?,
        val slot: Int?,
        val slotLabel: String?,
        val preampDb: Double?,
        val bandCount: Int?,
        val bands: List<Band>,
        val complete: Boolean,
        val backup: Backup?,
        val frames: List<Frame>,
        val notes: List<String>,
        /** SnowSky rows only ([read]'s `fiioSnowsky`): the slot query answered a different value after the bands than before them, so on a USER slot it is stale and [slot] is left out (null); the test finds the slot. */
        val slotStale: Boolean = false,
    ) {
        /** The same read with the slot the test found ([UnknownTest.Outcome.foundSlot]): what the compact report says as `slot`. */
        fun withSlot(found: Int?): Result = Result(family, vid, answered, firmware, found, slotLabel(family, vid, found), preampDb, bandCount, bands, complete, backup, frames, notes, slotStale && found == null)
    }

    private const val MAX_FRAMES = 64
    private const val MAX_NOTES = 8

    internal fun u(b: Byte) = b.toInt() and 255
    internal fun u16le(d: ByteArray, i: Int) = u(d[i]) or (u(d[i + 1]) shl 8)
    internal fun u16be(d: ByteArray, i: Int) = (u(d[i]) shl 8) or u(d[i + 1])
    internal fun i16le(d: ByteArray, i: Int): Int = u16le(d, i).let { if (it > 32767) it - 65536 else it }
    internal fun i16be(d: ByteArray, i: Int): Int = u16be(d, i).let { if (it > 32767) it - 65536 else it }
    internal fun u32le(d: ByteArray, i: Int): Long = (u(d[i]).toLong()) or (u(d[i + 1]).toLong() shl 8) or (u(d[i + 2]).toLong() shl 16) or (u(d[i + 3]).toLong() shl 24)
    internal fun hex2(n: Int) = "%02X".format(n)

    /** The JavaScript's `ascii`: printable ASCII from [from] up to a zero byte or [to]; an unprintable byte makes the whole text "" (it is not text). */
    internal fun ascii(d: ByteArray, from: Int, to: Int): String {
        val sb = StringBuilder()
        var i = from
        while (i < to && i < d.size) {
            val b = u(d[i])
            if (b == 0) break
            if (b < 0x20 || b > 0x7E) return ""
            sb.append(b.toChar())
            i++
        }
        return sb.toString().trim()
    }

    /** Uppercase hex, a space between the bytes, trailing zero padding left out, at most [max] bytes (the report's `tx` and `rx`). */
    fun hex(bytes: ByteArray, max: Int = UnknownProbe.MAX_REPLY_BYTES): String {
        var n = minOf(bytes.size, max)
        while (n > 0 && bytes[n - 1] == 0.toByte()) n--
        return (0 until n).joinToString(" ") { hex2(u(bytes[it])) }
    }

    /** `typeName`: the name the family gives [code], or `TYPE_n`. */
    private fun typeName(table: Map<Int, String>, code: Long): String = (if (code in 0..Int.MAX_VALUE) table[code.toInt()] else null) ?: "TYPE_$code"

    private val WP_TYPES = mapOf(1 to "LOW_SHELF", 2 to "PEAK", 3 to "HIGH_SHELF", 4 to "LOW_PASS", 5 to "HIGH_PASS")
    private val KT_TYPES = mapOf(0 to "PEAK", 3 to "LOW_SHELF", 4 to "HIGH_SHELF")
    private val FIIO_TYPES = mapOf(0 to "PEAK", 1 to "LOW_SHELF", 2 to "HIGH_SHELF", 3 to "BAND_PASS", 4 to "LOW_PASS", 5 to "HIGH_PASS", 6 to "ALL_PASS")
    private val GEN1_TYPES = mapOf(0 to "PEAK", 1 to "LOW_SHELF", 2 to "HIGH_SHELF")

    /** The slot label of the index, as the page shows it (null = none): FiiO USER1.., Moondrop PEQ, WalkPlay and gen 1 Custom. */
    internal fun slotLabel(family: UnknownProbe.Family, vid: Int, slot: Int?): String? = when {
        slot == null -> null
        family == UnknownProbe.Family.FIIO -> when (slot) { 7 -> "USER1"; in 160..169 -> "USER" + (slot - 159); else -> null }
        family == UnknownProbe.Family.WALKPLAY -> if (vid == UnknownProbe.VID_MOONDROP) (if (slot == 7 || slot == 9) "PEQ" else null) else (if (slot == 0) "Custom" else null)
        family == UnknownProbe.Family.MOONDROP_GEN1 -> if (slot == 0) "Custom" else null
        else -> null
    }

    /** What the drivers collect; [Result] is made of it. */
    private class Acc(val family: UnknownProbe.Family, val vid: Int) {
        var answered = false
        var firmware: String? = null
        var slot: Int? = null
        var preampDb: Double? = null
        var bandCount: Int? = null
        val bands = ArrayList<Band>()
        var complete = false
        var backup: Backup? = null
        var slotStale = false
    }

    /** The link to the device: one frame at a time, validated, [UnknownProbe.MAX_ATTEMPTS] attempts, every exchange recorded. */
    internal class Link(val plan: UnknownProbe.Plan, val port: ProbePort, private val strict: Boolean = false) {
        val frames = ArrayList<Frame>()
        val notes = ArrayList<String>()
        var stopped = false
        var silentNoted = false
        /** FiiO frame builder of this link: one codec, so the sequence byte counts 0, 1, 2 ... over every frame of the link, reads and writes alike (the JavaScript's `link.seq`). The KA15 record's config (checksum frames) with room for 20 bands. */
        val fiio: FiioCodec by lazy { FiioCodec(GeneratedDevices.FIIO_KA15.copy(maxFilters = UnknownProbe.FIIO_MAX_BANDS)) }

        fun note(text: String) { if (notes.size < MAX_NOTES) notes += text.filterNot { it.code < 0x20 || it.code == 0x7F }.take(120) }
        private fun stop(text: String) { stopped = true; note(text) }

        /**
         * A read: answered by the first input report [match] accepts, null on silence (after the attempts) or once the read has stopped. A [strict] link (the write test's) does not swallow a refused
         * frame or a transport error: they go to the caller, which must know that it could not read.
         */
        fun ask(op: String, data: ByteArray, match: (ByteArray) -> Boolean): ByteArray? = ask(op, data, false, match)

        /**
         * The same read; with [keepOther], when no report is the answer, the frame keeps the last whole report that came instead (the CAPE read: what a DAC says that does not know the command is the
         * finding). The read itself is still null.
         */
        fun ask(op: String, data: ByteArray, keepOther: Boolean, match: (ByteArray) -> Boolean): ByteArray? {
            if (stopped) return null
            var other: ByteArray? = null
            val safe: (ByteArray) -> Boolean = { d -> runCatching { match(d) }.getOrDefault(false).also { if (!it && keepOther) other = d } }
            var rx: ByteArray? = null
            for (attempt in 0 until UnknownProbe.MAX_ATTEMPTS) {
                val wire = try { plan.wire(data) } catch (e: IllegalArgumentException) { if (strict) throw e; stop("$op refused: ${e.message}"); return null }
                try { rx = port.exchange(wire, UnknownProbe.REPLY_TIMEOUT_MS, safe) } catch (e: IOException) { if (strict) throw e; stop("$op: transport error: ${e.message}"); break }
                if (rx != null) break
            }
            if (frames.size < MAX_FRAMES) frames += Frame(op, data, rx ?: other)
            if (rx == null && !stopped && !silentNoted) { silentNoted = true; note("no answer to $op") }
            return rx
        }

        /**
         * A write of the test: checked against the write table with [ctx] (and the port checks it again before it leaves), sent ONCE; an [ack] is waited for up to the reply timeout but never required; then [settleMs].
         * Only [UnknownTest] calls it, and only after the tap of the sheet. A refusal or a transport error is thrown.
         */
        fun write(op: String, data: ByteArray, ctx: UnknownWriteTable.Context, ack: ((ByteArray) -> Boolean)?, settleMs: Long): ByteArray? {
            val wire = plan.wireWrite(data, ctx)
            val safe: ((ByteArray) -> Boolean)? = ack?.let { a -> { d: ByteArray -> runCatching { a(d) }.getOrDefault(false) } }
            val rx = if (safe != null) port.exchange(wire, UnknownProbe.REPLY_TIMEOUT_MS, safe) else { port.send(wire); null }
            if (frames.size < MAX_FRAMES) frames += Frame(op, data, rx)
            port.pause(settleMs)
            return rx
        }
    }

    internal fun wp(vararg payload: Int): ByteArray = WalkPlay.report(*payload).copyOfRange(1, 1 + payload.size)

    // ---- WalkPlay / Moondrop 0x4B ------------------------------------------------------------------------------------------------------------------------------------

    /**
     * [real]: the reply is a band of the table - type code 1-5, Q above 0 and frequency 1-24000 Hz (every band reply of every proven WalkPlay log passes, the factory states included). A unit that is asked for a band past
     * its table answers all the same (the Echo-A, 8 bands, answered 8 and 9 with 192 Hz, Q 0, type 0: it reads past its table), so the read stops at the first reply that is not a band.
     */
    private class Parsed(val uninit: Boolean, val real: Boolean, val band: Band)

    /** The band reply [d] (bytes after the ID): the registers by [WalkPlay.parseBand], the type name and the enabled rule as the JavaScript has them. */
    private fun wpParseBand(d: ByteArray): Parsed {
        val b = WalkPlay.parseBand(byteArrayOf(WalkPlay.REPORT_ID.toByte()) + d)
        val r = b.registers
        val uninit = r.freq == 0xFFFF && r.q256 == 0xFFFF && r.gain256 == -1
        val type = d[33].toInt() and 255
        return Parsed(uninit, !uninit && type in 1..5 && r.q256 > 0 && r.freq in 1..24000, Band(u(d[4]), typeName(WP_TYPES, type.toLong()), r.freq.toLong(), b.gainDb, b.q,
            !(uninit || type == 0 || r.freq == 0 || r.freq == 0xFFFF || b.q == 0.0)))
    }

    internal fun wpBandReply(index: Int): (ByteArray) -> Boolean = { d -> d.size >= 36 && u(d[0]) == WalkPlay.READ && u(d[1]) == WalkPlay.CMD_PEQ && u(d[4]) == index }
    internal fun wpSimpleReply(cmd: Int, minSize: Int): (ByteArray) -> Boolean = { d -> d.size >= minSize && u(d[0]) == WalkPlay.READ && u(d[1]) == cmd }

    private fun readWalkPlay(link: Link, acc: Acc) {
        val moondrop = acc.vid == UnknownProbe.VID_MOONDROP
        val v = link.ask("VERSION", wp(WalkPlay.READ, WalkPlay.CMD_VERSION, 0), wpSimpleReply(WalkPlay.CMD_VERSION, 3))
        if (v != null) {
            acc.answered = true
            ascii(v, 3, if (moondrop) 16 else 6).takeIf { it.isNotEmpty() }?.let { acc.firmware = it }
        }
        val raws = ArrayList<Pair<Int, ByteArray>>()
        var preRaw: Double? = null
        var slotConsistent = true
        if (moondrop) {
            val slotReply: (ByteArray) -> Boolean = { d -> d.size >= 4 && u(d[0]) == WalkPlay.READ && u(d[1]) == MoondropCodec.CMD_EQ_ACTIVE && u(d[2]) == 0 }
            val slotFrame = wp(WalkPlay.READ, MoondropCodec.CMD_EQ_ACTIVE, 0)
            val idx = link.ask("SLOT", slotFrame, slotReply)
            if (idx != null) { acc.answered = true; acc.slot = u(idx[3]) }
            if (!acc.answered) return
            for (m in 0 until 10) {
                val md = link.ask("BAND$m", wp(WalkPlay.READ, WalkPlay.CMD_PEQ, MOONDROP_BAND_LEN, 0, m, 0), wpBandReply(m)) ?: break
                if (m == 0 && acc.slot == null) acc.slot = u(md[35])
                val p = wpParseBand(md)
                if (!p.real) break
                if (u(md[35]) != acc.slot) slotConsistent = false
                acc.bands += p.band
                raws += m to md.copyOfRange(0, minOf(md.size, 37))
            }
            val preGain = link.ask("PRE_GAIN", wp(WalkPlay.READ, MoondropCodec.CMD_PRE_GAIN, 0), wpSimpleReply(MoondropCodec.CMD_PRE_GAIN, 5))
                ?: link.ask("PREAMP", wp(WalkPlay.READ, WalkPlay.CMD_GLOBAL_GAIN, 0), wpSimpleReply(WalkPlay.CMD_GLOBAL_GAIN, 5))
            if (preGain != null) { preRaw = WalkPlay.jsRound(i16le(preGain, 3) / 256.0 * 100) / 100; acc.preampDb = preRaw }
            // the MOONDROP Position (issue 66): the global gain `80 03 00` is asked too when the pre-gain answered, so the report holds both (the reply goes into the frames only; the preamp stays the pre-gain)
            if (link.plan.positionRead && preGain != null && link.frames.none { it.op == "PREAMP" }) link.ask("GLOBAL_GAIN", wp(WalkPlay.READ, WalkPlay.CMD_GLOBAL_GAIN, 0), wpSimpleReply(WalkPlay.CMD_GLOBAL_GAIN, 5))
            if (idx != null) {
                val closing = link.ask("SLOT", slotFrame, slotReply)
                slotConsistent = slotConsistent && closing != null && u(closing[3]) == acc.slot
            }
        } else {
            if (v == null) return
            val first = link.ask("SLOT", wp(WalkPlay.READ, WalkPlay.CMD_PEQ, 0), wpBandReply(0))
            if (first != null) {
                val p0 = wpParseBand(first)
                acc.slot = u(first[35])
                if (p0.real) {
                    acc.bands += p0.band
                    raws += 0 to first.copyOfRange(0, minOf(first.size, 37))
                    for (i in 1 until 10) {
                        val d = link.ask("BAND$i", wp(WalkPlay.READ, WalkPlay.CMD_PEQ, 0, 0, i, 0), wpBandReply(i)) ?: break
                        val p = wpParseBand(d)
                        if (!p.real) break
                        acc.bands += p.band
                        raws += i to d.copyOfRange(0, minOf(d.size, 37))
                    }
                }
            }
            val pre = link.ask("PREAMP", wp(WalkPlay.READ, WalkPlay.CMD_GLOBAL_GAIN, 0), wpSimpleReply(WalkPlay.CMD_GLOBAL_GAIN, 5))
            if (pre != null) { preRaw = (if (u(pre[4]) > 127) u(pre[4]) - 256 else u(pre[4])).toDouble(); acc.preampDb = preRaw }
        }
        acc.bandCount = acc.bands.size
        acc.complete = acc.slot != null && acc.bands.size >= 1 && preRaw != null && slotConsistent
        acc.backup = WalkPlayBackup(acc.vid, acc.slot, acc.firmware, preRaw, raws)
    }

    /** The length byte of the Moondrop band query: 24 (`80 09 18 00 i 00`). */
    internal const val MOONDROP_BAND_LEN = 0x18

    // ---- KT Micro -----------------------------------------------------------------------------------------------------------------------------------------------

    internal fun ktReply(reg: Int): (ByteArray) -> Boolean = { d -> d.size >= 10 && u(d[0]) == reg && u(d[4]) == KtMicroCodec.READ }
    internal fun ktRead(reg: Int): ByteArray = KtMicroCodec.readRegister(reg).payload
    internal fun regName(reg: Int) = "REG_" + hex2(reg)

    /** The channel flags (0x01) did not answer and the digital gain register 0x66 holds something other than 0 in its first two bytes: the digital DAC gain is not known, and Contour's KT send refuses to write. */
    internal fun ktGainUnknown(regs: Map<Int, List<Int>>): Boolean = 0x01 !in regs && (regs[0x66]?.take(2)?.any { it != 0 } == true)

    /**
     * The registers 0x24 and 0x26-0x2F of a KT unit hold text, not an EQ: every non-zero byte of them is a printable ASCII character (0x20-0x7E) and there are at least four. The Kiwi Ears S-Link keeps its name and a date there (issue 28:
     * 0x24 "2026", 0x26 "0935", 0x2C-0x2F "Kiwi Ears S-Link"), the Tangzu HE-ZBSM too (issue 30: "3302", "2605", "15", "HE-Z", "BSM"). A unit that holds bands has the EQ switch at 0x24 (0-3: a control byte, never printable) and Q and gain words with a
     * byte above 0x7E or below 0x20 in them somewhere, so no unit of the repo's records and proven logs and none of the reports 12, 32, 37, 39 and 50 is taken for text; a switch byte is enough to say no.
     */
    internal fun ktRegistersAreText(regs: Map<Int, List<Int>>): Boolean {
        var characters = 0
        for ((reg, value) in regs) {
            if (reg != 0x24 && reg !in 0x26..0x2F) continue
            for (b in value) {
                if (b == 0) continue
                if (b < 0x20 || b > 0x7E) return false
                characters++
            }
        }
        return characters >= 4
    }

    /** The registers 0x34-0x3F the S-Link read and the extra read of a text unit ask, in this order; the S-Link's skips 0x3E, which is never touched ([KtMicroCatalog.kt3016Map]). */
    private val KT_EXTRA_REGISTERS = 0x34..0x3F

    /** The registers the PJ3 read asks: its switch 0x34 and the six pairs 0x35-0x40 ([KtMicroCatalog.kt1132Map]), none skipped (0x3E is its Q of band 4). */
    private val KT_EXTRA_REGISTERS_1132 = 0x34..0x40

    private fun readKt(link: Link, acc: Acc) {
        val plan = link.plan
        val regs = LinkedHashMap<Int, List<Int>>()
        fun value(d: ByteArray) = (6..9).map { u(d[it]) }
        if (plan.row === UnknownProbe.cm991) link.note("The KT read has no slot or preamp register. 0x66 is digital DAC gain.")
        val sw = link.ask(regName(0x24), ktRead(0x24), ktReply(0x24)) ?: return
        acc.answered = true
        regs[0x24] = value(sw)
        var all = true
        for (r in 0x26..0x2F) {
            val d = if (all) link.ask(regName(r), ktRead(r), ktReply(r)) else null
            if (d == null) { all = false; continue }
            regs[r] = value(d)
        }
        // registers that hold text are no bands: whatever 0x24-0x2F say stays in the frames of the report
        val text = ktRegistersAreText(regs)
        val ktMap = plan.ktMap
        val mapped = ktMap != null
        if (mapped || (text && plan.ktTextRead)) {
            // the S-Link's and the PJ3's switch and bands (and what an unknown text unit holds there): reads only; two silent registers in a row end it
            var misses = 0
            for (r in if (plan.kt1132) KT_EXTRA_REGISTERS_1132 else KT_EXTRA_REGISTERS) {
                if (misses >= 2 || (plan.kt3016 && r == 0x3E)) continue
                val d = link.ask(regName(r), ktRead(r), ktReply(r))
                if (d == null) { misses++; continue }
                misses = 0
                regs[r] = value(d)
            }
        }
        val fw = link.ask(regName(0x04), ktRead(0x04), ktReply(0x04))
        if (fw != null) { ascii(fw, 6, 10).takeIf { it.length >= 2 }?.let { acc.firmware = it }; regs[0x04] = value(fw) }
        val dg = link.ask(regName(0x66), ktRead(0x66), ktReply(0x66))
        if (dg != null) regs[0x66] = value(dg)
        // the channel flags: with them the digital DAC gain is known; a unit that does not answer and holds a nonzero 0x66 cannot be written to by Contour (sends are refused), which the report says
        val fl = link.ask(regName(0x01), ktRead(0x01), ktReply(0x01))
        if (fl != null) regs[0x01] = value(fl)
        else if (dg != null && ktGainUnknown(regs)) link.note("channel flags (0x01) not answered and 0x66 is not zero: the digital DAC gain is not known")
        val map = ktMap ?: KtMicroCatalog.kt0211
        if (text && !mapped) link.note("registers 0x24-0x2F hold text, not bands: no band is read")
        if (plan.kt3016) link.note("bands read at the KT_3016L registers: switch 0x34, bands 0x35-0x3D and 0x3F")
        if (plan.kt1132) link.note("bands read at the KT0231H registers: switch 0x34, bands 0x35-0x40")
        // [KtMicroCatalog.KT_TYPE8_READ_TESTER]: a type byte of 8..15 whose low three bits are a type of the KT map is "8 + type" (the WalkPlay page's `8 + (7 and type)`); the registers of the backup stay as the DAC gave them
        val type8Bands = ArrayList<Int>()
        if (!text || mapped) for (i in map.bands.indices) {
            val gf = regs[map.bands[i].gainFrequency]; val qt = regs[map.bands[i].qType]
            if (gf == null || qt == null) break
            val gfb = gf.map { it.toByte() }.toByteArray(); val qtb = qt.map { it.toByte() }.toByteArray()
            val freq = u16le(gfb, 2); val q = u16le(qtb, 0) / 1000.0
            val code = if (plan.ktType8) KtMicroCodec.type8Code(qt[2]) else qt[2]
            if (code != qt[2]) type8Bands += i
            acc.bands += Band(i, typeName(KT_TYPES, code.toLong()), freq.toLong(), i16le(gfb, 0) / 10.0, q, freq > 0 && q > 0)
        }
        if (type8Bands.isNotEmpty()) link.note("type byte had bit 8 (8 + type, as the WalkPlay page writes it) on band ${type8Bands.joinToString(",")}: read as the type")
        acc.bandCount = if (text && !mapped) null else acc.bands.size
        acc.complete = if (text && !mapped) false else if (mapped) map.enableRegister in regs && acc.bands.size == map.bands.size else all && acc.bands.size == map.bands.size
        acc.backup = KtBackup(acc.vid, acc.firmware, regs.entries.sortedBy { it.key }.map { it.key to it.value })
    }

    // ---- Moondrop Echo-BP (read only) ---------------------------------------------------------------------------------------------------------------------------

    /**
     * The Echo-BP read, the MOONDROP Hub's own ([EchoBpCodec]): the firmware (`80 0C 00`), the 32 bands (`80 09 02 00 i`) and the pre-gain (`80 23 00`), each at most [UnknownProbe.MAX_ATTEMPTS] times, at least [EchoBpCodec.GAP_MS] apart; every reply goes into the frames as it
     * came (a reply that is not the answer to the band asked is kept there too, [Link.ask] with keepOther). The bands are decoded as the Hub does (frequency u16 at 27, Q and gain Q8.8 at 29 and 31, the type at 33) and not judged: a band of any value is a band of the report, a type that
     * the Hub does not list is `TYPE_n`. The reply carries the index of its band, which the Hub does not check: when it is another one, a note says so and the band keeps the index asked. Nothing is written: [Result.backup] stays null and [Result.complete] false, so the write test is never offered ([UnknownTest.NOT_RESTORABLE]).
     */
    private fun readEchoBp(link: Link, acc: Acc) {
        link.note("Moondrop Echo-BP, read only: OP 0x80 frames of the MOONDROP Hub, no write")
        fun gap() = link.port.pause(EchoBpCodec.GAP_MS)
        val v = link.ask("VERSION", EchoBpCodec.versionQuery(), true, EchoBpCodec::isVersionReply)
        if (v != null) {
            acc.answered = true
            // the Hub's `nr(n, He, Ze(n, He - 1))`: the text is the bytes from 3 on, as many as the LEN byte says (the rest of the report when it says none)
            ascii(v, 3, 3 + (u(v[2]).takeIf { it in 1..60 } ?: 32)).takeIf { it.isNotEmpty() }?.let { acc.firmware = it }
        }
        var mismatched = false
        for (i in 0 until EchoBpCodec.BAND_COUNT) {
            gap()
            val d = link.ask("BAND$i", EchoBpCodec.bandQuery(i), true, EchoBpCodec::isBandReply) ?: break
            acc.answered = true
            val b = EchoBpCodec.parseBand(d)
            if (b.echoedIndex != i && !mismatched) { mismatched = true; link.note("BAND$i answered with the index ${b.echoedIndex}") }
            acc.bands += Band(i, typeName(EchoBpCodec.TYPES, b.type.toLong()), b.frequencyHz.toLong(), WalkPlay.jsRound(b.gainDb * 100) / 100, WalkPlay.jsRound(b.q * 1000) / 1000, b.type in 1..5 && b.frequencyHz > 0 && b.qQ8 > 0)
        }
        gap()
        val pre = link.ask("PRE_GAIN", EchoBpCodec.preGainQuery(), true, EchoBpCodec::isPreGainReply)
        if (pre != null) { acc.answered = true; acc.preampDb = WalkPlay.jsRound(EchoBpCodec.parsePreGainQ8(pre) / 256.0 * 100) / 100 }
        acc.bandCount = if (acc.bands.isEmpty()) null else acc.bands.size
    }

    // ---- FiiO ---------------------------------------------------------------------------------------------------------------------------------------------------

    internal fun fiioReply(cmd: Int, dataLen: Int, extra: ((ByteArray) -> Boolean)? = null): (ByteArray) -> Boolean = { d ->
        d.size >= dataLen + 8 && u(d[0]) == 0xBB && u(d[1]) == 0x0B && u(d[4]) == cmd && u(d[5]) == dataLen && u(d[dataLen + 7]) == 0xEE && (extra?.invoke(d) ?: true)
    }

    private fun readFiio(link: Link, acc: Acc, snowsky: Boolean) {
        // The link's codec: the KA15 record's (checksum frames: sequence 0, 1, 2 ... and the CRC, as the web app's frames) with room for the 20 bands the JavaScript reads
        val codec = link.fiio
        val s = link.ask("SLOT", codec.querySlot().payload(), fiioReply(FiioCodec.SLOT, 1)) ?: return
        acc.answered = true
        val slot = u(s[6])
        acc.slot = slot
        val isBypass = slot == 10 || slot == 11 || slot == 240
        val c = link.ask("COUNT", codec.queryCount().payload(), fiioReply(FiioCodec.COUNT, 1))
        val count = if (c != null) u(c[6]) else -1
        val plainPre = fiioReply(FiioCodec.PREAMP, 2)
        val countReply = fiioReply(FiioCodec.COUNT, 1)
        // on a bypass slot the DAC may answer the preamp read with a count of 0 ("no EQ active")
        val preMatch: (ByteArray) -> Boolean = { d -> plainPre(d) || (isBypass && countReply(d) && u(d[6]) == 0) }
        val pre = link.ask("PREAMP", codec.queryPreamp().payload(), preMatch)
        var preTenths: Int? = null
        var bypassNoEq = false
        if (pre != null) {
            if (u(pre[4]) == FiioCodec.COUNT) { preTenths = 0; acc.preampDb = 0.0; bypassNoEq = true }
            else { preTenths = i16be(pre, 6); acc.preampDb = preTenths / 10.0 }
        }
        val raws = ArrayList<FiioRawBand>()
        var ok = if (bypassNoEq) count in 0..UnknownProbe.FIIO_MAX_BANDS else count in 1..UnknownProbe.FIIO_MAX_BANDS
        var i = 0
        while (ok && !bypassNoEq && i < count) {
            val index = i
            val b = link.ask("BAND$i", codec.queryBand(i).payload(), fiioReply(FiioCodec.BAND, 8) { d -> u(d[6]) == index })
            if (b == null) { ok = false; break }
            val gainTenths = i16be(b, 7); val freq = u16be(b, 9); val qh = u16be(b, 11); val type = u(b[13])
            acc.bands += Band(i, typeName(FIIO_TYPES, type.toLong()), freq.toLong(), gainTenths / 10.0, qh / 100.0, freq > 0)
            raws += FiioRawBand(i, gainTenths, freq, qh, type)
            i++
        }
        val closing = link.ask("SLOT", codec.querySlot().payload(), fiioReply(FiioCodec.SLOT, 1))
        acc.bandCount = if (count >= 0) count else null
        if (snowsky) {
            // The SnowSky family (Tiny A and B): the slot query is right on a stock preset and Close EQ, and on a USER slot it answers a boot value or the last band index (the proven logs of the Tiny A and Melody). The slot is
            // known only when the query says the same before and after the bands and it is a stock preset (0-6) or Close EQ (240); anything else is a USER slot of unknown number, which the write test finds by reading the banks.
            val stable = closing != null && u(closing[6]) == slot
            val known = stable && (slot in 0..6 || slot == 240)
            if (!known) {
                acc.slot = null; acc.slotStale = true
                link.note("the active slot is not known: on a USER slot the slot query answers a boot value or the last band index")
            }
            acc.complete = ok && preTenths != null && closing != null
        } else acc.complete = ok && preTenths != null && closing != null && u(closing[6]) == slot
        acc.backup = FiioBackup(acc.vid, slot, count, preTenths, raws)
    }

    // ---- Moondrop gen 1 -----------------------------------------------------------------------------------------------------------------------------------------

    private fun gen1Reply(cmd: Int, arg: Long? = null): (ByteArray) -> Boolean = { d -> d.size == MoondropGen1Codec.PAYLOAD_BYTES && u(d[3]) == cmd && (u(d[4]) and 0x80) != 0 && (arg == null || u32le(d, 13) == arg) }

    private fun readGen1(link: Link, acc: Acc) {
        val p = link.ask("PRESET", MoondropGen1Codec.presetQuery().payload, gen1Reply(MoondropGen1Codec.CMD_PRESET))
        if (p == null) { link.note("moondrop-gen1-control-pipe"); return }
        acc.answered = true
        acc.complete = gen1Eq(acc, p) { n -> link.ask("BAND$n", MoondropGen1Codec.bandQuery(n).payload, gen1Reply(MoondropGen1Codec.CMD_BAND_READ, n.toLong())) }
    }

    /** The preset of its reply [p] (null = not read) and the bands 1-9 as [band] brings them, up to the first it does not; true when all nine were read. */
    private fun gen1Eq(acc: Acc, p: ByteArray?, band: (n: Int) -> ByteArray?): Boolean {
        val preset = p?.let { u32le(it, 13) }
        if (preset != null && preset <= 255) acc.slot = preset.toInt()
        val raws = ArrayList<Gen1RawBand>()
        for (n in 1..9) {
            val d = band(n) ?: break
            var gain = u(d[29]) or (u(d[30]) shl 8) or (u(d[31]) shl 16)
            if (gain and 0x800000 != 0) gain -= 0x1000000
            val f = u32le(d, 17); val qRaw = u32le(d, 21); val type = u32le(d, 25)
            acc.bands += Band(n - 1, typeName(GEN1_TYPES, type), f, gain.toDouble(), Math.floor(qRaw / 256.0 * 1000 + 0.5) / 1000, f > 0)
            raws += Gen1RawBand(n - 1, f, qRaw, type, gain)
        }
        acc.bandCount = acc.bands.size
        acc.backup = Gen1Backup(acc.vid, acc.slot, raws)
        return raws.size == 9
    }

    // ---- Synaptics CAPE -----------------------------------------------------------------------------------------------------------------------------------------

    /** The error code of a CAPE reply, or null: its bytes 1-2 are the length in dwords as a signed number, and below zero they are the error (fwupd `FuSynapticsCapeError`, -1056 = the command is not supported). */
    private fun capeError(d: ByteArray): Int? = i16le(d, 1).takeIf { it < 0 }

    /**
     * True when the band fields of a band reply are all zero: frequency (u32 at 17), Q (u32 at 21), type (u32 at 25) and gain (the three bytes at 29-31). A firmware that has the command handler but no band table answers every band so
     * (the Audiocular D07, issue 45: bytes 14-37 with the report ID, offsets 13-36 without it, all zero).
     */
    private fun capeBandEmpty(d: ByteArray): Boolean = u32le(d, 17) == 0L && u32le(d, 21) == 0L && u32le(d, 25) == 0L && (29..31).all { d[it] == 0.toByte() }

    /**
     * The answer to [cmd]: a whole report that repeats the command with the reply bit, and either an error or - for a band - the number asked for, or an empty band (the number asked for or 0, every band field zero: the answer of a
     * firmware without a band table).
     */
    private fun capeReply(cmd: Int, arg: Long? = null): (ByteArray) -> Boolean = { d ->
        gen1Reply(cmd)(d) && (capeError(d) != null || gen1Reply(cmd, arg)(d) || (cmd == MoondropGen1Codec.CMD_BAND_READ && u32le(d, 13) == 0L && capeBandEmpty(d)))
    }

    /**
     * The version (it proves the channel), the active preset and the bands, the last two with the gen-1 frames. Whether this firmware has the EQ commands is the question, so the preset and band 1 are asked whatever came before
     * them, and an error is an answer: its frame carries the reply and a note its code. The bands end at the first that is not read. So does an empty band (every band field zero): the frame keeps the bytes that came, a note says
     * `BANDn answered with an empty band`, the band is not added and the DAC counts as answered. The band reply of the Audiocular D07 is built from the description of the reporter of issue 45 (all fields zero), not from copied
     * bytes: that issue quotes only the PRESET frame word for word.
     */
    private fun readCape(link: Link, acc: Acc) {
        fun ask(op: String, data: ByteArray, cmd: Int, arg: Long? = null): ByteArray? {
            val d = link.ask(op, data, keepOther = true, match = capeReply(cmd, arg)) ?: return null
            acc.answered = true
            val error = capeError(d) ?: return d
            link.note("$op answered with error $error")
            return null
        }
        // the version is the lowest byte of each of the four dwords (fwupd fu_synaptics_cape_device_setup_version)
        ask("VERSION", MoondropGen1Codec.payload(UnknownProbe.CAPE_VERSION, MoondropGen1Codec.FLAG_READ), UnknownProbe.CAPE_VERSION)?.let { v -> acc.firmware = (0..3).joinToString(".") { u(v[9 + 4 * it]).toString() } }
        val p = ask("PRESET", MoondropGen1Codec.presetQuery().payload, MoondropGen1Codec.CMD_PRESET)
        val all = gen1Eq(acc, p) { n ->
            ask("BAND$n", MoondropGen1Codec.bandQuery(n).payload, MoondropGen1Codec.CMD_BAND_READ, n.toLong())?.takeUnless { d -> capeBandEmpty(d).also { if (it) link.note("BAND$n answered with an empty band") } }
        }
        acc.complete = p != null && all
        if (!acc.answered) { acc.bandCount = null; acc.backup = null }
    }

    /**
     * Reads the whole EQ of the device [plan] matched, over [port]. Never throws: what a failure leaves is in the result and its [Result.notes].
     */
    fun read(plan: UnknownProbe.Plan, port: ProbePort, fiioSnowsky: Boolean = false): Result = readLink(Link(plan, port), fiioSnowsky)

    /** The read on [link] (the write test reads on its own strict link, so the frame sequence of a FiiO runs on over the whole session). */
    internal fun readLink(link: Link, fiioSnowsky: Boolean = false): Result {
        val plan = link.plan
        val acc = Acc(plan.family, plan.vid)
        // the MOONDROP Position (issue 66) is told apart in the report by this first note: its family label is the WalkPlay row's
        if (plan.positionRead) link.note("MOONDROP Position 35D8:0123, read only test: Dawn Pro 2 read frames, no write")
        try {
            when (plan.family) {
                UnknownProbe.Family.WALKPLAY -> readWalkPlay(link, acc)
                UnknownProbe.Family.KT_MICRO -> readKt(link, acc)
                UnknownProbe.Family.FIIO -> readFiio(link, acc, fiioSnowsky)
                UnknownProbe.Family.MOONDROP_GEN1 -> readGen1(link, acc)
                UnknownProbe.Family.SYNAPTICS_CAPE -> readCape(link, acc)
                UnknownProbe.Family.MOONDROP_GEN2_READ -> readEchoBp(link, acc)
            }
        } catch (e: Exception) {
            // a reply that does not parse (too short for its field, say): the read ends here, what was read stays
            acc.complete = false
            link.note("a reply could not be read: ${e.javaClass.simpleName}")
        }
        val bands = acc.bands.toList()
        return Result(
            plan.family, plan.vid, acc.answered, acc.firmware, acc.slot, slotLabel(plan.family, plan.vid, acc.slot), acc.preampDb, acc.bandCount, bands,
            acc.complete, acc.backup, link.frames.toList(), link.notes.toList(), acc.slotStale,
        )
    }
}
