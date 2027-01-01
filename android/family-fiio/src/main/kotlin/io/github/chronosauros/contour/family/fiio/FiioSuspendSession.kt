package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*

/** The background read was asked to stop. Thrown between complete exchanges only, so no reply is left unread. */
internal class VisitStopped : RuntimeException("Stopped")

class FiioSelectionRefused(actual: Int, expected: Int, message: String) : SlotMismatchException(actual, expected, message)

data class FiioReadback(val codec: FiioCodec, val raw: FiioSnapshot, val names: Map<Int, String> = emptyMap()) {
    val slot get() = raw.activeSlot
    val preamp get() = codec.intendedPreampDb(raw.preampTenths)
}
data class FiioWriteResult(val verified: Boolean, val reason: String?, val readback: FiioReadback?,
                           val expected: FiioSnapshot? = null, val pending: Boolean = false)

internal fun Throwable.isLinkFailure() = this is LinkClosedException || this is LinkTimeoutException

/** Logical HID operations. The adapter owns physical session checks and quiet-input draining. */
class FiioSuspendSession(
    val config: FiioConfig,
    internal val link: ReportLink,
    internal val guard: () -> Unit = {},
    private val note: (String) -> Unit = {},
    internal val reconnected: (() -> Boolean)? = null,
    private val validate: (Profile) -> Unit = {},
) {
    var mutations = 0
        private set
    internal val melody = config.snowskyExchange
    companion object {
        /** After a READ slot switch, as FiioWritePlan.delayAfterSelectMs before a send. */
        const val SELECT_SETTLE_MS = 300L
        /** How long a gesture waits at most for [FiioConfig.preampSettleMs] to be given up. */
        private const val PREAMP_SETTLE_STEP_MS = 100
        /**
         * A settings read-back that is silent or still shows the old value is asked again after this long, up to [LATE_READBACKS] times, before a write is called
         * unanswered or mismatched: the KA15 answers a filter change late (hardware 21.10.2026, runs/2026-10-21-fiio-ka15-02-phone: the restore wrote the filter, got no
         * read-back, and a read ten seconds later showed it written). The same 2.5 s the WalkPlay engine waits before it asks again; a read only, the write is never repeated.
         */
        const val LATE_READBACK_MS = 2500L
        /** The KA15 FILTER write is read back no sooner than this (DacSettings.kt: it stopped answering after a FILTER write on 17.10.2026). */
        const val FILTER_SETTLE_MS = 1000L
        const val LATE_READBACKS = 2
        /** Between the slot queries of [FiioConfig.slotConfirmQueries] (the Air Link): the gap [retryTimeouts] keeps between two asks of a silent DAC. */
        const val SLOT_CONFIRM_GAP_MS = 400L
    }

    internal suspend fun <T> guarded(op: suspend () -> T): T {
        guard()
        return op().also { guard() }
    }

    internal suspend fun pause(ms: Long) { if (ms > 0) link.pause(ms.toInt()) }
    internal suspend fun send(id: Int, bytes: ByteArray) {
        mutations++
        link.send(id, ReportKind.OUTPUT, bytes)
        frameDone()
    }

    internal suspend fun request(id: Int, bytes: ByteArray, check: (ByteArray) -> Boolean): ByteArray =
        link.request(id, bytes.also { if (it.first() == 0xaa.toByte()) mutations++ }, 500, check).also {
            require(check(it)) { "Uncorrelated native reply" }
            frameDone()
        }

    internal fun codec() = FiioCodec(config)
    // Progress of a write: every HID frame sent or answered is a step done, out of the steps [write] planned (estimated up front,
    // narrowed once the first read says whether the slot has to be switched; never fewer than one step ahead of those done).
    private var progress: ((done: Int, total: Int) -> Unit)? = null
    private var stepsDone = 0
    private var stepsTotal = 0
    private fun frameDone() { progress?.let { stepsDone++; it(stepsDone, maxOf(stepsTotal, stepsDone + 1)) } }
    /** The DAC changed slots for a read and its preamp was not asked for since ([FiioConfig.preampSettleMs]). */
    private var preampUnsettled = false
    private suspend fun settlePreamp(stop: () -> Boolean) {
        if (!preampUnsettled) return
        var left = config.preampSettleMs
        while (left > 0) {
            if (stop()) throw VisitStopped()
            minOf(left, PREAMP_SETTLE_STEP_MS).let { pause(it.toLong()); left -= it }
        }
        preampUnsettled = false
    }
    private suspend fun fiioReply(c: FiioCodec, f: FiioFrame): ByteArray {
        fun logical(p: ByteArray) = c.logicalReply(f.reportId, p, p.size)
        val raw = request(f.reportId, f.payload()) { p -> runCatching {
            val l = logical(p)
            require(l[4] == f.payload()[4])
            if ((l[4].toInt() and 255) in setOf(FiioCodec.BAND, FiioCodec.NAME)) require(l[6] == f.payload()[6])
        }.isSuccess }
        return logical(raw)
    }
    /** The slot reply after a preset switch (or on the slot already active): one query, or for a DAC with [FiioConfig.slotConfirmQueries] above 1 (the Air Link) up to that many,
     * [SLOT_CONFIRM_GAP_MS] apart, until the DAC names [slot] (a slow switch or a stale first reply). Read-only; the caller compares the last reply with [slot]. */
    private suspend fun confirmSlot(c: FiioCodec, query: FiioFrame, slot: Int): ByteArray {
        var reply = retryTimeouts { fiioReply(c, query) }
        for (i in 1 until c.config.slotConfirmQueries) {
            val now = c.parseSlot(reply)
            if (now == slot) break
            note("FiiO slot query $i: the DAC reports slot $now, waiting for slot $slot")
            pause(SLOT_CONFIRM_GAP_MS)
            reply = retryTimeouts { fiioReply(c, query) }
        }
        return reply
    }
    /** Read-only queries are idempotent, so a silent DAC (busy after a bank switch or a flash save) may be asked again.
     * Never wrap a mutation in this. Only a reply timeout is retried; a lost session or a bad reply still aborts. */
    internal suspend fun <T> retryTimeouts(attempts: Int = 8, gapMs: Long = 400, op: suspend () -> T): T {
        var last: LinkTimeoutException? = null
        repeat(attempts) { i ->
            try { return op() } catch (e: LinkTimeoutException) {
                last = e
                if (i < attempts - 1) pause(gapMs)
            }
        }
        throw requireNotNull(last)
    }
    /** One write, one echo (the SnowSky SAVE uses a different reply). KA15 stops answering
     * until it is unplugged when 12 writes go out back to back and no echo is read (hardware, 03.10.2026). A missing
     * parameter echo is not fatal; the full post-save read decides success. A SnowSky SELECT requires its echo. */
    private suspend fun writeAndConsumeEcho(f: FiioFrame, requireEcho: Boolean = false) {
        val frame = f.payload()
        val cmd = frame[4]
        try {
            request(f.reportId, frame) { p ->
                p.size >= 6 && p[0] == 0xAA.toByte() && p[1] == 0x0A.toByte() && p[4] == cmd &&
                    (!melody || melodyEcho(frame, p))
            }
        } catch (e: LinkTimeoutException) { if (requireEcho) throw e }
    }
    private fun melodyEcho(frame: ByteArray, reply: ByteArray): Boolean {
        // A name write is echoed as the stored field (LEN 9, slot + 9 bytes, upper-case, rest cleared), not byte for byte.
        if ((frame[4].toInt() and 255) == FiioCodec.NAME) return reply.size >= 18 && (reply[5].toInt() and 255) == 9 &&
            reply[6] == frame[6] && (7 until frame.size - 2).all { reply[it] == frame[it] } && reply[17] == 0xEE.toByte()
        if (reply.size < frame.size || reply[5] != frame[5] || reply[frame.lastIndex] != 0xEE.toByte()) return false
        val band = (frame[4].toInt() and 255) == FiioCodec.BAND
        if (!(6 until frame.size - 2).all { (band && it in 11..12) || reply[it] == frame[it] }) return false
        if (!band) return true
        fun q(bytes: ByteArray) = ((bytes[11].toInt() and 255) shl 8) or (bytes[12].toInt() and 255)
        return kotlin.math.abs(q(frame) - q(reply)) <= 1 + q(frame) / 250
    }
    /** Melody 1.20 sends 00 EE 00 <counter> 00 plus stale tail, never an AA SAVE echo.
     * Neither this completion report nor silence verifies a save; the following slot/curve read does. */
    private suspend fun saveMelody(f: FiioFrame) {
        try {
            request(f.reportId, f.payload()) { p ->
                p.size >= 5 && p[0] == 0.toByte() && p[1] == 0xEE.toByte() && p[2] == 0.toByte() && p[4] == 0.toByte()
            }
        } catch (_: LinkTimeoutException) { /* Readback decides. */ }
    }
    /**
     * The KA15 SAVE (0x19): the DAC reports `00 ee` when the flash write is done, about 820-830 ms after the frame (hardware, hang analysis 22.10.2026). The report is read here
     * so it never sits unread in front of the polls that follow (the first poll after a save used to go out ~845 ms later, met that report, and the KA15 never answered again).
     * Silence is accepted: the read after [FiioWritePlan.delayAfterSaveMs] decides the save, not this report.
     */
    private suspend fun saveKa15(f: FiioFrame) {
        try {
            request(f.reportId, f.payload()) { p -> p.size >= 2 && p[0] == 0.toByte() && p[1] == 0xEE.toByte() }
        } catch (_: LinkTimeoutException) { /* Readback decides. */ }
    }
    private fun melodySlotMismatch(c: FiioCodec, expected: Int, actual: Int) =
        "${c.config.shortName ?: c.config.productName} requested ${c.config.slotLabels[expected] ?: "USER"} (slot $expected), but DAC reports slot $actual; not verified"
    internal suspend fun readFiio(c: FiioCodec): FiioReadback {
        // KA15: names first, as the official app does on connect. SnowSky: names last, so no name traffic sits
        // before the slot query whose reply goes stale ([FiioConfig.nameBySlotId]).
        if (c.config.eqSwitch && !c.parseEqSwitch(fiioReply(c, c.queryEqSwitch()))) return FiioReadback(c, c.eqOffSnapshot())
        val early = c.config.userSlotNames && !c.config.nameBySlotId
        val slot = (if (early) readNames(c) else emptyMap()).let { names -> readFiioBody(c, fiioReply(c, c.querySlot()), names) }
        return if (c.config.userSlotNames && !early) withNames(c, slot) else slot
    }
    private suspend fun readNames(c: FiioCodec) = c.config.userSlots.sorted().associateWith { readName(c, it) }
    /** SnowSky: the names read after the curve (they never decide the slot). */
    private suspend fun withNames(c: FiioCodec, state: FiioReadback) = if (c.config.userSlotNames) state.copy(names = readNames(c)) else state
    /** The preamp query of a DAC that may answer it with its bypass "no EQ active" frame ([FiioConfig.bypassPreampAnswersAsCount]): the 0x17 reply, or on the bypass slot that one 0x18 frame. */
    private suspend fun bypassPreampReply(c: FiioCodec, activeSlot: Int): ByteArray {
        val f = c.queryPreamp()
        val raw = request(f.reportId, f.payload()) { p -> runCatching {
            val l = c.logicalReply(f.reportId, p, p.size)
            require(l[4] == f.payload()[4] || c.isBypassNoEqReply(l, activeSlot))
        }.isSuccess }
        return c.logicalReply(f.reportId, raw, raw.size)
    }
    private suspend fun readFiioBody(c: FiioCodec, slot: ByteArray, names: Map<Int, String> = emptyMap(),
                                     stop: () -> Boolean = { false }): FiioReadback {
        val count = fiioReply(c, c.queryCount())
        settlePreamp(stop)
        val bypassCheck = c.config.bypassPreampAnswersAsCount && c.parseSlot(slot) == c.config.bypassSlot
        val preamp = if (bypassCheck) bypassPreampReply(c, c.parseSlot(slot)) else fiioReply(c, c.queryPreamp())
        if (bypassCheck && c.isBypassNoEqReply(preamp, c.parseSlot(slot))) // measured on the RETRO NANO: Close EQ answers the preamp query with a 0x18 frame, data 0; no bands to read
            return FiioReadback(c, c.bypassSnapshot(slot, count, fiioReply(c, c.querySlot())), names = names)
        val bands = c.activeBandQueries(c.parseCount(count)).map {
            if (stop()) throw VisitStopped()
            fiioReply(c, it)
        }
        // USER band/preamp traffic corrupts the SnowSky slot reply. Never query/predict it here.
        // 0..6 may still be a stock preset, and Close EQ is stable: retain their closing guard.
        val opening = c.parseSlot(slot)
        val raw = if (melody && (opening in c.config.userSlots || opening in 7..9))
            c.melodyUserSnapshot(slot, count, preamp, bands)
        else {
            val closing = fiioReply(c, c.querySlot())
            // SnowSky cold plug on a USER slot: the first reply is a boot value (0 on the Tiny A, Pixel 14.10.2026) and
            // after the band reads the same register says the last band index. A stock preset answers the same both times.
            if (melody && c.parseSlot(closing) != opening && c.parseSlot(closing) in 7..9) c.melodyUserSnapshot(closing, count, preamp, bands)
            else c.snapshot(slot, count, preamp, bands, closing)
        }
        return FiioReadback(c, raw, names = names)
    }
    private suspend fun readName(c: FiioCodec, slot: Int) = c.parseName(fiioReply(c, c.queryName(slot)), slot)
    /** After a verified save the USER slot takes the profile's name, unless the name is in another script than Latin
     * ([FiioCodec.nameFitsSlot]): then the slot keeps its own. A name that does not read back is a note, never a failed save:
     * the EQ is already on the DAC. */
    private suspend fun nameAfterSave(c: FiioCodec, back: FiioReadback, slot: Int, profileName: String): Pair<FiioReadback, String?> {
        if (!FiioCodec.nameFitsSlot(profileName)) return back to null
        val name = FiioCodec.slotName(profileName, c.config.nameLength)
        if (name.isEmpty() || back.names[slot] == name) return back to null
        return try {
            writeAndConsumeEcho(c.writeName(slot, name))
            val read = retryTimeouts { readName(c, slot) }
            back.copy(names = back.names + (slot to read)) to (if (read == name) null else "Slot name reads back as $read, not $name")
        } catch (e: LinkTimeoutException) {
            back to "Slot name not confirmed: no reply"
        } catch (e: IllegalArgumentException) { back to "Slot name not confirmed: ${e.message}" }
    }
    /** Renames one USER slot (KA15) and reads the name back; the DAC's EQ is untouched. */
    suspend fun renameSlot(slot: Int, name: String, explicitUserAction: Boolean): String = guarded {
        require(explicitUserAction) { "Rename requires an explicit user action" }
        val c = codec()
        val frame = c.writeName(slot, name)
        retryTimeouts { readName(c, slot) }
        writeAndConsumeEcho(frame)
        retryTimeouts { readName(c, slot) }
    }
    suspend fun read(): FiioReadback = guarded { codec().let { c -> retryTimeouts(5) { readFiio(c) } } }
    /** Switches the DAC to USER [slot], as its own preset button would (nothing is written or saved), and returns the slot one
     * query confirms; no band is read. A tap on a slot Contour already knows, and the end of the background scan on connect.
     * Same echo and settle handling as [readSlot]; the SnowSky DACs always select. The caller compares the answer with [slot]. */
    suspend fun selectSlot(slot: Int, explicitUserAction: Boolean): Int = guarded {
        require(explicitUserAction) { "Switching slots requires an explicit user action" }
        val c = codec()
        selectAndConfirm(c, c.selectUserSlot(slot))
    }
    /** [selectSlot] for the model's bypass / Close EQ ([FiioCodec.selectBypassSlot]): only to put the DAC back on the slot it was found on (the bench's `select`). The app never calls it. */
    suspend fun selectBypassSlot(explicitUserAction: Boolean): Int = guarded {
        require(explicitUserAction) { "Switching slots requires an explicit user action" }
        val c = codec()
        selectAndConfirm(c, c.selectBypassSlot())
    }
    private suspend fun selectAndConfirm(c: FiioCodec, select: FiioFrame): Int = c.parseSlot(selectAndQuery(c, select))
    private suspend fun selectAndQuery(c: FiioCodec, select: FiioFrame): ByteArray {
        if (c.config.consumeWriteEchoes) writeAndConsumeEcho(select, requireEcho = melody) else send(select.reportId, select.payload())
        preampUnsettled = true
        pause(SELECT_SETTLE_MS)
        turnOnEq(c)
        return retryTimeouts { fiioReply(c, c.querySlot()) }
    }
    /** A USER slot was chosen, so it has to play ([FiioConfig.eqSwitch]). Nothing goes out when the EQ is on already. */
    private suspend fun turnOnEq(c: FiioCodec) {
        if (!c.config.eqSwitch) return
        suspend fun on() = c.parseEqSwitch(retryTimeouts { fiioReply(c, c.queryEqSwitch()) })
        if (on()) return
        c.turnOnEq().let { send(it.reportId, it.payload()) }
        pause(SELECT_SETTLE_MS)
        check(on()) { "The DAC did not turn its EQ on" }
    }
    /** [readSlot] for the background: always one select, its check and the EQ, no names. The caller returns to the slot that played.
     * [stop] is asked between complete exchanges and ends the read with [VisitStopped]. */
    internal suspend fun visitSlot(slot: Int, stop: () -> Boolean): FiioReadback = guarded {
        val c = codec()
        val selected = selectAndQuery(c, c.selectUserSlot(slot))
        val actual = c.parseSlot(selected)
        if (actual != slot) throw SlotMismatchException(actual, slot, "FiiO slot switch failed")
        retryTimeouts(3) { readFiioBody(c, selected, stop = stop) }
    }
    /** One repeat for a DAC that confirms another slot: the visit must not end on a bank nobody chose. */
    internal suspend fun returnToSlot(slot: Int) = guarded {
        val c = codec()
        var actual = selectAndConfirm(c, c.selectUserSlot(slot))
        if (actual != slot) actual = selectAndConfirm(c, c.selectUserSlot(slot))
        if (actual != slot) throw SlotMismatchException(actual, slot, "FiiO did not return to its slot")
    }
    /** A tap on a FiiO USER slot Contour has not seen, and the background scan on connect: switches the DAC to USER [slot], as its own
     * preset button would (nothing is written or saved), and reads that slot. The SnowSky DACs always select, like a send: their USER slot reply may be stale. */
    suspend fun readSlot(slot: Int, explicitUserAction: Boolean): FiioReadback = guarded {
        require(explicitUserAction) { "Reading another slot requires an explicit user action" }
        val c = codec()
        val before = if (melody) null else read()
        if (before?.raw?.activeSlot != slot) {
            val select = c.selectUserSlot(slot)
            if (c.config.consumeWriteEchoes) writeAndConsumeEcho(select, requireEcho = melody) else send(select.reportId, select.payload())
            preampUnsettled = true
            pause(SELECT_SETTLE_MS)
            turnOnEq(c)
        }
        val selected = retryTimeouts { fiioReply(c, c.querySlot()) }
        val selectedSlot = c.parseSlot(selected)
        if (selectedSlot != slot) throw SlotMismatchException(selectedSlot, slot,
            if (melody) melodySlotMismatch(c, slot, selectedSlot) else "FiiO slot switch failed")
        if (melody) withNames(c, retryTimeouts { readFiioBody(c, selected) }) else retryTimeouts(5) { readFiio(c) }
    }
    /** [targetSlot]: the USER slot chosen in the app (KA15 slot picker); null = the target's fixed destination.
     * [onProgress] (done, total): the HID frames completed so far out of those planned; called on the calling thread. */
    suspend fun write(profile: Profile, explicitHold: Boolean, targetSlot: Int? = null, onProgress: ((done: Int, total: Int) -> Unit)? = null): FiioWriteResult {
        guard()
        // A DAC that leaves the USB bus on SAVE ([FiioConfig.disconnectOnSave]) ends the session at the SAVE frame: no guard after it (the session is gone or going), the result is pending.
        return writeBody(profile, explicitHold, targetSlot, onProgress).also { if (!it.pending) guard() }
    }
    private suspend fun writeBody(profile: Profile, explicitHold: Boolean, targetSlot: Int?, onProgress: ((done: Int, total: Int) -> Unit)?): FiioWriteResult {
        require(explicitHold) { "HOLD TO SEND required" }
        validate(profile)
        // Frames planned: the read before, select + check + backup read, preamp + count + one per band, save, the read-back, the name.
        val fiio = config
        val leavesOnSave = fiio.disconnectOnSave
        val readFrames = 3 + codec().padToDeviceCount(profile.bands).size + (if (melody) 0 else 1) + (if (fiio.userSlotNames) fiio.userSlots.size else 0)
        progress = onProgress
        stepsDone = 0
        val extra = if (fiio.productName == "FIIO KA17") 9 else if (fiio.mutedSend) 1 else 0
        stepsTotal = readFrames + (2 + readFrames) + (2 + codec().padToDeviceCount(profile.bands).size) + extra + 1 + (if (leavesOnSave) 0 else readFrames + (if (fiio.userSlotNames) 2 else 0))
        onProgress?.invoke(0, stepsTotal)
        return try {
            val before = read()
            val c = before.codec
            val fitted = profile.copy(bands = c.padToDeviceCount(profile.bands), preampDb = profile.effectivePreampDb(c.config.dsp))
            // The Air Link ([FiioConfig.writesActiveUserSlot]): with no slot chosen in the app, the USER slot the DAC is on is the destination, with no preset switch (devicePEQ writes the
            // active preset). 09.12.2026: on firmware 2.3.0 a send to slot 8 failed twice while the tester's unit sat on Custom2, so the slot it reports, not a number from devicePEQ, decides.
            val onUserSlot = before.raw.activeSlot.takeIf { targetSlot == null && !melody && c.config.writesActiveUserSlot && it in c.config.userSlots }
            if (onUserSlot != null) note("FiiO send: to USER slot $onUserSlot, the slot the DAC is on (no preset switch)")
            val p = c.planOnExplicitSend(fitted, targetSlot ?: onUserSlot ?: config.userSlots.min(), true)
            // The official app never switches presets to save the active one. On the Pixel a KA15 preset
            // switch silenced every later HID reply (hardware, 03.10.2026), so only switch when needed.
            // The SnowSky DACs must always select: their initial USER slot reply may already be stale.
            val alreadyActive = !melody && before.raw.activeSlot == p.targetSlot
            if (alreadyActive) stepsTotal -= 2 + readFrames // no switch, and the read before is the backup
            suspend fun select(plan: FiioWritePlan) {
                // 0x19 saves the active preset whatever its slot byte says, so another USER slot needs the switch.
                if (c.config.consumeWriteEchoes) writeAndConsumeEcho(plan.selection, requireEcho = melody) else send(plan.selection.reportId, plan.selection.payload())
                pause(plan.delayAfterSelectMs.toLong())
            }
            if (!alreadyActive) select(p)
            val selected = confirmSlot(c, p.selectionVerification, p.targetSlot)
            val selectedSlot = c.parseSlot(selected)
            if (selectedSlot != p.targetSlot) {
                if (melody) throw SlotMismatchException(selectedSlot, p.targetSlot, melodySlotMismatch(c, p.targetSlot, selectedSlot))
                // Only a preset switch and slot queries went out, no preamp, band or save frame: the DAC holds the EQ it held, so the app reports a refused send, not an interrupted one.
                throw FiioSelectionRefused(selectedSlot, p.targetSlot, "FiiO destination selection failed: asked for slot ${p.targetSlot}, the DAC reports slot $selectedSlot (it was on slot ${before.raw.activeSlot}); nothing was written")
            }
            if (!alreadyActive) turnOnEq(c)
            val backup = if (melody) retryTimeouts { readFiioBody(c, selected) }
                else if (alreadyActive) before else retryTimeouts { readFiio(c) }
            val writes = c.writesAfterSelection(p, selected, backup.raw)
            val volume = Ka17Volume.silence(this, c)
            writes.forEach {
                if (c.config.consumeWriteEchoes) writeAndConsumeEcho(it) else send(it.reportId, it.payload())
                if ((it.payload()[4].toInt() and 255) == FiioCodec.COUNT) pause(p.delayAfterCountMs.toLong())
                pause(c.config.writeGapMs.toLong())
            }
            pause(p.delayBeforeSaveMs.toLong())
            if (leavesOnSave) {
                // The DAC leaves the USB bus after SAVE (devicePEQ: the JA11): the frame is the last thing asked of it - no echo, no wait, no read, no guard (the session is gone or going). Nothing is verified here:
                // the first read after the DAC is back must show [FiioWritePlan.expected] (the app: DeviceController's pending save; the bench: read-plan or parse --expect).
                guard()
                // An IOException here is the transport's session check after the transfer (the DAC detached with the frame): the frame went out, and the read after the DAC is back decides, so it is pending, not a failure.
                // A frame that did not go out is no IOException (a short report is an IllegalArgumentException) and the read after it would not match.
                try {
                    mutations++
                    link.send(p.save.reportId, ReportKind.OUTPUT, p.save.payload())
                } catch (e: RuntimeException) {
                    if (!e.isLinkFailure()) throw e
                    note("SAVE: the session ended with the frame (the DAC left the bus): ${e.message}")
                }
                frameDone()
                return FiioWriteResult(false, null, null, expected = p.expected, pending = true)
            }
            if (melody) saveMelody(p.save) else if (c.config.consumeWriteEchoes) saveKa15(p.save) else send(p.save.reportId, p.save.payload())
            pause(p.delayAfterSaveMs.toLong())
            val back = if (melody) {
                // SAVE restores the slot register. Anchor the snapshot before any band/preamp traffic.
                val saved = retryTimeouts { fiioReply(c, c.querySlot()) }
                val savedSlot = c.parseSlot(saved)
                if (savedSlot != p.targetSlot) throw SlotMismatchException(savedSlot, p.targetSlot, melodySlotMismatch(c, p.targetSlot, savedSlot))
                // The names read before the send stand; nameAfterSave updates the slot written.
                retryTimeouts { readFiioBody(c, saved) }.copy(names = before.names)
            } else retryTimeouts { readFiio(c) }
            val ok = c.matches(p.expected, back.raw)
            if (ok) volume?.restore(this, c)
            if (!ok) FiioWriteResult(false, "FiiO native register mismatch", back)
            else if (!c.config.userSlotNames) FiioWriteResult(true, null, back)
            else nameAfterSave(c, back, p.targetSlot, profile.name).let { (named, note) -> FiioWriteResult(true, note, named) }
        } finally { progress = null }
    }
}
