package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.core.FilterType
import kotlin.io.path.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class RecordV2CatalogTest {
    private val devices = Path(requireNotNull(System.getProperty("contour.repoRoot")), "devices")
    private val families = mapOf(
        FamilyId.WALKPLAY to listOf("aful-ember-01", "crinear-protocol-max", "crinear-protocol-micro",
            "epz-tp65", "hi-max", "letshuoer-lc01", "moondrop-echo-a", "nicehck-octave",
            "tanchjim-space-ii", "trn-black-pearl", "truthear-keyx"),
        FamilyId.MOONDROP to listOf("moondrop-dawn-pro-2", "moondrop-freedsp-mini"),
        FamilyId.FIIO to listOf("fiio-air-link", "fiio-ja11", "fiio-jiezi", "fiio-k13-r2r", "fiio-ka15",
            "snowsky-melody", "snowsky-retro-nano", "snowsky-tiny-a"),
        FamilyId.KTMICRO to listOf("jcally-jm12", "jcally-pj3", "kiwi-ears-ad1", "kiwi-ears-ad1-pro",
            "kiwi-ears-allegro-mini", "moondrop-chu-ii-dsp"),
        FamilyId.FOSI to listOf("fosi-audio-ds3"),
        FamilyId.MOONDROP_GEN1 to listOf("moondrop-dusk", "moondrop-may"),
    )

    private fun source(id: String) = devices.resolve("$id.json").readText()
    private fun load(id: String) = RecordV2Loader.load(source(id), id)

    @Test fun migratedCatalog() {
        val templates = mutableListOf<String>()
        val ids = mutableSetOf<String>()
        val sourceTemplates = mutableListOf<String>()
        fun collect(path: String, node: JsonElement) {
            when (node) {
                is JsonObject -> {
                    if (node["origin"] == JsonPrimitive("unverified_template")) sourceTemplates += path
                    node.forEach { (key, value) -> collect("$path.$key", value) }
                }
                is JsonArray -> node.forEachIndexed { index, value -> collect("$path[$index]", value) }
                else -> Unit
            }
        }
        for ((family, models) in families) for (id in models) {
            val record = load(id)
            assertTrue(ids.add(record.id))
            assertEquals(family, record.family)
            assertEquals(if (id == "jcally-pj3") Stage.BETA else Stage.STABLE, record.stage, id)
            val report = RecordV2Validator.validate(record)
            assertTrue(report.isValid, report.errors.toString())
            val raw = Json.parseToJsonElement(source(id)).jsonObject
            for (key in listOf("peqModel", "settingsModel")) collect("$id.$key", raw.getValue(key))
            templates += report.unverifiedFields.map {
                "$id." + it.replaceFirst("peq.", "peqModel.").replaceFirst("settings[", "settingsModel[")
            }
            assertEquals(record.stage, record.transports.first().stage)
            assertFalse(record.transports.first().readOnly, id)
            assertEquals(record, Json.decodeFromString<DeviceRecord>(RecordV2Loader.export(source(id))))
        }
        assertEquals(30, ids.size)
        assertEquals(devices.listDirectoryEntries("*.json").map { it.nameWithoutExtension }.toSet(), ids)
        assertEquals(sourceTemplates.sorted(), templates.sorted())
        // Local acceptance runs supply the G1 log. The public build has no private gate script.
        System.getenv("CONTOUR_G1_LOG")?.let { log ->
            val prefix = "G1.V2 unverified_template: "
            val fields = Path(log).readText().lines().filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
            assertEquals(fields, templates.sorted(), "G1.V2 template paths")
            println("G1.V2 matches all ${fields.size} Kotlin paths")
        }
        println("Validated ${ids.size} records, ${templates.size} unverified_template fields")
        templates.sorted().forEach { println("unverified_template: $it") }
    }

    @Test fun usbIdentitiesAndSlotOwnership() {
        for ((id, pid) in mapOf("fiio-ja11" to 0x0101, "fiio-jiezi" to 0x0150, "fiio-ka15" to 0x0103)) {
            val alternate = load(id).transports.single().altIds.single()
            assertEquals(pid, alternate.pid)
            assertEquals(id != "fiio-ka15", alternate.readOnly)
        }
        val ja11 = load("fiio-ja11")
        assertEquals(WriteMode.SAVE_DISCONNECTS, ja11.persistence.writeMode)
        assertEquals(setOf(3), ja11.slots.user)
        assertEquals(setOf(0, 1, 2), ja11.slots.stock)
        assertEquals(setOf(4), ja11.slots.bypass)
        val ds3 = load("fosi-audio-ds3")
        val alternate = ds3.transports.single().altIds.single()
        assertEquals(0x20B1 to 0x80D5, alternate.vid to alternate.pid)
        assertEquals(WriteMode.AUTO_COMMIT, ds3.persistence.writeMode)
        assertTrue(ds3.settings.single { it.id == "usb-mode" }.reconnectsAfterWrite)
        val may = load("moondrop-may").transports.single()
        assertEquals(Stage.STABLE, may.stage)
        assertFalse(may.readOnly)
        val dusk = load("moondrop-dusk")
        assertEquals(setOf("no-write"), dusk.transports.single().platformLimits["web"])
        assertEquals(DspExecution.COEFFICIENTS, dusk.peq.acoustic.dspExecution.value)
    }

    @Test fun independentTransportsAndPolicies() {
        val retro = load("snowsky-retro-nano")
        assertEquals(listOf(TransportKind.USB_HID, TransportKind.BT_RFCOMM), retro.transports.map { it.kind })
        assertTrue(retro.transports.all { it.stage == Stage.STABLE })
        assertEquals(1000, retro.transports.last().idleCloseMs)
        assertTrue(FilterType.ALL_PASS in retro.peq.stored.types.value)
        assertTrue(retro.peq.stored.preampWholeDb!!.value)
        val melody = load("snowsky-melody").peq
        assertEquals(setOf("stored.gainDb", "stored.shelfQ"),
            melody.appPolicy.filter { it.decidedAt == "2026-12-15" }.map { it.key }.toSet())
        assertEquals(LimitOrigin.OWNER_POLICY, melody.stored.gainDb.origin)
        assertEquals(RangeBounds(-24.0, 12.0), melody.stored.gainDb.value)
        assertEquals(8.0, melody.stored.shelfQ?.value?.max)
        assertEquals(RangeBounds(-24.0, 0.0, 1.0), melody.stored.preamp?.value)
        assertTrue(load("fiio-k13-r2r").timing.minWriteGapMs >= 300)
    }

    @Test fun ktSettingsAndMeasuredRates() {
        val chu = load("moondrop-chu-ii-dsp")
        assertEquals(10.0, chu.peq.stored.freqHz.value.min)
        assertEquals(setOf(0), chu.slots.user)
        assertTrue(chu.slots.bypass.isEmpty())
        assertEquals(setOf("eq-switch", "global-gain"), chu.settings.map { it.id }.toSet())
        for (setting in chu.settings) {
            assertTrue(setting.storedWritable.value)
            assertEquals(LimitOrigin.READBACK, setting.storedWritable.origin)
            assertFalse(setting.acousticVerified)
        }
        val allegro = load("kiwi-ears-allegro-mini")
        assertEquals(24000.0, allegro.peq.acoustic.designRateHz?.value)
        assertEquals(40.0, allegro.peq.stored.freqHz.value.min)
        assertEquals(LimitOrigin.UNVERIFIED_TEMPLATE, load("kiwi-ears-ad1-pro").peq.acoustic.designRateHz?.origin)
    }

    @Test fun microAndEchoHaveIndependentLimitsAndRamEvidence() {
        val echo = load("moondrop-echo-a")
        assertEquals(Stage.STABLE, echo.stage)
        assertEquals(setOf(0), echo.slots.user)
        assertTrue(echo.slots.stock.isEmpty() && echo.slots.bypass.isEmpty())
        assertEquals(NamesMode.NONE, echo.slots.namesMode)
        assertEquals(AbSpec(RamWriteStatus.UNKNOWN, AbMode.NONE), echo.ab)
        assertEquals(RangeBounds(-30.0, 0.0, 1.0), echo.peq.stored.preamp?.value)
        assertEquals(RangeBounds(20.0, 20000.0), echo.peq.stored.freqHz.value)
        assertEquals(LimitOrigin.UNVERIFIED_TEMPLATE, echo.peq.stored.freqHz.origin)
        assertEquals(LimitOrigin.UNVERIFIED_TEMPLATE, echo.peq.stored.preamp?.origin)
        val micro = load("crinear-protocol-micro")
        assertEquals(null, micro.transports.single().usb?.productName)
        assertEquals(RamWriteStatus.PROVEN, micro.ab.ramWrite)
        assertEquals(AbMode.RAM, micro.ab.mode)
        assertEquals(RangeBounds(-30.0, 6.0, 1.0), micro.peq.stored.preamp?.value)
        assertEquals(LimitOrigin.READBACK, micro.peq.stored.preamp?.origin)
        assertTrue("+0.00 dB" in micro.peq.stored.preamp!!.evidence)
        for (record in listOf(echo, micro)) {
            assertEquals(DspExecution.COEFFICIENTS, record.peq.acoustic.dspExecution.value)
            assertEquals(LimitOrigin.MEASURED, record.peq.acoustic.dspExecution.origin)
            assertEquals(93750.0, record.peq.acoustic.designRateHz?.value)
        }
    }

    @Test fun automaticFlashWritesCannotOfferRamPreview() {
        for (id in listOf("tanchjim-space-ii", "aful-ember-01", "epz-tp65")) {
            val record = load(id)
            assertEquals(WriteMode.AUTO_COMMIT, record.persistence.writeMode)
            assertEquals(RamWriteStatus.DISPROVEN, record.ab.ramWrite)
            assertFalse(record.ab.evidence.isNullOrBlank())
            assertEquals(AbMode.NONE, record.ab.mode)
        }
        val ember = load("aful-ember-01")
        assertEquals(setOf("ember-filter"), ember.transports.single().platformLimits["web"])
        assertTrue(ember.settings.single { it.id == "ember-filter" }.quietAudioRequired)
        assertEquals(0.5, ember.peq.wireEncoding.shelfGainScale?.value)
        assertTrue(ember.peq.wireEncoding.wrapQ30!!.value)
        assertEquals(null, ember.peq.wireEncoding.qShelfFallback)
        val octave = load("nicehck-octave").peq
        assertEquals(LimitOrigin.UNVERIFIED_TEMPLATE, octave.stored.types.origin)
        assertTrue(octave.stored.types.value.containsAll(listOf(FilterType.LOW_SHELF, FilterType.HIGH_SHELF)))
        assertEquals(null, octave.wireEncoding.shelfGainScale)
        assertEquals(null, octave.wireEncoding.wrapQ30)
        assertEquals(DspExecution.UNKNOWN, octave.acoustic.dspExecution.value)
    }

    @Test fun shelfFallbackAndScaledCeilingsAreModelSpecific() {
        val max = load("crinear-protocol-max")
        val space = load("tanchjim-space-ii")
        val trn = load("trn-black-pearl")
        val dawn = load("moondrop-dawn-pro-2")
        for (record in listOf(max, space, trn, dawn)) {
            val wire = record.peq.wireEncoding
            assertEquals(true, wire.wrapQ30?.value)
            assertEquals(kotlin.math.sqrt(2.0), wire.shelfQScale?.value)
            assertEquals(record == max, wire.qHighShelfFallback?.value == true)
            assertEquals(record != max, wire.qShelfFallback?.value == true)
            val ceiling = if (record == max || record == trn) 8.0 else 10 / kotlin.math.sqrt(2.0)
            assertEquals(ceiling, record.peq.stored.shelfQ?.value?.max)
        }
        assertEquals(RamWriteStatus.UNKNOWN, max.ab.ramWrite)
        assertEquals(AbMode.NONE, max.ab.mode)
        assertEquals(RangeBounds(-12.0, 10.0), trn.peq.stored.gainDb.value)
        for (record in listOf(trn, max)) assertEquals(RangeBounds(-30.0, 0.0, 1.0), record.peq.stored.preamp?.value)
        assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF), trn.peq.stored.types.value)
        assertEquals(setOf(7, 9), dawn.slots.user)
        assertEquals(mapOf("eq-index" to false, "global-gain" to false, "pre-gain" to true),
            dawn.settings.associate { it.id to it.storedWritable.value })
        assertEquals(false, dawn.settings.single { it.id == "pre-gain" }.persist)
        val mini = load("moondrop-freedsp-mini")
        assertEquals(setOf(7), mini.slots.user)
        assertTrue(mini.settings.none { it.storedWritable.value })
        assertEquals(-18.0, mini.peq.vendorSpec?.gainDb?.value?.min)
        assertEquals(-12.0, mini.peq.stored.gainDb.value.min)
    }

    private fun reject(path: String, replacement: JsonElement?, message: String) {
        fun replace(obj: JsonObject, keys: List<String>): JsonObject {
            val key = keys.first()
            val old = obj.getValue(key)
            val value = if (keys.size == 1) replacement else replace(old.jsonObject, keys.drop(1))
            return JsonObject(if (value == null) obj - key else obj + (key to value))
        }
        val root = Json.parseToJsonElement(source("fiio-ja11")).jsonObject
        val input = if (path.startsWith("usb.")) {
            // Original 1.9.12 USB copy from 3f7771f3:devices/fiio-ja11.json.
            val original = requireNotNull(javaClass.getResource("/fiio-ja11-1.9.12.json")).readText()
            JsonObject(root + ("usb" to Json.parseToJsonElement(original).jsonObject.getValue("usb")))
        } else root
        val changed = replace(input, path.split('.'))
        val error = assertFailsWith<IllegalArgumentException> { RecordV2Loader.load(changed.toString()) }
        assertTrue(message in error.message.orEmpty(), error.message)
    }

    @Test fun rejectsMissingOrUndeclaredEvidence() {
        reject("peqModel.stored.bands.evidence", JsonPrimitive(" "), "bands.evidence")
        reject("peqModel.stored.bands.origin", JsonPrimitive("unverified_template"), "peq.unknown")
        reject("tested.hardwareProofs", null, "hardwareProofs")
        reject("tested.hardwareProofs", JsonArray(emptyList()), "hardwareProofs")
    }

    @Test fun rejectsInconsistentIdentityAndSlots() {
        reject("usb.pid", JsonPrimitive("0x0101"), "usb/altIds")
        reject("usb.altIds", JsonArray(emptyList()), "usb/altIds")
        reject("slots.stock", null, "stock")
        reject("slots.declaredWritable", JsonArray(emptyList()), "declaredWritable")
        reject("slots.bypass", JsonPrimitive("unknown"), "slots.bypass")
        reject("slots.bypass", JsonPrimitive(3), "overlaps")
        assertFailsWith<IllegalArgumentException> { RecordV2Loader.load(source("fiio-ja11"), "fiio-ka15") }
    }
}
