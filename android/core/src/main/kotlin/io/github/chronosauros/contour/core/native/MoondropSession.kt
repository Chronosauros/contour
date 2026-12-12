package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.WalkPlay

/**
 * Reads, selects and writes a native Moondrop DAC (Dawn Pro 2) through a [NativePort].
 *
 * An EQ write is MOONDROP Hub's "Write Cfg", frame for frame ([MoondropCodec.writeSteps]): the Hub sends `01 0F 01 07`, the bands tagged with the writable bank
 * ([MoondropCatalog.Model.writableIndex], 7), the commit, the gains and the save, and the bands of the bank the unit is on take the write (the owner's unit, firmware 1.5,
 * ignores the switch and stays on index 9: captured and read back 24.10.2026). Contour's banks are the record's set of EQ indexes ([MoondropCatalog.Model.writableIndexes]: 7 and 9):
 * a write starts only when the read before shows one of them (on a preset index nothing is sent), does not require the switch to take, and is verified by reading the eight bands
 * back and comparing them (and the pre-gain when it reads), whatever index the unit reports after. The index found before ([lastBefore]) and the one found after are logged and are
 * in [Snapshot.activeIndex] of the read-back.
 * [selectIndex], [readWritableBank] and [enableAllPeq] stay as bench tools.
 *
 * The FreeDSP Mini ([MoondropCatalog.freedspMini], supported since 1.9.0; shelves and pre-gain since 1.9.3, the wire of 1.8.5-freedsptest3) has two operations: [readMini] and [writeMini] (PEAK and shelf bands and the pre-gain to slot 7, saved only after they read back exactly as sent). Every Dawn method that
 * can send a frame with OP 0x01 ([write], [writeGain], [selectIndex], [enableAllPeq], [readWritableBank]) throws before any I/O for it, and so do [read] and [readFirmware], which ask the Dawn's questions (EQ index, global gain).
 * The port the session talks through is a [MiniAllowListPort]: it passes the three read frames, the Mini's band frame (slot 7, type 1, 2 or 3), the commit, the pre-gain, the EQ save and the offset save and throws on everything else, whoever built the frame, and
 * on every frame with OP 0x01 while [MoondropCatalog.FREEDSP_MINI_TESTER_WRITE] is false; no caller, build type or [io.github.chronosauros.contour.core.Proven] channel changes that.
 */
class MoondropSession(val model: MoondropCatalog.Model, port: NativePort) {
    /** The port the session talks through: for the FreeDSP Mini, [MiniAllowListPort] whoever built the port below it. */
    private val port: NativePort = if (model.freedspMini) MiniAllowListPort(port) else port
    private val io = NativeIo(this.port)

    private fun refuseBlockedWrites() = check(!model.writesBlocked) { MoondropCatalog.FREEDSP_MINI_READ_ONLY_TEXT }
    /** Every Dawn method that can send OP 0x01 starts here: refused before the port is touched; the FreeDSP Mini has [writeMini] and nothing else. */
    private fun <T> writing(op: () -> T): T {
        refuseBlockedWrites()
        check(!model.freedspMini) { "The FreeDSP Mini is written with writeMini only" }
        return io.guarded(op)
    }
    /** The Dawn's reads ask for the EQ index and the global gain; the FreeDSP Mini is read through [readMini] only. */
    private fun <T> dawnRead(op: () -> T): T { require(!model.freedspMini) { "The FreeDSP Mini is read with readMini only" }; return io.guarded(op) }

    private fun reply(frame: MoondropCodec.Frame, inputBytes: Int, bank: () -> Int?): MoondropCodec.Reply {
        val bytes = io.request(frame.reportId, frame.payload) { p -> runCatching {
            val r = MoondropCodec.Reply(port.deviceKey, frame.reportId, p)
            when (frame.kind) {
                MoondropCodec.Kind.SLOT -> MoondropCodec.parseSlot(r, port.deviceKey, inputBytes)
                MoondropCodec.Kind.BAND -> MoondropCodec.parseBand(r, port.deviceKey, model, requireNotNull(frame.index), requireNotNull(bank()), inputBytes)
                MoondropCodec.Kind.GLOBAL_GAIN -> MoondropCodec.parseGain(r, port.deviceKey, inputBytes, MoondropCodec.CMD_GLOBAL_GAIN)
                MoondropCodec.Kind.PRE_GAIN -> MoondropCodec.parseGain(r, port.deviceKey, inputBytes, MoondropCodec.CMD_PRE_GAIN)
                MoondropCodec.Kind.VERSION -> MoondropCodec.parseVersion(r, port.deviceKey, inputBytes)
                else -> error("Not an automatic read query")
            }
        }.isSuccess }
        return MoondropCodec.Reply(port.deviceKey, frame.reportId, bytes)
    }

    private fun inputBytes(): Int {
        val inputBytes = port.payloadSize(model.reportId, NativeHidReports.Kind.INPUT)
        val frames = MoondropCodec.readQueries(model)
        require(inputBytes >= 36 && port.payloadSize(model.reportId, NativeHidReports.Kind.OUTPUT) >= frames.maxOf { it.minimumDescriptorOutputPayloadBytes }) {
            "The HID report descriptor lacks the complete Moondrop report 0x4B"
        }
        return inputBytes
    }

    /** EQ index, all eight bands of the active bank, global gain, EQ index again; with [withPreGain] the pre-gain (0x23) as a last,
     * best-effort read (its reply layout is unproven: no valid answer leaves [MoondropCodec.Snapshot.preGain] null). */
    fun read(withPreGain: Boolean = false): MoondropCodec.Snapshot = dawnRead {
        val inBytes = inputBytes()
        var slot: Int? = null
        val replies = MoondropCodec.readQueries(model).map { frame ->
            reply(frame, inBytes) { slot }.also {
                if (slot == null) slot = MoondropCodec.parseSlot(it, port.deviceKey, inBytes)
            }
        }
        val pre = if (!withPreGain) null else try {
            reply(MoondropCodec.preGainQuery(), inBytes) { slot }
        } catch (e: java.io.IOException) {
            port.guard()
            if (!io.isReplyTimeout(e)) throw e
            port.log("Pre-gain (0x23) read: no valid reply; pre-gain unknown")
            null
        }
        MoondropCodec.snapshot(model, port.deviceKey, replies, inBytes, pre)
    }

    /** Switches the active EQ to [index] (`01 0F 01 i`, 150 ms; on MOONDROP Position tries `01 0F i` first then falls back to `01 0F 01 i`), with [persist] saves it (`01 01 00`, 200 ms), and returns the index one
     * read confirms. Nothing else is written; the caller compares the answer with [index]. */
    fun selectIndex(index: Int, explicitUserAction: Boolean, persist: Boolean = true): Int = writing {
        require(explicitUserAction) { "Switching the EQ index requires an explicit user action" }
        require(index in 0..255) { "EQ index $index out of range" }
        if (model.isPosition) {
            val confirmed = switchSlotForPosition(index)
            if (persist && confirmed == index) {
                io.send(model.reportId, MoondropCodec.savePayload())
                io.pause(MoondropCodec.DELAY_FLASH_MS)
                return@writing confirmedIndex()
            }
            return@writing confirmed
        }
        MoondropCodec.selectSteps(index, persist).forEach { io.send(model.reportId, it.payload); io.pause(it.delayAfterMs) }
        confirmedIndex()
    }

    /** Matches `moondrop_position.py`: try 3-byte `01 0F <slot>` (devicePEQ) first and poll `80 0F 00`, falling back to 4-byte `01 0F 01 <slot>`. */
    private fun switchSlotForPosition(index: Int): Int {
        val payloads = listOf(MoondropCodec.legacySelectPayload(index), MoondropCodec.selectPayload(index))
        var actual = -1
        for (payload in payloads) {
            io.send(model.reportId, payload)
            io.pause(maxOf(MoondropCodec.DELAY_EQ_INDEX_MS, 160L))
            repeat(3) { attempt ->
                if (attempt > 0) io.pause(MoondropCodec.DELAY_OP_MS)
                actual = confirmedIndex()
                if (actual == index) return actual
            }
        }
        return actual
    }

    private fun confirmedIndex(): Int {
        val inBytes = inputBytes()
        return MoondropCodec.parseSlot(io.retryTimeouts { reply(MoondropCodec.slotQuery(), inBytes) { null } }, port.deviceKey, inBytes)
    }

    /** The firmware version (`80 0C`, the read MDHUB's `readFirmwareVersion` makes), decoded as MDHUB does ([MoondropCodec.parseVersion]); read only. */
    fun readFirmware(): MoondropCodec.Firmware = dawnRead {
        val inBytes = inputBytes()
        val frame = MoondropCodec.versionQuery()
        MoondropCodec.requireSendable(frame.payload)
        val r = io.retryTimeouts { reply(frame, inBytes) { null } }
        MoondropCodec.parseVersion(r, port.deviceKey, inBytes)
    }

    /**
     * The FreeDSP Mini's read, the only thing this build does with it: FreeDSP-Studio's frames byte for byte ([FreeDspMiniCodec.readQueries]): the version `80 0C 01 00`, the eight bands `80 09 03 00 i 00` (the active EQ
     * slot is the slot byte of their replies) and the pre-gain `80 23 00`; never `80 0F 00` or `80 03`. Each query is best effort: a reply that does not come, or does not parse, is logged and leaves that field unknown, and the
     * read returns what came (a query is asked twice at most, as FreeDSP-Studio does). The raw payload of every reply is logged before it is parsed, and the descriptor's report sizes are logged when the port knows them but never
     * required. A band of any slot is taken as the unit reports it: no range, no type table. It throws only when the session is over or the connection fails (an IOException that is not a missing reply).
     */
    fun readMini(): FreeDspMiniCodec.Read = io.guarded {
        require(model.freedspMini) { "readMini is the read of the FreeDSP Mini" }
        val sizes = runCatching { "input ${port.payloadSize(model.reportId, NativeHidReports.Kind.INPUT)}, output ${port.payloadSize(model.reportId, NativeHidReports.Kind.OUTPUT)} payload bytes" }.getOrDefault("sizes not known to this port")
        port.log("FreeDSP Mini read: report 0x%02x, %s".format(model.reportId, sizes))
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
        if (slots.size > 1) port.log("FreeDSP Mini read: the band replies name different slots $slots; the first is taken")
        val slot = slots.firstOrNull()
        port.log("FreeDSP Mini read: firmware ${firmware?.text ?: "unknown"}, active slot ${slot?.let { s -> "$s" + (FreeDspMiniCodec.slotName(s)?.let { " ($it)" } ?: "") } ?: "unknown"}, " +
            "pre-gain ${preGain?.let { "${it.db} dB (raw ${it.rawQ8})" } ?: "unknown"}, ${bands.count { it != null }}/${model.bandCount} bands" + if (unanswered.isEmpty()) "" else "; no valid reply to: ${unanswered.joinToString(", ")}")
        bands.filterNotNull().forEach { b ->
            port.log("FreeDSP Mini band ${b.index}: type code ${b.nativeType} (${b.type?.name ?: "unnamed"}), ${b.frequencyHz} Hz, gain ${b.gainDb} dB (raw ${b.gainQ8}), Q ${b.q} (raw ${b.qQ8}), slot ${b.slot}")
        }
        FreeDspMiniCodec.Read(firmware, slot, bands.toList(), preGain, unanswered)
    }

    /** One FreeDSP Mini query: the frame, the first reply [parse] accepts (the raw payload of each candidate is logged first), asked again once when none comes; null when there is no valid reply. */
    private fun <T : Any> miniAsk(q: FreeDspMiniCodec.Query, parse: (ByteArray) -> T): T? {
        var parsed: T? = null
        var lastLogged: ByteArray? = null
        try {
            io.retryTimeouts(attempts = 2, gapMs = 50) {
                val bytes = io.request(model.reportId, q.payload) { p ->
                    val last = lastLogged
                    if (last == null || !last.contentEquals(p)) { lastLogged = p.copyOf(); port.log("FreeDSP Mini RX ${q.label}: ${p.joinToString(" ") { "%02x".format(it.toInt() and 255) }}") }
                    runCatching { parse(p) }.onFailure { port.log("FreeDSP Mini ${q.label}: the reply does not parse (${it.message})") }.isSuccess
                }
                parsed = parse(bytes)
            }
        } catch (e: java.io.IOException) {
            port.guard()
            if (!io.isReplyTimeout(e)) throw e
            port.log("FreeDSP Mini ${q.label}: no valid reply, left unknown")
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
    fun writeMini(bands: List<Band>, explicitHold: Boolean, preGainDb: Double? = null): WriteOutcome<FreeDspMiniCodec.Read> {
        check(model.freedspMini) { "writeMini is the write of the FreeDSP Mini" }
        refuseBlockedWrites()
        // the preflight: nothing of the port is touched, not even the session guard
        require(explicitHold) { "HOLD TO SEND required" }
        FreeDspMiniCodec.issues(model, bands).takeIf { it.isNotEmpty() }?.let { throw IllegalArgumentException(it.joinToString("; ")) }
        val want: Int? = preGainDb?.let { FreeDspMiniCodec.preGainRaw(it) }
        return io.guarded<WriteOutcome<FreeDspMiniCodec.Read>> {
            val before = readMini().also { lastMiniBefore = it }
            val slots = before.bands.filterNotNull().map { it.slot }.distinct()
            port.log("FreeDSP Mini write: slot found ${before.slot ?: "none"}" + (before.slot?.let { s -> FreeDspMiniCodec.slotName(s)?.let { " ($it)" } }.orEmpty()))
            if (slots.size == 1 && slots[0] != FreeDspMiniCodec.SLOT_CUSTOM) {
                port.log("FreeDSP Mini write: no write, the unit is not on Custom EQ")
                throw WriteRefused(FreeDspMiniCodec.otherSlotText(slots[0]))
            }
            if (slots != listOf(FreeDspMiniCodec.SLOT_CUSTOM) || before.bands.any { it == null }) {
                port.log("FreeDSP Mini write: no write, the read before is incomplete (slots $slots, no valid reply to: ${before.unanswered.joinToString(", ").ifEmpty { "none" }})")
                throw WriteRefused(FreeDspMiniCodec.INCOMPLETE_READ_TEXT)
            }
            // The pre-gain to write: the profile's raw value, the unit's raw value, the frame. No answer to the read before = nothing to compare and nothing to attenuate against: nothing is sent.
            val pre: PreGainSend? = if (want == null) null else {
                val held = before.preGain?.rawQ8
                if (held == null) {
                    port.log("FreeDSP Mini write: no write, the unit did not answer the pre-gain read")
                    throw WriteRefused(FreeDspMiniCodec.INCOMPLETE_READ_TEXT)
                }
                port.log("FreeDSP Mini write: pre-gain held ${FreeDspMiniCodec.dbText(held)} dB (raw $held), want ${FreeDspMiniCodec.dbText(want)} dB (raw $want)")
                PreGainSend(want, held, FreeDspMiniCodec.preGainPayload(model, want))
            }
            val full = try { FreeDspMiniCodec.plan(model, bands, before.bands) } catch (e: IllegalArgumentException) {
                port.log("FreeDSP Mini write: no write, ${e.message}")
                throw WriteRefused(FreeDspMiniCodec.INCOMPLETE_READ_TEXT)
            }
            val frames = full.map { FreeDspMiniCodec.bandPayload(it) }
            val commit = MoondropCodec.commitPayload()
            val save = MoondropCodec.savePayload()
            val offsetSave = FreeDspMiniCodec.offsetSavePayload()
            // every frame is proven sendable before the first one goes out; `01 04 00` is refused by MoondropCodec.requireSendable for every DAC, so this one frame is checked by the Mini's own list alone
            (frames + listOf(commit, save) + listOfNotNull(pre?.payload)).forEach { MoondropCodec.requireSendable(it); check(FreeDspMiniCodec.isAllowed(it)) { "refused before I/O: ${hexAll(it)}" } }
            check(FreeDspMiniCodec.isAllowed(offsetSave)) { "refused before I/O: ${hexAll(offsetSave)}" }
            lastMiniExpected = full
            var preRead: MoondropCodec.Gain? = before.preGain // the pre-gain last read
            fun readPreGain(): MoondropCodec.Gain? = miniAsk(FreeDspMiniCodec.preGainQuery(), FreeDspMiniCodec::parsePreGain).also { preRead = it }
            fun sendPreGain(p: PreGainSend) {
                io.send(model.reportId, p.payload); io.pause(FreeDspMiniCodec.DELAY_PRE_GAIN_MS)
                port.log("FreeDSP Mini write: pre-gain written ${FreeDspMiniCodec.dbText(p.want)} dB (raw ${p.want})")
            }
            /** Reads `80 23 00`: null when it equals what was sent, else the failure text. */
            fun checkPreGain(p: PreGainSend): String? {
                val got = readPreGain()
                return when {
                    got == null -> { port.log("FreeDSP Mini write: pre-gain no reply to the read-back"); FreeDspMiniCodec.PRE_GAIN_NO_REPLY_TEXT }
                    got.rawQ8 != p.want -> { port.log("FreeDSP Mini write: pre-gain DIFFERS: sent raw ${p.want}, got raw ${got.rawQ8}"); FreeDspMiniCodec.preGainNotTakenText(p.want, got.rawQ8) }
                    else -> { port.log("FreeDSP Mini write: pre-gain read back = sent (${FreeDspMiniCodec.dbText(got.rawQ8)} dB)"); null }
                }
            }
            fun failed(reason: String, bandsNow: List<FreeDspMiniCodec.Band?>): WriteOutcome<FreeDspMiniCodec.Read> {
                port.log("FreeDSP Mini write: no save: $reason")
                val unanswered = bandsNow.indices.filter { bandsNow[it] == null }.map { "band $it" } + (if (pre != null && preRead == null) listOf("pre-gain") else emptyList())
                return WriteOutcome(false, false, reason, FreeDspMiniCodec.Read(before.firmware, bandsNow.firstNotNullOfOrNull { it?.slot } ?: before.slot, bandsNow, preRead, unanswered))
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
                if (r == null) { problems += "band $i not read back"; notTaken += i + 1; port.log("FreeDSP Mini write: band $i: no reply to the read-back") }
                else FreeDspMiniCodec.differences(frames[i], r).let { d ->
                    if (d.isEmpty()) port.log("FreeDSP Mini write: band $i read back = sent")
                    else { problems += "band $i: ${d.joinToString(", ")}"; notTaken += i + 1; port.log("FreeDSP Mini write: band $i DIFFERS: ${d.joinToString(", ")}; sent ${hexRange(frames[i])}, got ${hexRange(r)}") }
                }
            }
            val parsed = replies.mapIndexed { i, r -> r?.let { FreeDspMiniCodec.parseBand(it, i) } }
            if (problems.isNotEmpty()) {
                port.log("FreeDSP Mini write: no save: ${problems.joinToString("; ")}")
                return@guarded failed(FreeDspMiniCodec.notTakenText(notTaken), parsed)
            }
            // A higher pre-gain is never raised before the bands have read back equal
            if (pre != null) {
                if (pre.want > pre.held) sendPreGain(pre)
                checkPreGain(pre)?.let { return@guarded failed(it, parsed) }
            }
            io.send(model.reportId, save); io.pause(FreeDspMiniCodec.DELAY_SAVE_MS)
            port.log("FreeDSP Mini write: EQ save sent")
            if (pre != null) {
                io.send(model.reportId, offsetSave); io.pause(FreeDspMiniCodec.DELAY_SAVE_MS)
                port.log("FreeDSP Mini write: offset save sent")
            }
            val after = readMini()
            val afterProblems = after.bands.mapIndexedNotNull { i, b -> if (b == null) "band $i not read" else if (b.frequencyHz != full[i].frequencyHz || b.qQ8 != full[i].qQ8 || b.gainQ8 != full[i].gainQ8 || b.nativeType != full[i].nativeType || b.slot != FreeDspMiniCodec.SLOT_CUSTOM) "band $i" else null } +
                (if (pre != null && after.preGain?.rawQ8 != pre.want) listOf("pre-gain ${after.preGain?.rawQ8 ?: "not read"}") else emptyList())
            port.log("FreeDSP Mini write: read after the save: " + if (afterProblems.isEmpty()) "the eight bands${if (pre != null) " and the pre-gain" else ""} equal what was sent" else "differs or unread: ${afterProblems.joinToString(", ")}")
            WriteOutcome(true, false, null, after)
        }
    }

    /** The pre-gain of one send: the profile's raw value [want], the unit's [held] (the read before) and the frame. */
    private class PreGainSend(val want: Int, val held: Int, val payload: ByteArray)

    private fun hexAll(p: ByteArray) = p.joinToString(" ") { b -> "%02x".format(b.toInt() and 255) }

    private fun hexRange(p: ByteArray) = (FreeDspMiniCodec.COMPARE_FROM..minOf(FreeDspMiniCodec.COMPARE_TO, p.size - 1)).joinToString(" ") { "%02x".format(p[it].toInt() and 255) }

    /** What [enableAllPeq] saw: the whole read before and the whole read after the one frame. */
    class EnableAllPeqResult(val before: MoondropCodec.Snapshot, val after: MoondropCodec.Snapshot)

    /**
     * MDHUB's `enableAllPEQ` alone (`01 0A 04 <index> 00 FF FF`, [MoondropCodec.enableAllPeqPayload]) and, with [persist], `01 01 00`: no band, no EQ index switch, no gain. Preflight
     * before any I/O; the read before ([lastBefore]), the frame (through [MoondropCodec.requireSendable] with this index), the read after. The caller compares the two: whether the
     * unit followed to another EQ index, or any band changed, is the finding. [persist] saves the active bank whatever it is (as `select --persist`): whether that is safe on a
     * bank that is not Contour's is unknown, so it is off unless asked for.
     */
    fun enableAllPeq(index: Int, persist: Boolean, explicitUserAction: Boolean): EnableAllPeqResult = writing {
        require(explicitUserAction) { "An explicit user action is required" }
        val steps = MoondropCodec.enableAllPeqSteps(index, persist) // preflight everything before the first frame
        steps.forEach { MoondropCodec.requireSendable(it.payload, enableIndex = index) }
        val before = read().also { lastBefore = it }
        steps.forEach { io.send(model.reportId, it.payload); io.pause(it.delayAfterMs) }
        EnableAllPeqResult(before, read())
    }

    /** Switches to the writable bank (no save) and reads it: a tap on the slot before a backup. */
    fun readWritableBank(explicitUserAction: Boolean, withPreGain: Boolean = false): MoondropCodec.Snapshot = writing {
        require(explicitUserAction) { "Reading another EQ index requires an explicit user action" }
        val now = read().also { lastBefore = it }
        if (now.activeIndex != model.writableIndex) {
            val confirmed = selectIndex(model.writableIndex, explicitUserAction = true, persist = false)
            require(confirmed == model.writableIndex) { "EQ index switch failed: asked ${model.writableIndex}, the DAC reports $confirmed" }
        }
        read(withPreGain)
    }

    /** The bands as [write] will send them: all eight in order, the ones not given are neutral (PK, 0 dB, Q 0.707, the unit's default frequencies). */
    fun padBands(bands: List<MoondropCodec.BandWrite>): List<MoondropCodec.BandWrite> {
        require(bands.size <= model.bandCount) { "${bands.size} bands; ${model.productName} has ${model.bandCount}" }
        return List(model.bandCount) { i ->
            val b = bands.getOrNull(i)
            if (b == null) MoondropCodec.neutralBand(i) else b.also { require(it.index == i) { "Band ${it.index} stands at position $i" } }
        }
    }

    /** The bands the last [write] intended, set before its first mutating frame. */
    var lastExpected: List<MoondropCodec.BandWrite>? = null
        private set

    /** What the DAC showed on the read that opens the last [write] or [readWritableBank] (set before its first mutating frame):
     * the EQ index it was found on, which a test returns to with [selectIndex]. */
    var lastBefore: MoondropCodec.Snapshot? = null
        private set

    /**
     * Writes one gain, PRE-GAIN (0x23) or GLOBAL GAIN (0x03), and reads everything back: `01 23 02 lo hi` / `01 03 02 lo hi` (0.1 dB grid, signed Q8.8) and
     * nothing else; no band, no commit, never `01 04 00`. Preflight before any I/O (range); then the read before ([lastBefore], with the pre-gain: a gain whose
     * read does not answer is not written over); then the frame, every frame through [MoondropCodec.requireSendable]; then the read after, which must show
     * the new raw value, the same active index and the same bands. With [persist] `01 01 00` follows, and only on the writable index (the save is the active
     * bank's). The persistence of a gain over a power cycle is not proven: it takes a read after replugging.
     */
    fun writeGain(register: MoondropCodec.GainRegister, db: Double, explicitHold: Boolean, persist: Boolean = false): WriteOutcome<MoondropCodec.Snapshot> = writing {
        require(explicitHold) { "An explicit user action is required" }
        val steps = MoondropCodec.gainSteps(model, register, db, persist) // preflight everything before the first frame
        val want = MoondropCodec.gainRawQ8(model, register, db)
        steps.forEach { MoondropCodec.requireSendable(it.payload) }
        val before = read(withPreGain = true).also { lastBefore = it }
        require(register != MoondropCodec.GainRegister.PRE || before.preGain != null) { "Pre-gain (0x23) gave no valid read; it is not written over, nothing sent" }
        if (persist) require(model.isWritable(before.activeIndex)) {
            "The DAC is on EQ index ${before.activeIndex}, not one of Contour's banks (${model.writableIndexes.sorted().joinToString(", ")}): the flash save is the active bank's, nothing sent"
        }
        steps.forEach { io.send(model.reportId, it.payload); io.pause(it.delayAfterMs) }
        val back = read(withPreGain = true)
        val problems = ArrayList<String>()
        if (back.activeIndex != before.activeIndex) problems += "EQ index ${before.activeIndex} -> ${back.activeIndex}"
        if (back.bands != before.bands) problems += "the bands changed"
        val got = when (register) { MoondropCodec.GainRegister.PRE -> back.preGain?.rawQ8; MoondropCodec.GainRegister.GLOBAL -> back.globalGain.rawQ8 }
        val ok = got != null && if (register == MoondropCodec.GainRegister.PRE) MoondropCodec.preGainMatches(model, want, got) else got == want
        if (got == null) problems += "${register.what} not read back"
        else if (!ok) problems += "${register.what} $want -> $got (Q8.8)"
        WriteOutcome(problems.isEmpty(), false, problems.joinToString("; ").ifEmpty { null }, back)
    }

    private fun notPeqMode(index: Int) =
        "The DAC is on EQ index $index, one of the unit's own presets (Contour writes EQ index ${model.writableIndexes.sorted().joinToString(" or ")}): switch the DAC to its PEQ mode first; nothing written"

    /**
     * Writes [bands] (all eight; see [padBands]) and, when [preGainDb] is given, the pre-gain, the way MOONDROP Hub's Write Cfg does ([MoondropCodec.writeSteps]):
     * a read first (its global gain is written back unchanged) that must show an EQ index of the model's writable set ([MoondropCatalog.Model.writableIndexes]; on a preset index
     * it throws and sends nothing), then the Hub's frames, then a read of the active bank. The outcome is decided by comparing the eight bands (and the pre-gain when it reads)
     * with what was sent, whatever EQ index the unit reports after (both are logged; [lastBefore] holds the first). Nothing is sent when the preflight fails, and a write that reads
     * back different bands sends nothing more. The offset save `01 04 00` is never sent.
     */
    fun write(bands: List<MoondropCodec.BandWrite>, preGainDb: Double?, explicitHold: Boolean): WriteOutcome<MoondropCodec.Snapshot> = writing {
        require(explicitHold) { "HOLD TO SEND required" }
        val full = padBands(bands)
        MoondropCodec.writeSteps(model, full, preGainDb) // preflight everything before the first frame
        lastExpected = full
        val before = read().also { lastBefore = it }
        if (!model.isWritable(before.activeIndex)) {
            require(model.switchesIndex) { notPeqMode(before.activeIndex) }
            port.log("Moondrop write: switching EQ index ${before.activeIndex} -> ${model.writableIndex}")
            val switched = if (model.isPosition) {
                switchSlotForPosition(model.writableIndex)
            } else {
                io.send(model.reportId, MoondropCodec.selectPayload(model.writableIndex))
                io.pause(maxOf(MoondropCodec.DELAY_EQ_INDEX_MS, 160L))
                confirmedIndex()
            }
            require(model.isWritable(switched)) {
                "Could not switch ${model.displayName} from EQ index ${before.activeIndex} to ${model.writableIndex} (DAC reports $switched); nothing written"
            }
        }
        val steps = MoondropCodec.writeSteps(model, full, preGainDb, before.globalGain.rawQ8)
        steps.forEach { MoondropCodec.requireSendable(it.payload) }
        steps.forEach { io.send(model.reportId, it.payload); io.pause(it.delayAfterMs) }
        val back = read(withPreGain = preGainDb != null)
        port.log("Moondrop write: EQ index found ${before.activeIndex}, after the write ${back.activeIndex}")
        val problems = ArrayList(MoondropCodec.matches(full, back.activeIndex, back.bands))
        val note = if (preGainDb == null) null else {
            val want = WalkPlay.toInt32(WalkPlay.jsRound(preGainDb * 256))
            when {
                back.preGain == null -> "pre-gain not confirmed: no valid read of 0x23"
                !MoondropCodec.preGainMatches(model, want, back.preGain.rawQ8) -> { problems += "pre-gain ${want} -> ${back.preGain.rawQ8} (Q8)"; null }
                else -> null
            }
        }
        if (problems.isNotEmpty()) problems += "EQ index ${before.activeIndex} -> ${back.activeIndex}"
        val reason = (problems + listOfNotNull(note)).joinToString("; ").ifEmpty { null }
        WriteOutcome(problems.isEmpty(), false, reason, back)
    }
}

/**
 * The port a [MoondropSession] of the FreeDSP Mini talks through. It lets through exactly [FreeDspMiniCodec.isAllowed]: FreeDSP-Studio's three read frames, a band write (OP 01, CMD 09, LEN 0x21, slot byte 07, type byte 01, 02 or 03), the commit
 * `01 0A 04 00 00 FF FF`, the pre-gain `01 23 02 lo hi` (-30..0 dB), the EQ save `01 01 00` and the offset save `01 04 00`, and throws before the real port is touched on anything else, in [send] and in [request] alike, whatever the session, the build type or
 * [io.github.chronosauros.contour.core.Proven] says. With [writesOn] false (the test 1 behaviour, [MoondropCatalog.FREEDSP_MINI_TESTER_WRITE]) every frame with OP 0x01 is refused with the read-only text.
 */
internal class MiniAllowListPort(private val inner: NativePort, private val writesOn: Boolean = MoondropCatalog.FREEDSP_MINI_TESTER_WRITE) : NativePort by inner {
    private fun hex(payload: ByteArray) = payload.joinToString(" ") { "%02x".format(it.toInt() and 255) }
    private fun refuse(payload: ByteArray) {
        check(writesOn || payload.isEmpty() || (payload[0].toInt() and 255) != 0x01) { MoondropCatalog.FREEDSP_MINI_READ_ONLY_TEXT }
        check(FreeDspMiniCodec.isAllowed(payload)) { "Refused before I/O: not a frame the FreeDSP Mini is sent (${hex(payload.copyOf(minOf(payload.size, 8)))}${if (payload.size > 8) " ..." else ""})" }
    }
    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) { refuse(payload); inner.send(id, kind, payload) }
    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray { refuse(payload); return inner.request(id, payload, matches) }
}

/**
 * A refusal of [MoondropSession.writeMini] that came before any frame with OP 0x01 went out (the unit is not on Custom EQ, or its read before is incomplete): the unit holds what it held. The app shows the message as the
 * result and keeps what it knew of the unit; it does not word it as an interrupted send.
 */
class WriteRefused(message: String) : IllegalStateException(message)
