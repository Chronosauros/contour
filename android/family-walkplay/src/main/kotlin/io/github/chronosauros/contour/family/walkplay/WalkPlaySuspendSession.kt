package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import io.github.chronosauros.contour.family.walkplay.WalkPlayFrameAllowList as WalkPlayGuard
import io.github.chronosauros.contour.family.walkplay.WalkPlaySettingsCodec as WalkPlaySettings
import io.github.chronosauros.contour.family.walkplay.WalkPlayResetCodec as WalkPlayReset
import io.github.chronosauros.contour.family.walkplay.WalkPlayVariant as DeviceProtocol

data class WalkPlayOutcome<S>(val verified: Boolean, val pending: Boolean, val reason: String?, val readback: S?)

data class WalkPlaySnapshot(val firmware: String, val slot: Int, val bands: List<WalkPlay.DeviceBand>, val preampDb: Int)

data class WalkPlayReading(val id: String, val value: Int?)

/** The transport owns the deadline, drain and physical endpoint checks. */
class WalkPlaySuspendSession(
    private val profile: WalkPlayModelSpec,
    private val link: ReportLink,
    private val guard: () -> Unit = {},
    private val note: (String) -> Unit = {},
) {
    constructor(device: WalkPlayBoundDevice, link: ReportLink) : this(device.model, link)

    private val p get() = profile.protocol
    var mutations = 0
        private set

    private suspend fun <T> guarded(block: suspend () -> T): T {
        guard()
        return block().also { guard() }
    }

    private suspend fun pause(ms: Long) {
        if (ms > 0) link.pause(ms.toInt())
    }

    fun plan(eq: Profile) = WalkPlayPlanner(profile).plan(eq.bands, eq.preampDb)

    var lastPlan: WalkPlayPlan.Ready? = null
        private set

    var lastSlot: Int? = null
        private set

    private fun full(payload: ByteArray) = byteArrayOf(WalkPlay.REPORT_ID.toByte()) + payload
    private fun payload(report: ByteArray): ByteArray {
        require(report.size == WalkPlay.REPORT_SIZE && (report[0].toInt() and 255) == WalkPlay.REPORT_ID) { "Not a 64-byte WalkPlay report" }
        return report.copyOfRange(1, report.size)
    }

    private var context = WalkPlayGuard.Context.NORMAL

    var lastSettingBefore: Int? = null
        private set

    private fun checked(report: ByteArray): ByteArray {
        val p = payload(report)
        WalkPlayGuard.refusal(p, profile, context)?.let { throw IllegalArgumentException("Refused, never sent: $it") }
        require(WalkPlayGuard.classify(profile, WireFrame(TransportKind.USB_HID, WalkPlay.REPORT_ID, p)) != FrameClass.FORBIDDEN) {
            "Refused, never sent: unknown WalkPlay frame"
        }
        return report
    }

    private suspend fun send(report: ByteArray) {
        link.send(WalkPlay.REPORT_ID, ReportKind.OUTPUT, payload(checked(report)))
        mutations++
    }

    private suspend fun request(
        report: ByteArray, what: String, usable: (ByteArray) -> Boolean = { true },
        matches: (ByteArray) -> Boolean,
    ): ByteArray {
        var last: LinkTimeoutException? = null
        checked(report)
        repeat(ATTEMPTS) { attempt ->
            try {
                val reply = full(link.request(WalkPlay.REPORT_ID, payload(report), 200) { matches(full(it)) })
                // A correlated but unusable reply spends the same GET budget as a timeout.
                // Return the final reply to the decoder even if its value is invalid.
                if (attempt + 1 == ATTEMPTS || usable(reply)) return reply
            } catch (e: LinkTimeoutException) {
                last = e
            }
        }
        throw LinkTimeoutException("the DAC did not answer $what", last)
    }

    private suspend fun bandReply(i: Int): ByteArray = try {
        request(WalkPlay.bandRequest(i), "band $i") { profile.isBandReply(it, i) }
    } catch (e: LinkTimeoutException) {
        if (p != DeviceProtocol.TRN || e.message?.startsWith("the DAC did not answer") != true) throw e
        note("band $i missing: asked once more")
        request(WalkPlay.bandRequest(i), "band $i") { profile.isBandReply(it, i) }
    }

    suspend fun read(): WalkPlaySnapshot = guarded {
        val version = profile.parseVersion(request(WalkPlay.versionRequest(), "version") { profile.isReply(it, WalkPlay.CMD_VERSION) })
        val slot = profile.parseSlot(request(WalkPlay.slotRequest(), "slot") { profile.isSlotReply(it) }, profile.caps)
        val bands = (0 until profile.bands).map { i -> profile.parseBand(bandReply(i), i, profile.caps) }
        val preamp = profile.parsePreamp(request(profile.preampRequest(), "preamp") { profile.isReply(it, WalkPlay.CMD_GLOBAL_GAIN) })
        // the snapshot holds what the DAC plays with these bands; the Max's register stands above it ([OwnCutHeadroom.lift])
        WalkPlaySnapshot(version, slot, bands, preamp - profile.lift(bands.map { it.registers }))
    }

    /**
     * RAM only. The KEYX loses band frames (1-3 %), so each of its bands is read back and sent again, as in its send, at most
     * [RESENDS] times; every band gets its turn. Returns the numbers of the bands that still differ. The other DACs are not asked.
     */
    suspend fun writeTemporary(bands: List<WalkPlay.BandWrite>, slot: Int, explicitHold: Boolean): List<Int> = guarded {
        require(explicitHold) { "HOLD TO SEND required" }
        require(profile.ram && !profile.readOnly) { "A/B unavailable on the ${profile.name.removePrefix("CrinEar ")}: RAM-only writes are not verified" }
        require(bands.all { it.index in 0 until profile.bands })
        val steps = WalkPlay.temporaryBandSequence(bands, slot, profile.ramLatch, confirm = p == DeviceProtocol.KEYX)
        val lost = ArrayList<Int>()
        for (step in steps) {
            val taken = try {
                transmit(listOf(step)) == null
            } catch (e: LinkTimeoutException) {
                if (step.bandReads == null) throw e
                false
            }
            if (!taken) lost += requireNotNull(step.bandReads).index + 1
        }
        lost
    }

    suspend fun probeRequest(report: ByteArray, command: Int): ByteArray? = try {
        require(report.size >= 3 && (report[1].toInt() and 255) == WalkPlay.READ && (report[2].toInt() and 255) == command) {
            "A probe may only request the matching read command"
        }
        request(report, "probe 0x${command.toString(16).padStart(2, '0')}") { WalkPlay.isReply(it, command) }
    } catch (e: LinkTimeoutException) {
        if (e.message?.startsWith("the DAC did not answer") == true) null else throw e
    }

    suspend fun writePlan(plan: WalkPlayPlan.Ready, explicitHold: Boolean, slotByte: Int? = null, expectedSlot: Int? = null): WalkPlayOutcome<WalkPlaySnapshot> = guarded {
        require(explicitHold) { "HOLD TO SEND required" }
        require(!profile.readOnly) { "${profile.name} is read only" }
        val steps0 = runCatching { profile.writeSequence(plan, 0) }.getOrNull() // preflight: nothing leaves if a band does not encode
        requireNotNull(steps0) { "The plan does not encode" }
        var current: List<WalkPlay.Registers>? = null
        val found = if (profile.experimental) {
            require(plan.bands.size == profile.bands && plan.bands.indices.all { plan.bands[it].index == it }) { "Plan does not cover every ${profile.name} slot" }
            val before = read()
            if (p == DeviceProtocol.EPZ_TP65) {
                // No preamp frame leaves for a TP65, so the DAC keeps the preamp it holds: a plan that asks for another one is refused here, before the first write frame.
                if (plan.preampDb != before.preampDb) throw LinkClosedException("the ${profile.name} holds a preamp of ${before.preampDb} dB and Contour does not write it yet; this EQ asks for ${plan.preampDb} dB: nothing was sent")
            }
            if (p == DeviceProtocol.EPZ_TP65 || p == DeviceProtocol.KEYX) current = before.bands.map { it.registers }
            before.slot
        } else {
            request(WalkPlay.versionRequest(), "version") { WalkPlay.isReply(it, WalkPlay.CMD_VERSION) }
            WalkPlay.parseSlot(request(WalkPlay.slotRequest(), "slot") { WalkPlay.isReply(it, WalkPlay.CMD_PEQ) })
        }
        require(expectedSlot == null || found == expectedSlot) { "Slot byte changed before send" }
        val slot = slotByte ?: found
        lastPlan = plan
        lastSlot = slot
        var stopped = transmit(profile.writeSequence(plan, slot, current))
        var back = read()
        var problems = stopped?.let { listOf(it) } ?: mismatches(plan, back, slot)
        // The EMBER-01 loses an output frame now and then (dac-lab run 2026-12-04-aful-ember-01-12-mac-full-volume: about one in two hundred, sometimes two in twenty) and the KEYX 1-3 % of its band writes
        // (run 2026-12-23-truthear-keyx-02-mac-law) and the Max 2 of 700 writes (run 2026-12-24-crinear-protocol-max) and the Space II one in 2 of 24 sends (run 2026-12-24-tanchjim-space-ii, `send-phone.log`), so a send that did not read back is sent whole once more and read again; what it reads then is the verdict.
        // Only these four: the other DACs' proven frames stay as they are.
        // Retry only after a measured band or preamp difference with the same slot byte, never after silence,
        // an invalid reply or a changed slot byte (owner rule 18.12.2026).
        if (stopped == null && problems.isNotEmpty() && (p == DeviceProtocol.EMBER_01 || p == DeviceProtocol.KEYX || p == DeviceProtocol.MAX || p == DeviceProtocol.SPACE_2) && back.slot == slot) {
            note("${profile.name}: ${problems.joinToString("; ")}: sent once more")
            if (p == DeviceProtocol.KEYX) current = back.bands.map { it.registers }
            stopped = transmit(profile.writeSequence(plan, slot, current))
            back = read()
            problems = stopped?.let { listOf(it) } ?: mismatches(plan, back, slot)
        }
        WalkPlayOutcome(problems.isEmpty(), false, problems.joinToString("; ").ifEmpty { null }, back)
    }

    /** Sends [steps] in order. Null when all of them left, else why the rest, the save included, was not sent: a value that did not read what the next step depends on. */
    private suspend fun transmit(steps: List<WalkPlay.Step>): String? {
        for (step in steps) {
            send(step.report)
            pause(step.delayAfterMs)
            var resends = 0
            while (!taken(step)) {
                if (resends++ == RESENDS) return (step.bandReads?.let { "band ${it.index + 1} did not read back" }
                    ?: "the preamp did not read ${step.preampReads} dB") + ", so nothing was saved"
                send(step.report)
                pause(step.delayAfterMs)
            }
        }
        return null
    }

    /** True when the DAC reads what [step] waits for, or it waits for nothing. */
    private suspend fun taken(step: WalkPlay.Step): Boolean {
        step.preampReads?.let { want ->
            return profile.parsePreamp(request(profile.preampRequest(), "preamp") { profile.isReply(it, WalkPlay.CMD_GLOBAL_GAIN) }) == want
        }
        val want = step.bandReads ?: return true
        return profile.parseBand(bandReply(want.index), want.index, profile.caps).registers == want
    }

    fun mismatches(plan: WalkPlayPlan.Ready, back: WalkPlaySnapshot, slot: Int): List<String> {
        val out = ArrayList<String>()
        plan.bands.forEachIndexed { i, w ->
            val want = w.registers()
            val have = back.bands[i].registers
            if (want != have) out += "band ${i + 1}: wrote $want, read $have"
        }
        if (back.preampDb != plan.preampDb) out += "preamp: wrote ${plan.preampDb}, read ${back.preampDb}"
        if (profile.experimental && back.slot != slot) out += "slot: wrote $slot, read ${back.slot}"
        return out
    }

    // Settings. Channel and build policy stay in the front end.

    private suspend fun classRequest(toDevice: Boolean, channel: Int, uac: RowRead.UacVolume, data: ByteArray): Int {
        val value = UAC_VOLUME shl 8 or channel
        WalkPlayGuard.classRefusal(profile, toDevice, UAC_CUR, value, uac.unit, data)?.let { throw IllegalArgumentException("Refused, never sent: $it") }
        val count = link.classRequest(ClassRequest(if (toDevice) 0x21 else 0xa1, UAC_CUR, value, uac.unit shl 8, data))
        if (toDevice) mutations++
        return count
    }

    // A missing reply (timeout or short stereo transfer) leaves the outer result null.
    private sealed class SettingReply(val value: Int? = null) {
        object Invalid : SettingReply()
        class Measured(value: Int) : SettingReply(value)
        object OffScaleStereo : SettingReply()

        fun differsFrom(expected: Int) = when (this) {
            Invalid -> false
            is Measured -> value != expected
            OffScaleStereo -> true // Both raw channels were read, but one cannot represent the target.
        }
    }

    private suspend fun readReply(s: WalkPlayRow, expected: Int? = null, page: Boolean = false): SettingReply? = try {
        // Only a page read is best effort. The GET after a SET must stand on its own.
        if (page && s.read is RowRead.WalkPlayGet) link.optionalRead(s.id) { queryValue(s, null) }
        else queryValue(s, expected)
    } catch (e: LinkTimeoutException) {
        if (e.message?.startsWith("the DAC did not answer") == true) null else throw e
    }

    private suspend fun queryValue(s: WalkPlayRow, expected: Int?): SettingReply? {
        val uac = s.read as? RowRead.UacVolume
        if (uac != null) {
            val channels = UAC_CHANNELS.map { ch ->
                val b = ByteArray(2)
                if (classRequest(false, ch, uac, b) != b.size) return null
                (b[0].toInt() and 255) or (b[1].toInt() shl 8)
            }
            // Show the louder channel on a read. After a SET, report either channel that missed the exact raw value.
            val raw = if (expected == null) channels.max() else channels.firstOrNull { it != expected * 128 } ?: channels.first()
            if (raw / 128 !in s.min..s.max || expected != null && raw % 128 != 0) return SettingReply.OffScaleStereo
            return SettingReply.Measured(raw / 128)
        }
        // Only retry bad values during verification. Each balance channel has its own GET.
        fun usable(bytes: ByteArray) = expected == null || WalkPlaySettings.decode(s, bytes) != null
        val asks = WalkPlaySettings.readRequests(s)
        val value = if (s.id == WalkPlaySettings.BALANCE) {
            val c0 = request(asks[0], "${s.label} channel 0", ::usable) { WalkPlaySettings.isReply(s, it, 0) }
            if (!usable(c0)) return SettingReply.Invalid
            val c1 = request(asks[1], "${s.label} channel 1", ::usable) { WalkPlaySettings.isReply(s, it, 1) }
            WalkPlaySettings.balanceValue(s, c0, c1)
        } else {
            WalkPlaySettings.decode(s, request(asks.single(), s.label, ::usable) { WalkPlaySettings.isReply(s, it) })
        }
        return if (value == null) SettingReply.Invalid else SettingReply.Measured(value)
    }

    suspend fun readSettings(rows: List<WalkPlayRow> = WalkPlaySettings.of(profile)): List<WalkPlayReading> = guarded {
        rows.filter { it.read != null }.map { WalkPlayReading(it.id, readReply(it, page = true)?.value) }
    }

    /**
     * The Protocol Max and the Space II set their codec up again on these rows and do not answer meanwhile. Asked after 100 ms with music playing, a phone got 1 of 8 FILTER and OUTPUT changes of the Max confirmed and 0 of 3 of
     * the Space II, and both DACs went silent until an unplug, the Space II also on its first GAIN change. After [CODEC_SETTLE_MS] every change came back: 22 of 22 and 21 of 21, GAIN and DRE 10 of 10 (dac-lab runs
     * 2026-12-24-crinear-protocol-max and 2026-12-24-tanchjim-space-ii, `phone-rows*.log`, `hang-*.txt`). BALANCE, MIC and VOLUME are fine at 100 ms, and so is every row of the KEYX.
     */
    private fun settleAfter(id: String): Long = when (p) {
        DeviceProtocol.MAX -> if (id in CODEC_ROWS_MAX) CODEC_SETTLE_MS else SETTING_GAP_MS
        DeviceProtocol.SPACE_2 -> if (id in CODEC_ROWS_SPACE_2) CODEC_SETTLE_MS else SETTING_GAP_MS
        else -> SETTING_GAP_MS
    }

    suspend fun writeSetting(id: String, value: Int, explicitHold: Boolean, save: Boolean = false): WalkPlayOutcome<Int> = guarded {
        require(explicitHold) { "HOLD TO SEND required" }
        require(!profile.readOnly) { "${profile.name} is read only" }
        val s = WalkPlaySettings.row(profile, id)
        val uac = s.read as? RowRead.UacVolume
        require(uac == null || link.capabilities.supportsUacClassRequest) { "UAC unavailable" }
        val frames = if (uac != null) emptyList<ByteArray>().also { s.checkValue(value) } else WalkPlaySettings.writeReports(s, value)
        lastSettingBefore = readReply(s)?.value
        suspend fun write() {
            if (uac != null) {
                val raw = value * 128
                for (ch in UAC_CHANNELS) {
                    val b = byteArrayOf(raw.toByte(), (raw shr 8).toByte())
                    if (classRequest(true, ch, uac, b) != b.size) throw LinkClosedException("the DAC did not take the ${s.label.lowercase()} of channel $ch")
                }
                pause(SETTING_GAP_MS)
                return
            }
            for (f in frames) { send(f); pause(settleAfter(id)) }
            if (id == WalkPlaySettings.VOLUME) {
                // the Space II's volume is always followed by the vendor's flash save `01 04` (not the mic's `01 01 00`); the guard lets it through in this context only
                val before = context
                context = WalkPlayGuard.Context.VOLUME_SAVE
                try { send(WalkPlaySettings.saveVolumeReport()) } finally { context = before }
                pause(SAVE_GAP_MS)
            } else if (save) {
                // on a Max the save is allowed through the guard as the flash save after a mic write and nowhere else
                val before = context
                if (id == WalkPlaySettings.MIC) context = WalkPlayGuard.Context.MIC_SAVE
                try { send(WalkPlaySettings.saveReport()) } finally { context = before }
                pause(SAVE_GAP_MS)
            }
        }
        write()
        var reply = readReply(s, value)
        // A different value is evidence of a dropped OUT (SPACE II, 3 of 16 A/B
        // switches, 16.11.2026; the Max, 1 of 17 filter, balance and mic writes, run 2026-12-24-crinear-protocol-max). Neither silence nor an invalid HID value can
        // justify repeating SET or its flash save.
        if (reply?.differsFrom(value) == true && (p == DeviceProtocol.SPACE_2 || p == DeviceProtocol.EMBER_01 || p == DeviceProtocol.KEYX || p == DeviceProtocol.MAX)) {
            note("setting ${s.id}: the DAC reads ${reply.value ?: "off scale"}, wrote $value: sent once more")
            write()
            reply = readReply(s, value)
        }
        val back = reply?.value
        WalkPlayOutcome(back == value, false, if (back == value) null else "the DAC reads ${back ?: "nothing"}, wrote $value", back)
    }

    // Factory reset and restore.

    suspend fun captureForReset(explicitUserAction: Boolean, takenAtMs: Long): WalkPlayResetBackup = guarded {
        require(explicitUserAction) { "A backup before a reset requires an explicit user action" }
        require(WalkPlayReset.offered(profile)) { "${profile.name} has no factory reset in Contour" }
        val state = read()
        val readings = readSettings()
        WalkPlayResetBackup(profile.id, takenAtMs, state.firmware, state.slot, state.preampDb, state.bands.map { it.registers },
            readings.mapNotNull { r -> r.value?.let { r.id to it } }.toMap(), readings.filter { it.value == null }.map { it.id })
    }

    suspend fun factoryReset(ticket: WalkPlayResetTicket, log: (String) -> Unit = {}): WalkPlayResetSent {
        guard()
        val steps = WalkPlayReset.sequence(profile, ticket) // refuses another DAC and a ticket that was spent
        context = WalkPlayGuard.Context.RESET
        var sent = 0
        try {
            for (step in steps) {
                log("reset TX ${hexOf(payload(step.report))}")
                send(step.report)
                sent++
                pause(step.delayAfterMs)
            }
            pause(WalkPlayReset.SETTLE_MS) // the DAC may restart: nothing is asked of it before this
            return WalkPlayResetSent(sent, null)
        } catch (e: RuntimeException) {
            if (e !is LinkClosedException && e !is LinkTimeoutException) throw e
            if (sent == 0) throw e
            val note = "the session ended after step $sent of ${steps.size}: ${e.message}"
            log("reset: $note")
            return WalkPlayResetSent(sent, note)
        } finally {
            context = WalkPlayGuard.Context.NORMAL
        }
    }

    private fun hexOf(b: ByteArray) = b.copyOf(b.indexOfLast { it != 0.toByte() }.coerceAtLeast(2) + 1).joinToString(" ") { it.toHexString() }

    suspend fun restoreAfterReset(backup: WalkPlayResetBackup, settingRows: List<WalkPlayRow> = WalkPlaySettings.of(profile), log: (String) -> Unit = {}): WalkPlayRestoreResult = guarded {
        require(WalkPlayReset.offered(profile)) { "${profile.name} has no factory reset in Contour" }
        backup.problems(profile).let { require(it.isEmpty()) { "Backup incomplete: " + it.joinToString("; ") } }
        val lines = ArrayList<String>()
        var ok = true
        var lost = false
        try {
            // the slot (tag) byte of every band row is the backup's, not the one the DAC reads after the reset (the reset may have changed it)
            val r = writePlan(WalkPlayPlan.Ready(backup.writes(profile.caps.coefficientRateHz), backup.preampDb), explicitHold = true, slotByte = backup.slot)
            log("reset restore: bands and preamp ${if (r.verified) "VERIFIED" else "NOT VERIFIED"}${r.reason?.let { ": $it" }.orEmpty()}")
            lines += if (r.verified) "Bands and preamp: restored" else "Bands and preamp: NOT restored: ${r.reason}"
            if (!r.verified) ok = false
        } catch (e: IllegalArgumentException) {
            lines += "Bands and preamp: NOT restored: ${e.message}"; ok = false
        } catch (e: RuntimeException) {
            if (e !is LinkClosedException && e !is LinkTimeoutException) throw e
            lines += "Bands and preamp: NOT restored: ${e.message}"; ok = false; lost = true
        }
        val rows = settingRows.associateBy { it.id }
        for ((id, value) in backup.settings.entries.sortedBy { it.key }) {
            val row = rows[id] ?: continue
            if (lost) { lines += "${row.label}: not restored (the DAC session ended)"; ok = false; continue }
            if (row.writeCommand == null) { lines += "${row.label}: read only, not written back"; continue }
            try {
                val now = readReply(row)?.value
                if (now == value) { lines += "${row.label}: unchanged"; continue }
                val back = writeSetting(id, value, explicitHold = true)
                lines += if (back.verified) "${row.label}: restored" else "${row.label}: NOT restored: ${back.reason}"
                if (!back.verified) ok = false
            } catch (e: IllegalArgumentException) {
                lines += "${row.label}: NOT restored: ${e.message}"; ok = false
            } catch (e: RuntimeException) {
                if (e !is LinkClosedException && e !is LinkTimeoutException) throw e
                lines += "${row.label}: NOT restored: ${e.message}"; ok = false; lost = true
            }
        }
        WalkPlayRestoreResult(lines, ok)
    }

    private companion object {

        const val UAC_CUR = 0x01
        const val UAC_VOLUME = 0x02
        val UAC_CHANNELS = 1..2

        const val SETTING_GAP_MS = 100L
        const val CODEC_SETTLE_MS = 800L
        val CODEC_ROWS_MAX = setOf(WalkPlaySettings.DAC_FILTER, WalkPlaySettings.WORK_MODE)
        val CODEC_ROWS_SPACE_2 = CODEC_ROWS_MAX + WalkPlaySettings.GAIN_MODE + WalkPlaySettings.DRE
        const val SAVE_GAP_MS = 200L

        const val ATTEMPTS = 3
        const val RESENDS = 3
    }
}
