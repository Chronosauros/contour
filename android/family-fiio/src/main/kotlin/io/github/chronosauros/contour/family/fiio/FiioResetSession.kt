package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.core.native.SettingWriteOutcome

/**
 * What the DAC holds right now, as a [FiioResetBackup]: every USER slot (the SnowSky DACs always switch to it: [readSlot]) with its name and native
 * registers, then every readable setting ([readSettings]; a silent one is listed in [FiioResetBackup.unreadSettings]), then the DAC goes back to the
 * USER slot it was on (a stock preset cannot be selected back from here). Used before the reset (the backup) and after it (what the reset left).
 * Nothing is written or saved; switching the slot is what a tap on a slot does.
 */
suspend fun FiioSuspendSession.captureForReset(explicitUserAction: Boolean, takenAtMs: Long, log: (String) -> Unit = {}): FiioResetBackup = guarded {
    val image = readResetImage(explicitUserAction, takenAtMs, log)
    // Post-reset comparison has its own readback. A return timeout here remains diagnostic.
    val back = image.activeSlot?.takeIf { it in config.userSlots }
    if (back != null) try { selectSlot(back, explicitUserAction = true) } catch (e: LinkTimeoutException) {
        log("reset backup: the DAC did not confirm the return to slot $back")
    }
    image
}

/** Leaves the last USER selected. The caller must handle the return to the original slot. */
internal suspend fun FiioSuspendSession.readResetImage(
    explicitUserAction: Boolean, takenAtMs: Long, log: (String) -> Unit = {},
): FiioResetBackup = guarded {
    require(explicitUserAction) { "A backup before a reset requires an explicit user action" }
    val c = codec()
    require(FiioReset.offered(c.config)) { "${c.config.productName} has no factory reset in Contour" }
    val first = retryTimeouts(5) { readFiio(c) }
    val slots = c.config.userSlots.sorted().map { slot ->
        log("reset backup: reading slot $slot")
        val state = readSlot(slot, explicitUserAction = true)
        FiioSlotBackup(slot, state.names[slot], state.raw)
    }
    val known = config.settings.map { it.id }.toSet()
    val readings = readSettings(log).filter { it.id in known }
    val settings = readings.mapNotNull { r -> r.value?.let { r.id to it } }.toMap()
    FiioResetBackup(c.config.productName, takenAtMs, first.slot, slots, settings, readings.filter { it.value == null }.map { it.id })
}

/**
 * Sends the factory reset: `aa 0a 00 SEQ 21 01 00 CRC ee`, built by [FiioCodec.resetFrame] from [ticket] only. No answer, a late answer or the
 * session ending after the frame went out are all normal (the DAC may restart): they come back in [FiioResetSent], never as an exception, and
 * nothing counts as reset until a read after it says so. The session is not guarded after the send (the DAC may already be gone).
 * The DAC answers the frame at once, but not with the echo `aa 0a ... 21` of the other commands: it sends a bare `00 ee` and its reply counter (Melody, Tiny A and KA15 phone
 * runs, 21-25.10.2026). That answer is not an echo, so [FiioResetSent.echoed] stays false, but the note and the log name it instead of saying "no answer".
 */
suspend fun FiioSuspendSession.factoryReset(ticket: FiioResetTicket, log: (String) -> Unit = {}): FiioResetSent {
    guard()
    val c = codec()
    val frame = c.resetFrame(ticket) // refuses another model and a ticket that was spent
    val tx = frame.payload()
    log("reset TX ${hex(tx)}")
    var other: ByteArray? = null
    return try {
        val echo = request(frame.reportId, tx) { p ->
            (p.size >= 6 && p[0] == 0xAA.toByte() && p[1] == 0x0A.toByte() && p[4] == tx[4]).also { if (!it && other == null) other = p.copyOf(minOf(p.size, 4)) }
        }
        log("reset RX ${hex(echo)}")
        FiioResetSent(true, null)
    } catch (e: RuntimeException) {
        if (!e.isLinkFailure()) throw e
        val answer = other
        if (answer != null && e is LinkTimeoutException) log("reset RX (not an echo) ${hex(answer)}")
        val note = if (e !is LinkTimeoutException) "the session ended after the reset frame: ${e.message}"
            else if (answer != null) "the DAC answered the reset frame, but not with an echo of it (it may be restarting)"
            else "no answer to the reset frame (the DAC may be restarting)"
        log("reset: $note")
        FiioResetSent(false, note)
    }
}

/**
 * Writes [backup] back after a reset: each USER slot (the exact registers, through [write]: switch, backup read, writes, SAVE, read-back, then the
 * name), then every saved setting that differs from what the DAC reads now and may be written ([DacWrite]; VOLUME STEPS first, the volume last), then
 * the USER slot the DAC was on. A slot or setting that fails is a line, never a silent skip; a lost session stops the restore. [FiioRestoreResult.ok]
 * is true only when everything that had to be written read back as saved.
 */
suspend fun FiioSuspendSession.restoreAfterReset(backup: FiioResetBackup, log: (String) -> Unit = {}): FiioRestoreResult = guarded {
    val c = codec()
    require(FiioReset.offered(c.config)) { "${c.config.productName} has no factory reset in Contour" }
    backup.problems(c.config).let { require(it.isEmpty()) { "Backup incomplete: " + it.joinToString("; ") } }
    val lines = ArrayList<String>()
    var ok = true
    var lost = false
    for (sb in backup.slots.sortedBy { it.slot }) {
        val label = c.config.slotLabels[sb.slot] ?: "slot ${sb.slot}"
        if (lost) { lines += "$label: not restored (the DAC session ended)"; ok = false; continue }
        try {
            val eq = c.importExact(sb.snapshot)
            val profile = Profile("restore-${sb.slot}", sb.name.orEmpty(), bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)
            val r = write(profile, explicitHold = true, targetSlot = sb.slot)
            val back = r.readback
            // A normal send verifies the planned (whole-dB on KA15) preamp and treats a failed rename as a note.
            // A restore must also match the saved register and name.
            val problems = buildList {
                if (!r.verified || back == null) add("$label: NOT restored: ${r.reason ?: "no reply"}")
                else {
                    val name = back.names[sb.slot]
                    if (r.reason != null) add("$label: NOT restored: ${r.reason}")
                    else if (c.config.userSlotNames && name != sb.name) add("$label name: NOT restored: the DAC reads $name, saved ${sb.name}")
                    if (back.raw.preampTenths != sb.snapshot.preampTenths)
                        add("$label PREAMP: NOT restored: the DAC reads ${back.preamp} dB, saved ${eq.preampDb} dB")
                }
            }
            log("reset restore: $label " + if (problems.isEmpty()) "VERIFIED" else "NOT VERIFIED: ${problems.joinToString("; ")}")
            if (problems.isEmpty()) lines += "$label: restored" else { lines += problems; ok = false }
        } catch (e: RuntimeException) {
            if (!e.isLinkFailure()) throw e
            lines += "$label: NOT restored: ${e.message}"; ok = false; lost = true
        } catch (e: IllegalArgumentException) {
            lines += "$label: NOT restored: ${e.message}"; ok = false
        }
    }
    val byId = config.settings.associateBy { it.id }
    var confirmedSteps: Int? = null
    for ((id, value) in backup.settings.entries.sortedBy { FiioReset.restoreRank(it.key) }) {
        val s = byId[id] ?: continue
        val label = s.label
        if (lost) { lines += "$label: not restored (the DAC session ended)"; ok = false; continue }
        if (!s.writeEnabled) continue // read-only on this DAC: nothing to write back
        try {
            val now = readValue(c, s, log)
            if (now == null) {
                lines += "$label: NOT restored: no reply"
                ok = false
                continue
            }
            // Even the same volume number can be louder on a different scale.
            if (id == "volume" && (confirmedSteps == null || value !in s.min..s.maxFor { confirmedSteps })) {
                lines += "$label: NOT restored: ${byId.getValue("volume-steps").label}"
                ok = false; continue
            }
            if (now == value) {
                if (id == "volume-steps") confirmedSteps = value
                lines += "$label: unchanged"; continue
            }
            // A row whose write takes the DAC off the bus (the KA15's USB AUDIO) is not written here: the slot select and the rows after it would go with
            // the session. The restore says what the DAC holds instead; the DAC page switches it (DacSetting.reconnectsAfterWrite).
            if (s.reconnectsAfterWrite) {
                lines += "$label: NOT restored: the DAC reads $now, saved $value"
                ok = false; continue
            }
            when (val o = writeOne(c, s, value, log)) {
                SettingWriteOutcome.Verified -> {
                    if (id == "volume-steps") confirmedSteps = value
                    lines += "$label: restored"
                }
                is SettingWriteOutcome.Mismatch -> { lines += "$label: NOT restored: the DAC reads ${o.read}, saved $value"; ok = false }
                SettingWriteOutcome.NoReply, SettingWriteOutcome.NotQuiet -> { lines += "$label: NOT restored: no reply"; ok = false }
            }
        } catch (e: RuntimeException) {
            if (!e.isLinkFailure()) throw e
            lines += "$label: NOT restored: ${e.message}"; ok = false; lost = true
        } catch (e: IllegalArgumentException) {
            lines += "$label: NOT restored: ${e.message}"; ok = false
        }
    }
    val slot = backup.activeSlot
    if (!lost && slot != null && slot in c.config.userSlots) {
        try {
            val now = selectSlot(slot, explicitUserAction = true)
            lines += if (now == slot) "The DAC is back on ${c.config.slotLabels[slot] ?: "slot $slot"}" else "The DAC reports slot $now, not ${c.config.slotLabels[slot] ?: "slot $slot"}"
            if (now != slot) ok = false
        } catch (e: Exception) {
            if (!e.isLinkFailure() && e !is IllegalArgumentException) throw e
            lines += "The DAC did not confirm the return to slot $slot: ${e.message}"
            ok = false
        }
    } else if (slot != null && slot !in c.config.userSlots) lines += "The DAC was on a stock preset or Close EQ before the reset: choose it on the DAC"
    FiioRestoreResult(lines, ok)
}
