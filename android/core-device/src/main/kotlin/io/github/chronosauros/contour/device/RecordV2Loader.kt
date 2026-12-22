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

/** Transitional reader. USB identities come from transports, with legacy copies checked when present. */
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
            val driver = source.required("driver").jsonObject
            val slots = source.required("slots").jsonObject
            require("bluetooth" !in source && "presetBands" !in slots)
            require("presetBands" !in driver || driver["presetBands"] is JsonObject)
            put("driver", driver)
            put("slots", projectSlots(slots))
            put("peq", source.required("peqModel"))
            put("settings", source.required("settingsModel"))
            put("tested", buildJsonObject {
                put("hardwareProofs", source.required("tested").jsonObject.required("hardwareProofs"))
            })
        }
        val record = Json.decodeFromJsonElement<DeviceRecord>(projected)
        require(expectedId == null || record.id == expectedId) { "Expected $expectedId, found ${record.id}" }
        checkUsb(source, record)
        val bt = record.driver["bluetooth"]?.jsonObject
        if (bt != null) {
            require(bt["transport"] == JsonPrimitive("rfcomm") && "notes" !in bt && "tested" !in bt)
        }
        val rfcomm = record.transports.count { it.kind == TransportKind.BT_RFCOMM }
        require(rfcomm == if (bt == null) 0 else 1) {
            "${record.id}: bluetooth requires one RFCOMM transport"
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

    private fun checkUsb(source: JsonObject, record: DeviceRecord) {
        val route = requireNotNull(record.transports.singleOrNull { it.kind == TransportKind.USB_HID }) {
            "${record.id}: expected one USB HID transport"
        }
        require(record.transports.all { it === route || (it.usb == null && it.altIds.isEmpty()) })
        val primary = requireNotNull(route.usb) { "Missing usb-hid.usb" }
        val identities = listOf(primary) + route.altIds
        // The JSON decoder can coerce quoted numbers and booleans. Only legacy IDs accept strings.
        val hid = source.required("transports").jsonArray[record.transports.indexOf(route)].jsonObject
        require(!hid.required("readOnly").jsonPrimitive.isString)
        for (row in listOf(hid.required("usb")) + hid["altIds"]?.jsonArray.orEmpty()) {
            for (key in listOf("vid", "pid", "matchByName", "readOnly")) {
                require(row.jsonObject[key]?.jsonPrimitive?.isString != true) { "Invalid USB $key" }
            }
        }
        require(identities.all { it.vid in 0..65535 && it.pid in 0..65535 })
        require(route.altIds.all { it.matchByName }) { "Alternate USB identity requires matchByName" }
        require(identities.none { it.matchByName && (it.productName.isNullOrBlank() || it.productName == "unknown") }) {
            "Name matching requires usb.productName"
        }

        val usb = source["usb"]?.jsonObject ?: return
        val vid = usbNumber(usb.required("vid").jsonPrimitive.content)
        fun JsonObject.flag(key: String, default: Boolean): Boolean = when (this[key]) {
            null -> default
            JsonPrimitive(true) -> true
            JsonPrimitive(false) -> false
            else -> throw IllegalArgumentException("Invalid usb.$key")
        }
        fun identity(row: JsonObject, alternate: Boolean) = UsbIdSpec(
            vid = row["vid"]?.let { usbNumber(it.jsonPrimitive.content) } ?: vid,
            pid = usbNumber(row.required("pid").jsonPrimitive.content),
            productName = row["productName"]?.let { Json.decodeFromJsonElement<String?>(it) }
                ?.takeUnless { it == "unknown" },
            nameAliases = row["nameAliases"]?.let { Json.decodeFromJsonElement<Set<String>>(it) }.orEmpty(),
            matchByName = row.flag("matchByName", false) || alternate,
            readOnly = !row.flag("writes", true),
        )
        val alternatives = usb["altIds"]?.jsonArray.orEmpty().map {
            require("altIds" !in it.jsonObject)
            identity(it.jsonObject, true)
        }
        require(primary == identity(usb, false) &&
            route.altIds.groupingBy { it }.eachCount() == alternatives.groupingBy { it }.eachCount()) {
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
        require("names" !in slots)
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
            put("namesMode", slots.required("namesMode"))
            slots["labels"]?.takeUnless { it == unknown }?.let { put("labels", it.jsonObject) }
        }
    }
}
