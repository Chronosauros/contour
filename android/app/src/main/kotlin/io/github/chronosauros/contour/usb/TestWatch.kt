package io.github.chronosauros.contour.usb

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.chronosauros.contour.ContourApplication
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.DacImport
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.native.EqRead
import io.github.chronosauros.contour.core.native.ReplugResult
import io.github.chronosauros.contour.core.native.ReplugWatch
import io.github.chronosauros.contour.core.native.TestSteps
import io.github.chronosauros.contour.core.native.TesterAnswers
import io.github.chronosauros.contour.core.native.ToneCheck
import io.github.chronosauros.contour.core.native.UnderTestReport
import io.github.chronosauros.contour.core.native.WatchNote
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.model.DacRead
import io.github.chronosauros.contour.session.AttachedEndpoint
import io.github.chronosauros.contour.session.DeviceResolver
import io.github.chronosauros.contour.session.UsbResolution
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import io.github.chronosauros.contour.device.FamilyId
import io.github.chronosauros.contour.device.LogEntry
import io.github.chronosauros.contour.device.WireReplayFormat
import io.github.chronosauros.contour.session.TesterReport
import io.github.chronosauros.contour.core.native.UnknownReport
import org.json.JSONArray
import org.json.JSONObject

/**
 * What a DAC under test (an added one, marked TEST, or a known one a tester switch has opened) still owes the owner of Contour: the report, and the answer to "does the EQ stay after unplugging?". Every VERIFIED send
 * stores the EQ the DAC read back ([ReplugWatch]: the last one before the unplug counts) and opens the sheet that asks for the unplug ([guide]); the next time the DAC is plugged in (after an unplug the app saw, [onDetached],
 * [onConnectRead]) what the connect read holds is compared with it, the sheet shows the result (when it is still open, or the app is on top) and the Library gets a card, EQ STAYED AFTER UNPLUGGING or EQ LOST AFTER UNPLUGGING, whose REPORT
 * ([report]) opens the report page (contoureq.app/add/) with that result in the link (`verify.replugTested`, `persistedAfterReplug`). The sheet's REPORT is the card's.
 * The card goes away only with its X or with a REPORT that opened the page (a tap beside them or a swipe leaves it), and never comes back (once, in 1.9.6-test3, the cards closed by the broken REPORT of earlier versions open again). What TestWatch knows of a DAC (did the first send save, why not, was an unplug seen, is the card shown or closed) is one line, [noteOf],
 * in the report that opens from the device page, the card, the sheet and ADD TO CONTOUR, and [log] writes the steps in every channel (the Logcat tag of [UsbLog] and its buffer): vid:pid, the USB name and yes/no only, never an EQ, a path, a serial number or another device.
 * An added DAC gets its record at ADD TO CONTOUR ([onAdded], the report as it was sent there); a known one at its first connect read ([onSeen], the report of its USB identity). The sheet lives in the process only: after a process death the
 * records stay in the app's private files (`files/test-watch.json`) and the card follows the replug as it did before the sheet existed.
 */
object TestWatch {
    private const val FILE = "test-watch.json"

    /** [Record.sendState]: the first send was verified and kept; it ended without a verified read-back; `importExact` refused the read-back, followed by its reason. */
    private const val SAVED = "saved"
    private const val UNVERIFIED = "unverified"
    private const val REJECTED = "rejected:"

    /** Written with every record from 1.9.6-test3 on: a card closed with this mark was closed by its X or by a REPORT that opened the page. */
    private const val REPORT_FIXED = "reportFixed"

    /**
     * One DAC under test: its identity, the report kept for it, the replug test ([w]), whether the card is still open, and [known] = a known DAC under test (its record is dropped when a tester switch goes off), not an added one.
     * [answers] = what the tester typed or tapped for the report (model, maker app, tone; owner 09.12.2026): every report of this DAC carries them, and the screens that ask for them show them again. [reported] = a REPORT opened the
     * page after the verdict (the last step of the TEST DAC page; `dismiss` is called by the X as well, so it cannot tell). Files written before 1.9.6-test8 have neither.
     */
    class Record(val vid: Int, val pid: Int, val name: String, var payload: String, val w: ReplugWatch = ReplugWatch(), var cardOpen: Boolean = false, var sendState: String? = null, val known: Boolean = false,
                 var answers: TesterAnswers = TesterAnswers(), var reported: Boolean = false)

    /** What the TEST DAC page of an added DAC shows of its record, as state: the page recomposes when it changes ([pages]). */
    data class Page(val hasReport: Boolean, val sent: Boolean, val verdict: Boolean, val reported: Boolean) {
        val steps: TestSteps get() = TestSteps.of(sent, verdict, reported)
    }

    /** The identity a DAC is kept under: the USB ids and the USB product name. */
    data class Id(val vid: Int, val pid: Int, val name: String)

    /** A card of the Library: [kept] = the EQ was still there after the unplug. */
    data class Card(val vid: Int, val pid: Int, val name: String, val kept: Boolean)

    private val records = ArrayList<Record>()
    private val answerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var answerSave: Job? = null
    private var pendingAnswers: Context? = null
    var cards: List<Card> by mutableStateOf(emptyList())
        private set

    /** The TEST DAC page's view of every record, by identity. */
    var pages: Map<Id, Page> by mutableStateOf(emptyMap())
        private set

    /**
     * The sheet of the replug test: [kept] null = waiting for the unplug (UNPLUG THE DAC AND PLUG IT BACK IN, STOP WAITING), true / false = the verdict (EQ STAYED / LOST AFTER UNPLUGGING, REPORT). Null = no sheet.
     * Opened by a verified send ([onVerifiedSend]); the verdict turns an open one into the result, and opens it when the app is [appOnTop].
     */
    data class Guide(val vid: Int, val pid: Int, val name: String, val kept: Boolean?)
    var guide: Guide? by mutableStateOf(null)
        private set

    /** The app is on screen (set by the activity): a verdict opens the result sheet only then, or when the waiting sheet is still open. */
    @Volatile var appOnTop = false
        set(value) {
            field = value
            if (!value) flushAnswers()
        }

    /** Started: the file was read, so a known DAC under test may be kept. Not in the cn edition (no reporting, [init] is not called there). */
    @Volatile private var ready = false

    private var memoryOnly = false

    /** A review session owns its reports until the physical store is loaded again. */
    @Synchronized
    internal fun useMemory() {
        pendingAnswers?.let { save(it) }
        answerSave?.cancel()
        pendingAnswers = null
        memoryOnly = true
        ready = false
        records.clear()
        guide = null
        publish()
    }

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    @Synchronized
    fun init(context: Context) {
        if (memoryOnly) {
            answerSave?.cancel()
            pendingAnswers = null
            guide = null
            memoryOnly = false
        }
        // An Activity recreation must not reload the older file over answers still being saved.
        if (ready && pendingAnswers != null) return
        ready = true
        records.clear()
        var reopened = 0
        runCatching {
            val f = file(context).takeIf { it.isFile } ?: return@runCatching
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                // a verdict card closed before REPORT worked ([REPORT_FIXED] missing: written up to 1.9.6-test2, where REPORT closed it with nothing sent) opens once more, so its result can still be reported
                val reopen = o.has("kept") && !o.optBoolean("cardOpen") && !o.optBoolean(REPORT_FIXED)
                if (reopen) reopened++
                records += Record(o.getInt("vid"), o.getInt("pid"), o.getString("name"), o.getString("payload"),
                    ReplugWatch(o.optString("sent").takeIf { it.isNotEmpty() }, o.optString("sentKey").takeIf { it.isNotEmpty() }, if (o.has("kept")) o.getBoolean("kept") else null,
                        o.optString("after").takeIf { it.isNotEmpty() }, o.optString("afterNote").takeIf { it.isNotEmpty() }),
                    o.optBoolean("cardOpen") || reopen, o.optString("sendState").takeIf { it.isNotEmpty() }, o.optBoolean("known"),
                    o.optJSONObject("answers")?.let { a -> TesterAnswers(a.optString("model").takeIf { it.isNotEmpty() }, a.optString("makerApp").takeIf { it.isNotEmpty() }, a.optString("tone").takeIf { it.isNotEmpty() }) } ?: TesterAnswers(),
                    o.optBoolean("reported"))
            }
        }
        // every channel: the number only (the names of the added DACs are the list of the person's devices); the review build lists them
        log("watch: ${records.size} record(s) loaded" + if (reopened > 0) ", $reopened closed card(s) open again for REPORT" else "")
        if (reopened > 0) save(context)
        if (Proven.channel == BuildChannel.PERF) log("watch: " + records.joinToString { "${it.name} sent=${it.w.reference != null} sentKey=${it.w.key != null} kept=${it.w.verdict}" })
        publish()
    }

    /** Every channel writes the steps of the watch (Logcat and the buffer of [UsbLog]); a line carries the vid:pid, the USB name and yes/no only. */
    private fun log(text: String) = UsbLog.line(text)

    private fun id(vid: Int, pid: Int) = "%04X:%04X".format(vid, pid)

    private fun label(r: Record) = "watch ${id(r.vid, r.pid)} ${r.name}"

    private fun sendOf(r: Record): WatchNote.Send = when {
        r.sendState == SAVED -> WatchNote.Send.Saved
        r.sendState == UNVERIFIED -> WatchNote.Send.Unverified
        r.sendState?.startsWith(REJECTED) == true -> WatchNote.Send.Rejected(r.sendState!!.removePrefix(REJECTED))
        r.w.reference != null -> WatchNote.Send.Saved
        else -> WatchNote.Send.None
    }

    private fun cardOf(r: Record) = when {
        r.w.verdict == null -> WatchNote.Card.NONE
        r.cardOpen -> WatchNote.Card.SHOWN
        else -> WatchNote.Card.CLOSED
    }

    /** The TestWatch line of the added DAC [vid]:[pid] [name] for its report ([WatchNote.line]), or null when it has no watch record. */
    @Synchronized
    fun noteOf(vid: Int, pid: Int, name: String?): String? =
        find(vid, pid, name)?.let { WatchNote.line(it.vid, it.pid, sendOf(it), it.w.unplugSeen, cardOf(it)) }

    private fun publish() {
        cards = records.filter { it.cardOpen && it.w.verdict != null }.map { Card(it.vid, it.pid, it.name, it.w.verdict == true) }
        pages = records.associate { Id(it.vid, it.pid, it.name) to Page(it.payload.isNotBlank(), sendOf(it) == WatchNote.Send.Saved, it.w.verdict != null, it.reported) }
    }

    private fun save(context: Context?, entries: List<Record> = records): Boolean = memoryOnly || runCatching {
        val arr = JSONArray()
        entries.forEach { r ->
            arr.put(JSONObject().put("vid", r.vid).put("pid", r.pid).put("name", r.name).put("payload", r.payload).put("sentKey", r.w.key ?: "").put("sent", r.w.reference ?: "")
                .also { o -> r.w.verdict?.let { o.put("kept", it) }; r.w.after?.let { o.put("after", it) }; r.w.afterNote?.let { o.put("afterNote", it) } }.put("cardOpen", r.cardOpen).put("sendState", r.sendState ?: "").put("known", r.known).put(REPORT_FIXED, true)
                .also { o -> r.answers.takeUnless { it.isEmpty }?.let { a -> o.put("answers", JSONObject().also { j -> a.model?.let { j.put("model", it) }; a.makerApp?.let { j.put("makerApp", it) }; a.tone?.let { j.put("tone", it) } }) }; if (r.reported) o.put("reported", true) })
        }
        val f = file(requireNotNull(context))
        val tmp = File(f.parentFile, "$FILE.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(f)
    }.getOrDefault(false).also { if (!it) log("watch: save failed") }

    private fun find(vid: Int, pid: Int, name: String?) = records.firstOrNull { it.vid == vid && it.pid == pid && it.name == name }

    /** Review hook, perf channel only (`--es undertest 3302:43E8`): the supported DAC with these USB ids counts as under test until the process ends. */
    @Volatile private var reviewIds: Pair<Int, Int>? = null

    /** Arms the review hook for the DAC [vid]:[pid]; false (and nothing armed) outside the perf channel. */
    fun armReview(vid: Int, pid: Int): Boolean {
        if (Proven.channel != BuildChannel.PERF) return false
        reviewIds = vid to pid
        log("watch review hook: ${id(vid, pid)} counts as under test until the process ends")
        return true
    }

    internal fun reviewArmed(endpoint: AttachedEndpoint): Boolean =
        Proven.channel == BuildChannel.PERF && reviewIds == (endpoint.vid to endpoint.pid)

    @Synchronized
    fun awaitsReplug(who: Id): Boolean {
        val r = find(who.vid, who.pid, who.name) ?: return false
        return r.w.unplugSeen && r.w.verdict == null && (appOnTop ||
            guide?.let { it.vid == r.vid && it.pid == r.pid && it.name == r.name } == true)
    }

    @Synchronized
    internal fun pendingReference(who: Id): Profile? {
        val w = find(who.vid, who.pid, who.name)?.w ?: return null
        if (!w.unplugSeen || w.verdict != null) return null
        return runCatching { Json.decodeFromString(Profile.serializer(), requireNotNull(w.reference)) }.getOrNull()
    }

    /** ADD TO CONTOUR: keeps the report that was sent, for the card that may follow. */
    @Synchronized
    fun onAdded(context: Context?, a: AddedDac, payload: String) {
        if (storeReport(context, a, payload) { true }) return
        // Keep any previous watch. A newly added DAC still needs an in-memory watch for its first send.
        if (find(a.vid, a.pid, a.name) == null) {
            records += Record(a.vid, a.pid, a.name, payload)
            publish()
        }
    }

    /** Persist the report first. An interruption between files can leave only an orphan watch, pruned at startup. */
    @Synchronized
    fun addWithReport(context: Context, a: AddedDac, payload: String): Boolean =
        storeReport(context, a, payload) { AddedStore.tryAdd(context, a) }

    private fun storeReport(context: Context?, a: AddedDac, payload: String, commit: () -> Boolean): Boolean {
        val next = records.filterNot { it.vid == a.vid && it.pid == a.pid && it.name == a.name } + Record(a.vid, a.pid, a.name, payload)
        if (payload.isBlank() || !save(context, next)) return false
        if (!commit()) {
            save(context) // put the previous records back
            return false
        }
        records.clear()
        records.addAll(next)
        log("watch ${id(a.vid, a.pid)} ${a.name}: added, nothing sent yet")
        publish()
        return true
    }

    /**
     * The first connect read of a KNOWN DAC under test (from the session catalogue): it gets its record, with the report [payload] makes of its USB identity (what REPORT THIS DAC would send for it). A record that exists is left as it is;
     * nothing is kept before [init] (the cn edition has no reporting) or when no report could be made.
     */
    @Synchronized
    fun onSeen(context: Context, who: Id, payload: () -> String?) {
        if (!ready || find(who.vid, who.pid, who.name) != null) return
        val report = payload()?.takeIf { it.isNotBlank() } ?: return
        records += Record(who.vid, who.pid, who.name, report, known = true)
        log("watch ${id(who.vid, who.pid)} ${who.name}: seen under test, nothing sent yet")
        save(context)
        publish()
    }

    /** Start: what is no longer an added DAC (a Contour record now supports it, or the review hook went off) or a known one under test (its tester switch is off) has no watch record and no card. */
    @Synchronized
    fun prune(context: Context, keep: List<AddedDac>) {
        if (!AddedStore.canPrune) return
        val host = (context.applicationContext as ContourApplication).container
        val resolver = DeviceResolver(host.catalog)
        fun watched(r: Record): Boolean {
            if (Proven.channel == BuildChannel.PERF && reviewIds == (r.vid to r.pid)) return true
            val hit = resolver.resolveUsb(r.vid, r.pid, r.name, host.channel)
            if (hit !is UsbResolution.Matched) return hit is UsbResolution.Ambiguous
            val device = host.catalog.bind(hit.entry.id, host.channel)
            return device.requiresTesterWatch ||
                (host.channel != ReleaseChannel.RELEASE && device.record.tested.hardwareProofs.isEmpty())
        }
        val gone = records.removeAll { r ->
            if (r.known) !watched(r)
            else keep.none { it.vid == r.vid && it.pid == r.pid && it.name == r.name }
        }
        if (gone) save(context)
        if (guide?.let { g -> find(g.vid, g.pid, g.name) } == null) guide = null
        publish()
    }

    /** The answers a report of [r] carries: the tone only while the tone check is what the DAC was tested with (a tone answered for an earlier test says nothing about this one). */
    private fun answersFor(r: Record): TesterAnswers =
        if (r.w.verdict == true && ToneCheck.isToneReference(r.w.reference)) r.answers else r.answers.copy(tone = null)

    /** The report kept for [a] (the one sent at ADD TO CONTOUR), or null. */
    @Synchronized
    fun payloadOf(a: AddedDac): String? = find(a.vid, a.pid, a.name)?.payload

    /** REMOVE FROM CONTOUR: forgets everything kept for [a]. */
    @Synchronized
    fun forget(context: Context?, a: AddedDac) {
        records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        if (guide?.let { it.vid == a.vid && it.pid == a.pid && it.name == a.name } == true) guide = null
        save(context)
        publish()
    }

    /**
     * A VERIFIED send on a DAC under test ([who]): the EQ it read back is what the next plug-in is compared with, replacing the one of an earlier send until the unplug is seen ([ReplugWatch.onVerifiedSend]); then the sheet asks for the unplug.
     * [deviceKey]: the USB key of this connection.
     */
    @Synchronized
    fun onVerifiedSend(context: Context?, who: Id, deviceKey: String, back: DacRead, frames: List<LogEntry> = emptyList(), unitKey: String? = null) {
        val r = find(who.vid, who.pid, who.name) ?: return
        // a verdict with its reads stays as it is (its card until REPORT or X; a tester using the DAC is not asked to unplug at every send). A verdict of a record written up to 1.9.6-test4 kept no read after the unplug: the next send
        // starts the test again, so its REPORT can carry the full result - and only once that send's read-back is taken, so a send that cannot be compared never wipes the result there is
        val restart = r.w.verdict != null
        if (restart && (r.w.after != null || r.w.afterNote != null)) return
        val imported = back.importExact()
        val eq = (imported as? DacImport.Ready)?.eq
        if (eq == null && restart) {
            log("${label(r)}: send verified, read-back not usable, the earlier result stays")
            return
        }
        if (restart) { r.cardOpen = false; r.reported = false; log("${label(r)}: send after a verdict kept without its reads, the test starts again") }
        if (eq == null) {
            // verified, but the read-back cannot be taken as the EQ to compare with: nothing is kept (an older reference no longer says what the DAC holds), no card will follow, and the report says why
            r.w.onUnusableSend()
            r.sendState = REJECTED + WatchNote.reason((imported as? DacImport.Rejected)?.issues?.firstOrNull().orEmpty())
            log("${label(r)}: send verified, read-back not usable (${r.sendState})")
            save(context)
            publish()
            return
        }
        val stored = runCatching { Json.parseToJsonElement(r.payload) as JsonObject }.getOrNull()
        if (stored != null) {
            val replay = if (frames.isEmpty()) stored - "replay" else stored + ("replay" to WireReplayFormat.encode(frames))
            r.payload = JsonObject(replay).stamp("send", unitKey, back).toString()
        }
        r.sendState = SAVED
        r.w.onVerifiedSend(Json.encodeToString(Profile.serializer(), Profile("sent", "sent", bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)), deviceKey)
        log("${label(r)}: send saved as the reference, unplug not seen yet")
        guide = Guide(r.vid, r.pid, r.name, null)
        save(context)
        publish()
    }

    /** A later failed send invalidates the pending comparison. A completed verdict keeps its evidence. */
    @Synchronized
    fun onSendUnverified(context: Context?, who: Id, unitKey: String? = null) {
        val r = find(who.vid, who.pid, who.name) ?: return
        if (r.w.verdict != null) return
        // Another unit came back, so the watch ended without a comparison. The report must not look like a DAC without a number.
        runCatching {
            val report = Json.parseToJsonElement(r.payload) as JsonObject
            val trial = report["trial"] as? JsonObject
            if (trial != null && unitCheck(trial, unitKey, cold = true) == "changed")
                r.payload = JsonObject(report + ("trial" to JsonObject(trial + ("unitCheck" to JsonPrimitive("changed"))))).toString()
        }
        r.w.onUnusableSend()
        if (guide == Guide(r.vid, r.pid, r.name, null)) guide = null
        r.sendState = UNVERIFIED
        log("${label(r)}: send not verified, nothing kept")
        save(context)
        publish()
    }

    /**
     * The DAC [vid]:[pid] [name] left the bus. The USB path cannot tell a replug: a phone that tears its host port down gives the DAC the same one again (Pixel 9 Pro with an Echo-A, 02.12.2026:
     * /dev/bus/usb/001/002 before and after), so the unplug itself is what is remembered. The hub excludes the firmware reboot during SAVE.
     */
    @Synchronized
    fun onDetached(context: Context?, vid: Int, pid: Int, name: String?) {
        val r = find(vid, pid, name) ?: return
        if (!r.w.onDetached(false)) return
        log("${label(r)}: unplug seen")
        save(context)
    }

    /**
     * The read of a connection: after a verified send and an unplug that the app saw ([onDetached]), the EQ the DAC holds is compared with the last one that was sent. The sheet shows the result when it is still open or the app is on top
     * ([appOnTop]); the Library gets the card either way.
     */
    @Synchronized
    fun onConnectRead(context: Context?, who: Id, s: DacRead, confirmed: Boolean, unitKey: String? = null) {
        val r = find(who.vid, who.pid, who.name) ?: return
        if (r.w.reference == null) return
        // (a process that died and was started again with the DAC still plugged in saw no unplug: the key is still set, and nothing is claimed)
        log("${label(r)}: connect read, send saved, unplug seen=${r.w.unplugSeen}, verdict=${r.w.verdict}")
        // what the DAC holds now is kept with the verdict (the report sends it; up to 1.9.6-test4 it was compared and dropped, and the report sent the read of ADD TO CONTOUR in its place, GitHub #49 #23)
        val kept = r.w.onConnectRead(
            matches = { confirmed },
            read = {
                when (val imported = runCatching { s.importExact() }.getOrElse { DacImport.Rejected(listOf(it.message ?: "read failed")) }) {
                    is DacImport.Ready -> Json.encodeToString(EqRead.serializer(), EqRead(imported.eq.preampDb, imported.eq.bands, s.slot?.takeIf { it in 0..255 })) to null
                    is DacImport.Rejected -> null to "not an EQ Contour can open (" + WatchNote.reason(imported.issues.firstOrNull().orEmpty()) + ")"
                }
            },
        ) ?: return
        log("${label(r)}: compared after an unplug: kept=$kept, read kept=${r.w.after != null}")
        if (confirmed && kept) runCatching {
            r.payload = (Json.parseToJsonElement(r.payload) as JsonObject).stamp("cold", unitKey, s).toString()
        }
        r.cardOpen = true
        if (guide?.let { it.vid == r.vid && it.pid == r.pid && it.name == r.name } == true || appOnTop) guide = Guide(r.vid, r.pid, r.name, kept)
        save(context)
        publish()
    }

    private fun JsonObject.stamp(stage: String, key: String?, read: DacRead): JsonObject {
        val trial = this["trial"] as? JsonObject ?: return this
        val nonce = (trial["attempt"] as? JsonPrimitive)?.content ?: return this
        val copy = trial.toMutableMap()
        if (stage == "send") listOf("sendUnit", "coldUnit", "coldBuild", "slot", "sendFw", "coldFw").forEach { copy.remove(it) }
        copy[stage + "Build"] = JsonPrimitive(io.github.chronosauros.contour.BuildConfig.VERSION_CODE)
        DeviceReport.tag(nonce, key)?.let { copy[stage + "Unit"] = JsonPrimitive(it) }
        // KT has no slot to read (slot 0 comes from its template), and an inferred slot is not a reading either.
        if (stage == "send" && read.target.record.family != FamilyId.KTMICRO && !read.raw.slotInferred)
            read.slot?.let { copy["slot"] = JsonPrimitive(it) }
        read.raw.settingNotes["firmware"]?.takeIf { Regex("[0-9]+[.][0-9]+").matches(it) }?.let {
            copy[stage + "Fw"] = JsonPrimitive(it)
        }
        val check = unitCheck(copy, key, stage == "cold")
        if (check == null) copy.remove("unitCheck") else copy["unitCheck"] = JsonPrimitive(check)
        return JsonObject(this + ("trial" to JsonObject(copy)))
    }

    /**
     * Whether one unit went through the trial, by its USB serial number ([key] as `AndroidUsbHost.unitKey` gives it). "same": one number at TEST EQ, send and replug. "none": the DAC had no number
     * each time it was asked. "changed": the number differed, appeared or went away. Null: not known, because the trial is not finished or a number could not be read. Never the number itself.
     */
    private fun unitCheck(trial: Map<String, JsonElement>, key: String?, cold: Boolean): String? {
        fun text(name: String) = (trial[name] as? JsonPrimitive)?.content
        val tested = text("unit")
        val sent = text("sendUnit")
        val tag = DeviceReport.tag(text("attempt") ?: return null, key)
        val known = tested ?: sent.takeIf { cold }
        return when {
            // a new send can repeat the check against TEST EQ only when that had a number
            text("unitCheck") == "changed" && (cold || tested == null) -> "changed"
            key == null -> null
            known != null -> if (tag != known) "changed" else "same".takeIf { cold && sent == tested }
            text("unitCheck") == "none" -> if (tag == null) "none" else "changed"
            else -> null
        }
    }

    /** The sheet was closed (STOP WAITING, a swipe, or REPORT): the card of a verdict stays in the Library until its own X or REPORT. */
    @Synchronized
    fun closeGuide() { guide = null; flushAnswers() }

    /** The card was closed (its X, or REPORT): it is gone for good. */
    @Synchronized
    fun dismiss(context: Context, c: Card) {
        find(c.vid, c.pid, c.name)?.let { it.cardOpen = false; log("${label(it)}: card closed") }
        save(context)
        publish()
    }

    /** Build the report from the saved evidence and today's answers before choosing transport. */
    @Synchronized
    fun deliveryFor(base: String, vid: Int, pid: Int, name: String,
                    env: UnknownReport.Env = DeviceReport.coreEnvNow()): TesterReport.Delivery? {
        val r = find(vid, pid, name) ?: return null
        val report = UnderTestReport.build(r.payload, env, ReplugResult.of(r.w), noteOf(vid, pid, name), answersFor(r))
            ?: return null
        return runCatching { TesterReport.deliver(base, report, fragment = UnknownReport::fragment) }.getOrNull()
    }

    fun open(context: Context, base: String, vid: Int, pid: Int, name: String): ReportLink.Opened {
        val delivery = deliveryFor(base, vid, pid, name)
        if (delivery == null) {
            log("watch ${id(vid, pid)} $name: REPORT, no report kept, nothing opened")
            return ReportLink.Opened.NONE
        }
        if (Proven.channel == BuildChannel.PERF && delivery is TesterReport.Delivery.Url)
            UsbLog.line("report link: " + delivery.url)
        val opened = ReportLink.open(context, delivery)
        when (opened) {
            // a page that opened after the verdict is the last step of the TEST DAC page (whichever REPORT or SEND REPORT opened it)
            ReportLink.Opened.FILE -> Unit // A chooser is not confirmation of a completed upload.
            ReportLink.Opened.PAGE -> markReported(context, vid, pid, name)
            ReportLink.Opened.SHARED -> log("watch ${id(vid, pid)} $name: REPORT, the page did not open, the link went to the share menu")
            ReportLink.Opened.NONE -> log("watch ${id(vid, pid)} $name: REPORT, neither the page nor the share menu opened")
        }
        return opened
    }

    @Synchronized
    private fun markReported(context: Context, vid: Int, pid: Int, name: String) {
        val r = find(vid, pid, name) ?: return
        if (r.w.verdict == null || r.reported) return
        r.reported = true
        log("${label(r)}: the report page opened after the verdict")
        save(context)
        publish()
    }

    /** What the tester gave for the report of [vid]:[pid] [name] (empty when nothing, or no record). */
    @Synchronized
    fun answersOf(vid: Int, pid: Int, name: String): TesterAnswers = find(vid, pid, name)?.answers ?: TesterAnswers()

    /**
     * Keeps [answers] for the DAC [vid]:[pid] [name] as the tester types and taps: every later report of it carries them ([linkFor]). Texts are kept as typed (80 characters at most; the link cleans them, [TesterAnswers.cleaned]); the log
     * says which answers are there, never their text.
     */
    @Synchronized
    fun setAnswers(context: Context, vid: Int, pid: Int, name: String, answers: TesterAnswers) {
        val r = find(vid, pid, name) ?: return
        val a = answers.copy(model = answers.model?.let { TesterAnswers.truncateAnswer(it) }, makerApp = answers.makerApp?.let { TesterAnswers.truncateAnswer(it) })
        if (r.answers == a) return
        r.answers = a
        log("${label(r)}: answers: model=${if (a.model.isNullOrEmpty()) "no" else "yes"} makerApp=${if (a.makerApp.isNullOrEmpty()) "no" else "yes"} tone=${a.tone ?: "no"}")
        scheduleAnswers(context.applicationContext, 300L)
    }

    @Synchronized
    fun flushAnswers() {
        pendingAnswers?.let { scheduleAnswers(it, 0L) }
    }

    private fun scheduleAnswers(app: Context, waitMs: Long) {
        pendingAnswers = app
        answerSave?.cancel()
        answerSave = answerScope.launch {
            delay(waitMs)
            // Use the same lock as sends and deletions. A delayed save always serializes the latest records.
            synchronized(TestWatch) {
                if (isActive && save(app)) pendingAnswers = null
            }
        }
    }

    /** The tone check is asked for [vid]:[pid] [name]: its verdict is "kept" and the profile that was sent is the tone-check band ([ToneCheck.isToneReference] on the read-back). */
    @Synchronized
    fun toneCheckAsked(vid: Int, pid: Int, name: String): Boolean = find(vid, pid, name)?.let { it.w.verdict == true && ToneCheck.isToneReference(it.w.reference) } == true

    /** Review hook only (`--es testsheet kept-tone`): the tone section is shown although no USB output is there, and the tones play to the default output. */
    @Volatile private var reviewToneGuide: Guide? = null
    val reviewTone: Boolean get() = reviewToneGuide != null && guide === reviewToneGuide

    /** REPORT, of the card and of the sheet alike: [open]s the report page for [c]; only when the page opened are the card and the sheet closed (a link in the share menu keeps both: nothing says it was sent). */
    fun report(context: Context, base: String, c: Card): ReportLink.Opened {
        val opened = open(context, base, c.vid, c.pid, c.name)
        if (opened != ReportLink.Opened.PAGE) return opened
        dismiss(context, c)
        closeGuide()
        return opened
    }

    /**
     * The Library card's REPORT (owner 09.12.2026): the card opens the sheet of its verdict, so the questions are asked on this path too; the sheet's REPORT is [report]. False when the record has no verdict (nothing opened).
     */
    @Synchronized
    fun showGuide(c: Card): Boolean {
        val r = find(c.vid, c.pid, c.name) ?: return false
        val kept = r.w.verdict ?: return false
        guide = Guide(r.vid, r.pid, r.name, kept)
        return true
    }

    private tailrec fun Context.activity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activity()
        else -> null
    }

    /** Review hook only (`--es testcard kept|lost`): a card for the DAC [name], with [payload] as its report. */
    @Synchronized
    fun simulateCard(context: Context, a: AddedDac, payload: String, kept: Boolean, reference: String = "{}") {
        records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        records += Record(a.vid, a.pid, a.name, payload, ReplugWatch(reference, "simulated", kept), cardOpen = true)
        save(context)
        publish()
    }

    /**
     * Review hook only (`--es testsheet unplug|kept|lost|kept-tone`): the record of the DAC [a] as after a verified send ([kept] null) or after the verdict, and the sheet open on it. [tone]: the read-back is the tone-check band, so the
     * tone section stands in the sheet (with no USB output too: [reviewTone]).
     */
    @Synchronized
    fun simulateGuide(context: Context, a: AddedDac, payload: String, kept: Boolean?, tone: Boolean = false) {
        if (kept != null) simulateCard(context, a, payload, kept, if (tone) ToneCheck.referenceText() else "{}")
        else {
            records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
            records += Record(a.vid, a.pid, a.name, payload, ReplugWatch("{}", "simulated", null), sendState = SAVED)
            save(context)
            publish()
        }
        guide = Guide(a.vid, a.pid, a.name, kept)
        reviewToneGuide = guide.takeIf { Proven.channel == BuildChannel.PERF && tone }
    }
}
