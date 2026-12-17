package io.github.chronosauros.contour.device

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Transitional reader. Identity, driver and slot ownership have a single source in the v1 envelope. */
object RecordV2Loader {
    fun load(text: String, expectedId: String? = null): DeviceRecord {
        val source = Json.parseToJsonElement(text).jsonObject
        val projected = buildJsonObject {
            put("schemaVersion", 2)
            for (key in listOf("id", "name", "vendor", "family", "stage", "addedAt", "transports",
                "persistence", "ab", "timing")) {
                put(key, source.required(key))
            }
            for (key in listOf("shortName", "variant")) source[key]?.let { put(key, it) }
            // Preserve the RFCOMM dialling and register maps for family validation.
            // Evidence and run notes remain in the source envelope.
            val driver = source.required("driver").jsonObject
            val bt = source["bluetooth"] as? JsonObject
            val slots = source.required("slots").jsonObject
            val presets = slots["presetBands"] as? JsonObject
            require("bluetooth" !in driver && "presetBands" !in driver)
            put("driver", buildJsonObject {
                for ((key, value) in driver) put(key, value)
                if (bt != null) put("bluetooth", JsonObject(bt - setOf("notes", "tested")))
                if (presets != null) put("presetBands", presets.required("bands").jsonObject)
            })
            put("slots", projectSlots(slots))
            put("peq", source.required("peqModel"))
            put("settings", source.required("settingsModel"))
            put("tested", buildJsonObject {
                put("hardwareProofs", source.required("tested").jsonObject.required("hardwareProofs"))
            })
        }
        val record = Json.decodeFromJsonElement<DeviceRecord>(projected)
        require(expectedId == null || record.id == expectedId) { "Expected $expectedId, found ${record.id}" }
        checkUsb(source.required("usb").jsonObject, record)
        if (source["bluetooth"]?.jsonObject?.get("transport") == JsonPrimitive("rfcomm")) {
            require(record.transports.count { it.kind == TransportKind.BT_RFCOMM } == 1) {
                "${record.id}: bluetooth requires one RFCOMM transport"
            }
        }
        val report = RecordV2Validator.validate(record)
        require(report.isValid) { "${record.id}: ${report.errors.joinToString()}" }
        return record
    }

    /** Export only the fields of record-v2.schema.json, with defaults omitted. */
    fun export(text: String): String = Json.encodeToString(load(text))

    private fun JsonObject.required(key: String) = requireNotNull(get(key)) { "Missing $key" }

    private fun usbNumber(value: String): Int {
        val number = if (value.startsWith("0x", ignoreCase = true)) value.drop(2).toInt(16) else value.toInt()
        require(number in 0..65535) { "Invalid USB identifier $value" }
        return number
    }

    private fun checkUsb(usb: JsonObject, record: DeviceRecord) {
        val route = requireNotNull(record.transports.singleOrNull { it.kind == TransportKind.USB_HID }) {
            "${record.id}: expected one USB HID transport"
        }
        val vid = usbNumber(usb.required("vid").jsonPrimitive.content)
        fun identity(row: JsonObject, alternate: Boolean) = UsbIdSpec(
            vid = row["vid"]?.let { usbNumber(it.jsonPrimitive.content) } ?: vid,
            pid = usbNumber(row.required("pid").jsonPrimitive.content),
            productName = row["productName"]?.let { Json.decodeFromJsonElement<String?>(it) }
                ?.takeUnless { it == "unknown" },
            nameAliases = row["nameAliases"]?.let { Json.decodeFromJsonElement<Set<String>>(it) }.orEmpty(),
            matchByName = alternate || row["matchByName"] == JsonPrimitive(true),
            readOnly = row["writes"] == JsonPrimitive(false),
        )
        require(listOfNotNull(route.usb).plus(route.altIds).none {
            it.matchByName && it.productName.isNullOrBlank()
        }) { "Name matching requires usb.productName" }
        val alternatives = usb["altIds"]?.jsonArray.orEmpty().map { identity(it.jsonObject, true) }
        require(route.usb == identity(usb, false) && route.altIds.size == alternatives.size &&
            route.altIds.toSet() == alternatives.toSet()) {
            "${record.id}: usb/altIds disagree with transports"
        }
    }

    private fun projectSlots(slots: JsonObject): JsonObject {
        val empty = JsonArray(emptyList())
        val user = slots.required("user")
        val custom = JsonArray(listOf(JsonPrimitive("Custom")))
        val stock = if (user == custom) slots["stock"] ?: empty else slots.required("stock")
        val bypass = slots.required("bypass")
        val unknown = JsonPrimitive("unknown")
        require(bypass != unknown || user == unknown) { "Unknown slots.bypass with declared user slots" }
        val names = when (val value = slots.required("names").jsonPrimitive.content) {
            "unknown" -> "none"
            "device-by-slot", "device-by-index" -> "device"
            else -> value
        }
        // A single named Custom bank has logical index zero. An EQ switch is not a slot.
        // Never synthesize writable indices for an unknown slot map.
        val users = when (user) {
            custom -> JsonArray(listOf(JsonPrimitive(0)))
            unknown -> empty
            else -> user.jsonArray
        }
        slots["declaredWritable"]?.let {
            require(it == user) { "slots.user disagrees with slots.declaredWritable" }
        }
        val bypassSlots = when {
            bypass == JsonNull || bypass == unknown -> empty
            bypass is JsonArray -> bypass
            bypass.jsonPrimitive.isString -> {
                val description = bypass.jsonPrimitive.content
                require(description.startsWith("EQ switch,") || description.startsWith("EQ enable register ")) {
                    "Unexpected slots.bypass description"
                }
                empty
            }
            else -> JsonArray(listOf(bypass))
        }
        return buildJsonObject {
            put("user", users)
            put("stock", if (stock == unknown) empty else stock.jsonArray)
            put("bypass", bypassSlots)
            put("namesMode", names)
            slots["labels"]?.takeUnless { it == unknown }?.let { put("labels", it.jsonObject) }
        }
    }
}
