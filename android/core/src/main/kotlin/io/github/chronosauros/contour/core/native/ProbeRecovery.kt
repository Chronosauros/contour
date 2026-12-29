package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.native.UnknownTest.BackupState
import io.github.chronosauros.contour.core.native.UnknownTest.BackupStore
import io.github.chronosauros.contour.core.native.UnknownTest.Consent
import io.github.chronosauros.contour.core.native.UnknownTest.FIIO_MODEL_UNKNOWN
import io.github.chronosauros.contour.core.native.UnknownTest.FIIO_SELECT_SETTLE_MS
import io.github.chronosauros.contour.core.native.UnknownTest.FIIO_SLOT_UNKNOWN
import io.github.chronosauros.contour.core.native.UnknownTest.INCOMPLETE_BACKUP
import io.github.chronosauros.contour.core.native.UnknownTest.MAX_RESTORE_TRIES
import io.github.chronosauros.contour.core.native.UnknownTest.NOT_RESTORABLE
import io.github.chronosauros.contour.core.native.UnknownTest.NO_ANSWER
import io.github.chronosauros.contour.core.native.UnknownTest.Outcome
import io.github.chronosauros.contour.core.native.UnknownTest.SNOWSKY_QUIET_MS
import io.github.chronosauros.contour.core.native.UnknownTest.Saved
import io.github.chronosauros.contour.core.native.UnknownTest.Status
import io.github.chronosauros.contour.core.native.UnknownTest.Step
import io.github.chronosauros.contour.core.native.UnknownTest.backupState
import io.github.chronosauros.contour.core.native.UnknownTest.bankComplete
import io.github.chronosauros.contour.core.native.UnknownTest.ctxOf
import io.github.chronosauros.contour.core.native.UnknownTest.decide
import io.github.chronosauros.contour.core.native.UnknownTest.keyOf
import io.github.chronosauros.contour.core.native.UnknownTest.ktLayoutRefused
import io.github.chronosauros.contour.core.native.UnknownTest.sameBank
import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.family.moondrop.MoondropCodec
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay

internal object ProbeRecovery {
    // ---- the session --------------------------------------------------------------------------------------------------------------------------------------------

    private class Session(
        val plan: UnknownProbe.Plan, val port: ProbePort, val store: BackupStore, val name: String, val pid: Int, val onStep: (Step) -> Unit,
    ) {
        val key = keyOf(plan.vid, pid, name)
        val link = UnknownRead.Link(plan, port, strict = true)
        var backup: UnknownRead.Backup? = null
        var originalSlot: Int? = null
        var ctx = ctxOf(plan, 0)
        var wrote = false
        var restoreDone = false
        /** A SnowSky row: the slot query is trusted only straight after a select ([verifyLiveSlot] is not asked after a band read). */
        var snowsky = false
        var slotMoved = false
        var slotBack = true
        var readbackMatch: Boolean? = null
        var restoredMatch: Boolean? = null
        var testFrame: ByteArray? = null
        var readBack: ByteArray? = null
        var restored: ByteArray? = null
        var restoreFrame: ByteArray? = null

        var savedJson: String? = null
        var preWriteFailure = "backup-read-failed"

        fun persist(discoveryBank: UnknownRead.FiioBackup? = null) {
            preWriteFailure = "backup-save-failed"
            val json = ProbeBackupCodec.encode(Saved(plan.vid, pid, name, plan.family, backup, originalSlot, discoveryBank))
            // Different full names can share a filename. Only replace this session's own earlier snapshot.
            synchronized(UnknownTest) {
                check(store.load(key) == savedJson)
                store.save(key, json)
                savedJson = json
            }
            preWriteFailure = "slot-check-failed"
        }

        fun deleteSaved() {
            val expected = savedJson ?: return
            synchronized(UnknownTest) {
                if (store.load(key) == expected) store.delete(key)
            }
        }

        fun currentSlot(): Int? = if (plan.row === UnknownProbe.ru3) ProbeCayinRu3.mode(link) else when (plan.family) {
            UnknownProbe.Family.FIIO -> link.ask("SLOT", link.fiio.querySlot().payload(), UnknownRead.fiioReply(FiioCodec.SLOT, 1))?.let { UnknownRead.u(it[6]) }
            UnknownProbe.Family.WALKPLAY -> if (plan.vid == UnknownProbe.VID_MOONDROP) {
                link.ask("SLOT", UnknownRead.wp(WalkPlay.READ, MoondropCodec.CMD_EQ_ACTIVE, 0)) { d -> d.size >= 4 && UnknownRead.u(d[0]) == WalkPlay.READ && UnknownRead.u(d[1]) == MoondropCodec.CMD_EQ_ACTIVE && UnknownRead.u(d[2]) == 0 }
                    ?.let { UnknownRead.u(it[3]) } ?: (ProbeBandTest.readBand0(link, plan.family, plan.vid) as? ProbeBandTest.WpBand0)?.raw?.let { UnknownRead.u(it[35]) }
            } else (ProbeBandTest.readBand0(link, plan.family, plan.vid) as? ProbeBandTest.WpBand0)?.raw?.let { UnknownRead.u(it[35]) }
            else -> null
        }

        /** The JavaScript's `verifyLiveSlot`: the families with bank switching must still be on the slot of the backup, and it must be one the test may write. */
        fun verifyLiveSlot() {
            val b = requireNotNull(backup)
            if (snowsky) return // the slot is checked right after the select that named it, never after a band query
            when {
                // bank 9 is addressed by its number, but the test and the put-back run only while it is the one that plays
                plan.row === UnknownProbe.ru3 -> {
                    val s = currentSlot()
                    if (s != ProbeBandTest.slotOf(b)) throw IllegalStateException("slot-drift: the RU3 mode is $s, expected ${ProbeBandTest.slotOf(b)}")
                }
                plan.family == UnknownProbe.Family.FIIO -> {
                    val s = currentSlot()
                    if (s != ProbeBandTest.slotOf(b) || !UnknownWriteTable.fiioSlotWritable(s ?: -1)) throw IllegalStateException("slot-drift: FiiO active slot is $s, expected writable backup slot ${ProbeBandTest.slotOf(b)}")
                }
                plan.family == UnknownProbe.Family.WALKPLAY && plan.vid == UnknownProbe.VID_MOONDROP -> {
                    val s = currentSlot()
                    if (s != ProbeBandTest.slotOf(b) || !((s ?: -1) >= 7)) throw IllegalStateException("slot-drift: Moondrop active EQ index is $s, expected writable backup index ${ProbeBandTest.slotOf(b)}")
                }
            }
        }

        fun send(ws: List<ProbeBandTest.W>) { for (w in ws) link.write(w.op, w.bytes, ctx, w.ack, w.settleMs) }

        /** The JavaScript's `restoreNow(write = true)`: slot check, then up to 2 tries of the restore writes and a band-0 compare. */
        fun restoreNow(): Boolean {
            val b = requireNotNull(backup)
            try { verifyLiveSlot() } catch (e: Exception) { restoredMatch = false; throw e }
            val first = ProbeBandTest.restoreWrites(link, b)
            restoreFrame = first.firstOrNull()?.bytes
            val expected = ProbeBandTest.expectedRestore(b, restoreFrame, plan)
            val fiio = plan.family == UnknownProbe.Family.FIIO
            var match = false
            var attempt = 0
            // an RU3 is never sent a write twice: a put-back it did not take waits for the next attach
            val tries = if (plan.row === UnknownProbe.ru3) 1 else MAX_RESTORE_TRIES
            while (attempt < tries && !match) {
                send(ProbeBandTest.restoreWrites(link, b))
                val read = ProbeBandTest.readBand0(link, plan.family, plan.vid)
                restored = (read as? ProbeBandTest.WpBand0)?.raw ?: (read as? ProbeBandTest.Ru3Band0)?.body
                attempt++
                if (ProbeBandTest.matches(read, expected, false)) { match = true; break }
                // The Tiny raises the stored Q by 0.01 on every write (3.67, 3.68, 3.69 in RAM; the flash is untouched): when the read-back differs in nothing but that Q, the restore is written ONCE more with the
                // difference taken off, so it reads back as the backup; at most one extra write, then what it reads is accepted within the known drift.
                if (fiio && read is ProbeBandTest.FiioBand0 && expected is ProbeBandTest.FiioBand0 && read.qHundredths != expected.qHundredths && ProbeBandTest.matches(read, expected, true)) {
                    send(ProbeBandTest.restoreWrites(link, b, expected.qHundredths - read.qHundredths))
                    match = ProbeBandTest.matches(ProbeBandTest.readBand0(link, plan.family, plan.vid), expected, true)
                    break
                }
                match = ProbeBandTest.matches(read, expected, fiio)
            }
            restoredMatch = match
            restoreDone = match
            return match
        }

        /** FiiO: select [slot] (the select frame of the family, allowed only for the slots of [ctx]) and confirm it by a read of the active slot. */
        fun selectSlot(slot: Int): Boolean {
            link.write("SELECT_$slot", link.fiio.rawSelectSlot(slot).payload(), ctx, { d -> d.size >= 7 && UnknownRead.u(d[4]) == FiioCodec.SLOT }, FIIO_SELECT_SETTLE_MS)
            return currentSlot() == slot
        }
    }

    /**
     * The slot a SnowSky row's DAC is on (the slot query is right on a stock preset and Close EQ and stale on a USER slot, see [UnknownRead.Result.slotStale]). When the query said the same before and after the band
     * read and it is a stock preset (0-6) or Close EQ (240), that is the slot. Otherwise a USER slot of unknown number plays: the bank just read is the one that plays, USER1, USER2 and USER3 are selected in turn
     * (each select checked straight after it) and read, and the first whose bank is equal is the slot. Until then keep the original bank and the move pending, without guessing a slot from the stale reply.
     */
    private fun findOriginalSlot(s: Session, read: UnknownRead.Result, row: FiioUserSlots.Row): Int? {
        if (!read.slotStale) return read.slot
        val bank = read.backup as UnknownRead.FiioBackup
        s.persist(discoveryBank = bank)
        s.slotMoved = true
        for (slot in row.userSlots) {
            if (!s.selectSlot(slot)) throw IllegalStateException("the DAC did not switch to USER slot $slot")
            val r = UnknownRead.readLink(s.link, true)
            val b = r.backup as? UnknownRead.FiioBackup ?: continue
            if (bankComplete(r) && sameBank(b, bank)) return slot
        }
        return null
    }

    fun run(consent: Consent, plan: UnknownProbe.Plan, port: ProbePort, store: BackupStore, productName: String?, pid: Int, onStep: (Step) -> Unit = {}): Outcome {
        @Suppress("UNUSED_VARIABLE") val tap = consent
        val owed = backupState(store, keyOf(plan.vid, pid, productName)) != BackupState.Missing
        // The Position keeps its existing read-only test. A blocked USB mode or CM991 refuses before any frame.
        if (!plan.positionRead) plan.writeRefusal?.let { reason ->
            return Outcome(Status.SKIPPED, null, null, reason, owed)
        }
        if (owed) return Outcome(Status.SKIPPED, null, null, NOT_RESTORABLE, true)
        val s = Session(plan, port, store, productName ?: "", pid, onStep)
        var error: String? = null
        var reason: String? = null
        try {
            plan.writeContext = s.ctx
            // one pass; a reason to stop before any write leaves it with `break`, and the cleanup below runs all the same
            do {
                val row = if (plan.family == UnknownProbe.Family.FIIO) FiioUserSlots.find(productName) else null
                s.snowsky = row?.snowsky == true
                // the SnowSky exchange rules ([FiioMelodyExchange]): input an earlier session left behind is dropped before the first request
                if (s.snowsky) port.settle(SNOWSKY_QUIET_MS)
                val read = UnknownRead.readLink(s.link, s.snowsky)
                var work = read
                var fiioRow: FiioUserSlots.Row? = null
                if (s.snowsky) {
                    val user1 = requireNotNull(row).userSlots.first()
                    if (!read.answered) { reason = NO_ANSWER; break }
                    if (!bankComplete(read)) { reason = INCOMPLETE_BACKUP; break }
                    // This may already be USER1. Refuse an unsafe or indistinguishable band before moving it.
                    if (read.slotStale) {
                        reason = ProbeBandTest.baselineRefusal(requireNotNull(read.backup), s.link)
                        if (reason != null) break
                    }
                    // a select frame may name a slot of the row's own list only (stock 0-6, USER, Close EQ 240)
                    s.ctx = ctxOf(plan, user1, row.allSlots)
                    plan.writeContext = s.ctx
                    val orig = findOriginalSlot(s, read, row)
                    if (orig == null) { reason = FIIO_SLOT_UNKNOWN; break }
                    s.originalSlot = orig
                    s.persist()
                    s.slotMoved = true
                    if (!s.selectSlot(user1)) throw IllegalStateException("the DAC did not switch to USER slot $user1")
                    work = UnknownRead.readLink(s.link, true)
                    if ((work.backup as? UnknownRead.FiioBackup)?.slot != user1) throw IllegalStateException("slot-drift: the slot query right after the select of USER slot $user1 did not say $user1")
                } else {
                if (plan.family == UnknownProbe.Family.FIIO && read.answered && read.complete && !UnknownWriteTable.fiioSlotWritable(read.slot ?: -1)) {
                    fiioRow = row
                    if (fiioRow == null) { reason = FIIO_MODEL_UNKNOWN; break }
                }
                if (fiioRow != null) {
                    // the slot the DAC is on, saved before anything moves it
                    val orig = requireNotNull(read.slot)
                    s.originalSlot = orig
                    val user1 = fiioRow.userSlots.first()
                    s.ctx = ctxOf(plan, user1, setOf(user1, orig))
                    plan.writeContext = s.ctx
                    s.persist()
                    s.slotMoved = true
                    if (!s.selectSlot(user1)) throw IllegalStateException("the DAC did not switch to USER slot $user1")
                    work = UnknownRead.readLink(s.link)
                }
                }
                val why = decide(work, plan, pid, productName, s.snowsky)
                if (why != null) { reason = why; break }
                val backup = requireNotNull(work.backup)
                reason = ProbeBandTest.baselineRefusal(backup, s.link)
                if (reason != null) break
                s.backup = backup
                s.ctx = ctxOf(plan, ProbeBandTest.slotOf(backup) ?: 0, s.ctx.selectable, backup)
                plan.writeContext = s.ctx
                s.persist()
                onStep(Step.BACKUP_SAVED)
                // the write
                s.verifyLiveSlot()
                val writes = ProbeBandTest.testWrites(s.link, backup)
                s.testFrame = writes.first().bytes
                s.wrote = true
                s.send(writes)
                val expected = ProbeBandTest.expectedTest(backup, s.testFrame)
                val observed = ProbeBandTest.readBand0(s.link, plan.family, plan.vid)
                s.readBack = (observed as? ProbeBandTest.WpBand0)?.raw ?: (observed as? ProbeBandTest.Ru3Band0)?.body
                s.readbackMatch = ProbeBandTest.matches(observed, expected, plan.family == UnknownProbe.Family.FIIO)
                onStep(Step.TEST_SENT)
            } while (false)
        } catch (e: Exception) {
            error = (e.message ?: (e::class.simpleName ?: "Exception")).take(160)
        } finally {
            // the restore runs whatever went wrong
            try {
                if (s.wrote && !s.restoreDone) s.restoreNow()
            } catch (e: Exception) { if (error == null) error = (e.message ?: (e::class.simpleName ?: "Exception")).take(160) }
            try {
                if (s.slotMoved && s.originalSlot != null && (s.restoreDone || !s.wrote)) {
                    val orig = s.originalSlot!!
                    s.slotBack = s.selectSlot(orig)
                    if (!s.slotBack) throw IllegalStateException("the DAC did not switch back to slot $orig")
                } else if (s.slotMoved) s.slotBack = false
            } catch (e: Exception) { s.slotBack = false; if (error == null) error = (e.message ?: (e::class.simpleName ?: "Exception")).take(160) }
            plan.writeContext = null
        }
        val sentSomething = s.wrote || s.slotMoved
        val confirmed = (!s.wrote || s.restoreDone) && (!s.slotMoved || s.slotBack)
        // nothing owed: nothing was written and nothing moved, or both are confirmed back
        if (!sentSomething || confirmed) runCatching { s.deleteSaved() }
        if (s.restoreDone) onStep(Step.RESTORED)
        val kept = sentSomething && !confirmed
        val status = when {
            reason != null -> Status.SKIPPED
            !s.wrote && error != null -> Status.ERROR
            !s.wrote -> Status.SKIPPED
            error != null -> Status.ERROR
            s.restoredMatch == false -> Status.RESTORE_MISMATCH
            s.readbackMatch == false -> Status.READBACK_MISMATCH
            s.readbackMatch == true && s.restoredMatch == true -> Status.PASSED
            else -> Status.FAILED
        }
        return Outcome(status, s.readbackMatch, s.restoredMatch, error ?: reason, kept, s.originalSlot.takeIf { s.snowsky }).also {
            if (!s.wrote) it.noWriteReason = reason ?: s.preWriteFailure
            val wp = s.backup as? UnknownRead.WalkPlayBackup
            val ru3 = s.backup as? UnknownRead.Ru3Backup
            if (ru3 != null && s.wrote) {
                it.comparison = ProbeCayinRu3.comparison(ru3, s.testFrame, s.readBack, s.restoreFrame, s.restored)
            } else if (wp != null && wp.vid == 0x3302 && s.wrote) {
                val before = wp.bands.singleOrNull { b -> b.first == 0 }?.second
                it.comparison = mapOf("before" to before, "test" to s.testFrame, "back" to s.readBack,
                    "restore" to s.restoreFrame, "restored" to s.restored).mapNotNull { (k, bytes) ->
                    val size = if (k == "test" || k == "restore") 37 else 36
                    bytes?.takeIf { b -> b.size >= size }?.let { b -> k to b.copyOfRange(0, size).toHexString() }
                }.toMap()
            } else if (s.wrote) it.comparison = bandFrames(plan, s.link.frames)
        }
    }

    /**
     * Band 0 of a KT Micro or FiiO test as it crossed the link: the last read before the write, the write, its read-back, the last restore and the read after it.
     * KT keeps the band in two registers, so a step is both ten-byte frames in register order. A FiiO frame has 16 bytes. A step that lacks a frame is left out.
     */
    private fun bandFrames(plan: UnknownProbe.Plan, frames: List<UnknownRead.Frame>): Map<String, String> {
        val (names, read, size) = when (plan.family) {
            UnknownProbe.Family.KT_MICRO -> Triple(plan.ktBand0.toList().map { hexWord(it) }, "REG_", 10)
            UnknownProbe.Family.FIIO -> Triple(listOf("BAND0"), "", 16)
            else -> return emptyMap()
        }
        val test = frames.indexOfFirst { it.op.startsWith("WRITE_") }.takeIf { it >= 0 } ?: return emptyMap()
        val restore = frames.indexOfFirst { it.op.startsWith("RESTORE_") }.takeIf { it >= 0 } ?: frames.size
        fun step(part: List<UnknownRead.Frame>, prefix: String, bytes: (UnknownRead.Frame) -> ByteArray?): String? =
            names.map { name -> part.lastOrNull { it.op == prefix + name }?.let(bytes)?.takeIf { it.size >= size } ?: return null }
                .joinToString("") { it.copyOf(size).toHexString() }
        val after = frames.drop(restore)
        return listOf(
            "before" to step(frames.take(test), read) { it.rx },
            "test" to step(frames.subList(test, restore), "WRITE_") { it.tx },
            "back" to step(frames.subList(test, restore), read) { it.rx },
            "restore" to step(after, "RESTORE_") { it.tx },
            "restored" to step(after.drop(after.indexOfLast { it.op.startsWith("RESTORE_") } + 1), read) { it.rx },
        ).mapNotNull { (key, hex) -> hex?.let { key to it } }.toMap()
    }

    fun restorePending(plan: UnknownProbe.Plan, port: ProbePort, store: BackupStore, productName: String?, pid: Int, onStep: (Step) -> Unit = {}): Boolean {
        val key = keyOf(plan.vid, pid, productName)
        val state = backupState(store, key)
        if (state == BackupState.Missing) return true
        if (state !is BackupState.Valid) return false
        val saved = state.saved
        if (plan.writeRefusal != null || saved.family != plan.family || saved.vid != plan.vid ||
            saved.pid != pid || saved.name != productName.orEmpty() || (plan.pid != null && plan.pid != pid)) return false
        // A build without the S-Link map must not treat its saved text registers as the original pair.
        if (saved.backup is UnknownRead.KtBackup && ktLayoutRefused(plan, pid, productName)) return false
        val s = Session(plan, port, store, productName ?: "", pid, onStep)
        s.savedJson = state.json
        s.backup = saved.backup
        s.originalSlot = saved.originalSlot
        val row = if (plan.family == UnknownProbe.Family.FIIO) FiioUserSlots.find(productName) else null
        s.snowsky = row?.snowsky == true
        var ok = false
        try {
            val b = saved.backup
            val selectable = row?.allSlots.orEmpty()
            if (saved.originalSlot != null && saved.originalSlot !in selectable) return false
            if (s.snowsky) port.settle(SNOWSKY_QUIET_MS)
            if (saved.discoveryBank != null) {
                // No band was written and the original USER number was never established. Only a
                // complete read of the original playing bank can clear this without guessing a select.
                if (!s.snowsky) return false
                val now = UnknownRead.readLink(s.link, true)
                if (!now.slotStale || !bankComplete(now) || !sameBank(saved.discoveryBank, now.backup as UnknownRead.FiioBackup)) return false
            }
            s.ctx = ctxOf(plan, b?.let { ProbeBandTest.slotOf(it) } ?: 0, selectable, b)
            plan.writeContext = s.ctx
            var restored = true
            if (b != null) {
                // FiiO: the band to put back is on the saved slot; the DAC may have been left on another one
                if (b is UnknownRead.FiioBackup && (b.bands.first().qHundredths == 0 || !UnknownWriteTable.fiioSlotWritable(b.slot) ||
                    (row != null && b.slot !in row.userSlots))) return false
                if (s.snowsky) {
                    // the slot query cannot say where the DAC is (it is stale after a band read): the saved band is on the backup's USER slot, so that slot is selected and checked straight after the select
                    s.slotMoved = true
                    if (!s.selectSlot(requireNotNull(ProbeBandTest.slotOf(b)))) throw IllegalStateException("the DAC did not switch to slot ${ProbeBandTest.slotOf(b)}")
                } else if (b is UnknownRead.FiioBackup) {
                    val cur = s.currentSlot()
                    if (cur != b.slot && (b.slot !in selectable || !s.selectSlot(b.slot))) return false
                }
                // Only a band on the saved slot can establish that someone else changed it.
                val cur = ProbeBandTest.readBand0(s.link, plan.family, plan.vid) ?: return false
                if (cur is ProbeBandTest.WpBand0 && UnknownRead.u(cur.raw[35]) != ProbeBandTest.slotOf(b)) return false
                if (ProbeBandTest.ours(cur, b, s.link)) restored = s.restoreNow()
            }
            var back = true

            if (restored && plan.family == UnknownProbe.Family.FIIO && saved.originalSlot != null) {
                back = if (!s.snowsky && s.currentSlot() == saved.originalSlot) true else s.selectSlot(saved.originalSlot)
            }
            ok = restored && back
        } catch (e: Exception) {
            ok = false
        } finally {
            plan.writeContext = null
        }
        if (ok) { runCatching { s.deleteSaved() }; onStep(Step.RESTORED) }
        return ok
    }
}
