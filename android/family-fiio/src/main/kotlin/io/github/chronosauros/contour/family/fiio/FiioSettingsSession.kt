package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.native.SettingReading
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.FiioSuspendSession.Companion.FILTER_SETTLE_MS
import io.github.chronosauros.contour.family.fiio.FiioSuspendSession.Companion.LATE_READBACK_MS
import io.github.chronosauros.contour.family.fiio.FiioSuspendSession.Companion.LATE_READBACKS
import io.github.chronosauros.contour.core.native.SettingRead
import io.github.chronosauros.contour.core.native.SettingWriteOutcome

interface FiioProbeSink {
    fun tx(layer: String, cmd: String, hex: String)
    fun rx(layer: String, cmd: String, hex: String)
    fun noReply(layer: String, cmd: String)
    fun note(layer: String, text: String)
}

/** The write self-test of one setting: [result] is OK, MISMATCH, NO_REPLY or RESTORE_FAILED; a value is null where the DAC did not answer. */
data class WriteTestResult(val id: String, val from: Int?, val to: Int?, val back: Int?, val restored: Int?, val result: String, val extra: String? = null) {
    fun line() = "WRITETEST $id from=${from ?: "none"} to=${to ?: "none"} back=${back ?: "none"} restored=${restored ?: "none"} result=$result"
}

/**
 * Reads every readable setting of the device's list ([FiioConfig.settings]), one `get` after another through the same request
 * path as a normal read; nothing is written. [log] gets every TX and RX as hex with the setting id.
 *
 * Slot register: on the SnowSky DACs a USER slot's 0x16 reply goes stale after any other query and is right only straight after a
 * select or SAVE (PROTOCOL.md, commit 1a6f96b). Nothing here reads, assumes or changes the slot, and the app keeps the slot it
 * knows. The next normal read tolerates whatever the register holds (it already treats an opening reply that differs from the
 * closing one as "USER slot, number unknown"), except a value that looks like a USER slot id (160..162): so the toggles and the
 * choices, whose replies are small numbers (0..6), are read last and the levels first.
 */
suspend fun FiioSuspendSession.readSettings(log: (String) -> Unit = {}): List<SettingReading> =
    requireNotNull(readSettings({ false }, log))

/** Null when [stop], asked between complete exchanges, ended the read. A part of the settings is not a result: VOLUME needs VOLUME STEPS. */
internal suspend fun FiioSuspendSession.readSettings(stop: () -> Boolean, log: (String) -> Unit = {}): List<SettingReading>? = guarded {
    val c = codec()
    val readable = config.settings.filter { it.read is SettingRead.FiioGet }
    fun readRank(s: DacSetting) = if (s.kind == SettingKind.TOGGLE || s.kind == SettingKind.CHOICE) 1 else 0
    // The header info (sample rate, firmware) goes last. FiiO's own pause between commands for the model.
    val gap = (FiioProbe.fiioGapMs(c.config) ?: 0).toLong()
    val jobs = buildList<suspend () -> SettingReading> {
        for (s in readable.sortedBy(::readRank)) {
            val r = s.read as SettingRead.FiioGet
            add { readOne(c, s.id, r.command, r.replyData, r.decode, false, log) }
        }
        for (i in config.info) add { readOne(c, i.id, i.command, i.replyData, i.decode, true, log) }
    }
    val readings = jobs.mapIndexed { n, job ->
        if (n > 0) pause(gap)
        if (stop()) return@guarded null
        job()
    }
    // VOLUME STEPS arrives after VOLUME. Check the scale before publishing or backing up the reading.
    val volume = readable.firstOrNull { it.id == "volume" } ?: return@guarded readings
    val top = volume.maxFor { id -> readings.firstOrNull { it.id == id }?.value }
    readings.map { r ->
        if (r.id == volume.id && (r.value ?: Int.MIN_VALUE) > top) r.copy(value = null, note = "unparsable reply")
        else r
    }
}
internal fun hex(b: ByteArray) = b.joinToString(" ") { it.toHexString() }
private suspend fun FiioSuspendSession.readOne(c: FiioCodec, id: String, cmd: Int, replyData: Int, decode: (ByteArray) -> Int?, crcOptional: Boolean, log: (String) -> Unit): SettingReading {
    val f = c.querySetting(cmd)
    val tx = f.payload()
    log("settings $id TX ${hex(tx)}")
    try {
        val rx = link.optionalRead(id) {
            request(f.reportId, tx) { p -> p.size >= 7 && (p[0].toInt() and 255) == 0xBB &&
                (p[1].toInt() and 255) == 0x0B && (p[4].toInt() and 255) == cmd }
        }
        val logical = runCatching { c.settingReply(rx, cmd, replyData, crcOptional) }
        log("settings $id RX ${hex(logical.getOrDefault(rx))}")
        val value = logical.getOrNull()?.let { runCatching { decode(it) }.getOrNull() }
        log("settings $id = ${value ?: "NO REPLY (unparsable)"}")
        return SettingReading(id, value, if (value == null) "unparsable reply" else null)
    } catch (e: LinkTimeoutException) {
        log("settings $id NO REPLY")
        return SettingReading(id, null, "no reply")
    }
}
/** One settings read with up to two tries (a silent DAC is asked once more; an unparsable reply too). Reads only. */
internal suspend fun FiioSuspendSession.readValue(c: FiioCodec, s: DacSetting, log: (String) -> Unit): Int? {
    val r = s.read as? SettingRead.FiioGet ?: return null
    val gap = (FiioProbe.fiioGapMs(c.config) ?: 0).toLong()
    repeat(2) { n ->
        if (n > 0) pause(gap)
        readOne(c, s.id, r.command, r.replyData, r.decode, false, log).value?.let { return it }
    }
    return null
}
/**
 * One settings write: the SET, its echo (every write consumes its echo; the KA15 stops answering when writes pile up unread), the model's gap, then
 * the read-back: a GET of the same command, at most two tries. [request] takes only a reply whose command byte is the setting's, so a stale
 * report of another command is dropped, never taken for the value. A missing echo is logged and does not decide: the read-back does.
 */
internal suspend fun FiioSuspendSession.writeOne(c: FiioCodec, s: DacSetting, value: Int, log: (String) -> Unit): SettingWriteOutcome {
    val frame = c.setSetting(s, value)
    val gap = (FiioProbe.fiioGapMs(c.config) ?: 0).toLong()
    val tx = frame.payload()
    val cmd = tx[4]
    pause(gap)
    log("settings ${s.id} SET TX ${hex(tx)}")
    if (c.config.productName == "FIIO KA17") {
        // The KA17 has no SET echo. The GET below verifies the new value.
        send(frame.reportId, tx)
        pause(200)
    } else try {
        val echo = request(frame.reportId, tx) { p -> p.size >= 6 && p[0] == 0xAA.toByte() && p[1] == 0x0A.toByte() && p[4] == cmd }
        log("settings ${s.id} SET RX ${hex(echo)}")
    } catch (e: RuntimeException) {
        if (!e.isLinkFailure()) throw e
        // a row that makes the DAC leave the bus ([DacSetting.reconnectsAfterWrite]) may lose its echo to the detach: not an error, the read after it is back decides
        if (e !is LinkTimeoutException && !s.reconnectsAfterWrite) throw e
        log("settings ${s.id} SET no echo")
    }
    if (s.reconnectsAfterWrite) {
        require(reconnected?.invoke() == true) {
            "Missing USB detach and return after ${s.label} SET"
        }
    }
    pause(gap)
    // The KA15 stopped answering after a FILTER write read back at once (17.10.2026): it settles first, the late re-reads below stay as the second chance.
    if (settleBeforeReadMs(c, s) > 0) pause(settleBeforeReadMs(c, s))
    var got = readValue(c, s, log)
    var late = 0
    while (got != value && late < LATE_READBACKS) {
        late++
        log("settings ${s.id} read-back ${got ?: "NO REPLY"} (wrote $value), asking again in $LATE_READBACK_MS ms ($late of $LATE_READBACKS)")
        pause(LATE_READBACK_MS)
        got = readValue(c, s, log)
    }
    log("settings ${s.id} read-back ${got ?: "NO REPLY"} (wrote $value)")
    return when {
        got == null -> SettingWriteOutcome.NoReply
        got == value -> SettingWriteOutcome.Verified
        else -> SettingWriteOutcome.Mismatch(got)
    }
}
/** How long a settings write waits before its first read-back: the KA15 FILTER needs [FILTER_SETTLE_MS], every other row only the model's gap. */
private fun FiioSuspendSession.settleBeforeReadMs(c: FiioCodec, s: DacSetting): Long =
    if (s.id == "filter" && !melody && c.config.consumeWriteEchoes) FILTER_SETTLE_MS else 0L
/** One setting as the DAC reads now (up to two tries), or null when it does not answer. Reads only: the bench's `setting-plan` takes the value to restore from it. */
suspend fun FiioSuspendSession.readSetting(id: String, log: (String) -> Unit = {}): Int? = guarded {
    val c = codec()
    val s = config.settings.firstOrNull { it.id == id } ?: throw IllegalArgumentException("$id is not in the ${config.productName} list")
    readValue(c, s, log)
}
/** What the read-back said: the value when it answered, else null. */
private fun back(o: SettingWriteOutcome, wrote: Int): Int? = when (o) {
    SettingWriteOutcome.Verified -> wrote
    is SettingWriteOutcome.Mismatch -> o.read
    SettingWriteOutcome.NoReply, SettingWriteOutcome.NotQuiet -> null
}
/**
 * Sets one setting of the connected model and reads it back ([writeOne]). Refuses (IllegalArgumentException) what [DacWrite] refuses: a setting
 * that is not in this model's list, USB AUDIO, the never-send commands, a value out of range. The app calls it only for a setting whose
 * [DacSetting.writeEnabled] is true (proven, or a review build; the controller checks), and the perf-only write self-test uses [writeTest].
 */
suspend fun FiioSuspendSession.writeSetting(id: String, value: Int, log: (String) -> Unit = {}): SettingWriteOutcome = guarded {
    val c = codec()
    val s = config.settings.firstOrNull { it.id == id } ?: throw IllegalArgumentException("$id is not in the ${config.productName} list")
    // JA11 T14 (2026-11-11-03) spans two connections. Replay keeps the recorded sequence number
    // across the break. Live ports use sendSettingThenLeave and a new connection. No USB AUDIO here.
    require(!s.reconnectsAfterWrite ||
        (reconnected != null && config.productName == "JadeAudio JA11" && s.id == "mic" && s.writeCommand == 0x12)) {
        "A reconnecting row needs verification after reattachment"
    }
    writeOne(c, s, value, log)
}
/**
 * The SET of a setting whose write makes the DAC leave the USB bus ([DacSetting.reconnectsAfterWrite]: the JA11's in-line mic switch) and nothing after it: the frame, its echo if one still arrives, no read-back, no guard after it
 * (the session is gone or going). Returns the value the caller must find with a settings read once the DAC is back ([writeSetting] reads back in the same session and is for rows that stay on the bus). Same refusals as [writeSetting].
 */
suspend fun FiioSuspendSession.sendSettingThenLeave(id: String, value: Int, log: (String) -> Unit = {}) {
    guard()
    val c = codec()
    val s = config.settings.firstOrNull { it.id == id } ?: throw IllegalArgumentException("$id is not in the ${config.productName} list")
    require(s.reconnectsAfterWrite) { "${s.label} does not make the DAC leave the bus: use writeSetting" }
    // The legacy catalog can preview a Melody UAC frame. Never send it.
    if (s.writeCommand == 0x20) require(config.productName == "FIIO KA15" && s.id == "uac" && s.writeVerified) {
        "USB AUDIO is read-only on this route"
    }
    val frame = c.setSetting(s, value)
    val tx = frame.payload()
    val cmd = tx[4]
    pause((FiioProbe.fiioGapMs(c.config) ?: 0).toLong())
    log("settings ${s.id} SET TX ${hex(tx)} (the DAC leaves the bus after it)")
    try {
        request(frame.reportId, tx) { p -> p.size >= 6 && p[0] == 0xAA.toByte() && p[1] == 0x0A.toByte() && p[4] == cmd }
        log("settings ${s.id} SET echoed")
    } catch (e: RuntimeException) {
        if (!e.isLinkFailure()) throw e
        log("settings ${s.id} SET no echo (${e.message}): the DAC may have left the bus with the frame")
    }
}
/**
 * The write self-test (perf and debug builds, `--es writetest <id> [--ei to <v>]`): read the original, write [to] (default: the next option,
 * original -1 / +1 for a level, one step towards L when the balance is centred, else one step back to the centre), echo and read back, write the
 * original, echo and read back. VOLUME STEPS also logs the VOLUME before, after the write and after the restore (120 may rescale it). When the
 * restore does not read back the original the result is RESTORE_FAILED and nothing more is sent. Refuses a setting that is not in the model's
 * list, 0x20 where it is read-only, and any row whose write takes the DAC off the bus (the KA15's USB AUDIO: no read-back in one session) before any frame goes out.
 */
suspend fun FiioSuspendSession.writeTest(id: String, to: Int?, log: (String) -> Unit = {}): WriteTestResult = guarded {
    val c = codec()
    val s = config.settings.firstOrNull { it.id == id } ?: throw IllegalArgumentException("$id is not in the ${config.productName} list")
    DacWrite.checkSetting(c.config, s)
    require(!s.reconnectsAfterWrite) { "${s.label} takes the DAC off the bus: the self-test cannot read it back in one session" }
    require(s.read is SettingRead.FiioGet) { "${s.label} has no read-back" }
    fun finish(r: WriteTestResult): WriteTestResult { log(r.line()); r.extra?.let(log); return r }
    val original = readValue(c, s, log) ?: return@guarded finish(WriteTestResult(id, null, to, null, null, "NO_REPLY"))
    // the top of a level that follows another setting (the volume follows VOLUME STEPS)
    val top = s.maxRule?.let { rule ->
        val src = config.settings.firstOrNull { it.id == rule.settingId }?.let { readValue(c, it, log) }
        s.maxFor { if (it == rule.settingId) src else null }
    } ?: s.max
    val volume = if (id == "volume-steps") config.settings.firstOrNull { it.id == "volume" } else null
    val volumeBefore = volume?.let { readValue(c, it, log) }
    val goal = to ?: when (s.kind) {
        SettingKind.TOGGLE, SettingKind.CHOICE -> (original + 1) % s.options.size
        SettingKind.LEVEL -> if (original > s.min) original - s.step else original + s.step
        SettingKind.BALANCE -> if (original == 0) -1 else original - original.compareTo(0)
    }
    DacWrite.checkValue(s, goal)
    if (s.kind == SettingKind.LEVEL) require(goal <= top) { "${s.label}: $goal is above the current top $top" }
    val first = writeOne(c, s, goal, log)
    val volumeAfterWrite = volume?.let { readValue(c, it, log) }
    val second = writeOne(c, s, original, log)
    val volumeAfterRestore = volume?.let { readValue(c, it, log) }
    val extra = volume?.let { "WRITETEST $id volume before=${volumeBefore ?: "none"} afterWrite=${volumeAfterWrite ?: "none"} afterRestore=${volumeAfterRestore ?: "none"}" }
    val backValue = back(first, goal)
    val restored = back(second, original)
    if (second != SettingWriteOutcome.Verified) {
        log("WRITETEST $id RESTORE_FAILED: wrote $original back, the DAC reads ${restored ?: "nothing"}. NOTHING MORE IS SENT - check the DAC by hand")
        return@guarded finish(WriteTestResult(id, original, goal, backValue, restored, "RESTORE_FAILED", extra))
    }
    val result = when (first) {
        SettingWriteOutcome.Verified -> "OK"
        is SettingWriteOutcome.Mismatch -> "MISMATCH"
        SettingWriteOutcome.NoReply, SettingWriteOutcome.NotQuiet -> "NO_REPLY"
    }
    finish(WriteTestResult(id, original, goal, backValue, restored, result, extra))
}
/**
 * The DAC probe's FiiO frame layer (review builds): the active slot (0x16), every GET of [FiioProbe.FIIO_COMMANDS], the slot again, each with
 * its TX and RX (or no reply) in [report]. [gapMs] is FiiO's own pause between commands for the model. Reads only: a frame that is not on the
 * allow-list cannot be built. Never retries (a silent command is a result), never selects, switches or asks for a slot's content.
 */
suspend fun FiioSuspendSession.probeFiio(report: FiioProbeSink, gapMs: Int) {
    val c = codec()
    val layer = "fiio"
    var slotBefore: Int? = null
    FiioProbe.FIIO_SEQUENCE.forEachIndexed { i, cmd ->
        if (i > 0) pause(gapMs.toLong())
        val f = FiioProbe.fiioFrame(c, cmd)
        val tx = f.payload()
        val name = "0x" + cmd.toString(16).padStart(2, '0')
        report.tx(layer, name, hex(tx))
        try {
            val rx = request(f.reportId, tx) { p -> p.size >= 7 && (p[0].toInt() and 255) == 0xBB && (p[1].toInt() and 255) == 0x0B && (p[4].toInt() and 255) == cmd }
            val logical = runCatching { c.settingReply(rx, cmd, 0) }.getOrNull()
            report.rx(layer, name, logical?.let(::hex) ?: "raw ${hex(rx)}")
            if (cmd == FiioProbe.FIIO_SLOT && logical != null && logical.size >= 7 && (logical[5].toInt() and 255) >= 1) {
                val slot = logical[6].toInt() and 255
                if (i == 0) { slotBefore = slot; report.note(layer, "slot before $slot") }
                else report.note(layer, "slot after $slot" + if (slot == slotBefore) " (same)" else " (differs from before $slotBefore; SnowSky slot registers go stale after queries)")
            }
        } catch (e: LinkTimeoutException) {
            report.noReply(layer, name)
        }
    }
}

// KA17 2.25 pops when a live filter moves down in frequency even with zero band gain.
// Do not carry a volume across a disconnect, a scale change or a manual adjustment.
internal class Ka17Volume private constructor(private val row: DacSetting, private val steps: Int, private val level: Int) {
    companion object {
        suspend fun silence(session: FiioSuspendSession, c: FiioCodec): Ka17Volume? {
            if (c.config.productName != "FIIO KA17") return null
            val row = c.config.settings.single { it.id == "volume" }
            val scale = session.readSetting("volume-steps")
            require(scale == 0 || scale == 1) { "KA17 volume scale unavailable" }
            val level = requireNotNull(session.readSetting("volume")) { "KA17 volume unavailable" }
            require(level in 0..row.maxFor { scale })
            if (level == 0) return null
            check(session.writeOne(c, row, 0, {}) == SettingWriteOutcome.Verified) { "KA17 mute not confirmed" }
            return Ka17Volume(row, scale, level)
        }
    }

    suspend fun restore(session: FiioSuspendSession, c: FiioCodec) {
        session.guard()
        check(session.readSetting("volume-steps") == steps) { "KA17 volume scale changed" }
        val current = checkNotNull(session.readSetting("volume")) { "KA17 volume unavailable" }
        if (current != 0) return
        check(session.writeOne(c, row, level, {}) == SettingWriteOutcome.Verified) { "KA17 volume not restored" }
    }
}
