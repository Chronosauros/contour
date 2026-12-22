package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*

data class KtWriteOutcome<M : KtModelSpec>(
    val verified: Boolean, val pending: Boolean, val reason: String?, val readback: KtSnapshot<M>?,
)

/**
 * How long a KT DAC that was saved is waited for once it is back on USB. After SAVE it leaves the bus and returns in 0.8-3 s (JCally JM12, runs 2026-11-10-jcally-jm12-*); twice it came back and
 * answered no read until it was unplugged and plugged in again. The app reads again every second; after [SILENT_READS] reads that failed with the DAC on the bus the send ends, never as saved, and
 * [silentVerdict] is what it tells the person.
 */
object KtSaveWait {
    const val SILENT_READS = 5
    fun silentVerdict(failedReads: Int): String? =
        if (failedReads >= SILENT_READS) "the DAC is back on USB but does not answer; unplug it, plug it back in, then tap to read it" else null
}

/** One serialized session. The adapter owns the endpoint, waiting and connection checks. */
class KtSuspendSession<M : KtModelSpec>(
    val model: M,
    private val link: ReportLink,
    private val deviceKey: String = model.productName,
    private val checkEndpoint: (() -> Unit)? = null,
    private val note: (String) -> Unit = {},
) {
    private fun guard() { checkEndpoint?.invoke() }

    private inline fun <T> guarded(block: () -> T): T {
        guard()
        return block().also { guard() }
    }

    /** The plan of the last [write], set as soon as its read is done (before the first mutating frame). */
    var lastPlan: KtPlan<M>? = null
        private set

    private companion object { const val REQUEST_MS = 200 }

    private suspend fun reply(f: KtFrame, command: Int = KtCodec.READ): KtReply {
        val reg = f.payload[0].toInt() and 255
        val bytes = link.request(f.reportId, f.payload, REQUEST_MS) { p -> runCatching {
            KtCodec.parseRegister(KtReply(deviceKey, f.reportId, p), deviceKey, reg, command)
        }.isSuccess }
        return KtReply(deviceKey, f.reportId, bytes)
    }

    /** The EQ registers, the enable register once more to prove it did not change, then the channel flags (best effort). */
    suspend fun read(): KtSnapshot<M> = guarded {
        val replies = KtCodec.readQueries(model).map { reply(it) }
        val required = KtCodec.snapshot(model, deviceKey, replies)
        val enable = model.registers.enableRegister
        val closing = KtCodec.parseRegister(reply(KtCodec.readRegister(enable)), deviceKey, enable)
        require(closing == required.registers.single { it.register == enable }) { "KT EQ enable changed during read" }
        // Last and best-effort: unsupported flags must not break a previously working EQ read.
        val flags = optionalFlags()
        val s = KtCodec.snapshot(model, deviceKey, replies + listOfNotNull(flags))
        if (s.digitalGain == null) note("KT channel layout unknown: no valid 0x01 reply; digital DAC gain unknown.")
        s
    }

    private suspend fun optionalFlags(): KtReply? = try {
        link.optionalRead("channel-flags") { reply(KtCodec.readRegister(KtCodec.CHANNEL_FLAGS_REGISTER)) }
    } catch (e: LinkTimeoutException) {
        guard(); null
    } catch (e: LinkClosedException) {
        // Only NativePort can re-check liveness after an optional request failed.
        val recheck = checkEndpoint ?: throw e
        recheck()
        null
    } catch (e: IllegalArgumentException) { guard(); null }

    /** What [write] would send for [profile] given the state [before] (nothing is sent). */
    fun plan(profile: Profile, before: KtSnapshot<M>, eqEnabled: Boolean? = true): KtPlan<M> =
        KtCodec.compile(profile, before, eqEnabled)

    /** Reads the DAC, then writes [profile] (bands, and the EQ switch when it differs from [eqEnabled]; null = the switch is left as the read found it) register by register, every write
     * acknowledged, then SAVE. Returns a pending outcome: the read after the DAC is back decides. */
    suspend fun write(profile: Profile, explicitHold: Boolean, eqEnabled: Boolean? = true): KtWriteOutcome<M> {
        guard() // not again after SAVE: the DAC is off the bus by then
        require(explicitHold) { "HOLD TO SEND required" }
        return run(plan(profile, read(), eqEnabled).also { lastPlan = it })
    }

    /** Reads the DAC, then writes only the EQ switch (register 0x24) and SAVE; the bands stay. Pending like [write]. Refused when the switch is already there. */
    suspend fun writeSwitch(eqEnabled: Boolean, explicitHold: Boolean): KtWriteOutcome<M> {
        guard()
        require(explicitHold) { "An explicit user action is required" }
        return run(KtCodec.compileSwitch(read(), eqEnabled).also { lastPlan = it })
    }

    /** The 0x3B value the last [writeGlobalGain] found on the DAC (what a restore writes back), set before its first mutating frame. */
    var lastGainBefore: KtRegisterValue? = null
        private set

    /**
     * Reads the DAC and its Global Gain (0x3B), then writes only the Global Gain to [step] (1-15; step 0 is refused before anything is read), acknowledged,
     * and with [save] SAVE: pending like [write] (the DAC leaves the bus; the proof is [readGlobalGain] after it is back, against
     * [KtPlan<M>.expectedGlobalGain], with [KtCodec.mismatches]). Without [save] the write stays in RAM and the gain is read back in the same
     * session: verified or not at once. The bands and the EQ switch are not touched. Refused (nothing written) when 0x3B does not answer or does not read
     * as a plain step.
     */
    suspend fun writeGlobalGain(step: Int, explicitHold: Boolean, save: Boolean = true): KtWriteOutcome<M> {
        guard()
        require(explicitHold) { "An explicit user action is required" }
        require(model.globalGainUserSteps != null) { "${model.productName} offers no Global Gain: register 0x3B is never written for it" }
        KtCodec.requireGlobalGainStep(step)
        val before = read()
        val current = readGlobalGain() ?: throw LinkTimeoutException("Global Gain (0x3B) gave no valid reply; nothing written")
        lastGainBefore = current
        val plan = KtCodec.compileGlobalGain(before, current, step, save).also { lastPlan = it }
        if (save) return run(plan)
        sendFrames(plan)
        val back = read()
        val gain = readGlobalGain()
        val problems = KtCodec.mismatches(plan, back, gain)
        return KtWriteOutcome(problems.isEmpty(), false, problems.joinToString("; ").ifEmpty { null }, back)
    }

    /** The Global Gain register (0x3B), read only and best effort: the raw four bytes, or null when the DAC gives no valid reply. Read only; the write is [writeGlobalGain]. */
    suspend fun readGlobalGain(): KtRegisterValue? = guarded {
        val reg = KtCodec.GLOBAL_GAIN_REGISTER
        try {
            val back = link.optionalRead("global-gain") { reply(KtCodec.readRegister(reg)) }
            KtCodec.parseRegister(back, deviceKey, reg)
        } catch (e: LinkTimeoutException) {
            guard(); null
        } catch (e: LinkClosedException) {
            guard(); throw e
        } catch (e: IllegalArgumentException) { guard(); null }
    }

    // ---- factory reset (CLEAR, 0x43): backup, the frame, the read after it, the restore. Bench only (KtReset) ------------------------------------------------------------------

    /**
     * What the DAC holds right now, as a [KtResetBackup]: the EQ registers and the Global Gain (0x3B). Used before CLEAR (the backup) and after it (what CLEAR left). Nothing is written.
     */
    suspend fun captureForReset(explicitUserAction: Boolean, takenAtMs: Long): KtResetBackup<M> = guarded {
        require(explicitUserAction) { "A backup before a reset requires an explicit user action" }
        val state = read()
        KtResetBackup(takenAtMs, state, readGlobalGain())
    }

    /**
     * Sends CLEAR (the vendor's flash clear), built from [ticket] only, and waits for the DAC to echo it (byte 6 = 3 is the ack the vendor tool waits for). A missing answer is a
     * note, never an exception: the DAC may restart or leave the bus, and nothing counts as reset until a read after it says so. No SAVE follows (the vendor sequence has none).
     * Then the session waits [KtReset.SETTLE_MS]; the read after it is the caller's.
     */
    suspend fun factoryClear(ticket: KtResetTicket, log: (String) -> Unit = {}): KtResetSent {
        require(model.resetOffered) { "${model.productName} has no reset in Contour: CLEAR (0x43) is never sent to it" }
        guard()
        require(ticket.model == model && ticket.deviceKey == deviceKey) { "Reset confirmed for another KT device" }
        val frame = KtCodec.compileClear(ticket)
        var acknowledged = false
        var note: String? = null
        try {
            val reply = link.request(frame.reportId, frame.payload, REQUEST_MS) { KtCodec.isClearReply(it) }
            acknowledged = KtCodec.clearAck(reply, model.registers)
            if (!acknowledged) note = "CLEAR was echoed with byte 6 = ${reply[6].toInt() and 255}, not ${model.registers.writeAck}: whether it ran is for the read after to say"
        } catch (e: LinkTimeoutException) {
            note = "no acknowledgement of CLEAR (the DAC may have restarted or left the bus): whether it ran is for the read after to say"
        }
        log("reset: CLEAR sent" + (note?.let { ", $it" } ?: ", acknowledged"))
        link.pause(KtReset.SETTLE_MS.toInt())
        return KtResetSent(acknowledged, note)
    }

    /**
     * Writes [backup] back after a CLEAR, given what the read after it found ([after]): the EQ switch and the bands the CLEAR changed, byte for byte ([KtCodec.compileRestore]) and SAVE,
     * then, after the DAC is back (a read proves it), the Global Gain when it differs ([writeGlobalGain]), SAVE again, and a last read. Every SAVE takes the DAC off the USB bus: this
     * session runs on a transport that survives that (the bench replays the rig's log and the rig reconnects between calls); the app's transport does not, so it will need the same steps
     * as separate sessions. A step that fails is a line, never a silent skip; [KtRestoreResult.ok] is true only when everything that had to be written read back as saved.
     */
    suspend fun restoreAfterReset(backup: KtResetBackup<M>, after: KtResetBackup<M>, log: (String) -> Unit = {}): KtRestoreResult {
        guard()
        backup.problems(model).let { require(it.isEmpty()) { "Backup incomplete: " + it.joinToString("; ") } }
        val lines = ArrayList<String>()
        var ok = true
        var lost = false
        val plan = KtCodec.compileRestore(backup.snapshot, after.snapshot)
        if (plan == null) lines += "EQ switch and bands: unchanged by the reset, nothing written"
        else try {
            lastPlan = plan
            run(plan)
            link.pause(KtReset.SETTLE_MS.toInt()) // the DAC left the bus on SAVE: the read below is the first thing asked of it
            val problems = KtCodec.mismatches(plan, read())
            log("reset restore: EQ switch and bands ${if (problems.isEmpty()) "VERIFIED" else "NOT VERIFIED"}")
            lines += if (problems.isEmpty()) "EQ switch and bands: restored" else "EQ switch and bands: NOT restored: ${problems.joinToString("; ")}"
            if (problems.isNotEmpty()) ok = false
        } catch (e: RuntimeException) {
            if (e !is LinkClosedException && e !is LinkTimeoutException && e !is IllegalArgumentException) throw e
            lines += "EQ switch and bands: NOT restored: ${e.message}"; ok = false; lost = e !is IllegalArgumentException
        }
        val wanted = requireNotNull(backup.globalGain)
        if (lost) { lines += "Global Gain: not restored (the DAC session ended)"; ok = false }
        else if (after.globalGain?.value == wanted.value) lines += "Global Gain: unchanged by the reset, nothing written"
        else try {
            val step = requireNotNull(KtCodec.globalGainStep(wanted))
            writeGlobalGain(step, explicitHold = true, save = true)
            link.pause(KtReset.SETTLE_MS.toInt())
            val problems = KtCodec.mismatches(requireNotNull(lastPlan), read(), readGlobalGain())
            log("reset restore: Global Gain ${if (problems.isEmpty()) "VERIFIED" else "NOT VERIFIED"}")
            lines += if (problems.isEmpty()) "Global Gain: restored" else "Global Gain: NOT restored: ${problems.joinToString("; ")}"
            if (problems.isNotEmpty()) ok = false
        } catch (e: RuntimeException) {
            if (e !is LinkClosedException && e !is LinkTimeoutException && e !is IllegalArgumentException) throw e
            lines += "Global Gain: NOT restored: ${e.message}"; ok = false
        }
        return KtRestoreResult(lines, ok)
    }

    internal suspend fun sendFrames(p: KtPlan<M>) {
        require(p.model == model && p.deviceKey == deviceKey && model.qualified) { "Unqualified KT model" }
        for (f in p.frames) {
            if (f.expectsReply) {
                val reg = f.payload[0].toInt() and 255
                val response = try {
                    reply(f, KtCodec.WRITE)
                } catch (e: LinkTimeoutException) {
                    throw LinkTimeoutException("KT write acknowledgement missing at 0x${reg.toString(16)}; send stopped", e)
                }
                KtCodec.checkWriteAck(response, deviceKey, reg, model.registers)
            } else {
                link.send(f.reportId, ReportKind.OUTPUT, f.payload)
                // SAVE can immediately detach the DAC. No wait, retry or further transfer.
                if (p.reconnectAfterSave && KtCodec.isSave(f.payload)) return
            }
            if (f.delayAfterMs > 0) link.pause(f.delayAfterMs)
        }
    }

    private suspend fun run(p: KtPlan<M>): KtWriteOutcome<M> {
        sendFrames(p)
        if (!model.saveOnSend) {
            val back = read()
            val problems = KtCodec.mismatches(p, back)
            return KtWriteOutcome(problems.isEmpty(), false, problems.joinToString("; ").ifEmpty { null }, back)
        }
        val message = if (model.perf) "Save sent; the DAC reconnects: read it again after it is back and compare (not verified)"
            else "Saved. The DAC restarts - Contour reads it again when it is back."
        return KtWriteOutcome(false, true, message, null)
    }
}
