package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.native.UnknownRead.Acc
import io.github.chronosauros.contour.core.native.UnknownRead.Band
import io.github.chronosauros.contour.core.native.UnknownRead.FIIO_TYPES
import io.github.chronosauros.contour.core.native.UnknownRead.FiioBackup
import io.github.chronosauros.contour.core.native.UnknownRead.FiioRawBand
import io.github.chronosauros.contour.core.native.UnknownRead.GEN1_TYPES
import io.github.chronosauros.contour.core.native.UnknownRead.Gen1Backup
import io.github.chronosauros.contour.core.native.UnknownRead.Gen1RawBand
import io.github.chronosauros.contour.core.native.UnknownRead.KT_TYPES
import io.github.chronosauros.contour.core.native.UnknownRead.KtBackup
import io.github.chronosauros.contour.core.native.UnknownRead.Link
import io.github.chronosauros.contour.core.native.UnknownRead.Result
import io.github.chronosauros.contour.core.native.UnknownRead.ascii
import io.github.chronosauros.contour.core.native.UnknownRead.fiioReply
import io.github.chronosauros.contour.core.native.UnknownRead.i16be
import io.github.chronosauros.contour.core.native.UnknownRead.i16le
import io.github.chronosauros.contour.core.native.UnknownRead.ktGainUnknown
import io.github.chronosauros.contour.core.native.UnknownRead.ktRead
import io.github.chronosauros.contour.core.native.UnknownRead.ktRegistersAreText
import io.github.chronosauros.contour.core.native.UnknownRead.ktReply
import io.github.chronosauros.contour.core.native.UnknownRead.regName
import io.github.chronosauros.contour.core.native.UnknownRead.typeName
import io.github.chronosauros.contour.core.native.UnknownRead.u
import io.github.chronosauros.contour.core.native.UnknownRead.u16be
import io.github.chronosauros.contour.core.native.UnknownRead.u16le
import io.github.chronosauros.contour.core.native.UnknownRead.u32le
import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec as MoondropGen1Codec
import io.github.chronosauros.contour.family.ktmicro.KtCodec as KtMicroCodec
import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay

internal object ProbeReaders {
    /** The registers 0x34-0x3F the S-Link read and the extra read of a text unit ask, in this order; the S-Link's skips 0x3E, which is never touched ([KtRegisterMap.kt3016]). */
    private val KT_EXTRA_REGISTERS = 0x34..0x3F

    fun readKt(link: Link, acc: Acc) {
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
        val mapped = plan.ktMap != null
        if (mapped || (text && plan.ktTextRead)) {
            // the S-Link's switch and bands (and what an unknown text unit holds there): reads only; two silent registers in a row end it
            var misses = 0
            for (r in if (plan.ktMap == KtRegisterMap.kt0231h) 0x34..0x40 else KT_EXTRA_REGISTERS) {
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
        val map = plan.ktMap ?: KtRegisterMap.standard
        if (text && !mapped) link.note("registers 0x24-0x2F hold text, not bands: no band is read")
        if (map == KtRegisterMap.kt0231h) link.note("bands read at the KT0231H registers: switch 0x34, bands 0x35-0x40")
        if (plan.kt3016) link.note("bands read at the KT_3016L registers: switch 0x34, bands 0x35-0x3D and 0x3F")
        // [UnknownProbe.ktType8ReadEnabled]: a type byte of 8..15 whose low three bits are a type of the KT map is "8 + type" (the WalkPlay page's `8 + (7 and type)`); the registers of the backup stay as the DAC gave them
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
        acc.complete = acc.bands.size == map.bands.size && (if (mapped) map.enableRegister in regs else !text && all)
        acc.backup = KtBackup(acc.vid, acc.firmware, regs.entries.sortedBy { it.key }.map { it.key to it.value })
    }

    // ---- Moondrop Echo-BP (read only) ---------------------------------------------------------------------------------------------------------------------------

    /**
     * The Echo-BP read, the MOONDROP Hub's own ([EchoBpCodec]): the firmware (`80 0C 00`), the 32 bands (`80 09 02 00 i`) and the pre-gain (`80 23 00`), each at most [UnknownProbe.MAX_ATTEMPTS] times, at least [EchoBpCodec.GAP_MS] apart; every reply goes into the frames as it
     * came (a reply that is not the answer to the band asked is kept there too, [Link.ask] with keepOther). The bands are decoded as the Hub does (frequency u16 at 27, Q and gain Q8.8 at 29 and 31, the type at 33) and not judged: a band of any value is a band of the report, a type that
     * the Hub does not list is `TYPE_n`. The reply carries the index of its band, which the Hub does not check: when it is another one, a note says so and the band keeps the index asked. Nothing is written: [Result.backup] stays null and [Result.complete] false, so the write test is never offered ([UnknownTest.NOT_RESTORABLE]).
     */
    fun readEchoBp(link: Link, acc: Acc) {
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

    fun readFiio(link: Link, acc: Acc, snowsky: Boolean) {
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

    fun readGen1(link: Link, acc: Acc) {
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
            acc.bands += Band(n - 1, typeName(GEN1_TYPES, type), f, gain.toDouble(), kotlin.math.floor(qRaw / 256.0 * 1000 + 0.5) / 1000, f > 0)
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
    fun readCape(link: Link, acc: Acc) {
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
}
