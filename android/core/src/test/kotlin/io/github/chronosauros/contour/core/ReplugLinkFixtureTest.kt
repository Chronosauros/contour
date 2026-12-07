package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.WatchNote
import io.github.chronosauros.contour.core.native.keptReportLink
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The only path that confirms a DAC is the link REPORT opens after a replug (the Library card's and the sheet's REPORT: `TestWatch.linkFor` -> `DeviceReport.linkOf` -> [keptReportLink]). This test builds those links for the three
 * kinds of report (an added DAC after a passed write test, kept and lost, and a known DAC under test, which has no write test) and keeps them in `android/core/src/test/resources/replug/replug-links.json`; the node tests of the page
 * (`docs/shared/device-report.test.mjs`) and of the API (`docs/api/device-report.test.mjs`) decode that file with the page's own code and send it through the validator. The deflate bytes can differ between JDKs, so what is compared
 * here is the JSON the link carries, not the text of the link. A missing file is written (then the test fails once, to be read and committed); to change it, delete it and run the test.
 */
class ReplugLinkFixtureTest {
    private val base = "https://contoureq.app/add/"
    private val env = UnknownReport.Env("Google Pixel 9 Pro", "16", 36, "1.9.3", "beta")

    private class Case(val name: String, val persisted: Boolean, val note: String, val link: String)

    private fun inflate(link: String): JsonElement {
        val raw = Base64.getUrlDecoder().decode(link.substringAfter("&d="))
        val inflater = Inflater(true)
        inflater.setInput(raw)
        val out = ByteArray(1 shl 18)
        val n = inflater.inflate(out)
        inflater.end()
        return Json.parseToJsonElement(String(out, 0, n, Charsets.UTF_8))
    }

    private fun built(): List<Case> {
        fun case(name: String, usb: UnknownReport.Usb, test: UnknownTest.Outcome?, persisted: Boolean): Case {
            // what the app does: the report kept at ADD TO CONTOUR (or at the first read of a known DAC), the result of the replug and the TestWatch line of the card (a verdict, an unplug seen, the card shown)
            val payload = UnknownReport.payload(usb, env, null, 0, test).toString()
            val note = WatchNote.line(usb.vid, usb.pid, WatchNote.Send.Saved, true, WatchNote.Card.SHOWN)
            return Case(name, persisted, note, keptReportLink(base, payload, persisted, note))
        }
        val keyx = UnknownReport.Usb(0x3302, 0x4343, "Truthear KEYX", "Truthear Co.", "1.00", "HID · 64-byte reports", emptyList())
        val octave = UnknownReport.Usb(0x3302, 0x39C3, "Octave", null, "1.00", "HID", emptyList())
        val passed = UnknownTest.Outcome(UnknownTest.Status.PASSED, true, true, null, false)
        return listOf(
            case("added-kept", keyx, passed, true),
            case("added-lost", keyx, passed, false),
            case("known-under-test-kept", octave, null, true),
        )
    }

    @Test fun `the links REPORT opens after a replug are the fixture the page and the API tests decode`() {
        val file = File(System.getProperty("contour.repoRoot"), "android/core/src/test/resources/replug/replug-links.json")
        val cases = built()
        for (c in cases) {
            val o = inflate(c.link).jsonObject
            val v = o.getValue("verify").jsonObject
            assertEquals("true", v.getValue("replugTested").jsonPrimitive.content, c.name)
            assertEquals(c.persisted.toString(), v.getValue("persistedAfterReplug").jsonPrimitive.content, c.name)
            assertTrue(o.getValue("probe").jsonObject.getValue("notes").jsonArray.any { it.jsonPrimitive.content == c.note }, "${c.name}: the TestWatch line is in probe.notes")
            assertTrue(c.link.length <= UnknownReport.LINK_MAX, c.name)
        }
        val fresh = buildJsonObject {
            put("base", base)
            put("cases", buildJsonArray {
                for (c in cases) add(buildJsonObject { put("name", c.name); put("persisted", c.persisted); put("note", c.note); put("link", c.link) })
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
            assertEquals(c.persisted.toString(), k.getValue("persisted").jsonPrimitive.content, c.name)
            assertEquals(c.note, k.getValue("note").jsonPrimitive.content, c.name)
            assertEquals(inflate(c.link), inflate(k.getValue("link").jsonPrimitive.content), "${c.name}: the fixture is what the app's link carries now; delete the file and run the test to write it again")
        }
    }
}
