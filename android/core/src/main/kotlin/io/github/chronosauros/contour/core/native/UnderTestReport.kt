package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.Band
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * An EQ as the DAC held it: [preampDb], [bands] (as Contour opens them, `importExact`) and the [slot] it was read from (null = not known). Kept by TestWatch for the replug test of a DAC under test:
 * the read-back right after the last verified send, and the first read after the unplug.
 */
@Serializable
data class EqRead(val preampDb: Double?, val bands: List<Band>, val slot: Int? = null)

/**
 * What the replug test of a DAC under test found, for its report: [kept] = the read after the unplug matched [sent]; [sent] = the read-back right after the last verified send; [after] = the first read after the unplug and
 * plug-in; [note] = why one of them is missing (null when both are there).
 */
class ReplugResult(val kept: Boolean, val sent: EqRead?, val after: EqRead?, val note: String?) {
    companion object {
        private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

        /**
         * The result [w] keeps, for the report: null before a verdict. [ReplugWatch.reference] is the read-back as the app's profile text; [ReplugWatch.after] the read after the unplug. A record written up to 1.9.6-test4 kept no read
         * after the unplug: the note says so and how to get it, never an older read in its place.
         */
        fun of(w: ReplugWatch): ReplugResult? {
            val kept = w.verdict ?: return null
            val sent = w.reference?.let { runCatching { json.decodeFromString(io.github.chronosauros.contour.core.Profile.serializer(), it) }.getOrNull() }?.let { EqRead(it.preampDb, it.bands) }
            val after = w.after?.let { runCatching { json.decodeFromString(EqRead.serializer(), it) }.getOrNull() }
            val note = when {
                after == null && !w.afterNote.isNullOrBlank() -> "after: ${w.afterNote}"
                after == null -> "read after the unplug not kept by this older test; send again and unplug for the full result"
                sent == null -> "sent: the read-back was not kept"
                else -> null
            }
            return ReplugResult(kept, sent, after, note)
        }
    }
}

/**
 * The report of a DAC under test (an added one, or a known one a tester switch opened), the one builder behind the Library card's REPORT, the replug sheet's REPORT and SEND REPORT of the TEST DAC page.
 *
 * Up to 1.9.6-test4 these sent the report kept at ADD TO CONTOUR again with only `verify.replugTested` / `persistedAfterReplug` changed, so the bands, preamp and slot were those read before the write test, not the profile the
 * tester sent, and `env` named the app and phone of that day (GitHub #49, #23); the TEST DAC page never carried the result at all (#74). Now the report is built when it is sent:
 *  - `usb` and `probe` stay as kept at ADD TO CONTOUR (the chip check and its frames, one read, one provenance), and so does `verify` of the TEST EQ write;
 *  - `env` is this app and phone now ([UnknownReport.Env.ver] too), the full version name (`1.9.6-test5`: the betas of one version differ only there);
 *  - with a [replug] result: `verify.replugTested` true, `persistedAfterReplug` = [ReplugResult.kept], and the new key `replug` = `kept`, `sent` and `after` (preamp, bands, slot) and `note`;
 *  - the TestWatch line [watchNote] in `probe.notes`.
 * The link stays at [UnknownReport.LINK_MAX] characters or less: the kept report shrinks (report descriptors, then frames, then interfaces); `replug`, the answers and the bands never do. Null when [stored] is not a report.
 */
object UnderTestReport {
    private const val MAX_BANDS = 32
    private const val NOTE_MAX = 120

    private fun clean(s: String, max: Int) = s.filterNot { it.code <= 0x1F || it.code == 0x7F }.take(max)

    /** The page and the API take a preamp of -100..32 dB in `probe` and -128..128 in `replug`: a value outside is left out (null), never sent to be refused. */
    private fun preamp(x: Double?): JsonPrimitive = if (x != null && x.isFinite() && x in -128.0..128.0) JsonPrimitive(x) else JsonNull

    /** A band as the report writes it: the frequency in whole hertz (the page takes integers), the type by its name. */
    private fun band(i: Int, b: Band) = buildJsonObject {
        put("i", i)
        put("type", b.type.name)
        put("f", Math.round(b.freqHz.coerceIn(0.0, 4294967295.0)))
        put("g", b.gainDb.coerceIn(-1000.0, 1000.0))
        put("q", b.q.coerceIn(0.0, 100000.0))
        put("enabled", b.enabled)
    }

    private fun eq(e: EqRead, withSlot: Boolean): JsonObject = buildJsonObject {
        if (withSlot) e.slot?.takeIf { it in 0..255 }?.let { put("slot", it) }
        put("preampDb", preamp(e.preampDb))
        put("bands", buildJsonArray { e.bands.take(MAX_BANDS).forEachIndexed { i, b -> add(band(i, b)) } })
    }

    /** The `replug` key of [r]. */
    fun replugJson(r: ReplugResult): JsonObject = buildJsonObject {
        put("kept", r.kept)
        put("sent", r.sent?.let { eq(it, withSlot = false) } ?: JsonNull)
        put("after", r.after?.let { eq(it, withSlot = true) } ?: JsonNull)
        r.note?.let { clean(it, NOTE_MAX) }?.takeIf { it.isNotBlank() }?.let { put("note", it) }
    }

    private fun envJson(env: UnknownReport.Env): JsonObject = buildJsonObject {
        put("phone", clean(env.phone, 80))
        put("android", clean(env.android, 16))
        put("sdk", env.sdk)
        put("app", env.app)
        put("channel", env.channel)
        env.ver?.let { clean(it, 32) }?.takeIf { it.isNotBlank() }?.let { put("ver", it) }
    }

    /**
     * The report JSON (see the object). The keys stand in the page's order: what the kept report had, `replug`, the tester's [answers] (cleaned, [TesterAnswers.cleaned]; left out when empty), then `env`. An `answers` the stored report
     * had is never kept: these are the ones of now.
     */
    fun build(stored: String, env: UnknownReport.Env, replug: ReplugResult?, watchNote: String?, answers: TesterAnswers? = null): JsonObject? = runCatching {
        val kept = kotlinx.serialization.json.Json.parseToJsonElement(stored).jsonObject
        val withResult = if (replug != null) requireNotNull(withReplugResult(stored, replug.kept)) else kept
        var o = JsonObject(withResult.filterKeys { it != "env" && it != "replug" && it != "answers" } + buildMap {
            (withResult["replug"].takeIf { replug == null })?.let { put("replug", it) }
            if (replug != null) put("replug", replugJson(replug))
            answers?.toJson()?.let { put("answers", it) }
            put("env", envJson(env))
        })
        if (watchNote != null) o = withWatchNote(o, watchNote)
        o
    }.getOrNull()

    /** The address REPORT opens for a DAC under test: [base] and the fragment of [build], shrunk to [UnknownReport.LINK_MAX]; null when [stored] is not a report. */
    fun link(base: String, stored: String, env: UnknownReport.Env, replug: ReplugResult?, watchNote: String?, answers: TesterAnswers? = null): String? {
        val full = build(stored, env, replug, watchNote, answers) ?: return null
        var last = full
        for (o in shrinks(full)) {
            val url = base + UnknownReport.fragment(o)
            if (url.length <= UnknownReport.LINK_MAX) return url
            last = o
        }
        return base + UnknownReport.fragment(last)
    }

    private fun JsonObject.with(key: String, value: kotlinx.serialization.json.JsonElement?): JsonObject = JsonObject(if (value == null) this - key else this + mapOf(key to value))

    private fun hexCut(s: String, bytes: Int): String = if (bytes <= 0) "" else s.take(bytes * 3 - 1).trimEnd()

    /** The report as it is, then ever smaller: report descriptors (128 bytes each, none), frame bytes (16 each), frames (8, none), interfaces (one less each step). `replug`, `verify`, the bands and the notes stay. */
    private fun shrinks(o: JsonObject): Sequence<JsonObject> = sequence {
        yield(o)
        var cur = o
        val usb = cur["usb"] as? JsonObject
        val hid = usb?.get("hid") as? JsonArray
        if (usb != null && hid != null) {
            cur = cur.with("usb", usb.with("hid", JsonArray(hid.map { h -> val ho = h.jsonObject; ho.with("desc", ho["desc"]?.jsonPrimitive?.content?.let { JsonPrimitive(hexCut(it, 128)) }) })))
            yield(cur)
            cur = cur.with("usb", (cur["usb"] as JsonObject).with("hid", null))
            yield(cur)
        }
        val probe = cur["probe"] as? JsonObject
        val frames = probe?.get("frames") as? JsonArray
        if (probe != null && frames != null && frames.isNotEmpty()) {
            val cut = JsonArray(frames.map { f -> val fo = f.jsonObject; JsonObject(fo + mapOf("tx" to JsonPrimitive(hexCut(fo["tx"]?.jsonPrimitive?.content.orEmpty(), 16)), "rx" to JsonPrimitive(hexCut(fo["rx"]?.jsonPrimitive?.content.orEmpty(), 16)))) })
            cur = cur.with("probe", probe.with("frames", cut)); yield(cur)
            cur = cur.with("probe", (cur["probe"] as JsonObject).with("frames", JsonArray(cut.take(8)))); yield(cur)
            cur = cur.with("probe", (cur["probe"] as JsonObject).with("frames", JsonArray(emptyList()))); yield(cur)
        }
        val u = cur["usb"] as? JsonObject
        val ifaces = u?.get("ifaces") as? JsonArray
        if (u != null && ifaces != null) for (n in ifaces.size - 1 downTo 1) { cur = cur.with("usb", u.with("ifaces", JsonArray(ifaces.take(n)))); yield(cur) }
    }
}
