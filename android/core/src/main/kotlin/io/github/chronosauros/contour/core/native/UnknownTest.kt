package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.WalkPlay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException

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
        /** Only fixed diagnostic codes go into probe.notes, never an exception message from storage or USB. */
        internal var noWriteReason: String? = if (status == Status.SKIPPED) reason ?: "refused" else null
    }

    const val NO_ANSWER = "no-answer"
    const val NOT_RESTORABLE = "not-restorable"
    const val INCOMPLETE_BACKUP = "incomplete-backup"
    const val FACTORY_SLOT = "factory-slot"
    const val FIIO_MODEL_UNKNOWN = "fiio-model-not-in-table"
    /** No SnowSky USER bank matches the playing bank. The move stays pending and no band is written. */
    const val FIIO_SLOT_UNKNOWN = "fiio-slot-not-found"
    /** The quiet a new SnowSky connection needs before its first request ([FiioMelodyExchange]: input left by an earlier session is dropped). */
    private const val SNOWSKY_QUIET_MS = 400L

    /** Both slot queries must answer, even when the answers are stale. */
    private fun bankComplete(read: UnknownRead.Result): Boolean = (read.backup as? UnknownRead.FiioBackup)?.let { b ->
        read.complete && b.count in 1..UnknownProbe.FIIO_MAX_BANDS && b.bands.size == b.count && b.preampTenths != null
    } ?: false

    /** The same bank: preamp and every band register equal. */
    private fun sameBank(a: UnknownRead.FiioBackup, b: UnknownRead.FiioBackup): Boolean = a.count == b.count && a.preampTenths == b.preampTenths &&
        a.bands.size == b.bands.size && a.bands.indices.all { i -> a.bands[i].let { x -> b.bands[i].let { y -> x.gainTenths == y.gainTenths && x.freq == y.freq && x.qHundredths == y.qHundredths && x.type == y.type } } }
    /** A KT chip whose bands are not at 0x26 (devicePEQ's KT_1132L and KT_3016L keep them at 0x35 and up, the EQ switch at 0x34): the test would write registers that are not a band, so it is report only; the S-Link (KT_3016L, while [KtMicroCatalog.KT3016_TESTER], [KtMicroCatalog.kt3016Map]) and the PJ3 (KT0231H, 31B2:1132, while [KtMicroCatalog.KT1132_TESTER], [KtMicroCatalog.kt1132Map]) are the exceptions, each with a map of its own; the other product ids of the group (the Kiwi Ears Chorus is devicePEQ's KT_1132L, the same 0x1132 with another layout) are report only. */
    const val KT_OTHER_LAYOUT = "kt-other-register-layout"
    /** The five bands the read returned do not look like bands at 0x26 (a type other than 0, 3, 4, a frequency outside 10-24000 Hz, a Q outside (0, 20], a gain beyond +-30 dB): report only. */
    const val KT_BANDS_IMPLAUSIBLE = "kt-bands-not-plausible"

    /** The switch register 0x34 of a unit read with the S-Link's or the PJ3's map does not read like a switch (a first byte outside 0-3, text, say): its map is not what the unit holds, so the test and ADD are refused and the frames go to the report. */
    const val KT_SWITCH_IMPLAUSIBLE = "kt-switch-not-plausible"

    /** The product ids of the KT chips with another register layout (devicePEQ `usbDeviceConfig.js`, deviceGroups "Kiwi Ears KT_1132L" 0x1132 and 0x3006, "Kiwi Ears KT_3016L" 0x3016; and the maker's own table of register maps by product id, `equalizer.kiwiears.com`: switch at 0x34 and bands from 0x35 for 31B2:1132, 3006, 3001, 3030 (KT_1132L) and 3016 (KT_3016L); base 0x26 with the switch at 0x24 for 31B2:0111, 0113, 0117, 011B and 3302:2017, 12C3, 20E3). */
    private val KT_OTHER_LAYOUT_PIDS = setOf(0x1132, 0x3006, 0x3016, 0x3001, 0x3030)
    fun ktOtherLayout(pid: Int): Boolean = pid in KT_OTHER_LAYOUT_PIDS

    /** The chip is refused for the write test and ADD because its bands are not at 0x26: [ktOtherLayout] but the S-Link and the PJ3 while their plan has the map ([UnknownProbe.Plan.ktMap]). */
    fun ktLayoutRefused(plan: UnknownProbe.Plan, pid: Int): Boolean = ktOtherLayout(pid) && plan.ktMap == null

    /**
     * Whether the [bandCount] (the five of the layout from 0x26, the six of the PJ3's map) bands a KT read returned are plausible as bands before a write is offered: type PEAK, LOW_SHELF or HIGH_SHELF (codes 0, 3, 4), frequency 10-24000 Hz, Q above 0 and up to 20, gain within
     * +-30 dB. The factory states of every KT record of the repo (the Allegro Mini and JM12 reads, the first read of each proven log of the AD1 and CHU II DSP) pass it as it stands; no widening was needed.
     */
    fun ktBandsPlausible(read: UnknownRead.Result, bandCount: Int = 5): Boolean =
        read.bands.size == bandCount && read.bands.all { b ->
            b.type in setOf("PEAK", "LOW_SHELF", "HIGH_SHELF") && b.f in 10L..24000L && b.q > 0.0 && b.q <= 20.0 && Math.abs(b.g) <= 30.0
        }

    /** The switch register of [plan]'s map in the backup of [read] reads 0-3 (a first byte outside it, text, no answer: the map is not what the unit holds); true for a plan without a map of its own. */
    fun ktMapSwitchPlausible(read: UnknownRead.Result, plan: UnknownProbe.Plan): Boolean {
        val map = plan.ktMap ?: return true
        return ((read.backup as? UnknownRead.KtBackup)?.registers?.toMap()?.get(map.enableRegister)?.firstOrNull() ?: -1) in 0..3
    }

    /** The test band, as the JavaScript's `TEST_BAND`. */
    const val TEST_FREQ = 1000
    const val TEST_GAIN_DB = -1.0
    const val TEST_Q = 1.0

    private const val MOONDROP_BAND_WRITE_LEN = 0x21

    /** The write context of [plan] at [slot]: the KT registers of band 0 are the plan's ([UnknownProbe.Plan.ktBand0]). */
    private fun ctxOf(plan: UnknownProbe.Plan, slot: Int, selectable: Set<Int> = emptySet()) = UnknownWriteTable.Context(plan.vid, slot, selectable, plan.ktBand0)

    private const val FIIO_SELECT_SETTLE_MS = 300L
    private const val MAX_RESTORE_TRIES = 2

    /** Keep the original filenames. The key can collide, so recovery checks the full saved identity.
     * Two units with identical VID, PID and USB name still cannot be distinguished. */
    fun keyOf(vid: Int, pid: Int, name: String?): String {
        val clean = (name ?: "").lowercase().map { if (it.isLetterOrDigit()) it else '-' }.joinToString("").take(40)
        return "%04x-%04x-%s".format(vid, pid, clean)
    }

    // ---- the backup on disk -------------------------------------------------------------------------------------------------------------------------------------

    private fun ints(l: List<Int>) = buildJsonArray { l.forEach { add(JsonPrimitive(it)) } }
    private fun nullable(v: Int?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
    private fun nullable(v: String?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
    private fun nullable(v: Double?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull

    /** What is saved: the DAC, the backup exactly as the device gave it, and the slot the DAC was on when the test had to move it (FiiO), null otherwise. */
    class Saved(val vid: Int, val pid: Int, val name: String, val family: UnknownProbe.Family, val backup: UnknownRead.Backup?, val originalSlot: Int?,
        val discoveryBank: UnknownRead.FiioBackup? = null) {
        val slotMoved: Boolean get() = originalSlot != null || discoveryBank != null
    }

    private fun fiioBank(b: UnknownRead.FiioBackup) = buildJsonObject {
        put("slot", b.slot); put("count", b.count); put("preampTenths", nullable(b.preampTenths))
        put("bands", buildJsonArray { b.bands.forEach { add(buildJsonObject { put("i", it.i); put("gainTenths", it.gainTenths); put("freq", it.freq); put("qHundredths", it.qHundredths); put("type", it.type) }) } })
    }

    private fun encode(s: Saved): String = buildJsonObject {
        put("v", 1); put("vid", s.vid); put("pid", s.pid); put("name", s.name); put("family", s.family.name)
        put("originalSlot", nullable(s.originalSlot))
        if (s.slotMoved) put("slotMoved", true)
        // A stale slot byte is never a restore target. Keep the playing bank separate from the writable backup.
        s.discoveryBank?.let { put("discoveryBank", fiioBank(it)) }
        put("backup", when (val b = s.backup) {
            null -> JsonNull
            is UnknownRead.WalkPlayBackup -> buildJsonObject {
                put("slot", nullable(b.slot)); put("firmware", nullable(b.firmware)); put("preampDb", nullable(b.preampDb))
                put("bands", buildJsonArray { b.bands.forEach { (i, raw) -> add(buildJsonObject { put("i", i); put("raw", ints(raw.map { it.toInt() and 255 })) }) } })
            }
            is UnknownRead.KtBackup -> buildJsonObject {
                put("firmware", nullable(b.firmware))
                put("registers", buildJsonArray { b.registers.forEach { (reg, v) -> add(buildJsonObject { put("reg", reg); put("value", ints(v)) }) } })
            }
            is UnknownRead.FiioBackup -> fiioBank(b)
            is UnknownRead.Gen1Backup -> buildJsonObject { put("slot", nullable(b.slot)) }
        })
    }.toString()

    private fun decode(o: JsonObject): Saved {
        val family = UnknownProbe.Family.valueOf(o.getValue("family").jsonPrimitive.content)
        val vid = o.getValue("vid").jsonPrimitive.int
        fun JsonElement.intOrNullNN() = if (this is JsonNull) null else jsonPrimitive.int
        fun JsonElement.strOrNull() = if (this is JsonNull) null else jsonPrimitive.contentOrNull
        fun JsonElement.byteValue() = jsonPrimitive.int.also { require(it in 0..255) }
        fun bank(j: JsonObject): UnknownRead.FiioBackup {
            val count = j.getValue("count").jsonPrimitive.int
            val bands = j.getValue("bands").jsonArray.map { e -> e.jsonObject.let {
                UnknownRead.FiioRawBand(it.getValue("i").jsonPrimitive.int, it.getValue("gainTenths").jsonPrimitive.int,
                    it.getValue("freq").jsonPrimitive.int, it.getValue("qHundredths").jsonPrimitive.int, it.getValue("type").byteValue())
            } }
            require(count in 1..UnknownProbe.FIIO_MAX_BANDS && bands.size == count)
            bands.forEachIndexed { index, r ->
                require(r.i == index && r.gainTenths in -32768..32767 && r.freq in 0..65535 && r.qHundredths in 0..65535)
            }
            return UnknownRead.FiioBackup(vid, j.getValue("slot").byteValue(), count, j.getValue("preampTenths").jsonPrimitive.int, bands)
        }
        val b = o.getValue("backup")
        val backup: UnknownRead.Backup? = if (b is JsonNull) null else b.jsonObject.let { j ->
            when (family) {
                UnknownProbe.Family.WALKPLAY -> UnknownRead.WalkPlayBackup(vid, j.getValue("slot").intOrNullNN(), j.getValue("firmware").strOrNull(),
                    j.getValue("preampDb").let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull?.toDouble() },
                    j.getValue("bands").jsonArray.map { e -> e.jsonObject.getValue("i").jsonPrimitive.int to e.jsonObject.getValue("raw").jsonArray.map { it.byteValue().toByte() }.toByteArray() })
                UnknownProbe.Family.KT_MICRO -> UnknownRead.KtBackup(vid, j.getValue("firmware").strOrNull(),
                    j.getValue("registers").jsonArray.map { e -> e.jsonObject.getValue("reg").byteValue() to e.jsonObject.getValue("value").jsonArray.map { it.byteValue() }.also { require(it.size == 4) } })
                UnknownProbe.Family.FIIO -> bank(j)
                UnknownProbe.Family.MOONDROP_GEN1, UnknownProbe.Family.SYNAPTICS_CAPE, UnknownProbe.Family.MOONDROP_GEN2_READ -> UnknownRead.Gen1Backup(vid, j.getValue("slot").intOrNullNN(), emptyList())
            }
        }
        val name = o.getValue("name").jsonPrimitive
        require(name.isString)
        val saved = Saved(vid, o.getValue("pid").jsonPrimitive.int, name.content, family, backup, o.getValue("originalSlot").intOrNullNN(),
            o["discoveryBank"]?.let { bank(it.jsonObject) })
        require(backup != null || saved.slotMoved)
        if (backup is UnknownRead.WalkPlayBackup) {
            require(backup.slot != null && backup.bands.isNotEmpty())
            backup.bands.forEachIndexed { index, (i, raw) ->
                require(i == index && raw.size in 36..37)
                if (i == 0 || vid == UnknownProbe.VID_MOONDROP) require(UnknownRead.u(raw[35]) == backup.slot)
            }
        }
        if (backup is UnknownRead.KtBackup) {
            val regs = backup.registers.toMap()
            val pair = (KtMicroCatalog.mapOfProduct(vid, saved.pid) ?: KtMicroCatalog.kt0211).bands.first()
            require(regs.size == backup.registers.size && pair.gainFrequency in regs && pair.qType in regs)
        }
        require(!saved.slotMoved || family == UnknownProbe.Family.FIIO)
        require(saved.discoveryBank == null || (backup == null && saved.originalSlot == null))
        o["slotMoved"]?.let { require(it.jsonPrimitive.boolean == saved.slotMoved) }
        return saved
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
            if (version.int != 1) BackupState.Unsupported else BackupState.Valid(decode(o), text)
        }
    } catch (_: Exception) { BackupState.Unreadable }

    /** The decoded backup, or null. Use [backupState] to distinguish missing from unreadable or unsupported. */
    fun pending(store: BackupStore, key: String): Saved? = (backupState(store, key) as? BackupState.Valid)?.saved

    // ---- the family drivers of the test --------------------------------------------------------------------------------------------------------------------------

    /** One write of a plan: the bytes after the report id, the acknowledgement to wait for (never required) and the pause after. */
    private class W(val op: String, val bytes: ByteArray, val ack: ((ByteArray) -> Boolean)?, val settleMs: Long)

    /** Band 0 as read back: WalkPlay the 37 bytes of its reply, KT the two registers, FiiO the raw registers. */
    private sealed interface Band0
    private class WpBand0(val raw: ByteArray) : Band0
    private class KtBand0(val r26: List<Int>, val r27: List<Int>) : Band0 // the two registers of band 0 (the plan's: 0x26 and 0x27, or the S-Link's 0x37 and 0x38)
    private class FiioBand0(val gainTenths: Int, val freq: Int, val qHundredths: Int, val type: Int) : Band0

    private val WP_APPLY: ByteArray get() = WalkPlay.TP65_APPLY.copyOfRange(1, 9)
    private fun fiioAck(d: ByteArray) = d.size >= 16 && UnknownRead.u(d[4]) == FiioCodec.BAND && UnknownRead.u(d[5]) == 8 && UnknownRead.u(d[15]) == 0xEE
    private fun ktAck(reg: Int): (ByteArray) -> Boolean = { d -> d.size >= 10 && UnknownRead.u(d[0]) == reg && UnknownRead.u(d[4]) == KtMicroCodec.WRITE }

    /** The writes that put band 0 of [backup] back, and the band-0 read that must equal them. FiiO frames are built on [link] (the sequence byte runs on). */
    private fun restoreWrites(link: UnknownRead.Link, backup: UnknownRead.Backup, qAdjust: Int = 0): List<W> = when (backup) {
        is UnknownRead.WalkPlayBackup -> {
            val b0 = requireNotNull(backup.bands.firstOrNull { it.first == 0 }?.second) { "no band 0 in the backup" }
            require(UnknownRead.u(b0[35]) == backup.slot)
            val raw = ByteArray(37)
            byteArrayOf(0x01, 0x09, (if (backup.vid == UnknownProbe.VID_MOONDROP) MOONDROP_BAND_WRITE_LEN else WalkPlay.BAND_LEN).toByte(), 0, 0, 0, 0).copyInto(raw)
            for (i in 7..33) raw[i] = b0[i]
            raw[35] = requireNotNull(backup.slot).toByte()
            listOf(W("RESTORE_BAND0", raw, null, 20), W("APPLY", WP_APPLY, null, 250))
        }
        is UnknownRead.KtBackup -> {
            val by = backup.registers.toMap()
            val (a, b) = link.plan.ktBand0
            listOf(
                W("RESTORE_%02X".format(a), KtMicroCodec.rawRegisterWrite(a, requireNotNull(by[a])), ktAck(a), 20),
                W("RESTORE_%02X".format(b), KtMicroCodec.rawRegisterWrite(b, requireNotNull(by[b])), ktAck(b), 20),
            )
        }
        is UnknownRead.FiioBackup -> {
            val b0 = requireNotNull(backup.bands.firstOrNull { it.i == 0 }) { "no band 0 in the backup" }
            val q = b0.qHundredths + qAdjust
            require(b0.qHundredths in 1..0xFFFF && q in 1..0xFFFF)
            listOf(W("RESTORE_BAND0", link.fiio.rawBandWrite(0, b0.gainTenths, b0.freq, q, b0.type).payload(), ::fiioAck, 100))
        }
        is UnknownRead.Gen1Backup -> error("Moondrop gen 1 has no write test")
    }

    /** The test write(s) of band 0. */
    private fun testWrites(link: UnknownRead.Link, backup: UnknownRead.Backup): List<W> = when (backup) {
        is UnknownRead.WalkPlayBackup -> {
            val frame = WalkPlay.bandWriteReport(WalkPlay.BandWrite(0, TEST_FREQ.toDouble(), TEST_GAIN_DB, TEST_Q, WalkPlay.TYPE_PK), requireNotNull(backup.slot),
                if (backup.vid == UnknownProbe.VID_MOONDROP) MOONDROP_BAND_WRITE_LEN else WalkPlay.BAND_LEN)
            listOf(W("WRITE_BAND0", frame.copyOfRange(1, 38), null, 20), W("APPLY", WP_APPLY, null, 250))
        }
        is UnknownRead.KtBackup -> link.plan.ktBand0.let { (a, b) -> listOf(
            W("WRITE_%02X".format(a), KtMicroCodec.rawRegisterWrite(a, listOf(0xF6, 0xFF, 0xE8, 0x03)), ktAck(a), 20),
            W("WRITE_%02X".format(b), KtMicroCodec.rawRegisterWrite(b, listOf(0xE8, 0x03, 0x00, 0x00)), ktAck(b), 20),
        ) }
        is UnknownRead.FiioBackup -> listOf(W("WRITE_BAND0", link.fiio.rawBandWrite(0, -10, TEST_FREQ, 100, 0).payload(), ::fiioAck, 100))
        is UnknownRead.Gen1Backup -> error("Moondrop gen 1 has no write test")
    }

    private fun readBand0(link: UnknownRead.Link, family: UnknownProbe.Family, vid: Int): Band0? = when (family) {
        UnknownProbe.Family.WALKPLAY -> {
            val moondrop = vid == UnknownProbe.VID_MOONDROP
            link.ask("BAND0", UnknownRead.wp(WalkPlay.READ, WalkPlay.CMD_PEQ, if (moondrop) UnknownRead.MOONDROP_BAND_LEN else 0, 0, 0, 0), UnknownRead.wpBandReply(0))
                ?.let { WpBand0(it.copyOfRange(0, minOf(it.size, 37))) }
        }
        UnknownProbe.Family.KT_MICRO -> {
            val (r0, r1) = link.plan.ktBand0
            val a = link.ask(UnknownRead.regName(r0), UnknownRead.ktRead(r0), UnknownRead.ktReply(r0))
            val b = link.ask(UnknownRead.regName(r1), UnknownRead.ktRead(r1), UnknownRead.ktReply(r1))
            if (a != null && b != null) KtBand0((6..9).map { UnknownRead.u(a[it]) }, (6..9).map { UnknownRead.u(b[it]) }) else null
        }
        UnknownProbe.Family.FIIO -> link.ask("BAND0", link.fiio.queryBand(0).payload(), UnknownRead.fiioReply(FiioCodec.BAND, 8) { d -> UnknownRead.u(d[6]) == 0 })?.let { b ->
            FiioBand0(UnknownRead.i16be(b, 7), UnknownRead.u16be(b, 9), UnknownRead.u16be(b, 11), UnknownRead.u(b[13]))
        }
        UnknownProbe.Family.MOONDROP_GEN1, UnknownProbe.Family.SYNAPTICS_CAPE, UnknownProbe.Family.MOONDROP_GEN2_READ -> null
    }

    /** The JavaScript's `matches`: [slack] allows the FiiO Q drift (the DAC stores 0.10 as 0.09), of the test band and of a restore: the Tiny A reads a Q of 3.67 that is written back as 3.68 (02.12.2026), so an exact compare never ends. */
    private fun matches(read: Band0?, expected: Band0, slack: Boolean): Boolean = when {
        read == null -> false
        read is WpBand0 && expected is WpBand0 -> (7..33).all { read.raw.getOrElse(it) { 0 } == expected.raw.getOrElse(it) { 0 } } && read.raw.getOrElse(35) { 0 } == expected.raw.getOrElse(35) { 0 }
        read is KtBand0 && expected is KtBand0 -> read.r26 == expected.r26 && read.r27 == expected.r27
        read is FiioBand0 && expected is FiioBand0 -> {
            val qOk = if (slack) Math.abs(read.qHundredths - expected.qHundredths) <= 1 + expected.qHundredths / 250 else read.qHundredths == expected.qHundredths
            qOk && read.gainTenths == expected.gainTenths && read.freq == expected.freq && read.type == expected.type
        }
        else -> false
    }

    /** What band 0 must read like after the writes of [writes]/[backup] (the test band, or the backup's own band 0). */
    private fun expectedTest(backup: UnknownRead.Backup, testFrame: ByteArray?): Band0 = when (backup) {
        is UnknownRead.WalkPlayBackup -> WpBand0(requireNotNull(testFrame))
        is UnknownRead.KtBackup -> KtBand0(listOf(0xF6, 0xFF, 0xE8, 0x03), listOf(0xE8, 0x03, 0x00, 0x00))
        is UnknownRead.FiioBackup -> FiioBand0(-10, TEST_FREQ, 100, 0)
        is UnknownRead.Gen1Backup -> error("no write test")
    }

    private fun expectedRestore(backup: UnknownRead.Backup, restoreFrame: ByteArray?, plan: UnknownProbe.Plan): Band0 = when (backup) {
        is UnknownRead.WalkPlayBackup -> WpBand0(requireNotNull(restoreFrame))
        is UnknownRead.KtBackup -> backup.registers.toMap().let { KtBand0(requireNotNull(it[plan.ktBand0.first]), requireNotNull(it[plan.ktBand0.second])) }
        is UnknownRead.FiioBackup -> backup.bands.first { it.i == 0 }.let { FiioBand0(it.gainTenths, it.freq, it.qHundredths, it.type) }
        is UnknownRead.Gen1Backup -> error("no write test")
    }

    private fun testBand(b: UnknownRead.Backup, link: UnknownRead.Link) =
        expectedTest(b, if (b is UnknownRead.WalkPlayBackup) testWrites(link, b).first().bytes else null)

    /** A read-back that would already pass cannot prove that the DAC accepted a write. */
    private fun baselineRefusal(b: UnknownRead.Backup, link: UnknownRead.Link): String? {
        val raw = (b as? UnknownRead.WalkPlayBackup)?.bands?.first { it.first == 0 }?.second
        val original = expectedRestore(b, raw, link.plan)
        if (original is FiioBand0 && original.qHundredths == 0) return NOT_RESTORABLE
        return if (matches(original, testBand(b, link), b is UnknownRead.FiioBackup)) "test-band-already-matches" else null
    }

    /** A KT disconnect can split either the test or the restore between its two register writes. */
    private fun ours(cur: Band0, b: UnknownRead.Backup, link: UnknownRead.Link): Boolean {
        val test = testBand(b, link)
        if (cur is KtBand0 && test is KtBand0) {
            val original = expectedRestore(b, null, link.plan) as KtBand0
            return (cur.r26 == test.r26 || cur.r26 == original.r26) && (cur.r27 == test.r27 || cur.r27 == original.r27)
        }
        return matches(cur, test, b is UnknownRead.FiioBackup)
    }

    private fun slotOf(b: UnknownRead.Backup): Int? = when (b) { is UnknownRead.WalkPlayBackup -> b.slot; is UnknownRead.FiioBackup -> b.slot; is UnknownRead.Gen1Backup -> b.slot; is UnknownRead.KtBackup -> null }

    /** The JavaScript's `verifyDecision` on a complete read: null = the test may go on, else the reason. */
    private fun decide(read: UnknownRead.Result, plan: UnknownProbe.Plan, pid: Int, snowsky: Boolean = false): String? {
        if (!read.answered) return NO_ANSWER
        if (plan.family == UnknownProbe.Family.KT_MICRO && ktLayoutRefused(plan, pid)) return KT_OTHER_LAYOUT
        if (plan.family == UnknownProbe.Family.MOONDROP_GEN1 || plan.family == UnknownProbe.Family.SYNAPTICS_CAPE || plan.family == UnknownProbe.Family.MOONDROP_GEN2_READ) return NOT_RESTORABLE
        plan.writeRefusal?.let { return it }
        val backup = read.backup
        if (!(if (snowsky) bankComplete(read) else read.complete) || backup == null) return INCOMPLETE_BACKUP
        if (plan.family == UnknownProbe.Family.KT_MICRO && !ktBandsPlausible(read, plan.ktMap?.bands?.size ?: 5)) return KT_BANDS_IMPLAUSIBLE
        if (plan.family == UnknownProbe.Family.KT_MICRO && !ktMapSwitchPlausible(read, plan)) return KT_SWITCH_IMPLAUSIBLE
        if (plan.family == UnknownProbe.Family.WALKPLAY && plan.vid == UnknownProbe.VID_MOONDROP && !((read.slot ?: -1) >= 7)) return FACTORY_SLOT
        // a SnowSky row is decided on the bank it reads on USER1 (its slot is the one the select just named, ctx below); the others on the slot the read says
        if (plan.family == UnknownProbe.Family.FIIO && !snowsky && !UnknownWriteTable.fiioSlotWritable(read.slot ?: -1)) return FACTORY_SLOT
        // the restore frames of this backup must pass the write table, or there is no way back: no write (built on a codec of their own, so the sequence of the real link is not used up)
        return runCatching {
            val probeLink = UnknownRead.Link(plan, NullPort, strict = true)
            val ctx = ctxOf(plan, if (snowsky) slotOf(backup) ?: 0 else read.slot ?: 0)
            for (w in restoreWrites(probeLink, backup)) plan.wireWrite(w.bytes, ctx)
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
        return decide(read, plan, pid)
    }

    private object NullPort : ProbePort { override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? = null }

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
        var restoreFrame: ByteArray? = null

        var savedJson: String? = null
        var preWriteFailure = "backup-read-failed"

        fun persist(discoveryBank: UnknownRead.FiioBackup? = null) {
            preWriteFailure = "backup-save-failed"
            val json = encode(Saved(plan.vid, pid, name, plan.family, backup, originalSlot, discoveryBank))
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

        fun currentSlot(): Int? = when (plan.family) {
            UnknownProbe.Family.FIIO -> link.ask("SLOT", link.fiio.querySlot().payload(), UnknownRead.fiioReply(FiioCodec.SLOT, 1))?.let { UnknownRead.u(it[6]) }
            UnknownProbe.Family.WALKPLAY -> if (plan.vid == UnknownProbe.VID_MOONDROP) {
                link.ask("SLOT", UnknownRead.wp(WalkPlay.READ, MoondropCodec.CMD_EQ_ACTIVE, 0)) { d -> d.size >= 4 && UnknownRead.u(d[0]) == WalkPlay.READ && UnknownRead.u(d[1]) == MoondropCodec.CMD_EQ_ACTIVE && UnknownRead.u(d[2]) == 0 }
                    ?.let { UnknownRead.u(it[3]) } ?: (readBand0(link, plan.family, plan.vid) as? WpBand0)?.raw?.let { UnknownRead.u(it[35]) }
            } else (readBand0(link, plan.family, plan.vid) as? WpBand0)?.raw?.let { UnknownRead.u(it[35]) }
            else -> null
        }

        /** The JavaScript's `verifyLiveSlot`: the families with bank switching must still be on the slot of the backup, and it must be one the test may write. */
        fun verifyLiveSlot() {
            val b = requireNotNull(backup)
            if (snowsky) return // the slot is checked right after the select that named it, never after a band query
            when {
                plan.family == UnknownProbe.Family.FIIO -> {
                    val s = currentSlot()
                    if (s != slotOf(b) || !UnknownWriteTable.fiioSlotWritable(s ?: -1)) throw IOException("slot-drift: FiiO active slot is $s, expected writable backup slot ${slotOf(b)}")
                }
                plan.family == UnknownProbe.Family.WALKPLAY && plan.vid == UnknownProbe.VID_MOONDROP -> {
                    val s = currentSlot()
                    if (s != slotOf(b) || !((s ?: -1) >= 7)) throw IOException("slot-drift: Moondrop active EQ index is $s, expected writable backup index ${slotOf(b)}")
                }
            }
        }

        fun send(ws: List<W>) { for (w in ws) link.write(w.op, w.bytes, ctx, w.ack, w.settleMs) }

        /** The JavaScript's `restoreNow(write = true)`: slot check, then up to 2 tries of the restore writes and a band-0 compare. */
        fun restoreNow(): Boolean {
            val b = requireNotNull(backup)
            try { verifyLiveSlot() } catch (e: IOException) { restoredMatch = false; throw e }
            val first = restoreWrites(link, b)
            restoreFrame = first.firstOrNull()?.bytes
            val expected = expectedRestore(b, restoreFrame, plan)
            val fiio = plan.family == UnknownProbe.Family.FIIO
            var match = false
            var attempt = 0
            while (attempt < MAX_RESTORE_TRIES && !match) {
                send(restoreWrites(link, b))
                val read = readBand0(link, plan.family, plan.vid)
                attempt++
                if (matches(read, expected, false)) { match = true; break }
                // The Tiny raises the stored Q by 0.01 on every write (3.67, 3.68, 3.69 in RAM; the flash is untouched): when the read-back differs in nothing but that Q, the restore is written ONCE more with the
                // difference taken off, so it reads back as the backup; at most one extra write, then what it reads is accepted within the known drift.
                if (fiio && read is FiioBand0 && expected is FiioBand0 && read.qHundredths != expected.qHundredths && matches(read, expected, true)) {
                    send(restoreWrites(link, b, expected.qHundredths - read.qHundredths))
                    match = matches(readBand0(link, plan.family, plan.vid), expected, true)
                    break
                }
                match = matches(read, expected, fiio)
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
            if (!s.selectSlot(slot)) throw IOException("the DAC did not switch to USER slot $slot")
            val r = UnknownRead.readLink(s.link, true)
            val b = r.backup as? UnknownRead.FiioBackup ?: continue
            if (bankComplete(r) && sameBank(b, bank)) return slot
        }
        return null
    }

    /**
     * The whole test. [read] is the read the sheet shows (only its family and slot decide whether a test is offered; the backup is a FRESH complete read made here). Never throws for a device error: the result says
     * what happened, and [Outcome.backupKept] that a restore is still owed. [productName] is the USB product name (the FiiO table), [pid] the product id.
     */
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
                        reason = baselineRefusal(requireNotNull(read.backup), s.link)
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
                    if (!s.selectSlot(user1)) throw IOException("the DAC did not switch to USER slot $user1")
                    work = UnknownRead.readLink(s.link, true)
                    if ((work.backup as? UnknownRead.FiioBackup)?.slot != user1) throw IOException("slot-drift: the slot query right after the select of USER slot $user1 did not say $user1")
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
                    if (!s.selectSlot(user1)) throw IOException("the DAC did not switch to USER slot $user1")
                    work = UnknownRead.readLink(s.link)
                }
                }
                val why = decide(work, plan, pid, s.snowsky)
                if (why != null) { reason = why; break }
                val backup = requireNotNull(work.backup)
                reason = baselineRefusal(backup, s.link)
                if (reason != null) break
                s.backup = backup
                s.ctx = ctxOf(plan, slotOf(backup) ?: 0, s.ctx.selectable)
                plan.writeContext = s.ctx
                s.persist()
                onStep(Step.BACKUP_SAVED)
                // the write
                s.verifyLiveSlot()
                val writes = testWrites(s.link, backup)
                s.testFrame = writes.first().bytes
                s.wrote = true
                s.send(writes)
                val expected = expectedTest(backup, s.testFrame)
                s.readbackMatch = matches(readBand0(s.link, plan.family, plan.vid), expected, plan.family == UnknownProbe.Family.FIIO)
                onStep(Step.TEST_SENT)
            } while (false)
        } catch (e: Exception) {
            error = (e.message ?: e.javaClass.simpleName).take(160)
        } finally {
            // the restore runs whatever went wrong
            try {
                if (s.wrote && !s.restoreDone) s.restoreNow()
            } catch (e: Exception) { if (error == null) error = (e.message ?: e.javaClass.simpleName).take(160) }
            try {
                if (s.slotMoved && s.originalSlot != null && (s.restoreDone || !s.wrote)) {
                    val orig = s.originalSlot!!
                    s.slotBack = s.selectSlot(orig)
                    if (!s.slotBack) throw IOException("the DAC did not switch back to slot $orig")
                } else if (s.slotMoved) s.slotBack = false
            } catch (e: Exception) { s.slotBack = false; if (error == null) error = (e.message ?: e.javaClass.simpleName).take(160) }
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
        }
    }

    /**
     * The restore owed from an earlier session
 (the sheet was closed in the middle, the port went away, the reply was lost): called first whenever the same DAC (VID, PID, USB name) is attached again. Puts band 0 of the
     * saved backup back (FiiO: on the saved slot, then back to the slot the DAC was on) and deletes the backup only when both are confirmed. True = nothing is owed any more.
     */
    fun restorePending(plan: UnknownProbe.Plan, port: ProbePort, store: BackupStore, productName: String?, pid: Int, onStep: (Step) -> Unit = {}): Boolean {
        val key = keyOf(plan.vid, pid, productName)
        val state = backupState(store, key)
        if (state == BackupState.Missing) return true
        if (state !is BackupState.Valid) return false
        val saved = state.saved
        if (plan.writeRefusal != null || saved.family != plan.family || saved.vid != plan.vid ||
            saved.pid != pid || saved.name != productName.orEmpty() || (plan.pid != null && plan.pid != pid)) return false
        // A build without the S-Link map must not treat its saved text registers as the original pair.
        if (saved.backup is UnknownRead.KtBackup && ktLayoutRefused(plan, pid)) return false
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
            s.ctx = ctxOf(plan, b?.let { slotOf(it) } ?: 0, selectable)
            plan.writeContext = s.ctx
            var restored = true
            if (b != null) {
                // FiiO: the band to put back is on the saved slot; the DAC may have been left on another one
                if (b is UnknownRead.FiioBackup && (b.bands.first().qHundredths == 0 || !UnknownWriteTable.fiioSlotWritable(b.slot) ||
                    (row != null && b.slot !in row.userSlots))) return false
                if (s.snowsky) {
                    // the slot query cannot say where the DAC is (it is stale after a band read): the saved band is on the backup's USER slot, so that slot is selected and checked straight after the select
                    s.slotMoved = true
                    if (!s.selectSlot(requireNotNull(slotOf(b)))) throw IOException("the DAC did not switch to slot ${slotOf(b)}")
                } else if (b is UnknownRead.FiioBackup) {
                    val cur = s.currentSlot()
                    if (cur != b.slot && (b.slot !in selectable || !s.selectSlot(b.slot))) return false
                }
                // Only a band on the saved slot can establish that someone else changed it.
                val cur = readBand0(s.link, plan.family, plan.vid) ?: return false
                if (cur is WpBand0 && UnknownRead.u(cur.raw[35]) != slotOf(b)) return false
                if (ours(cur, b, s.link)) restored = s.restoreNow()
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
