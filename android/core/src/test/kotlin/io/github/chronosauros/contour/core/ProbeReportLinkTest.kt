package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64
import java.util.zip.Inflater
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The link of SEND REPORT built from a full 10-band read ([UnknownReport], what the app's `DeviceReport.link` calls): at most 6000 characters, the bands intact, and (the second half of the check, in
 * Node) accepted by the page's own `validateReport` and `decodeFragment` of `docs/shared/webhid-probe.js`. The test writes the link to `-Dcontour.probeLinkOut` (the Gradle test task sets it to
 * `<core build dir>/probe-link/link.txt`); then
 *
 *     node android/tools/catalog/gen_probe_golden.mjs --check-link <that file>
 *
 * decodes it with the page's code and prints the length, the family and the band count (exit 1 if the page would refuse it).
 */
class ProbeReportLinkTest {
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    /** The read of the golden WalkPlay device with ten bands, replayed from the fixture (the answers by the frame asked). */
    private fun tenBandRead(): Pair<UnknownProbe.Plan, UnknownRead.Result> {
        val text = requireNotNull(javaClass.getResourceAsStream("/probe/golden-read.json")).bufferedReader().readText()
        val sc = Json.parseToJsonElement(text).jsonObject.getValue("scenarios").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == "walkplay-micro-10-bands" }
        val answers = sc.getValue("exchanges").jsonArray.associate { e -> e.jsonObject.getValue("tx").jsonPrimitive.content to e.jsonObject.getValue("rx").takeIf { it !is JsonNull }?.jsonPrimitive?.content }
        val plan = assertNotNull(UnknownProbe.plan(0x3302, listOf(UnknownProbe.Hid(3, unhex(sc.getValue("descriptor").jsonPrimitive.content))), false))
        val port = object : ProbePort {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? =
                answers[wire.copyOfRange(1, wire.size).joinToString(" ") { "%02X".format(it) }]?.let(::unhex)?.takeIf(match)
        }
        return plan to UnknownRead.read(plan, port)
    }

    private fun inflate(fragment: String): String {
        val raw = Base64.getUrlDecoder().decode(fragment.substringAfter("&d="))
        val inflater = Inflater(true)
        inflater.setInput(raw)
        val out = ByteArray(1 shl 18)
        val n = inflater.inflate(out)
        inflater.end()
        return String(out, 0, n, Charsets.UTF_8)
    }

    @Test fun `the report of an added DAC after unplugging says replugTested and persistedAfterReplug, and the design-rate note goes into the notes`() {
        val (plan, read) = tenBandRead()
        val usb = UnknownReport.Usb(0x3302, 0x4362, "Truthear KEYX", "Truthear Co.", "1.00", "HID", emptyList())
        val env = UnknownReport.Env("Google Pixel 9 Pro", "16", 36, "1.8.6", "perf")
        val test = UnknownTest.Outcome(UnknownTest.Status.PASSED, true, true, null, false)
        val payload = UnknownReport.payload(usb, env, UnknownProbe.Outcome(emptyList(), plan, read), 0, test, UnknownReport.rateNote(0x31B2, 0x0113, "Kiwi Ears AD1 Pro")).toString()
        val before = Json.parseToJsonElement(payload).jsonObject.getValue("verify").jsonObject
        assertEquals("false", before.getValue("replugTested").jsonPrimitive.content)
        assertTrue(Json.parseToJsonElement(payload).jsonObject.getValue("probe").jsonObject.getValue("notes").jsonArray.any { it.jsonPrimitive.content == "design rate 48000 Hz: measured on this product id" })
        for (kept in listOf(true, false)) {
            val v = requireNotNull(io.github.chronosauros.contour.core.native.withReplugResult(payload, kept)).getValue("verify").jsonObject
            assertEquals("true", v.getValue("replugTested").jsonPrimitive.content)
            assertEquals(kept.toString(), v.getValue("persistedAfterReplug").jsonPrimitive.content)
            assertEquals("passed", v.getValue("status").jsonPrimitive.content, "the rest of the verdict stays")
        }
    }

    @Test fun `the link of a full 10-band read is at most 6000 characters, keeps every band, and is written for the page's own validateReport`() {
        val (plan, read) = tenBandRead()
        assertEquals(10, read.bands.size)
        assertTrue(read.complete)
        // a real-looking 512-byte report descriptor (not repeating, so its compressed size is honest), a phone's worth of interfaces
        val descriptor = Random(20261202).nextBytes(UnknownProbe.MAX_DESCRIPTOR_BYTES)
        val usb = UnknownReport.Usb(
            0x3302, 0x4362, "Truthear KEYX", "Truthear Co.", "1.00", "HID · 64-byte reports",
            (0 until 10).map { UnknownReport.Interface(it, it % 3, if (it == 9) 3 else 1, 2, 0, listOf(UnknownReport.Endpoint(0x81 + it, 1, true, 96 + it), UnknownReport.Endpoint(0x07, 1, false, 776))) },
        )
        val env = UnknownReport.Env("Google Pixel 9 Pro", "16", 36, "1.8.6", "perf")
        val base = "https://contoureq.app/add/"
        val chip = UnknownProbe.Outcome(listOf(UnknownProbe.Hid(plan.interfaceId, descriptor)), plan, read)
        val link = UnknownReport.link(base, usb, env, chip)
        println("probe link: ${link.length} characters (fragment ${link.length - base.length}), 10 bands, ${read.frames.size} frames, 512-byte descriptor")
        assertTrue(link.length <= UnknownReport.LINK_MAX, "link is ${link.length}")
        assertTrue(link.startsWith("$base#v=2&d="))

        // the report as the page will read it: the descriptor whole, every band, the frames, the slot, the preamp
        val json = Json.parseToJsonElement(inflate(link.substring(base.length))).jsonObject
        val probe = json.getValue("probe").jsonObject
        assertEquals(10, probe.getValue("bands").jsonArray.size)
        assertEquals(10, probe.getValue("bandCount").jsonPrimitive.content.toInt())
        assertEquals("WalkPlay", probe.getValue("family").jsonPrimitive.content)
        assertEquals("0.2", probe.getValue("firmware").jsonPrimitive.content)
        assertEquals("Custom", probe.getValue("slot").jsonObject.getValue("label").jsonPrimitive.content)
        assertEquals(read.frames.size, probe.getValue("frames").jsonArray.size)
        assertEquals(descriptor.size, json.getValue("usb").jsonObject.getValue("hid").jsonArray[0].jsonObject.getValue("desc").jsonPrimitive.content.split(" ").size)

        // the worst case: eight 512-byte descriptors, sixteen interfaces of eight endpoints, 64 frames of 64 random bytes each way, long notes: shrunk, the bands never
        val rnd = Random(7)
        val fat = UnknownRead.Result(
            read.family, read.vid, true, read.firmware, read.slot, read.slotLabel, read.preampDb, 200, read.bands + UnknownRead.Band(10, "TYPE_9", 100, 5000.0, 2.0e7, true), true, read.backup,
            List(64) { UnknownRead.Frame("BAND$it", rnd.nextBytes(63), rnd.nextBytes(63)) }, List(7) { "n".repeat(120) },
        )
        val fatUsb = UnknownReport.Usb(
            0x3302, 0x4362, "x".repeat(64), "y".repeat(64), "1.00", "HID · 64-byte reports",
            (0 until 16).map { UnknownReport.Interface(it, 0, 1, 2, 0, List(8) { e -> UnknownReport.Endpoint(0x81 + e, 1, true, rnd.nextInt(1000)) }) },
        )
        val fatChip = UnknownProbe.Outcome(List(8) { UnknownProbe.Hid(it, rnd.nextBytes(512)) }, plan, fat)
        // App delivery must retain even the last padding byte and exchanges past the legacy link cap.
        val complete = UnknownRead.Result(
            fat.family, fat.vid, true, fat.firmware, fat.slot, fat.slotLabel, fat.preampDb, fat.bandCount,
            fat.bands, true, fat.backup, List(120) { UnknownRead.Frame("READ", rnd.nextBytes(64), ByteArray(64)) },
            fat.notes,
        )
        val full = UnknownReport.fullPayload(fatUsb, env, UnknownProbe.Outcome(emptyList(), plan, complete), null, null)
        val frames = full.getValue("probe").jsonObject.getValue("frames").jsonArray
        assertEquals(120, frames.size)
        assertEquals(UnknownReport.hex(complete.frames.last().tx), frames.last().jsonObject.getValue("tx").jsonPrimitive.content)
        assertEquals(UnknownReport.hex(ByteArray(64)), frames.last().jsonObject.getValue("rx").jsonPrimitive.content)

        val fatLink = UnknownReport.link(base, fatUsb, env, fatChip)
        assertTrue(fatLink.length <= UnknownReport.LINK_MAX, "worst case link is ${fatLink.length}")
        val fatProbe = Json.parseToJsonElement(inflate(fatLink.substring(base.length))).jsonObject.getValue("probe").jsonObject
        assertEquals(11, fatProbe.getValue("bands").jsonArray.size)
        // numbers the page would refuse (a band of 5000 dB, a count of 200) are clamped or left out, with a note, so the report stays one the page accepts
        assertEquals(1000.0, fatProbe.getValue("bands").jsonArray[10].jsonObject.getValue("g").jsonPrimitive.content.toDouble())
        assertTrue("bandCount" !in fatProbe)
        assertTrue(fatProbe.getValue("notes").jsonArray.any { "range" in it.jsonPrimitive.content })

        // for the page's own code, in Node: node android/tools/catalog/gen_probe_golden.mjs --check-link <file>
        System.getProperty("contour.probeLinkOut")?.let { path ->
            File(path).also { it.parentFile.mkdirs() }.writeText(link + "\n")
            println("probe link written to $path")
        }
    }
}
