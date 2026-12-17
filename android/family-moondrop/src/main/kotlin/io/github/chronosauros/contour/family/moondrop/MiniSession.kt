package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.device.LinkTimeoutException
import io.github.chronosauros.contour.device.ReportKind

internal class MiniSession(
    private val model: MoondropModelSpec,
    private val io: MoondropIo,
    private val checkPlan: (List<MoondropCodec.BandWrite>) -> Unit,
) {
    /**
     * The FreeDSP Mini's read: FreeDSP-Studio's frames byte for byte ([FreeDspMiniCodec.readQueries]): the version `80 0C 01 00`, the eight bands `80 09 03 00 i 00` (the active EQ
     * slot is the slot byte of their replies) and the pre-gain `80 23 00`; never `80 0F 00` or `80 03`. Each query is best effort: a reply that does not come, or does not parse, is logged and leaves that field unknown, and the
     * read returns what came (a query is asked twice at most, as FreeDSP-Studio does). The raw payload of every reply is logged before it is parsed, and the descriptor's report sizes are logged when the port knows them but never
     * required. A band of any slot is taken as the unit reports it: no range, no type table. It throws only when the session is over or the connection fails (an IOException that is not a missing reply).
     */
    suspend fun readMini(): FreeDspMiniCodec.Read = io.guarded {
        require(model.freedspMini) { "readMini is the read of the FreeDSP Mini" }
        val sizes = runCatching { "input ${io.payloadSize(model.reportId, ReportKind.INPUT)}, output ${io.payloadSize(model.reportId, ReportKind.OUTPUT)} payload bytes" }.getOrDefault("sizes not known to this port")
        io.log("FreeDSP Mini read: report 0x${model.reportId.hexByte()}, $sizes")
        var firmware: FreeDspMiniCodec.Firmware? = null
        var preGain: MoondropCodec.Gain? = null
        val bands = ArrayList<FreeDspMiniCodec.Band?>()
        val unanswered = ArrayList<String>()
        for (q in FreeDspMiniCodec.readQueries(model)) {
            val got: Any? = when (q.kind) {
                FreeDspMiniCodec.Kind.VERSION -> miniAsk(q, FreeDspMiniCodec::parseVersion).also { firmware = it }
                FreeDspMiniCodec.Kind.BAND -> miniAsk(q) { FreeDspMiniCodec.parseBand(it, requireNotNull(q.index)) }.also { bands += it }
                FreeDspMiniCodec.Kind.PRE_GAIN -> miniAsk(q, FreeDspMiniCodec::parsePreGain).also { preGain = it }
            }
            if (got == null) unanswered += q.label
        }
        val slots = bands.filterNotNull().map { it.slot }.distinct()
        if (slots.size > 1) io.log("FreeDSP Mini read: the band replies name different slots $slots; the first is taken")
        val slot = slots.firstOrNull()
        io.log("FreeDSP Mini read: firmware ${firmware?.text ?: "unknown"}, active slot ${slot?.let { s -> "$s" + (FreeDspMiniCodec.slotName(s)?.let { " ($it)" } ?: "") } ?: "unknown"}, " +
            "pre-gain ${preGain?.let { "${it.db} dB (raw ${it.rawQ8})" } ?: "unknown"}, ${bands.count { it != null }}/${model.bandCount} bands" + if (unanswered.isEmpty()) "" else "; no valid reply to: ${unanswered.joinToString(", ")}")
        bands.filterNotNull().forEach { b ->
            io.log("FreeDSP Mini band ${b.index}: type code ${b.nativeType} (${b.type?.name ?: "unnamed"}), ${b.frequencyHz} Hz, gain ${b.gainDb} dB (raw ${b.gainQ8}), Q ${b.q} (raw ${b.qQ8}), slot ${b.slot}")
        }
        FreeDspMiniCodec.Read(firmware, slot, bands.toList(), preGain, unanswered)
    }

    /** One FreeDSP Mini query: the frame, the first reply [parse] accepts (the raw payload of each candidate is logged first), asked again once when none comes; null when there is no valid reply. */
    private suspend fun <T : Any> miniAsk(q: FreeDspMiniCodec.Query, parse: (ByteArray) -> T): T? {
        var parsed: T? = null
        var lastLogged: ByteArray? = null
        try {
            io.retryTimeouts(attempts = 2, gapMs = 50) {
                val bytes = io.request(model.reportId, q.payload) { p ->
                    val last = lastLogged
                    if (last == null || !last.contentEquals(p)) { lastLogged = p.copyOf(); io.log("FreeDSP Mini RX ${q.label}: ${p.joinToString(" ") { it.hexByte() }}") }
                    runCatching { parse(p) }.onFailure { io.log("FreeDSP Mini ${q.label}: the reply does not parse (${it.message})") }.isSuccess
                }
                parsed = parse(bytes)
            }
        } catch (e: LinkTimeoutException) {
            io.guard()
            io.log("FreeDSP Mini ${q.label}: no valid reply, left unknown")
        }
        return parsed
    }

    /** What the read that opens [writeMini] showed (set before its first mutating frame). */
    var lastMiniBefore: FreeDspMiniCodec.Read? = null
        private set

    /** The eight band writes [writeMini] intended, set before its first mutating frame. */
    var lastMiniExpected: List<MoondropCodec.BandWrite>? = null
        private set

    /**
     * The FreeDSP Mini's only write (supported since 1.9.0; shelves and pre-gain since 1.9.3, the wire of 1.8.5-freedsptest3): PEAK, LOW SHELF and HIGH SHELF bands and the pre-gain to Custom EQ (slot 7), in FreeDSP-Studio's order (`write_bank`, dsp2.rs 644-695, without its slot-switch part), saved to flash only after
     * the unit has shown the eight bands and the pre-gain exactly as they were sent. [preGainDb] is the profile's effective pre-gain (the app always passes it; `null` = the pre-gain is left alone and no pre-gain frame, read or offset save is sent).
     * Nothing may ever play louder than the profile: a lower pre-gain goes out and reads back before the first band frame, a higher one only after the bands read back equal.
     *  1. Preflight, before any I/O: [explicitHold]; at most eight bands, every enabled one an offered type, 20-20000 Hz, -12..+12 dB, Q 0.1-10 and Q30-representable ([FreeDspMiniCodec.issues]); the pre-gain raw value (round(dB x 256), signed Q8.8) in -7680..0.
     *     Any issue throws, nothing is sent.
     *  2. The read before ([readMini], kept in [lastMiniBefore]): the unit must show slot 7 on all eight bands and, with a pre-gain to write, answer the pre-gain read. Another slot throws [FreeDspMiniCodec.otherSlotText], an incomplete read
     *     [FreeDspMiniCodec.INCOMPLETE_READ_TEXT]: [WriteRefused], no frame with OP 0x01 leaves the session.
     *  3. The profile's pre-gain below the unit's: `01 23 02 lo hi`, 65 ms, a read of `80 23 00`; not equal (or no reply) = stop, no band frame, no save.
     *  4. The eight band frames ([FreeDspMiniCodec.bandWrite]: the biquad designed from the rounded registers, a disabled or missing band PEAK 0 dB at the frequency and Q the unit had), 25 ms after each, then the commit
     *     `01 0A 04 00 00 FF FF` (50 ms), then a read of the eight bands; every reply's bytes 7..35 are compared with the frame sent (a band whose reply is lost is asked again once). Any difference or unread band: NO save,
     *     the reason is [FreeDspMiniCodec.notTakenText] with the band numbers.
     *  5. The profile's pre-gain above the unit's: `01 23`, 65 ms.
     *  6. With a pre-gain: `80 23 00` must read exactly what was sent, else NO save ([FreeDspMiniCodec.preGainNotTakenText], [FreeDspMiniCodec.PRE_GAIN_NO_REPLY_TEXT]).
     *  7. The EQ save `01 01 00` (200 ms), with a pre-gain the offset save `01 04 00` (200 ms) - both also when the pre-gain was already the unit's (RAM may hold one an interrupted send left, flash must end up with what plays) - then a read again.
     * Every frame goes through [MoondropCodec.requireSendable] (except `01 04 00`, which only [FreeDspMiniCodec.isAllowed] knows), through [FreeDspMiniCodec.isAllowed] here and again at the port. Never sent: `01 0F`, `01 03`, `01 05`, `01 FF`.
     * The outcome's readback is the last read, the pre-gain included.
     */
    suspend fun writeMini(bands: List<Band>, explicitHold: Boolean, preGainDb: Double? = null): MoondropOutcome<FreeDspMiniCodec.Read> {
        check(model.freedspMini) { "writeMini is the write of the FreeDSP Mini" }
        check(!model.writesBlocked) { FreeDspMiniCodec.READ_ONLY_TEXT }
        // the preflight: nothing of the port is touched, not even the session guard
        require(explicitHold) { "HOLD TO SEND required" }
        FreeDspMiniCodec.issues(model, bands).takeIf { it.isNotEmpty() }?.let { throw IllegalArgumentException(it.joinToString("; ")) }
        val want: Int? = preGainDb?.let { FreeDspMiniCodec.preGainRaw(it) }
        return io.guarded<MoondropOutcome<FreeDspMiniCodec.Read>> {
            val before = readMini().also { lastMiniBefore = it }
            val slots = before.bands.filterNotNull().map { it.slot }.distinct()
            io.log("FreeDSP Mini write: slot found ${before.slot ?: "none"}" + (before.slot?.let { s -> FreeDspMiniCodec.slotName(s)?.let { " ($it)" } }.orEmpty()))
            if (slots.size == 1 && slots[0] != FreeDspMiniCodec.SLOT_CUSTOM) {
                io.log("FreeDSP Mini write: no write, the unit is not on Custom EQ")
                throw WriteRefused(FreeDspMiniCodec.otherSlotText(slots[0]))
            }
            if (slots != listOf(FreeDspMiniCodec.SLOT_CUSTOM) || before.bands.any { it == null }) {
                io.log("FreeDSP Mini write: no write, the read before is incomplete (slots $slots, no valid reply to: ${before.unanswered.joinToString(", ").ifEmpty { "none" }})")
                throw WriteRefused(FreeDspMiniCodec.INCOMPLETE_READ_TEXT)
            }
            // The pre-gain to write: the profile's raw value, the unit's raw value, the frame. No answer to the read before = nothing to compare and nothing to attenuate against: nothing is sent.
            val pre: PreGainSend? = if (want == null) null else {
                val held = before.preGain?.rawQ8
                if (held == null) {
                    io.log("FreeDSP Mini write: no write, the unit did not answer the pre-gain read")
                    throw WriteRefused(FreeDspMiniCodec.INCOMPLETE_READ_TEXT)
                }
                io.log("FreeDSP Mini write: pre-gain held ${FreeDspMiniCodec.dbText(held)} dB (raw $held), want ${FreeDspMiniCodec.dbText(want)} dB (raw $want)")
                PreGainSend(want, held, FreeDspMiniCodec.preGainPayload(model, want))
            }
            val full = try { FreeDspMiniCodec.plan(model, bands, before.bands) } catch (e: IllegalArgumentException) {
                io.log("FreeDSP Mini write: no write, ${e.message}")
                throw WriteRefused(FreeDspMiniCodec.INCOMPLETE_READ_TEXT)
            }
            checkPlan(full)
            val frames = full.map { FreeDspMiniCodec.bandPayload(it) }
            val commit = MoondropCodec.commitPayload()
            val save = MoondropCodec.savePayload()
            val offsetSave = FreeDspMiniCodec.offsetSavePayload()
            // every frame is proven sendable before the first one goes out; `01 04 00` is refused by MoondropCodec.requireSendable for every DAC, so this one frame is checked by the Mini's own list alone
            (frames + listOf(commit, save) + listOfNotNull(pre?.payload)).forEach { MoondropCodec.requireSendable(it); check(FreeDspMiniCodec.isAllowed(it)) { "refused before I/O: ${hexAll(it)}" } }
            check(FreeDspMiniCodec.isAllowed(offsetSave)) { "refused before I/O: ${hexAll(offsetSave)}" }
            lastMiniExpected = full
            var preRead: MoondropCodec.Gain? = before.preGain // the pre-gain last read
            suspend fun readPreGain(): MoondropCodec.Gain? = miniAsk(FreeDspMiniCodec.preGainQuery(), FreeDspMiniCodec::parsePreGain).also { preRead = it }
            suspend fun sendPreGain(p: PreGainSend) {
                io.send(model.reportId, p.payload); io.pause(FreeDspMiniCodec.DELAY_PRE_GAIN_MS)
                io.log("FreeDSP Mini write: pre-gain written ${FreeDspMiniCodec.dbText(p.want)} dB (raw ${p.want})")
            }
            /** Reads `80 23 00`: null when it equals what was sent, else the failure text. */
            suspend fun checkPreGain(p: PreGainSend): String? {
                val got = readPreGain()
                return when {
                    got == null -> { io.log("FreeDSP Mini write: pre-gain no reply to the read-back"); FreeDspMiniCodec.PRE_GAIN_NO_REPLY_TEXT }
                    got.rawQ8 != p.want -> { io.log("FreeDSP Mini write: pre-gain DIFFERS: sent raw ${p.want}, got raw ${got.rawQ8}"); FreeDspMiniCodec.preGainNotTakenText(p.want, got.rawQ8) }
                    else -> { io.log("FreeDSP Mini write: pre-gain read back = sent (${FreeDspMiniCodec.dbText(got.rawQ8)} dB)"); null }
                }
            }
            fun failed(reason: String, bandsNow: List<FreeDspMiniCodec.Band?>): MoondropOutcome<FreeDspMiniCodec.Read> {
                io.log("FreeDSP Mini write: no save: $reason")
                val unanswered = bandsNow.indices.filter { bandsNow[it] == null }.map { "band $it" } + (if (pre != null && preRead == null) listOf("pre-gain") else emptyList())
                return MoondropOutcome(false, false, reason, FreeDspMiniCodec.Read(before.firmware, bandsNow.firstNotNullOfOrNull { it?.slot } ?: before.slot, bandsNow, preRead, unanswered))
            }
            // Attenuate first: nothing may ever play louder than the profile
            if (pre != null && pre.want < pre.held) {
                sendPreGain(pre)
                checkPreGain(pre)?.let { return@guarded failed(it, before.bands) }
            }
            frames.forEach { io.send(model.reportId, it); io.pause(FreeDspMiniCodec.DELAY_BAND_MS) }
            io.send(model.reportId, commit); io.pause(FreeDspMiniCodec.DELAY_COMMIT_MS)
            val replies = List(model.bandCount) { i -> miniAsk(FreeDspMiniCodec.bandQuery(i)) { p -> FreeDspMiniCodec.parseBand(p, i); p.copyOf() } }
            val problems = ArrayList<String>()
            val notTaken = ArrayList<Int>()
            replies.forEachIndexed { i, r ->
                if (r == null) { problems += "band $i not read back"; notTaken += i + 1; io.log("FreeDSP Mini write: band $i: no reply to the read-back") }
                else FreeDspMiniCodec.differences(frames[i], r).let { d ->
                    if (d.isEmpty()) io.log("FreeDSP Mini write: band $i read back = sent")
                    else { problems += "band $i: ${d.joinToString(", ")}"; notTaken += i + 1; io.log("FreeDSP Mini write: band $i DIFFERS: ${d.joinToString(", ")}; sent ${hexRange(frames[i])}, got ${hexRange(r)}") }
                }
            }
            val parsed = replies.mapIndexed { i, r -> r?.let { FreeDspMiniCodec.parseBand(it, i) } }
            if (problems.isNotEmpty()) {
                io.log("FreeDSP Mini write: no save: ${problems.joinToString("; ")}")
                return@guarded failed(FreeDspMiniCodec.notTakenText(notTaken), parsed)
            }
            // A higher pre-gain is never raised before the bands have read back equal
            if (pre != null) {
                if (pre.want > pre.held) sendPreGain(pre)
                checkPreGain(pre)?.let { return@guarded failed(it, parsed) }
            }
            io.send(model.reportId, save); io.pause(FreeDspMiniCodec.DELAY_SAVE_MS)
            io.log("FreeDSP Mini write: EQ save sent")
            if (pre != null) {
                io.send(model.reportId, offsetSave); io.pause(FreeDspMiniCodec.DELAY_SAVE_MS)
                io.log("FreeDSP Mini write: offset save sent")
            }
            val after = readMini()
            val afterProblems = after.bands.mapIndexedNotNull { i, b ->
                when {
                    b == null -> "band $i not read"
                    b.wire != frames[i].slice(FreeDspMiniCodec.COMPARE_FROM..FreeDspMiniCodec.COMPARE_TO) -> "band $i"
                    else -> null
                }
            } +
                (if (pre != null && after.preGain?.rawQ8 != pre.want) listOf("pre-gain ${after.preGain?.rawQ8 ?: "not read"}") else emptyList())
            io.log("FreeDSP Mini write: read after the save: " + if (afterProblems.isEmpty()) "the eight bands${if (pre != null) " and the pre-gain" else ""} equal what was sent" else "differs or unread: ${afterProblems.joinToString(", ")}")
            MoondropOutcome(afterProblems.isEmpty(), false, afterProblems.joinToString(", ").ifEmpty { null }, after)
        }
    }

    /** The pre-gain of one send: the profile's raw value [want], the unit's [held] (the read before) and the frame. */
    private class PreGainSend(val want: Int, val held: Int, val payload: ByteArray)

    private fun hexAll(p: ByteArray) = p.joinToString(" ") { it.hexByte() }

    private fun hexRange(p: ByteArray) = (FreeDspMiniCodec.COMPARE_FROM..minOf(FreeDspMiniCodec.COMPARE_TO, p.size - 1)).joinToString(" ") { p[it].hexByte() }
}
