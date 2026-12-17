package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.session.TesterReport.Delivery
import kotlinx.serialization.json.*
import kotlin.test.*

class TesterReportTest {
    private val base = "https://example.test/add/"
    private val report = Json.parseToJsonElement("""{
        "v":2,"src":"app","contact":"gone","serial":"gone","profiles":["gone"],"credit":"gone",
        "usb":{"vid":"ABCD","pid":"0123","name":"DAC<>@\u0001\u202e","mac":"gone","btAddress":"gone",
        "ifaces":[{"n":1,"eps":[{"email":"gone","address":"gone"}]}]},
        "probe":{"family":"none","slot":{"index":2,"label":"gone"},"frames":[],"slotNames":["gone"]},
        "env":{"phone":"Phone","serialNumber":"gone","filePath":"gone"}
    }""").jsonObject

    @Test fun projectsNestedObjectsAndUsesTheExactEncodedThreshold() {
        val safe = ReportSanitizer.sanitize(report)
        assertFalse("gone" in safe.toString())
        assertEquals(JsonPrimitive("DAC"), safe["usb"]!!.jsonObject["name"])
        val url = TesterReport.deliver(base, report) {
            assertEquals(safe, it)
            "#v=2&d=".padEnd(6000 - base.length, 'a')
        }
        assertEquals(6000, assertIs<Delivery.Url>(url).url.length)
        val file = assertIs<Delivery.File>(TesterReport.deliver(base, report) { "a".repeat(6001 - base.length) })
        assertEquals("contour-report-ABCD-0123.json", file.fileName)
        assertEquals(base + "?upload=1", file.uploadUrl)
        assertEquals(safe.toString(), file.sanitizedJson)
    }

    @Test fun fullReplayNeverUsesTheUrlEncoderOrDropsTrailingZeroes() {
        val bytes = "AB".repeat(63) + "00"
        val frames = JsonArray(List(120) {
            buildJsonObject {
                put("op", "READ"); put("mode", "READ_ONLY"); put("tx", bytes); put("rx", bytes)
                put("serialNumber", "gone"); put("path", "gone")
            }
        })
        val replay = buildJsonObject { put("format", "contour-replay-v1"); put("frames", frames) }
        val probe = JsonObject(report["probe"]!!.jsonObject + ("frames" to frames))
        for (pair in listOf("probe" to probe, "replay" to replay)) {
            val result = TesterReport.deliver(base, JsonObject(report + pair)) { error("unexpected URL") }
            val text = assertIs<Delivery.File>(result).sanitizedJson
            assertFalse("gone" in text)
            val actual = Json.parseToJsonElement(text).jsonObject["replay"]!!.jsonObject["frames"]!!.jsonArray
            assertEquals(120, actual.size)
            assertTrue(actual.all { it.jsonObject["tx"] == JsonPrimitive(bytes) && it.jsonObject["rx"] == JsonPrimitive(bytes) })
        }
    }
}
