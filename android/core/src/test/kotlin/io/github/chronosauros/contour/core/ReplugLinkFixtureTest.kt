package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.EqRead
import io.github.chronosauros.contour.core.native.ReplugResult
import io.github.chronosauros.contour.core.native.ReplugWatch
import io.github.chronosauros.contour.core.native.UnderTestReport
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.WatchNote
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The only path that confirms a DAC is the report of a DAC under test after its unplug (the Library card's REPORT, the replug sheet's REPORT and SEND REPORT of the TEST DAC page: `TestWatch.linkFor` -> [UnderTestReport.link]). This test
 * runs the chain the app runs - the report kept at ADD TO CONTOUR, a verified send ([ReplugWatch.onVerifiedSend] with the read-back), the unplug, the read after it - and checks what the link carries: the sent read-back and the read after the
 * unplug in `replug`, the ADD TO CONTOUR read untouched in `probe`, this app's `env` with `ver`. The kept report of the LC01 is the real one of GitHub #49 (`replug/lc01-added.json`, the report as the app kept it at ADD TO CONTOUR, env
 * replaced): up to 1.9.6-test4 its REPORT sent that report's flat bands again, not the profile the tester sent, which is what this test now fails on.
 * The links are kept in `android/core/src/test/resources/replug/replug-links.json`; the node tests of the page (`docs/shared/device-report.test.mjs`) and of the API (`docs/api/device-report.test.mjs`) decode that file with the page's own
 * code and send it through both validators. The deflate bytes can differ between JDKs, so what is compared here is the JSON the link carries. A missing file is written (then the test fails once, to be read and committed); to change it,
 * delete it and run the test.
 */
class ReplugLinkFixtureTest {
    private val base = "https://contoureq.app/add/"
    private val env = UnknownReport.Env("Google Pixel 9 Pro", "17", 37, "1.9.6", "beta", "1.9.6-test5")
    private val root = File(System.getProperty("contour.repoRoot"), "android/core/src/test/resources/replug")

    private class Case(val name: String, val kept: Boolean, val note: String, val link: String, val sent: EqRead?, val after: EqRead?, val replugNote: String?, val stored: JsonObject)

    private fun inflate(link: String): JsonObject {
        val raw = Base64.getUrlDecoder().decode(link.substringAfter("&d="))
        val inflater = Inflater(true)
        inflater.setInput(raw)
        val out = ByteArray(1 shl 18)
        val n = inflater.inflate(out)
        inflater.end()
        return Json.parseToJsonElement(String(out, 0, n, Charsets.UTF_8)).jsonObject
    }

    private fun band(id: Int, type: FilterType, f: Double, g: Double, q: Double) = Band("b$id", type, f, g, q)

    /** A profile a tester sends: shelves and peaks, nothing like the flat EQ the LC01 held at ADD TO CONTOUR. */
    private val sentEq = EqRead(-5.0, listOf(
        band(0, FilterType.LOW_SHELF, 105.0, 4.5, 0.7), band(1, FilterType.PEAK, 230.0, -2.0, 1.2), band(2, FilterType.PEAK, 1500.0, 1.5, 2.0),
        band(3, FilterType.PEAK, 3200.0, -3.0, 4.0), band(4, FilterType.PEAK, 6000.0, 2.5, 3.0), band(5, FilterType.HIGH_SHELF, 10000.0, -1.5, 0.7),
    ))
    private val flatEq = EqRead(0.0, (0 until 10).map { band(it, FilterType.PEAK, listOf(31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)[it], 0.0, 0.71) }, slot = 2)

    private fun profileText(e: EqRead) = Json.encodeToString(Profile.serializer(), Profile("sent", "sent", bands = e.bands, preampDb = e.preampDb, createdAt = 0, updatedAt = 0))

    /** What TestWatch does: a verified send, the unplug, the first read after it ([after] null = not an EQ Contour can open, with [why]; [oldRecord] = a verdict of a record written up to 1.9.6-test4, which kept no read). */
    private fun watch(sent: EqRead, kept: Boolean, after: EqRead?, why: String? = null, oldRecord: Boolean = false): ReplugWatch {
        if (oldRecord) return ReplugWatch(profileText(sent), null, kept)
        val w = ReplugWatch()
        w.onVerifiedSend(profileText(sent), "key 1")
        assertTrue(w.onDetached(sending = false))
        assertEquals(kept, w.onConnectRead(read = { (after?.let { Json.encodeToString(EqRead.serializer(), it) }) to why }, matches = { kept }))
        return w
    }

    private fun case(name: String, stored: String, vid: Int, pid: Int, w: ReplugWatch): Case {
        val r = requireNotNull(ReplugResult.of(w))
        val note = WatchNote.line(vid, pid, WatchNote.Send.Saved, true, WatchNote.Card.SHOWN)
        val link = requireNotNull(UnderTestReport.link(base, stored, env, r, note))
        return Case(name, r.kept, note, link, r.sent, r.after, r.note, Json.parseToJsonElement(stored).jsonObject)
    }

    private fun built(): List<Case> {
        val lc01 = File(root, "lc01-added.json").readText()
        val octave = UnknownReport.payload(UnknownReport.Usb(0x3302, 0x39C3, "Octave", null, "1.00", "HID", emptyList()), UnknownReport.Env("Google Pixel 9 Pro", "16", 36, "1.9.4", "beta")).toString()
        // the largest report: every probe note at 120 characters, 32 bands sent and read after; the link must still fit and keep them all
        val big = Json.parseToJsonElement(lc01).jsonObject.let { o ->
            val probe = o.getValue("probe").jsonObject
            JsonObject(o + mapOf("probe" to JsonObject(probe + mapOf("notes" to buildJsonArray { repeat(8) { add(JsonPrimitive("n$it ".padEnd(120, 'x'))) } }))))
        }.toString()
        val wide = EqRead(-12.5, (0 until 32).map { band(it, FilterType.PEAK, 20.0 + it * 617.3, -11.75 + it * 0.7, 0.5 + it * 0.37) }, slot = 7)
        // a report kept at the limit of its own day (64 frames of 64 bytes, a 512-byte report descriptor, bytes that do not compress): with the result added the link must shrink, and only the kept report may give way
        val rnd = java.util.Random(49)
        fun hexBytes(n: Int) = (0 until n).joinToString(" ") { "%02X".format(rnd.nextInt(256)) }
        val full = Json.parseToJsonElement(big).jsonObject.let { o ->
            val probe = o.getValue("probe").jsonObject
            val usb = o.getValue("usb").jsonObject
            JsonObject(o + mapOf(
                "probe" to JsonObject(probe + mapOf("frames" to buildJsonArray { repeat(64) { add(buildJsonObject { put("op", "F$it"); put("tx", hexBytes(64)); put("rx", hexBytes(64)) }) } })),
                "usb" to JsonObject(usb + mapOf("hid" to buildJsonArray { add(buildJsonObject { put("i", 3); put("desc", hexBytes(512)) }) })),
            ))
        }.toString()
        return listOf(
            case("added-kept", lc01, 0x3302, 0x43EF, watch(sentEq, true, sentEq.copy(slot = 2))),
            case("added-lost", lc01, 0x3302, 0x43EF, watch(sentEq, false, flatEq)),
            case("added-after-not-read", lc01, 0x3302, 0x43EF, watch(sentEq, false, null, "not an EQ Contour can open (band # type)")),
            case("added-old-record", lc01, 0x3302, 0x43EF, watch(sentEq, true, null, oldRecord = true)),
            case("known-under-test-kept", octave, 0x3302, 0x39C3, watch(sentEq, true, sentEq.copy(slot = 0))),
            case("largest", big, 0x3302, 0x43EF, watch(wide, true, wide)),
            case("largest-shrunk", full, 0x3302, 0x43EF, watch(wide, false, flatEq)),
        )
    }

    /** [e] as the report must carry it: the same bands in order, the frequency in whole hertz. */
    private fun assertCarries(e: EqRead?, got: JsonElement?, name: String) {
        if (e == null) { assertTrue(got == null || got.toString() == "null", "$name: nothing kept, nothing sent"); return }
        val o = requireNotNull(got).jsonObject
        assertEquals(e.preampDb, o.getValue("preampDb").jsonPrimitive.double, "$name: preamp")
        val bands = o.getValue("bands").jsonArray.map { it.jsonObject }
        assertEquals(e.bands.size, bands.size, "$name: every band")
        for ((i, b) in e.bands.withIndex()) {
            val j = bands[i]
            assertEquals(i, j.getValue("i").jsonPrimitive.int)
            assertEquals(b.type.name, j.getValue("type").jsonPrimitive.content, "$name band $i type")
            assertEquals(Math.round(b.freqHz), j.getValue("f").jsonPrimitive.long, "$name band $i f")
            assertEquals(b.gainDb, j.getValue("g").jsonPrimitive.double, "$name band $i g")
            assertEquals(b.q, j.getValue("q").jsonPrimitive.double, "$name band $i q")
        }
    }

    @Test fun `the report after a replug carries the profile sent and the read after the unplug, not the read of ADD TO CONTOUR`() {
        for (c in built()) {
            val o = inflate(c.link)
            assertTrue(c.link.length <= UnknownReport.LINK_MAX, "${c.name}: ${c.link.length} characters")
            val v = o.getValue("verify").jsonObject
            assertEquals("true", v.getValue("replugTested").jsonPrimitive.content, c.name)
            assertEquals(c.kept.toString(), v.getValue("persistedAfterReplug").jsonPrimitive.content, c.name)
            val replug = o.getValue("replug").jsonObject
            assertEquals(c.kept.toString(), replug.getValue("kept").jsonPrimitive.content, c.name)
            assertCarries(c.sent, replug["sent"], "${c.name} sent")
            assertCarries(c.after, replug["after"], "${c.name} after")
            assertEquals(c.replugNote, replug["note"]?.jsonPrimitive?.content, "${c.name}: the note says why a read is missing")
            // the chip check of ADD TO CONTOUR stays as it was, one read, one provenance (its bands never shrink)
            assertEquals(c.stored.getValue("probe").jsonObject["bands"], o.getValue("probe").jsonObject["bands"], "${c.name}: probe is the read of ADD TO CONTOUR")
            c.stored["verify"]?.jsonObject?.let { kept ->
                val replugKeys = setOf("replugTested", "persistedAfterReplug")
                assertEquals(JsonObject(kept - replugKeys), JsonObject(o.getValue("verify").jsonObject - replugKeys), "${c.name}: the write test of ADD TO CONTOUR stays")
            }
            // this app and phone, the full version: not the ones of the day the DAC was added
            val e = o.getValue("env").jsonObject
            assertEquals("1.9.6-test5", e.getValue("ver").jsonPrimitive.content, c.name)
            assertEquals("17", e.getValue("android").jsonPrimitive.content, c.name)
            assertTrue(o.getValue("probe").jsonObject.getValue("notes").jsonArray.any { it.jsonPrimitive.content == c.note }, "${c.name}: the TestWatch line is in probe.notes")
        }
        val all = built().associateBy { it.name }
        // GitHub #49: the LC01's kept report held a flat EQ; the report now sends the tester's profile
        val lc01 = inflate(all.getValue("added-kept").link)
        assertNotEquals(lc01.getValue("probe").jsonObject["bands"], lc01.getValue("replug").jsonObject.getValue("sent").jsonObject["bands"])
        assertEquals(2, lc01.getValue("replug").jsonObject.getValue("after").jsonObject.getValue("slot").jsonPrimitive.int)
        assertNull(inflate(all.getValue("added-old-record").link).getValue("replug").jsonObject["after"]?.takeIf { it.toString() != "null" }, "an old record sends no read in place of the one it did not keep")
        assertEquals(32, inflate(all.getValue("largest").link).getValue("replug").jsonObject.getValue("after").jsonObject.getValue("bands").jsonArray.size)
        // the kept report at its own limit: the full one would not fit with the result, so its descriptors and frames gave way, not the result and not the bands
        val shrunkCase = all.getValue("largest-shrunk")
        assertTrue(base.length + UnknownReport.fragment(requireNotNull(UnderTestReport.build(shrunkCase.stored.toString(), env, requireNotNull(ReplugResult.of(watch(shrunkCase.sent!!, false, flatEq))), shrunkCase.note))).length > UnknownReport.LINK_MAX, "the case must need shrinking")
        val shrunk = inflate(shrunkCase.link)
        val keptFrames = shrunkCase.stored.getValue("probe").jsonObject.getValue("frames").jsonArray.size
        assertTrue(shrunk.getValue("probe").jsonObject.getValue("frames").jsonArray.size < keptFrames || shrunk.getValue("usb").jsonObject["hid"] == null, "something of the kept report gave way")
        assertEquals(10, shrunk.getValue("replug").jsonObject.getValue("after").jsonObject.getValue("bands").jsonArray.size)
    }

    @Test fun `no result without a verdict`() {
        val w = ReplugWatch()
        assertNull(ReplugResult.of(w))
        w.onVerifiedSend(profileText(sentEq), "key 1")
        assertNull(ReplugResult.of(w), "sent, not unplugged: the report has no replug")
    }

    @Test fun `the links REPORT opens after a replug are the fixture the page and the API tests decode`() {
        val file = File(root, "replug-links.json")
        val cases = built()
        val fresh = buildJsonObject {
            put("base", base)
            put("cases", buildJsonArray {
                for (c in cases) add(buildJsonObject { put("name", c.name); put("persisted", c.kept); put("note", c.note); put("link", c.link); put("replug", inflate(c.link).getValue("replug")) })
            })
        }
        if (!file.isFile) {
            file.parentFile.mkdirs()
            file.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), fresh) + "\n")
            fail("${file.path} was missing and is written now: read it, commit it, run the test again")
        }
        val kept = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals(base, kept.getValue("base").jsonPrimitive.content)
        val keptCases = kept.getValue("cases").jsonArray.map { it.jsonObject }
        assertEquals(cases.map { it.name }, keptCases.map { it.getValue("name").jsonPrimitive.content })
        for ((c, k) in cases.zip(keptCases)) {
            assertEquals(c.kept.toString(), k.getValue("persisted").jsonPrimitive.content, c.name)
            assertEquals(c.note, k.getValue("note").jsonPrimitive.content, c.name)
            assertEquals(inflate(c.link), inflate(k.getValue("link").jsonPrimitive.content), "${c.name}: the fixture is what the app's link carries now; delete the file and run the test to write it again")
        }
    }
}
