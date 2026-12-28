package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Kotlin full read ([UnknownRead]) against the JavaScript contract: `android/tools/catalog/gen_probe_golden.mjs` runs `probeDevice` of `docs/shared/webhid-probe.js` against simulated devices
 * and writes `src/test/resources/probe/golden-read.json` (every report the JS driver sent, retries included, what the device answered, the frames, the decoded EQ and the raw backup). Here a fake
 * port replays that device to the Kotlin driver and compares: the same reports in the same order (byte for byte), the same frames, bands, slot, preamp, `complete` and backup. The scenarios:
 * all five families (WalkPlay on VID 0x3302 and on Moondrop's 0x35D8, KT Micro, FiiO with 14 bands and on its bypass slot, Moondrop gen 1, Synaptics CAPE with bands and with an error to every EQ read), a band of unknown type, a band at 0 Hz, one silent device
 * per transport and the partial answers (KT bands silent, WalkPlay without a preamp, Moondrop pre-gain silent so the preamp read follows, FiiO silent on the count, the preamp or band 5, a gen-1 band silent). When the JS drivers change, run the generator again and review the diff of the fixture.
 */
class ProbeGoldenTest {
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    private class Exchange(val tx: ByteArray, val rx: ByteArray?)

    /** Both numbers equal as numbers (JS writes -3, Kotlin -3.0), everything else as it is. */
    private fun same(a: JsonElement, b: JsonElement): Boolean = when {
        a is JsonNull || b is JsonNull -> a is JsonNull && b is JsonNull
        a is JsonPrimitive && b is JsonPrimitive ->
            if (!a.isString && !b.isString && a.contentOrNull != "true" && a.contentOrNull != "false") a.double == b.double else a == b
        a is JsonArray && b is JsonArray -> a.size == b.size && a.indices.all { same(a[it], b[it]) }
        a is JsonObject && b is JsonObject -> a.keys == b.keys && a.keys.all { same(a.getValue(it), b.getValue(it)) }
        else -> false
    }

    private fun nullable(v: Int?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
    private fun nullable(v: String?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
    private fun nullable(v: Double?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
    private fun ints(l: List<Int>) = buildJsonArray { l.forEach { add(JsonPrimitive(it)) } }

    /** The backup of the Kotlin read in the shape of the JavaScript's `backupSnapshot`. */
    private fun backupJson(family: String, b: UnknownRead.Backup, complete: Boolean): JsonObject = buildJsonObject {
        put("family", family)
        put("vid", b.vid)
        when (b) {
            is UnknownRead.Ru3Backup -> error("the page has no Cayin RU3 read")
            is UnknownRead.WalkPlayBackup -> {
                put("slot", nullable(b.slot)); put("firmware", nullable(b.firmware)); put("preampDb", nullable(b.preampDb))
                put("bands", buildJsonArray { b.bands.forEach { (i, raw) -> add(buildJsonObject { put("i", i); put("raw", ints(raw.map { it.toInt() and 255 })) }) } })
            }
            is UnknownRead.KtBackup -> {
                put("firmware", nullable(b.firmware))
                put("registers", buildJsonArray { b.registers.forEach { (reg, v) -> add(buildJsonObject { put("reg", reg); put("value", ints(v)) }) } })
            }
            is UnknownRead.FiioBackup -> {
                put("slot", b.slot); put("count", b.count); put("preampTenths", nullable(b.preampTenths))
                put("bands", buildJsonArray { b.bands.forEach { add(buildJsonObject { put("i", it.i); put("gainTenths", it.gainTenths); put("freq", it.freq); put("qHundredths", it.qHundredths); put("type", it.type) }) } })
            }
            is UnknownRead.Gen1Backup -> {
                put("slot", nullable(b.slot))
                put("bands", buildJsonArray { b.bands.forEach { add(buildJsonObject { put("i", it.i); put("freq", it.freq); put("qRaw", it.qRaw); put("type", it.type); put("gainDb", it.gainDb) }) } })
            }
        }
        put("complete", complete)
    }

    @Test fun `the Kotlin drivers send the same reports in the same order as the JS drivers and decode the same EQ, for all five families, a silent device and a partial answer`() {
        val text = requireNotNull(javaClass.getResourceAsStream("/probe/golden-read.json")) { "golden-read.json missing: run android/tools/catalog/gen_probe_golden.mjs" }.bufferedReader().readText()
        val scenarios = Json.parseToJsonElement(text).jsonObject.getValue("scenarios").jsonArray
        assertTrue(scenarios.size >= 9)
        val families = LinkedHashSet<String>()
        var compared = 0
        var retries = 0
        val differences = ArrayList<String>()

        for (sc in scenarios.map { it.jsonObject }) {
            val name = sc.getValue("name").jsonPrimitive.content
            val vid = sc.getValue("vid").jsonPrimitive.int
            val plan = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, unhex(sc.getValue("descriptor").jsonPrimitive.content))), false, sc.getValue("pid").jsonPrimitive.int, capeRead = true), "$name: the gate")
            assertEquals(sc.getValue("family").jsonPrimitive.content, plan.family.label, name)
            families += plan.family.label
            val exchanges = sc.getValue("exchanges").jsonArray.map { e ->
                Exchange(unhex(e.jsonObject.getValue("tx").jsonPrimitive.content), e.jsonObject.getValue("rx").takeIf { it !is JsonNull }?.jsonPrimitive?.content?.let(::unhex))
            }

            // the device: the JS device's own answers, in the order the JS driver asked
            var next = 0
            val port = object : ProbePort {
                override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                    assertEquals(plan.outputRawBytes, wire.size, "$name: the report is padded to the descriptor's Output size")
                    val data = wire.copyOfRange(1, wire.size)
                    val expected = exchanges.getOrNull(next)
                    next++
                    if (expected == null || !expected.tx.contentEquals(data)) {
                        differences += "$name #${next - 1}: sent ${UnknownRead.hex(data)}, the JS sent ${expected?.let { UnknownRead.hex(it.tx) } ?: "nothing"}"
                        return null
                    }
                    compared++
                    return expected.rx?.takeIf(match) ?: run { if (expected.rx != null) differences += "$name #${next - 1}: the reply is not accepted"; null }
                }
            }
            val r = UnknownRead.read(plan, port)
            if (next != exchanges.size) differences += "$name: sent $next reports, the JS sent ${exchanges.size}"
            retries += exchanges.zipWithNext().count { (a, b) -> a.tx.contentEquals(b.tx) }

            // the frames of the report
            val frames = sc.getValue("frames").jsonArray.map { it.jsonObject }
            assertEquals(frames.size, r.frames.size, "$name: frames")
            frames.forEachIndexed { k, f ->
                assertEquals(f.getValue("op").jsonPrimitive.content, r.frames[k].op, "$name frame $k op")
                assertEquals(f.getValue("tx").jsonPrimitive.content, r.frames[k].txHex, "$name frame $k tx")
                assertEquals(f.getValue("rx").jsonPrimitive.content, r.frames[k].rxHex, "$name frame $k rx")
            }

            // the decoded EQ
            val read = sc.getValue("read").jsonObject
            assertEquals(read.getValue("answered").jsonPrimitive.boolean, r.answered, "$name answered")
            assertEquals(read.getValue("complete").jsonPrimitive.boolean, r.complete, "$name complete")
            assertEquals(read.getValue("firmware").takeIf { it !is JsonNull }?.jsonPrimitive?.content, r.firmware, "$name firmware")
            val slot = read.getValue("slot").takeIf { it !is JsonNull }?.jsonObject
            assertEquals(slot?.getValue("index")?.jsonPrimitive?.int, r.slot, "$name slot")
            assertEquals(slot?.get("label")?.takeIf { it !is JsonNull }?.jsonPrimitive?.content, r.slotLabel, "$name slot label")
            assertEquals(read.getValue("preampDb").takeIf { it !is JsonNull }?.jsonPrimitive?.double, r.preampDb, "$name preamp")
            assertEquals(read.getValue("bandCount").takeIf { it !is JsonNull }?.jsonPrimitive?.int, r.bandCount, "$name band count")
            val bands = read.getValue("bands").jsonArray.map { it.jsonObject }
            assertEquals(bands.size, r.bands.size, "$name bands")
            bands.forEachIndexed { k, b ->
                val got = r.bands[k]
                assertEquals(b.getValue("i").jsonPrimitive.int, got.i, "$name band $k index")
                assertEquals(b.getValue("type").jsonPrimitive.content, got.type, "$name band $k type")
                assertEquals(b.getValue("f").jsonPrimitive.double, got.f.toDouble(), "$name band $k frequency")
                assertEquals(b.getValue("g").jsonPrimitive.double, got.g, 1e-9, "$name band $k gain")
                assertEquals(b.getValue("q").jsonPrimitive.double, got.q, 1e-9, "$name band $k Q")
                assertEquals(b.getValue("enabled").jsonPrimitive.boolean, got.enabled, "$name band $k enabled")
            }
            // what the JS says in its notes the Kotlin read says too (it may add the first silence)
            read.getValue("notes").jsonArray.forEach { n -> assertTrue(n.jsonPrimitive.content in r.notes, "$name: note ${n.jsonPrimitive.content} in ${r.notes}") }

            // the raw backup a restore needs
            val backup = sc.getValue("backup")
            if (backup is JsonNull) assertEquals(null, r.backup, "$name: no backup while nothing answered")
            else {
                val b = assertNotNull(r.backup, "$name: backup")
                val mine = backupJson(plan.family.label, b, r.complete)
                if (!same(mine, backup)) differences += "$name: backup differs\n  kotlin $mine\n  js     $backup"
            }
        }

        println("probe golden: ${families.size} families (${families.joinToString()}), ${scenarios.size} devices, $compared reports compared byte for byte ($retries of them retries of a silent frame), ${differences.size} differences")
        assertTrue(differences.isEmpty(), differences.joinToString("\n"))
        assertEquals(setOf("WalkPlay", "KT Micro", "FiiO", "Moondrop gen 1", "Synaptics CAPE"), families)
    }
}
