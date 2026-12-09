package io.github.chronosauros.contour.usb

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.native.EqRead
import io.github.chronosauros.contour.core.native.ReplugResult
import io.github.chronosauros.contour.core.native.ReplugWatch
import io.github.chronosauros.contour.core.native.UnderTestReport
import io.github.chronosauros.contour.core.native.WatchNote
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.DacImport
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What a DAC under test ([DeviceTarget.underTest]: an added one, marked TEST, or a known one a tester switch has opened) still owes the owner of Contour: the report, and the answer to "does the EQ stay after unplugging?". Every VERIFIED send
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

    /** One DAC under test: its identity, the report kept for it, the replug test ([w]), whether the card is still open, and [known] = a known DAC under test (its record is dropped when a tester switch goes off), not an added one. */
    class Record(val vid: Int, val pid: Int, val name: String, val payload: String, val w: ReplugWatch = ReplugWatch(), var cardOpen: Boolean = false, var sendState: String? = null, val known: Boolean = false)

    /** The identity a DAC is kept under: the USB ids and the USB product name. */
    data class Id(val vid: Int, val pid: Int, val name: String)

    /** A card of the Library: [kept] = the EQ was still there after the unplug. */
    data class Card(val vid: Int, val pid: Int, val name: String, val kept: Boolean)

    private val records = ArrayList<Record>()
    var cards: List<Card> by mutableStateOf(emptyList())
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

    /** A send runs on the DAC (set by the controller): a detach in it is the DAC's own SAVE and restart (KT Micro, Moondrop cables), never the owner's unplug. */
    @Volatile var sending = false

    /** Started: the file was read, so a known DAC under test may be kept. Not in the cn edition (no reporting, [init] is not called there). */
    @Volatile private var ready = false

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    @Synchronized
    fun init(context: Context) {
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
                    o.optBoolean("cardOpen") || reopen, o.optString("sendState").takeIf { it.isNotEmpty() }, o.optBoolean("known"))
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

    private fun publish() { cards = records.filter { it.cardOpen && it.w.verdict != null }.map { Card(it.vid, it.pid, it.name, it.w.verdict == true) } }

    private fun save(context: Context) {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(JSONObject().put("vid", r.vid).put("pid", r.pid).put("name", r.name).put("payload", r.payload).put("sentKey", r.w.key ?: "").put("sent", r.w.reference ?: "")
                .also { o -> r.w.verdict?.let { o.put("kept", it) }; r.w.after?.let { o.put("after", it) }; r.w.afterNote?.let { o.put("afterNote", it) } }.put("cardOpen", r.cardOpen).put("sendState", r.sendState ?: "").put("known", r.known).put(REPORT_FIXED, true))
        }
        val f = file(context)
        runCatching {
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(f)
        }
    }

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

    private fun reviewArmed(usb: UsbDevice?): Boolean = Proven.channel == BuildChannel.PERF && usb != null && reviewIds == (usb.vendorId to usb.productId)

    /** The identity [target] is kept under: an added DAC's own; a known one's USB ids and USB product name ([usb]). Null = the DAC is not under test, or a known one has no USB device here (the review hook's simulated unit). */
    fun idOf(target: DeviceTarget, usb: UsbDevice?): Id? {
        if (!target.underTest && !reviewArmed(usb)) return null
        val a = target.added
        if (a != null && target.isTest) return Id(a.vid, a.pid, a.name)
        val name = usb?.productName ?: return null
        return Id(usb.vendorId, usb.productId, name)
    }

    /**
     * The test waits for [who] to come back: a reference is kept, the unplug was seen and no verdict is given, and the sheet is open for it or the app is on top. The controller then asks for the USB permission an
     * added DAC (not in the attach filter) does not get by itself.
     */
    @Synchronized
    fun awaitsReplug(who: Id): Boolean {
        val r = find(who.vid, who.pid, who.name) ?: return false
        return r.w.unplugSeen && r.w.verdict == null && (appOnTop || guide?.let { it.vid == r.vid && it.pid == r.pid && it.name == r.name } == true)
    }

    /** ADD TO CONTOUR: keeps the report that was sent, for the card that may follow. */
    @Synchronized
    fun onAdded(context: Context, a: AddedDac, payload: String) {
        records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        records += Record(a.vid, a.pid, a.name, payload)
        log("watch ${id(a.vid, a.pid)} ${a.name}: added, nothing sent yet")
        save(context)
        publish()
    }

    /**
     * The first connect read of a KNOWN DAC under test ([DeviceTarget.underTest], not [DeviceTarget.isTest]): it gets its record, with the report [payload] makes of its USB identity (what REPORT THIS DAC would send for it). A record that exists is left as it is;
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
        val gone = records.removeAll { r ->
            if (r.known) DeviceTarget.findRecord(r.vid, r.pid, r.name)?.underTest != true && !(Proven.channel == BuildChannel.PERF && reviewIds == (r.vid to r.pid))
            else keep.none { it.vid == r.vid && it.pid == r.pid && it.name == r.name }
        }
        if (gone) save(context)
        if (guide?.let { g -> find(g.vid, g.pid, g.name) } == null) guide = null
        publish()
    }

    /** The report kept for [a] (the one sent at ADD TO CONTOUR), or null. */
    @Synchronized
    fun payloadOf(a: AddedDac): String? = find(a.vid, a.pid, a.name)?.payload

    /** REMOVE FROM CONTOUR: forgets everything kept for [a]. */
    @Synchronized
    fun forget(context: Context, a: AddedDac) {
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
    fun onVerifiedSend(context: Context, who: Id, deviceKey: String, back: DacSnapshot) {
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
        if (restart) { r.cardOpen = false; log("${label(r)}: send after a verdict kept without its reads, the test starts again") }
        if (eq == null) {
            // verified, but the read-back cannot be taken as the EQ to compare with: nothing is kept (an older reference no longer says what the DAC holds), no card will follow, and the report says why
            r.w.onUnusableSend()
            r.sendState = REJECTED + WatchNote.reason((imported as? DacImport.Rejected)?.issues?.firstOrNull().orEmpty())
            log("${label(r)}: send verified, read-back not usable (${r.sendState})")
            save(context)
            publish()
            return
        }
        r.sendState = SAVED
        r.w.onVerifiedSend(Json.encodeToString(Profile.serializer(), Profile("sent", "sent", bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)), deviceKey)
        log("${label(r)}: send saved as the reference, unplug not seen yet")
        guide = Guide(r.vid, r.pid, r.name, null)
        save(context)
        publish()
    }

    /** A send to a DAC under test ended without a verified read-back: nothing is kept to compare with, and the report says so. A send that did save is not undone by a later one. */
    @Synchronized
    fun onSendUnverified(context: Context, who: Id) {
        val r = find(who.vid, who.pid, who.name) ?: return
        if (r.w.reference != null || r.w.verdict != null) return
        r.sendState = UNVERIFIED
        log("${label(r)}: send not verified, nothing kept")
        save(context)
    }

    /**
     * The DAC [vid]:[pid] [name] left the bus. The USB path cannot tell a replug: a phone that tears its host port down gives the DAC the same one again (Pixel 9 Pro with an Echo-A, 02.12.2026:
     * /dev/bus/usb/001/002 before and after), so the unplug itself is what is remembered. A detach while a send runs ([sending]) is the DAC's own SAVE and restart: not an unplug of the owner's.
     */
    @Synchronized
    fun onDetached(context: Context, vid: Int, pid: Int, name: String?) {
        val r = find(vid, pid, name) ?: return
        if (!r.w.onDetached(sending)) return
        log("${label(r)}: unplug seen")
        save(context)
    }

    /**
     * The read of a connection: after a verified send and an unplug that the app saw ([onDetached]), the EQ the DAC holds is compared with the last one that was sent. The sheet shows the result when it is still open or the app is on top
     * ([appOnTop]); the Library gets the card either way.
     */
    @Synchronized
    fun onConnectRead(context: Context, who: Id, s: DacSnapshot) {
        val r = find(who.vid, who.pid, who.name) ?: return
        if (r.w.reference == null) return
        // (a process that died and was started again with the DAC still plugged in saw no unplug: the key is still set, and nothing is claimed)
        log("${label(r)}: connect read, send saved, unplug seen=${r.w.unplugSeen}, verdict=${r.w.verdict}")
        // what the DAC holds now is kept with the verdict (the report sends it; up to 1.9.6-test4 it was compared and dropped, and the report sent the read of ADD TO CONTOUR in its place, GitHub #49 #23)
        val kept = r.w.onConnectRead(
            matches = { sent -> runCatching { s.matches(Json.decodeFromString(Profile.serializer(), sent)) }.getOrDefault(false) },
            read = {
                when (val imported = runCatching { s.importExact() }.getOrElse { DacImport.Rejected(listOf(it.message ?: "read failed")) }) {
                    is DacImport.Ready -> Json.encodeToString(EqRead.serializer(), EqRead(imported.eq.preampDb, imported.eq.bands, s.slot.takeIf { it in 0..255 })) to null
                    is DacImport.Rejected -> null to "not an EQ Contour can open (" + WatchNote.reason(imported.issues.firstOrNull().orEmpty()) + ")"
                }
            },
        ) ?: return
        log("${label(r)}: compared after an unplug: kept=$kept, read kept=${r.w.after != null}")
        r.cardOpen = true
        if (guide?.let { it.vid == r.vid && it.pid == r.pid && it.name == r.name } == true || appOnTop) guide = Guide(r.vid, r.pid, r.name, kept)
        save(context)
        publish()
    }

    /** The sheet was closed (STOP WAITING, a swipe, or REPORT): the card of a verdict stays in the Library until its own X or REPORT. */
    @Synchronized
    fun closeGuide() { guide = null }

    /** The card was closed (its X, or REPORT): it is gone for good. */
    @Synchronized
    fun dismiss(context: Context, c: Card) {
        find(c.vid, c.pid, c.name)?.let { it.cardOpen = false; log("${label(it)}: card closed") }
        save(context)
        publish()
    }

    /**
     * The report page address of the DAC under test [vid]:[pid] [name], built now ([UnderTestReport]): the report kept at ADD TO CONTOUR (or at the first read of a known DAC) for its USB identity, chip check and write test, this app
     * and phone, the result of the replug with the read-back of the send and the read after the unplug (when a verdict was given), and the TestWatch line. Null when no report is kept. One builder for the card, the sheet and the
     * TEST DAC page.
     */
    @Synchronized
    fun linkFor(base: String, vid: Int, pid: Int, name: String): String? {
        val r = find(vid, pid, name) ?: return null
        val payload = r.payload.takeIf { it.isNotBlank() } ?: return null
        return UnderTestReport.link(base, payload, DeviceReport.coreEnvNow(), ReplugResult.of(r.w), noteOf(vid, pid, name))
    }

    /**
     * Opens the report page of [vid]:[pid] [name] ([linkFor]); the browser takes it. True = the page opened; false = no report is kept or no browser took the page, and the step is logged. The review build logs the link. A [context]
     * that is not an Activity starts the page in a new task: up to 1.9.6-test2 both REPORT buttons passed the application context without it, Android refused the start, and the card closed with nothing sent (GitHub #12, #23, #49).
     */
    fun open(context: Context, base: String, vid: Int, pid: Int, name: String): Boolean {
        val url = linkFor(base, vid, pid, name)
        if (url == null) {
            log("watch ${id(vid, pid)} $name: REPORT, no report kept, nothing opened")
            return false
        }
        if (Proven.channel == BuildChannel.PERF) UsbLog.line("report link: $url")
        val page = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { if (context.activity() == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return runCatching { context.startActivity(page) }.onFailure { log("watch ${id(vid, pid)} $name: REPORT, the page did not open (${it.javaClass.simpleName})") }.isSuccess
    }

    /** REPORT, of the card and of the sheet alike: [open]s the report page for [c]; only when it opened are the card and the sheet closed. */
    fun report(context: Context, base: String, c: Card): Boolean {
        if (!open(context, base, c.vid, c.pid, c.name)) return false
        dismiss(context, c)
        closeGuide()
        return true
    }

    private tailrec fun Context.activity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activity()
        else -> null
    }

    /** Review hook only (`--es testcard kept|lost`): a card for the DAC [name], with [payload] as its report. */
    @Synchronized
    fun simulateCard(context: Context, a: AddedDac, payload: String, kept: Boolean) {
        records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        records += Record(a.vid, a.pid, a.name, payload, ReplugWatch("{}", "simulated", kept), cardOpen = true)
        save(context)
        publish()
    }

    /** Review hook only (`--es testsheet unplug|kept|lost`): the record of the DAC [a] as after a verified send ([kept] null) or after the verdict, and the sheet open on it. */
    @Synchronized
    fun simulateGuide(context: Context, a: AddedDac, payload: String, kept: Boolean?) {
        if (kept != null) simulateCard(context, a, payload, kept)
        else {
            records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
            records += Record(a.vid, a.pid, a.name, payload, ReplugWatch("{}", "simulated", null), sendState = SAVED)
            save(context)
            publish()
        }
        guide = Guide(a.vid, a.pid, a.name, kept)
    }
}
