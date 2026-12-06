package io.github.chronosauros.contour.usb

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.native.WatchNote
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.DacImport
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What an added DAC (marked TEST) still owes the owner of Contour: the report as it was sent at ADD TO CONTOUR, and the answer to "does the EQ stay after unplugging?". The first VERIFIED send on the added DAC
 * stores the EQ the DAC read back; the next time the DAC is plugged in (after an unplug the app saw, [onDetached], [onConnectRead]) what the connect read holds is compared with it, and the Library gets a card, EQ STAYED AFTER UNPLUGGING or
 * EQ LOST AFTER UNPLUGGING, whose REPORT opens the same report page with that result in the link (`verify.replugTested`, `persistedAfterReplug`).
 * The card goes away only with its X or with REPORT (a tap beside them or a swipe leaves it), and never comes back. What TestWatch knows of a DAC (did the first send save, why not, was an unplug seen, is the card shown or closed) is one line, [noteOf],
 * in the report that opens from the device page, the card and ADD TO CONTOUR, and [log] writes the steps in every channel (the Logcat tag of [UsbLog] and its buffer): vid:pid, the USB name and yes/no only, never an EQ, a path, a serial number or another device.
 * Kept in the app's private files (`files/test-watch.json`).
 */
object TestWatch {
    private const val FILE = "test-watch.json"

    /** [Record.sendState]: the first send was verified and kept; it ended without a verified read-back; `importExact` refused the read-back, followed by its reason. */
    private const val SAVED = "saved"
    private const val UNVERIFIED = "unverified"
    private const val REJECTED = "rejected:"

    /** One added DAC: its identity, the report sent at ADD, the EQ of its first verified send, the USB key of that connection until the unplug is seen, the verdict, and whether the card is still open. */
    class Record(val vid: Int, val pid: Int, val name: String, val payload: String, var sentKey: String? = null, var sent: String? = null, var kept: Boolean? = null, var cardOpen: Boolean = false, var sendState: String? = null)

    /** A card of the Library: [kept] = the EQ was still there after the unplug. */
    data class Card(val vid: Int, val pid: Int, val name: String, val kept: Boolean)

    private val records = ArrayList<Record>()
    var cards: List<Card> by mutableStateOf(emptyList())
        private set

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    @Synchronized
    fun init(context: Context) {
        records.clear()
        runCatching {
            val f = file(context).takeIf { it.isFile } ?: return@runCatching
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                records += Record(o.getInt("vid"), o.getInt("pid"), o.getString("name"), o.getString("payload"), o.optString("sentKey").takeIf { it.isNotEmpty() }, o.optString("sent").takeIf { it.isNotEmpty() },
                    if (o.has("kept")) o.getBoolean("kept") else null, o.optBoolean("cardOpen"), o.optString("sendState").takeIf { it.isNotEmpty() })
            }
        }
        // every channel: the number only (the names of the added DACs are the list of the person's devices); the review build lists them
        log("watch: ${records.size} record(s) loaded")
        if (Proven.channel == BuildChannel.PERF) log("watch: " + records.joinToString { "${it.name} sent=${it.sent != null} sentKey=${it.sentKey != null} kept=${it.kept}" })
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
        r.sent != null -> WatchNote.Send.Saved
        else -> WatchNote.Send.None
    }

    private fun cardOf(r: Record) = when {
        r.kept == null -> WatchNote.Card.NONE
        r.cardOpen -> WatchNote.Card.SHOWN
        else -> WatchNote.Card.CLOSED
    }

    /** The TestWatch line of the added DAC [vid]:[pid] [name] for its report ([WatchNote.line]), or null when it has no watch record. */
    @Synchronized
    fun noteOf(vid: Int, pid: Int, name: String?): String? =
        find(vid, pid, name)?.let { WatchNote.line(it.vid, it.pid, sendOf(it), it.sent != null && it.sentKey == null, cardOf(it)) }

    private fun publish() { cards = records.filter { it.cardOpen && it.kept != null }.map { Card(it.vid, it.pid, it.name, it.kept == true) } }

    private fun save(context: Context) {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(JSONObject().put("vid", r.vid).put("pid", r.pid).put("name", r.name).put("payload", r.payload).put("sentKey", r.sentKey ?: "").put("sent", r.sent ?: "")
                .also { o -> r.kept?.let { o.put("kept", it) } }.put("cardOpen", r.cardOpen).put("sendState", r.sendState ?: ""))
        }
        val f = file(context)
        runCatching {
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(f)
        }
    }

    private fun find(vid: Int, pid: Int, name: String?) = records.firstOrNull { it.vid == vid && it.pid == pid && it.name == name }

    /** ADD TO CONTOUR: keeps the report that was sent, for the card that may follow. */
    @Synchronized
    fun onAdded(context: Context, a: AddedDac, payload: String) {
        records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        records += Record(a.vid, a.pid, a.name, payload)
        log("watch ${id(a.vid, a.pid)} ${a.name}: added, nothing sent yet")
        save(context)
        publish()
    }

    /** Start: what is no longer an added DAC (a Contour record now supports it, or the review hook went off) has no watch record and no card. */
    @Synchronized
    fun prune(context: Context, keep: List<AddedDac>) {
        if (records.removeAll { r -> keep.none { it.vid == r.vid && it.pid == r.pid && it.name == r.name } }) save(context)
        publish()
    }

    /** The report kept for [a] (the one sent at ADD TO CONTOUR), or null. */
    @Synchronized
    fun payloadOf(a: AddedDac): String? = find(a.vid, a.pid, a.name)?.payload

    /** REMOVE FROM CONTOUR: forgets everything kept for [a]. */
    @Synchronized
    fun forget(context: Context, a: AddedDac) {
        records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        save(context)
        publish()
    }

    /** The first VERIFIED send on an added DAC: the EQ it read back is what the next plug-in is compared with. [deviceKey]: the USB key of this connection. */
    @Synchronized
    fun onVerifiedSend(context: Context, target: DeviceTarget, deviceKey: String, back: DacSnapshot) {
        val a = target.added ?: return
        val r = find(a.vid, a.pid, a.name) ?: return
        if (r.sent != null || r.kept != null) return
        val imported = back.importExact()
        val eq = (imported as? DacImport.Ready)?.eq
        if (eq == null) {
            // verified, but the read-back cannot be taken as the EQ to compare with: no card will follow, and the report says why
            r.sendState = REJECTED + WatchNote.reason((imported as? DacImport.Rejected)?.issues?.firstOrNull().orEmpty())
            log("${label(r)}: first send verified, read-back not usable (${r.sendState})")
            save(context)
            return
        }
        r.sendState = SAVED
        log("${label(r)}: first send saved, unplug not seen yet")
        r.sentKey = deviceKey
        r.sent = Json.encodeToString(Profile.serializer(), Profile("sent", "sent", bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0))
        save(context)
    }

    /** A send to an added DAC ended without a verified read-back: nothing is kept to compare with, and the report says so. A send that did save is not undone by a later one. */
    @Synchronized
    fun onSendUnverified(context: Context, target: DeviceTarget) {
        val a = target.added ?: return
        val r = find(a.vid, a.pid, a.name) ?: return
        if (r.sent != null || r.kept != null) return
        r.sendState = UNVERIFIED
        log("${label(r)}: send not verified, nothing kept")
        save(context)
    }

    /**
     * The DAC [vid]:[pid] [name] left the bus. The USB path cannot tell a replug: a phone that tears its host port down gives the DAC the same one again (Pixel 9 Pro with an Echo-A, 02.12.2026:
     * /dev/bus/usb/001/002 before and after), so the unplug itself is what is remembered.
     */
    @Synchronized
    fun onDetached(context: Context, vid: Int, pid: Int, name: String?) {
        val r = find(vid, pid, name) ?: return
        if (r.sent == null || r.kept != null || r.sentKey == null) return
        r.sentKey = null
        log("${label(r)}: unplug seen")
        save(context)
    }

    /** The read of a connection: after the first verified send and an unplug that the app saw ([onDetached]), the EQ the DAC holds is compared with the one that was sent. */
    @Synchronized
    fun onConnectRead(context: Context, target: DeviceTarget, s: DacSnapshot) {
        val a = target.added ?: return
        val r = find(a.vid, a.pid, a.name) ?: return
        val sent = r.sent ?: return
        // (a process that died and was started again with the DAC still plugged in saw no unplug: [sentKey] is still set, and nothing is claimed)
        log("${label(r)}: connect read, first send saved, unplug seen=${r.sentKey == null}, verdict=${r.kept}")
        if (r.kept != null || r.sentKey != null) return
        val profile = runCatching { Json.decodeFromString(Profile.serializer(), sent) }.getOrNull() ?: return
        r.kept = runCatching { s.matches(profile) }.getOrDefault(false)
        log("${label(r)}: compared after an unplug: kept=${r.kept}")
        r.cardOpen = true
        save(context)
        publish()
    }

    /** The card was closed (its X, or REPORT): it is gone for good. */
    @Synchronized
    fun dismiss(context: Context, c: Card) {
        find(c.vid, c.pid, c.name)?.let { it.cardOpen = false; log("${label(it)}: card closed") }
        save(context)
        publish()
    }

    /** The report page address for [c] with the result of the replug in it ([persisted] = the EQ was kept); null when the report kept is empty. */
    @Synchronized
    fun linkFor(base: String, c: Card): String? = find(c.vid, c.pid, c.name)?.payload?.takeIf { it.isNotBlank() }?.let { DeviceReport.linkOf(base, it, c.kept, noteOf(c.vid, c.pid, c.name)) }

    /** Review hook only (`--es testcard kept|lost`): a card for the DAC [name], with [payload] as its report. */
    @Synchronized
    fun simulateCard(context: Context, a: AddedDac, payload: String, kept: Boolean) {
        records.removeAll { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        records += Record(a.vid, a.pid, a.name, payload, sent = "{}", sentKey = "simulated", kept = kept, cardOpen = true)
        save(context)
        publish()
    }
}
