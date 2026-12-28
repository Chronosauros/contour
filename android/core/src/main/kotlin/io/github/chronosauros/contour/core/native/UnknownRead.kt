package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.family.moondrop.MoondropCodec
import io.github.chronosauros.contour.family.ktmicro.KtCodec as KtMicroCodec
import io.github.chronosauros.contour.family.walkplay.CayinRu3
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import io.github.chronosauros.contour.core.Discovery

/**
 * The transport of [UnknownRead], one report out and one in; no Android types. The app's [ProbePort] is the HID interface [UnknownProbe.plan] matched.
 */
interface ProbePort {
    /**
     * Sends [wire] (the report with its ID first, zero padded to the descriptor's Output size, already checked by [UnknownProbe.validate]) ONCE and waits up to [timeoutMs] for the first input report
     * of the same report ID that [match] accepts ([match] sees the bytes after the ID). Returns those bytes, or null for silence. A transport failure is an exception.
     */
    fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray?

    /**
     * Waits until the input has been quiet for [quietMs] (anything that arrives meanwhile is dropped, at most one second in all). The SnowSky exchange rules ([FiioMelodyExchange]) quarantine input a failed or earlier session
     * left behind before the first request of a new connection; the default does nothing.
     */
    fun settle(quietMs: Long) {}

    /** Sends [wire] ONCE and waits for nothing (a write without an acknowledgement). */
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
    /** Cayin RU3: the mode that was on and the ten 33-byte band bodies of Custom PEQ, byte for byte. */
    class Ru3Backup(override val vid: Int, val mode: Int, val firmware: String?, val bands: List<ByteArray>) : Backup
    class KtBackup(override val vid: Int, val firmware: String?, val registers: List<Pair<Int, List<Int>>>) : Backup
    class FiioBackup(override val vid: Int, val slot: Int, val count: Int, val preampTenths: Int?, val bands: List<FiioRawBand>) : Backup
    class FiioRawBand(val i: Int, val gainTenths: Int, val freq: Int, val qHundredths: Int, val type: Int)
    class Gen1Backup(override val vid: Int, val slot: Int?, val bands: List<Gen1RawBand>) : Backup
    class Gen1RawBand(val i: Int, val freq: Long, val qRaw: Long, val type: Long, val gainDb: Int)

    /**
     * The read. [answered]: the device answered at least one frame of its family. [slot] and [slotLabel] (null = no label for that index) are the active slot; [bandCount] null = not read;
     * [complete]: the JavaScript's rule (a slot, at least one band, the preamp and a consistent slot for WalkPlay; all five bands for KT; the count, the bands, the preamp and an equal closing slot for
     * FiiO; all nine bands for gen 1), the condition of a safe write test in the next stage. [backup] is null while nothing answered. [frames] every frame exchanged.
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

    private const val MAX_NOTES = 8

    internal fun u(b: Byte) = b.toInt() and 255
    internal fun u16le(d: ByteArray, i: Int) = u(d[i]) or (u(d[i + 1]) shl 8)
    internal fun u16be(d: ByteArray, i: Int) = (u(d[i]) shl 8) or u(d[i + 1])
    internal fun i16le(d: ByteArray, i: Int): Int = u16le(d, i).let { if (it > 32767) it - 65536 else it }
    internal fun i16be(d: ByteArray, i: Int): Int = u16be(d, i).let { if (it > 32767) it - 65536 else it }
    internal fun u32le(d: ByteArray, i: Int): Long = (u(d[i]).toLong()) or (u(d[i + 1]).toLong() shl 8) or (u(d[i + 2]).toLong() shl 16) or (u(d[i + 3]).toLong() shl 24)
    internal fun hex2(n: Int) = hexWord(n)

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
    internal fun typeName(table: Map<Int, String>, code: Long): String = (if (code in 0..Int.MAX_VALUE) table[code.toInt()] else null) ?: "TYPE_$code"

    private val WP_TYPES = mapOf(1 to "LOW_SHELF", 2 to "PEAK", 3 to "HIGH_SHELF", 4 to "LOW_PASS", 5 to "HIGH_PASS")
    internal val KT_TYPES = mapOf(0 to "PEAK", 3 to "LOW_SHELF", 4 to "HIGH_SHELF")
    internal val FIIO_TYPES = mapOf(0 to "PEAK", 1 to "LOW_SHELF", 2 to "HIGH_SHELF", 3 to "BAND_PASS", 4 to "LOW_PASS", 5 to "HIGH_PASS", 6 to "ALL_PASS")
    internal val GEN1_TYPES = mapOf(0 to "PEAK", 1 to "LOW_SHELF", 2 to "HIGH_SHELF")

    /** The slot label of the index, as the page shows it (null = none): FiiO USER1.., Moondrop PEQ, WalkPlay and gen 1 Custom. */
    internal fun slotLabel(family: UnknownProbe.Family, vid: Int, slot: Int?): String? = when {
        slot == null -> null
        vid == CayinRu3.VID -> CayinRu3.MODES[slot]
        family == UnknownProbe.Family.FIIO -> when (slot) { 7 -> "USER1"; in 160..169 -> "USER" + (slot - 159); else -> null }
        family == UnknownProbe.Family.WALKPLAY -> if (vid == UnknownProbe.VID_MOONDROP) (if (slot == 7 || slot == 9) "PEQ" else null) else (if (slot == 0) "Custom" else null)
        family == UnknownProbe.Family.MOONDROP_GEN1 -> if (slot == 0) "Custom" else null
        else -> null
    }

    /** What the drivers collect; [Result] is made of it. */
    internal class Acc(val family: UnknownProbe.Family, val vid: Int) {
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
        /** A Cayin RU3 may lose about one read in ten, so it is asked more often. */
        private val attempts = if (plan.row === UnknownProbe.ru3) CayinRu3.READ_ATTEMPTS else UnknownProbe.MAX_ATTEMPTS
        /** FiiO frame builder of this link: one codec, so the sequence byte counts 0, 1, 2 ... over every frame of the link, reads and writes alike (the JavaScript's `link.seq`). The KA15 record's config (checksum frames) with room for 20 bands. */
        val fiio: FiioCodec by lazy { FiioCodec(Discovery.fiio("fiio-ka15").copy(maxFilters = UnknownProbe.FIIO_MAX_BANDS)) }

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
            for (attempt in 0 until attempts) {
                val wire = try { plan.wire(data) } catch (e: IllegalArgumentException) { if (strict) throw e; stop("$op refused: ${e.message}"); return null }
                try { rx = port.exchange(wire, UnknownProbe.REPLY_TIMEOUT_MS, safe) } catch (e: Exception) { if (strict) throw e; stop("$op: transport error"); break }
                if (rx != null) break
            }
            frames += Frame(op, data, rx ?: other)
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
            frames += Frame(op, data, rx)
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

    // ---- FiiO ---------------------------------------------------------------------------------------------------------------------------------------------------

    internal fun fiioReply(cmd: Int, dataLen: Int, extra: ((ByteArray) -> Boolean)? = null): (ByteArray) -> Boolean = { d ->
        d.size >= dataLen + 8 && u(d[0]) == 0xBB && u(d[1]) == 0x0B && u(d[4]) == cmd && u(d[5]) == dataLen && u(d[dataLen + 7]) == 0xEE && (extra?.invoke(d) ?: true)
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
                UnknownProbe.Family.WALKPLAY -> if (plan.row === UnknownProbe.ru3) ProbeCayinRu3.read(link, acc) else readWalkPlay(link, acc)
                UnknownProbe.Family.KT_MICRO -> ProbeReaders.readKt(link, acc)
                UnknownProbe.Family.FIIO -> ProbeReaders.readFiio(link, acc, fiioSnowsky)
                UnknownProbe.Family.MOONDROP_GEN1 -> ProbeReaders.readGen1(link, acc)
                UnknownProbe.Family.SYNAPTICS_CAPE -> ProbeReaders.readCape(link, acc)
                UnknownProbe.Family.MOONDROP_GEN2_READ -> ProbeReaders.readEchoBp(link, acc)
            }
        } catch (e: Exception) {
            // a reply that does not parse (too short for its field, say): the read ends here, what was read stays
            acc.complete = false
            link.note("a reply could not be read: ${(e::class.simpleName ?: "Exception")}")
        }
        val bands = acc.bands.toList()
        return Result(
            plan.family, plan.vid, acc.answered, acc.firmware, acc.slot, slotLabel(plan.family, plan.vid, acc.slot), acc.preampDb, acc.bandCount, bands,
            acc.complete, acc.backup, link.frames.toList(), link.notes.toList(), acc.slotStale,
        )
    }
}

internal fun hexWord(value: Int, width: Int = 2) = value.toUInt().toString(16).padStart(width, '0').uppercase()
