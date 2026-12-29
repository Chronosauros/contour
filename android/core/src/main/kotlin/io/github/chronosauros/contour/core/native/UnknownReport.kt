package io.github.chronosauros.contour.core.native

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import io.github.chronosauros.contour.core.RawDeflate
import kotlin.io.encoding.Base64

/**
 * The report of a USB audio device Contour does not support, in the link format v2 of `docs/shared/webhid-probe.js` (`validateReport`, `decodeFragment`) shared with the page contoureq.app/add/:
 * `#v=2&d=` and the base64url of the deflate-raw compressed JSON. Pure Kotlin, so a JVM test can build the link the app builds and the page's own code can decode it; the app's `DeviceReport` feeds it
 * with what Android tells. The link never carries personal data (no serial number, profiles, file names, accounts, name or contact).
 *
 * `probe` carries what the full read ([UnknownRead]) found: `family`, `firmware`, `slot` (index and label), `preampDb`, `bandCount`, `bands`, `frames` (every exchange: `op`, `tx`, `rx`) and `notes`.
 * The link (base address and fragment) stays at [LINK_MAX] characters or less: when it would not, the report descriptors shrink first, then the frames, then the interface list; the bands are never dropped.
 */
object UnknownReport {
    class Endpoint(val address: Int, val type: Int, val inbound: Boolean, val maxPacket: Int)
    class Interface(val id: Int, val alt: Int, val cls: Int, val sub: Int, val pro: Int, val endpoints: List<Endpoint>)
    /** The device as Android tells without the permission: [name] exact, [version] the bcdDevice as Android writes it, [eqControl] the report's words for the EQ channel. */
    class Usb(val vid: Int, val pid: Int, val name: String, val maker: String?, val version: String?, val eqControl: String, val interfaces: List<Interface>)
    /** [app] the version without its suffix, [channel] its channel, [ver] the full version name (`1.9.6-test5`: the betas of one version differ only there; null = not sent). */
    class Env(val phone: String, val android: String, val sdk: Int, val app: String, val channel: String, val ver: String? = null)

    /** The longest link (the base address and the fragment) SEND REPORT opens. */
    const val LINK_MAX = 6000
    private const val NAME_MAX = 64
    private const val PHONE_MAX = 80
    private const val ANDROID_MAX = 16
    private const val FIRMWARE_MAX = 32
    private const val HID_MAX = 8
    private const val IFACES_MAX = 16
    private const val EPS_MAX = 8
    private const val NOTE_MAX = 120
    /** The most notes the page takes. */
    private const val MAX_NOTES = 8
    /** The most bands the report carries (the page's limit). */
    private const val MAX_BANDS = 32

    /** USB endpoint transfer types as `UsbConstants` has them. */
    private const val XFER_CONTROL = 0
    private const val XFER_ISOC = 1
    private const val XFER_BULK = 2

    private val BCD = Regex("^[0-9A-Za-z.]{1,8}$")

    private fun hex4(v: Int) = hexWord(v, 4)

    /** [s] without the control characters U+0000-U+001F and U+007F (the page rejects them), cut to [max] characters. */
    private fun clean(s: String, max: Int): String = s.filterNot { it.code <= 0x1F || it.code == 0x7F }.take(max)

    private fun typeWord(t: Int) = when (t) { XFER_CONTROL -> "ctl"; XFER_ISOC -> "iso"; XFER_BULK -> "bulk"; else -> "int" }

    /** The most a report shrinks by, rung by rung: descriptor bytes each, bytes of a frame's `tx` and `rx`, frames kept, interfaces kept. */
    private class Rung(val desc: Int, val frameBytes: Int, val frames: Int, val ifaces: Int)

    private val LADDER: List<Rung> = listOf(
        Rung(UnknownProbe.MAX_DESCRIPTOR_BYTES, UnknownProbe.MAX_REPLY_BYTES, 64, IFACES_MAX),
        Rung(256, UnknownProbe.MAX_REPLY_BYTES, 64, IFACES_MAX),
        Rung(128, UnknownProbe.MAX_REPLY_BYTES, 64, IFACES_MAX),
        Rung(0, UnknownProbe.MAX_REPLY_BYTES, 64, IFACES_MAX),
        Rung(0, 32, 64, IFACES_MAX),
        Rung(0, 16, 64, IFACES_MAX),
        Rung(0, 16, 8, IFACES_MAX),
    ) + (IFACES_MAX - 1 downTo 1).map { Rung(0, 16, 8, it) }

    /** The `usb.hid` key: the report descriptor of each HID interface that was read, [descLimit] bytes at most each; null when none was read or [descLimit] is 0. */
    private fun hid(o: UnknownProbe.Outcome, descLimit: Int): JsonArray? {
        if (descLimit <= 0 || o.hids.isEmpty()) return null
        return buildJsonArray {
            for (h in o.hids.take(HID_MAX)) add(buildJsonObject {
                put("i", h.id)
                put("desc", hex(h.descriptor.copyOf(minOf(h.descriptor.size, descLimit))))
            })
        }
    }

    /** Bytes as the report writes them: two uppercase hex digits each, a space between. */
    fun hex(b: ByteArray): String = b.joinToString(" ") { hexWord(it.toInt() and 255) }

    /**
     * The `probe` key: `family` (the row that matched, or "none"; "none" too when the chip check did not run) and what the read found. The page rejects a report without `probe` and `frames`.
     * [frameBytes] and [frameCount] are the shrink of the frames at this rung.
     */
    private fun probe(chip: UnknownProbe.Outcome?, frameBytes: Int, frameCount: Int, extraNotes: List<String>, watchNote: String? = null): JsonObject = buildJsonObject {
        put("family", chip?.family?.label ?: "none")
        val r = chip?.read
        // The page rejects a whole report for one number outside its range, and an unknown DAC is where odd numbers turn up (a count of 200, a gain of 3000 dB): such a value is clamped, or left out
        // (the count, the preamp), and a note says so; the frames keep the raw bytes.
        var clamped = false
        fun clampTo(x: Double, lo: Double, hi: Double): Double = x.coerceIn(lo, hi).also { if (it != x) clamped = true }
        if (r != null) {
            r.firmware?.let { clean(it, FIRMWARE_MAX) }?.takeIf { it.isNotEmpty() }?.let { put("firmware", it) }
            r.slot?.let { idx ->
                put("slot", buildJsonObject {
                    put("index", idx)
                    r.slotLabel?.let { put("label", it) }
                })
            }
            // the page takes -100..100 dB, the API -128..32: a value outside both would pass the page and be refused at SEND with nothing filed
            r.preampDb?.let { if (it in -100.0..32.0) put("preampDb", it) else clamped = true }
            r.bandCount?.let { if (it in 0..MAX_BANDS) put("bandCount", it) else clamped = true }
            if (r.bands.isNotEmpty()) put("bands", buildJsonArray {
                for (b in r.bands.take(MAX_BANDS)) add(buildJsonObject {
                    put("i", b.i); put("type", b.type); put("f", b.f); put("g", clampTo(b.g, -1000.0, 1000.0)); put("q", clampTo(b.q, 0.0, 100000.0)); put("enabled", b.enabled)
                })
            })
        }
        fun payload(bytes: ByteArray) = if (frameBytes == Int.MAX_VALUE) hex(bytes) else UnknownRead.hex(bytes, frameBytes)
        put("frames", buildJsonArray {
            for (f in (r?.frames.orEmpty()).take(frameCount)) add(buildJsonObject {
                put("op", f.op)
                put("tx", payload(f.tx))
                put("rx", f.rx?.let { payload(it) } ?: "")
            })
        })
        val readNotes = (if (clamped) listOf("a value was outside the report's range and was left out or clamped") else emptyList()) +
            (if (chip == null) listOf("chip check not run in the app") else r?.notes.orEmpty())
        // The page takes 8 notes. Keep room for the write-test reason and TestWatch line.
        val tail = extraNotes + listOfNotNull(watchNote)
        val shown = readNotes.take(MAX_NOTES - tail.size) + tail
        if (shown.isNotEmpty()) put("notes", buildJsonArray { for (n in shown) add(JsonPrimitive(clean(n, NOTE_MAX))) })
    }

    /**
     * The `verify` key, in the shape the page's `checkVerify` accepts: the result of the write test of [UnknownTest], with `replugTested` false (the test writes without a save, so a replug proves nothing about persistence). Absent when
     * nothing was written (the test did not run or was refused before the first write).
     */
    private fun verify(t: UnknownTest.Outcome?): JsonObject? {
        if (t == null || t.noWriteReason != null) return null
        return buildJsonObject {
            put("status", t.status.word)
            put("testBand", buildJsonObject { put("i", 0); put("type", "PEAK"); put("f", UnknownTest.TEST_FREQ); put("g", UnknownTest.TEST_GAIN_DB); put("q", UnknownTest.TEST_Q) })
            put("readbackMatch", t.readbackMatch?.let { JsonPrimitive(it) } ?: JsonNull)
            put("replugTested", false)
            put("persistedAfterReplug", JsonNull)
            put("restoredMatch", t.restoredMatch?.let { JsonPrimitive(it) } ?: JsonNull)
        }
    }

    /** What the report says in `probe.notes` about a test that did not write: report only, and why. */
    private fun testNotes(t: UnknownTest.Outcome?): List<String> = when {
        t == null -> emptyList()
        t.noWriteReason != null -> listOf("write test not run: ${t.noWriteReason}" + if (t.backupKept) ", recovery pending" else "")
        t.backupKept -> listOf("write test: the original EQ is not confirmed back; it is restored when the DAC is attached again")
        else -> emptyList()
    }

    /** A DAC that passed the test and can be added (ADD TO CONTOUR) offers LOW and HIGH SHELF as its supported relative takes them (the relative's frames, shelf Q and limits); the test itself wrote a PEAK band only, so the shelves are not measured on this unit. */
    private fun shelfNotes(usb: Usb, chip: UnknownProbe.Outcome?, test: UnknownTest.Outcome?): List<String> {
        val read = chip?.read ?: return emptyList()
        val plan = chip.plan ?: return emptyList()
        val added = (if (test?.passed == true) io.github.chronosauros.contour.core.AddedDacs.templateFor(read, plan, usb.name, usb.pid) else null) ?: return emptyList()
        if (added.kind == io.github.chronosauros.contour.core.AddedDac.Kind.CAYIN_RU3) return listOf("PEAK only, 10 bands, -6 to +9 dB, Q 0.35 to 2; no range or sound measured by Contour")
        if (added.offeredTypes != io.github.chronosauros.contour.core.AddedDac.OFFERED_TYPES) return listOf("PEAK only: a measured SchemeNo18 unit plays shelves at twice the gain of the register")
        if (added.kind == io.github.chronosauros.contour.core.AddedDac.Kind.WALKPLAY_MAX && added.pid == io.github.chronosauros.contour.core.AddedDacs.OCTAVE_PID) return listOf("shelves (LOW, HIGH) with the gain register at half of the intended gain, as the AFUL EMBER-01 needs; not measured on this unit")
        return listOf("shelves (LOW, HIGH) follow the supported relative's code and limits, not measured on this unit")
    }

    private fun json(usb: Usb, env: Env, chip: UnknownProbe.Outcome?, rung: Rung, ifaceLimit: Int, test: UnknownTest.Outcome?, rateNote: String?, watchNote: String?, answers: JsonObject?): JsonObject = buildJsonObject {
        put("v", 2)
        put("src", "app")
        put("usb", buildJsonObject {
            put("vid", hex4(usb.vid))
            put("pid", hex4(usb.pid))
            put("name", clean(usb.name, NAME_MAX))
            usb.maker?.let { m -> clean(m, NAME_MAX).takeIf { it.isNotEmpty() }?.let { put("maker", it) } }
            usb.version?.takeIf { BCD.matches(it) }?.let { put("bcd", it) }
            put("eqControl", usb.eqControl)
            put("ifaces", buildJsonArray {
                for (i in usb.interfaces.take(ifaceLimit)) add(buildJsonObject {
                    put("n", i.id); put("alt", i.alt); put("cls", i.cls); put("sub", i.sub); put("pro", i.pro)
                    put("eps", buildJsonArray {
                        for (e in i.endpoints.take(EPS_MAX)) add(buildJsonObject {
                            put("a", hexWord(e.address)); put("t", typeWord(e.type)); put("d", if (e.inbound) "in" else "out"); put("m", e.maxPacket)
                        })
                    })
                })
            })
            chip?.let { hid(it, rung.desc) }?.let { put("hid", it) }
        })
        put("probe", probe(chip, rung.frameBytes, rung.frames, testNotes(test) + listOfNotNull(rateNote) + shelfNotes(usb, chip, test), watchNote))
        verify(test)?.let { put("verify", it) }
        // the tester's answers (owner 09.12.2026) stand right before `env`, as the page orders them; no rung drops them
        answers?.let { put("answers", it) }
        put("env", buildJsonObject {
            put("phone", clean(env.phone, PHONE_MAX))
            put("android", clean(env.android, ANDROID_MAX))
            put("sdk", env.sdk)
            put("app", env.app)
            put("channel", env.channel)
            env.ver?.let { clean(it, 32) }?.takeIf { it.isNotBlank() }?.let { put("ver", it) }
        })
    }

    /**
     * The report as the JSON object of the format, with the [chip] check when it ran; [baseLength] is the address the fragment will follow. When the link would pass [LINK_MAX] characters the report descriptors shrink first (512 bytes each by the
     * format, then 256, 128, none), then the frames (their bytes, then their number), then the interface list goes down from the format's 16. The bands and the [answers] (cleaned here, [TesterAnswers.cleaned]; left out when empty) never shrink.
     */
    fun payload(usb: Usb, env: Env, chip: UnknownProbe.Outcome? = null, baseLength: Int = 0, test: UnknownTest.Outcome? = null, rateNote: String? = null, watchNote: String? = null, answers: TesterAnswers? = null): JsonObject {
        var last: JsonObject? = null
        val answersJson = answers?.toJson()
        for (rung in LADDER) {
            val o = json(usb, env, chip, rung, rung.ifaces, test, rateNote, watchNote, answersJson)
            if (baseLength + fragment(o).length <= LINK_MAX) return o
            last = o
        }
        return requireNotNull(last)
    }

    /** Initial, unabridged payload for app delivery and replug storage. No link fitting here. */
    fun fullPayload(usb: Usb, env: Env, chip: UnknownProbe.Outcome?, test: UnknownTest.Outcome?,
                    rateNote: String?, watchNote: String? = null, answers: TesterAnswers? = null): JsonObject =
        json(usb, env, chip, Rung(UnknownProbe.MAX_DESCRIPTOR_BYTES, Int.MAX_VALUE, Int.MAX_VALUE, IFACES_MAX),
            IFACES_MAX, test, rateNote, watchNote, answers?.toJson())

    /** `#v=2&d=` and the base64url (no padding) of the deflate-raw JSON of [o]. */
    fun fragment(o: JsonObject): String =
        "#v=2&d=" + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(RawDeflate(o.toString().encodeToByteArray()).encode())

    /** The address SEND REPORT opens: [base] (the page of this build's language) and the fragment. */
    fun link(base: String, usb: Usb, env: Env, chip: UnknownProbe.Outcome? = null, test: UnknownTest.Outcome? = null, rateNote: String? = null, watchNote: String? = null, answers: TesterAnswers? = null): String = base + fragment(payload(usb, env, chip, base.length, test, rateNote, watchNote, answers))

    /** The note of a KT Micro report: which design rate was used and whether it is measured on this product id, from the chip name, or assumed for the tone probe, or why the unit is report only ([KtDesignRates.note]; [name] is the USB product name, [registersHz] the band registers as read). */
    fun rateNote(vid: Int, pid: Int, name: String?, registersHz: List<Int> = emptyList()): String = KtDesignRates.note(vid, pid, name, registersHz)
}

/**
 * The report of a DAC under test after its unplug and plug-in (the KEPT / LOST AFTER UNPLUGGING card and sheet): [payload] is the report as it was kept (JSON text), and its `verify` now says `replugTested` true and [persisted]
 * (`persistedAfterReplug`); null when the stored text is not a report. A report with no write test (a known DAC under test, whose first send is the app's own) has no `verify`: it gets one that says the page's write test was `skipped`
 * (the page's own test band, nothing read back by it), so the result has a place to stand in the format the page and the API accept.
 */
fun withReplugResult(payload: String, persisted: Boolean): kotlinx.serialization.json.JsonObject? = runCatching {
    val o = kotlinx.serialization.json.Json.parseToJsonElement(payload) as kotlinx.serialization.json.JsonObject
    val v = (o["verify"] as? kotlinx.serialization.json.JsonObject) ?: skippedVerify()
    val verify = kotlinx.serialization.json.JsonObject(v + mapOf("replugTested" to JsonPrimitive(true), "persistedAfterReplug" to JsonPrimitive(persisted)))
    kotlinx.serialization.json.JsonObject(o + mapOf("verify" to verify))
}.getOrNull()

/** The `verify` of a report whose write test was not run: the shape of the page's own skipped result. */
private fun skippedVerify(): JsonObject = buildJsonObject {
    put("status", "skipped")
    put("testBand", buildJsonObject { put("i", 0); put("type", "PEAK"); put("f", UnknownTest.TEST_FREQ); put("g", UnknownTest.TEST_GAIN_DB); put("q", UnknownTest.TEST_Q) })
    put("readbackMatch", JsonNull)
    put("replugTested", false)
    put("persistedAfterReplug", JsonNull)
    put("restoredMatch", JsonNull)
}


/**
 * [payload] (a report kept as JSON text, see [withReplugResult]) with the TestWatch line [note] ([WatchNote.line]) in `probe.notes`: an older TestWatch line is replaced, and when the page's 8 notes are full the last other note makes room.
 * The format of the report does not change. [o] is returned as it is when it has no `probe`.
 */
fun withWatchNote(o: kotlinx.serialization.json.JsonObject, note: String): kotlinx.serialization.json.JsonObject {
    val probe = o["probe"] as? kotlinx.serialization.json.JsonObject ?: return o
    val others = (probe["notes"] as? JsonArray).orEmpty().filter { n -> (n as? JsonPrimitive)?.content?.startsWith(WatchNote.PREFIX) != true }.take(7)
    val notes = JsonArray(others + JsonPrimitive(note.filterNot { it.code <= 0x1F || it.code == 0x7F }.take(120)))
    return kotlinx.serialization.json.JsonObject(o + mapOf("probe" to kotlinx.serialization.json.JsonObject(probe + mapOf("notes" to notes))))
}
