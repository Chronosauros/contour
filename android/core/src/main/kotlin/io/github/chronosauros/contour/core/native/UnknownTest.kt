package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import io.github.chronosauros.contour.family.walkplay.CayinRu3
import kotlinx.serialization.json.*

/**
 * The safe write test of a DAC Contour does not support, in Kotlin: `createVerifySession` of `docs/shared/webhid-probe.js` (the contract), frame for frame. A fresh complete read is the backup; ONE band changes
 * (band 0 to PEAK -1.0 dB at 1000 Hz, Q 1.0, written WITHOUT a flash save, no preamp, no settings, no volume); it is read back; the exact backup of band 0 is written back (2 tries) and compared. The replug step of the
 * JavaScript is not done: without a save a replug proves nothing about the EQ's persistence. The band is NOT always gone after a power cycle (the Tiny A kept one written without SAVE once another slot was saved; the Space II and the TP65 are noted the same way in PROTOCOL.md), so an interrupted test is put back by [restorePending] and the Library card says YOUR EQ IS NOT BACK YET.
 *
 * What makes it safe, beyond the JavaScript's rules:
 *  - every frame is checked against the WRITE table ([UnknownWriteTable]) right before it is sent, and nothing runs without a [Consent], which only the tap of the ADD sheet makes;
 *  - the backup is saved through [BackupStore] (the app's private files) BEFORE the first write and deleted only after the restore is confirmed; a session that cannot confirm it (a lost reply, the port gone, the
 *    sheet closed in the middle) leaves it, and [restorePending] puts it back the next time the same DAC (VID, PID, USB name) is attached, before anything else;
 *  - the restore always runs, also after an error ([run] ends in it), and a transport error never escapes: it ends in [Outcome] with [Outcome.backupKept];
 *  - FiiO: most people sit on a stock preset or Close EQ, where the page refuses the test. For a model of [FiioUserSlots] the test selects the first USER slot (the family's select frame), reads it completely, tests
 *    there, restores, and selects the original slot again and verifies it; a model that is not listed stays report only.
 * Pure JVM: the transport is the [ProbePort], the storage the [BackupStore].
 */
object UnknownTest {
    /** The tap of the sheet: no write frame is built without one. Only the ADD sheet's TEST EQ button calls [fromTap]. */
    class Consent private constructor() {
        companion object { fun fromTap(): Consent = Consent() }
    }

    /** Where the backup lives between the first write and the confirmed restore: the app's private files. [key] is [keyOf]. */
    interface BackupStore {
        fun save(key: String, json: String)
        fun load(key: String): String?
        fun delete(key: String)
    }

    /** The steps the sheet shows as they happen. */
    enum class Step { BACKUP_SAVED, TEST_SENT, RESTORED }

    /** The JavaScript's `verify.status` words. */
    enum class Status(val word: String) {
        PASSED("passed"), FAILED("failed"), READBACK_MISMATCH("readback-mismatch"), RESTORE_MISMATCH("restore-mismatch"), ERROR("error"), SKIPPED("skipped")
    }

    /**
     * What the test found. [status]: the JavaScript's. [readbackMatch], [restoredMatch]: as `verify` has them (null = not done). [reason]: why nothing was written (SKIPPED) - [NO_ANSWER], [NOT_RESTORABLE],
     * [INCOMPLETE_BACKUP], [FACTORY_SLOT], [FIIO_MODEL_UNKNOWN] - or what went wrong (ERROR). [backupKept]: the backup is still saved because the restore is not confirmed (it is put back the next time the DAC is attached).
     */
    class Outcome(val status: Status, val readbackMatch: Boolean?, val restoredMatch: Boolean?, val reason: String?, val backupKept: Boolean,
        /** SnowSky rows: the slot the DAC was on, found by reading the banks (the slot query is stale on a USER slot); what the compact report says as `slot`. Null = not found. */
        val foundSlot: Int? = null) {
        val passed: Boolean get() = status == Status.PASSED
        // Only the documented band-0 registers, never a link or the install's unit key.
        var comparison: Map<String, String> = emptyMap()
            internal set
        var attempt: String? = null
        var unitTag: String? = null
        /** The DAC was asked and has no USB serial number. False with no [unitTag] = it could not be asked. */
        var noSerial = false
        /** Only fixed diagnostic codes go into probe.notes, never an exception message from storage or USB. */
        internal var noWriteReason: String? = if (status == Status.SKIPPED) reason ?: "refused" else null
    }

    const val NO_ANSWER = "no-answer"
    const val NOT_RESTORABLE = "not-restorable"
    const val INCOMPLETE_BACKUP = "incomplete-backup"
    const val FACTORY_SLOT = "factory-slot"
    /** A Cayin RU3 on a firmware other than [CayinRu3.FIRMWARE]: the read and the report only. */
    const val RU3_FIRMWARE = "cayin-ru3-firmware"
    const val FIIO_MODEL_UNKNOWN = "fiio-model-not-in-table"
    /** No SnowSky USER bank matches the playing bank. The move stays pending and no band is written. */
    const val FIIO_SLOT_UNKNOWN = "fiio-slot-not-found"
    /** The quiet a new SnowSky connection needs before its first request ([FiioMelodyExchange]: input left by an earlier session is dropped). */
    internal const val SNOWSKY_QUIET_MS = 400L

    /** Both slot queries must answer, even when the answers are stale. */
    internal fun bankComplete(read: UnknownRead.Result): Boolean = (read.backup as? UnknownRead.FiioBackup)?.let { b ->
        read.complete && b.count in 1..UnknownProbe.FIIO_MAX_BANDS && b.bands.size == b.count && b.preampTenths != null
    } ?: false

    /** The same bank: preamp and every band register equal. */
    internal fun sameBank(a: UnknownRead.FiioBackup, b: UnknownRead.FiioBackup): Boolean = a.count == b.count && a.preampTenths == b.preampTenths &&
        a.bands.size == b.bands.size && a.bands.indices.all { i -> a.bands[i].let { x -> b.bands[i].let { y -> x.gainTenths == y.gainTenths && x.freq == y.freq && x.qHundredths == y.qHundredths && x.type == y.type } } }
    /** A KT chip whose bands are not at 0x26 (devicePEQ's KT_1132L and KT_3016L keep them at 0x35 and up, the EQ switch at 0x34): the test would write registers that are not a band, so it is report only; the S-Link (KT_3016L) is the exception while [UnknownProbe.kt3016Enabled], with a map of its own ([KtRegisterMap.kt3016]). */
    const val KT_OTHER_LAYOUT = "kt-other-register-layout"
    /** The returned KT bands do not look plausible (a type other than 0, 3, 4, a frequency outside 10-24000 Hz, a Q outside (0, 20], a gain beyond +-30 dB): report only. */
    const val KT_BANDS_IMPLAUSIBLE = "kt-bands-not-plausible"

    /** The mapped switch register 0x34 does not read like a switch (a first byte outside 0-3, text, say): its map is not what the unit holds, so the test and ADD are refused and the frames go to the report. */
    const val KT_SWITCH_IMPLAUSIBLE = "kt-switch-not-plausible"

    /** The product ids of the KT chips with another register layout (devicePEQ `usbDeviceConfig.js`, deviceGroups "Kiwi Ears KT_1132L" 0x1132 and 0x3006, "Kiwi Ears KT_3016L" 0x3016; and the maker's own table of register maps by product id, `equalizer.kiwiears.com`: switch at 0x34 and bands from 0x35 for 31B2:1132, 3006, 3001, 3030 (KT_1132L) and 3016 (KT_3016L); base 0x26 with the switch at 0x24 for 31B2:0111, 0113, 0117, 011B and 3302:2017, 12C3, 20E3). */
    private val KT_OTHER_LAYOUT_PIDS = setOf(0x1132, 0x3006, 0x3016, 0x3001, 0x3030)
    fun ktOtherLayout(pid: Int): Boolean = pid in KT_OTHER_LAYOUT_PIDS

    /** Only the mapped S-Link and the exact PJ3 identity may use a layout other than 0x26. */
    fun ktLayoutRefused(plan: UnknownProbe.Plan, pid: Int, name: String?): Boolean =
        if (plan.ktMap == KtRegisterMap.kt0231h) plan.pid != pid || !UnknownProbe.pj3Matches(plan.vid, pid, name)
        else ktOtherLayout(pid) && (plan.ktMap == null || plan.pid != pid)

    /**
     * Whether all bands a KT read returned are plausible as bands before a write is offered: type PEAK, LOW_SHELF or HIGH_SHELF (codes 0, 3, 4), frequency 10-24000 Hz, Q above 0 and up to 20, gain within
     * +-30 dB. The factory states of every KT record of the repo (the Allegro Mini and JM12 reads, the first read of each proven log of the AD1 and CHU II DSP) pass it as it stands; no widening was needed.
     */
    fun ktBandsPlausible(read: UnknownRead.Result, count: Int = 5): Boolean =
        read.bands.size == count && read.bands.all { b ->
            b.type in setOf("PEAK", "LOW_SHELF", "HIGH_SHELF") && b.f in 10L..24000L && b.q > 0.0 && b.q <= 20.0 && kotlin.math.abs(b.g) <= 30.0
        }

    /** The test band, as the JavaScript's `TEST_BAND`. */
    const val TEST_FREQ = 1000
    const val TEST_GAIN_DB = -1.0
    const val TEST_Q = 1.0

    internal const val MOONDROP_BAND_WRITE_LEN = 0x21

    /** The write context of [plan] at [slot]: the KT registers of band 0 are the plan's ([UnknownProbe.Plan.ktBand0]). */
    internal fun ctxOf(plan: UnknownProbe.Plan, slot: Int, selectable: Set<Int> = emptySet(), backup: UnknownRead.Backup? = null) =
        UnknownWriteTable.Context(plan.vid, slot, selectable, plan.ktBand0, (backup as? UnknownRead.Ru3Backup)?.bands?.firstOrNull())

    internal const val FIIO_SELECT_SETTLE_MS = 300L
    internal const val MAX_RESTORE_TRIES = 2

    /** Keep the original filenames. The key can collide, so recovery checks the full saved identity.
     * Two units with identical VID, PID and USB name still cannot be distinguished. */
    fun keyOf(vid: Int, pid: Int, name: String?): String {
        val clean = (name ?: "").lowercase().map { if (it.isLetterOrDigit()) it else '-' }.joinToString("").take(40)
        return "${hexWord(vid, 4).lowercase()}-${hexWord(pid, 4).lowercase()}-$clean"
    }

    // ---- the backup on disk -------------------------------------------------------------------------------------------------------------------------------------

    /** What is saved: the DAC, the backup exactly as the device gave it, and the slot the DAC was on when the test had to move it (FiiO), null otherwise. */
    class Saved(val vid: Int, val pid: Int, val name: String, val family: UnknownProbe.Family, val backup: UnknownRead.Backup?, val originalSlot: Int?,
        val discoveryBank: UnknownRead.FiioBackup? = null) {
        val slotMoved: Boolean get() = originalSlot != null || discoveryBank != null
    }

    sealed interface BackupState {
        data object Missing : BackupState
        class Valid(val saved: Saved, internal val json: String) : BackupState
        data object Unsupported : BackupState
        data object Unreadable : BackupState
    }

    /** Only Missing allows a new test. An unknown version must never be interpreted as a v1 backup. */
    fun backupState(store: BackupStore, key: String): BackupState = try {
        val text = store.load(key)
        if (text == null) BackupState.Missing else {
            val o = Json.parseToJsonElement(text).jsonObject
            val version = o.getValue("v").jsonPrimitive
            require(!version.isString)
            if (version.int != 1) BackupState.Unsupported else BackupState.Valid(ProbeBackupCodec.decode(o), text)
        }
    } catch (_: Exception) { BackupState.Unreadable }

    /** The decoded backup, or null. Use [backupState] to distinguish missing from unreadable or unsupported. */
    fun pending(store: BackupStore, key: String): Saved? = (backupState(store, key) as? BackupState.Valid)?.saved

    /** The JavaScript's `verifyDecision` on a complete read: null = the test may go on, else the reason. */
    internal fun decide(read: UnknownRead.Result, plan: UnknownProbe.Plan, pid: Int, productName: String?, snowsky: Boolean = false): String? {
        if (!read.answered) return NO_ANSWER
        if (plan.family == UnknownProbe.Family.KT_MICRO && ktLayoutRefused(plan, pid, productName)) return KT_OTHER_LAYOUT
        if (plan.family == UnknownProbe.Family.MOONDROP_GEN1 || plan.family == UnknownProbe.Family.SYNAPTICS_CAPE || plan.family == UnknownProbe.Family.MOONDROP_GEN2_READ) return NOT_RESTORABLE
        plan.writeRefusal?.let { return it }
        if (plan.row === UnknownProbe.ru3) {
            // another mode plays, so the bank Contour would test is not the one that sounds
            if (read.slot != null && read.slot != CayinRu3.CUSTOM_PEQ) return FACTORY_SLOT
            if (read.firmware != null && read.firmware != CayinRu3.FIRMWARE) return RU3_FIRMWARE
        }
        val backup = read.backup
        if (!(if (snowsky) bankComplete(read) else read.complete) || backup == null) return INCOMPLETE_BACKUP
        if (plan.family == UnknownProbe.Family.KT_MICRO && !ktBandsPlausible(read, plan.ktMap?.bands?.size ?: 5)) return KT_BANDS_IMPLAUSIBLE
        if (plan.ktMap != null && ((backup as? UnknownRead.KtBackup)?.registers?.toMap()?.get(plan.ktMap.enableRegister)?.firstOrNull() ?: -1) !in 0..3) return KT_SWITCH_IMPLAUSIBLE
        if (plan.family == UnknownProbe.Family.WALKPLAY && plan.vid == UnknownProbe.VID_MOONDROP && !((read.slot ?: -1) >= 7)) return FACTORY_SLOT
        // a SnowSky row is decided on the bank it reads on USER1 (its slot is the one the select just named, ctx below); the others on the slot the read says
        if (plan.family == UnknownProbe.Family.FIIO && !snowsky && !UnknownWriteTable.fiioSlotWritable(read.slot ?: -1)) return FACTORY_SLOT
        // the restore frames of this backup must pass the write table, or there is no way back: no write (built on a codec of their own, so the sequence of the real link is not used up)
        return runCatching {
            val probeLink = UnknownRead.Link(plan, NullPort, strict = true)
            val ctx = ctxOf(plan, if (snowsky) ProbeBandTest.slotOf(backup) ?: 0 else read.slot ?: 0, backup = backup)
            for (w in ProbeBandTest.restoreWrites(probeLink, backup)) plan.wireWrite(w.bytes, ctx)
            null
        }.getOrElse { "unrestorable-backup" }
    }

    /**
     * Whether the sheet may offer TEST EQ for [read] (the read it shows): null = yes, else the reason it is report only ([NO_ANSWER], [NOT_RESTORABLE], [INCOMPLETE_BACKUP], [FACTORY_SLOT], [FIIO_MODEL_UNKNOWN]).
     * The test itself decides again on a fresh read ([run]); this only keeps a button off that could not work. A FiiO on a stock preset or Close EQ is offered when [productName] is in [FiioUserSlots].
     */
    fun offer(read: UnknownRead.Result?, plan: UnknownProbe.Plan?, productName: String?, pid: Int): String? {
        if (read == null || plan == null) return NO_ANSWER
        val row = if (plan.family == UnknownProbe.Family.FIIO) FiioUserSlots.find(productName) else null
        // a SnowSky row: offered when the bank reads whole; the slot is found by the test, not by the slot query
        if (row?.snowsky == true) return if (!read.answered) NO_ANSWER else if (!bankComplete(read)) INCOMPLETE_BACKUP else null
        if (plan.family == UnknownProbe.Family.FIIO && read.answered && read.complete && !UnknownWriteTable.fiioSlotWritable(read.slot ?: -1)) {
            return if (row == null) FIIO_MODEL_UNKNOWN else null
        }
        return decide(read, plan, pid, productName)
    }

    /** What the sheet says in place of the curve when the person can do something about a refusal, or null. */
    fun hint(read: UnknownRead.Result?, plan: UnknownProbe.Plan?): String? =
        if (read?.answered == true && plan?.row === UnknownProbe.ru3) ProbeCayinRu3.hint(read) else null

    private object NullPort : ProbePort { override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? = null }

    /**
     * The whole test. [read] is the read the sheet shows (only its family and slot decide whether a test is offered; the backup is a FRESH complete read made here). Never throws for a device error: the result says
     * what happened, and [Outcome.backupKept] that a restore is still owed. [productName] is the USB product name (the FiiO table), [pid] the product id.
     */
    fun run(consent: Consent, plan: UnknownProbe.Plan, port: ProbePort, store: BackupStore, productName: String?, pid: Int, onStep: (Step) -> Unit = {}): Outcome =
        ProbeRecovery.run(consent, plan, port, store, productName, pid, onStep)

    /**
     * The restore owed from an earlier session
 (the sheet was closed in the middle, the port went away, the reply was lost): called first whenever the same DAC (VID, PID, USB name) is attached again. Puts band 0 of the
     * saved backup back (FiiO: on the saved slot, then back to the slot the DAC was on) and deletes the backup only when both are confirmed. True = nothing is owed any more.
     */
    fun restorePending(plan: UnknownProbe.Plan, port: ProbePort, store: BackupStore, productName: String?, pid: Int, onStep: (Step) -> Unit = {}): Boolean =
        ProbeRecovery.restorePending(plan, port, store, productName, pid, onStep)
}
