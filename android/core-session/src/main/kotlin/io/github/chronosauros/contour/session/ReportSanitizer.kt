package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.WireReplayFormat
import kotlinx.serialization.json.*

/** Project onto the app v2 schema at every level, including reports saved by earlier releases. */
object ReportSanitizer {
    private val controls = Regex("[@\\x60<>\\x00-\\x1f\\x7f-\\x9f\\u061c\\u200b-\\u200f\\u2028-\\u202e\\u2066-\\u2069\\ufeff]")
    private val privateText = Regex("""[\w.+-]+@[\w.-]+|(?:[0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}|(?:https?://|www\.|/Users/|/storage/|/data/|[A-Za-z]:\\)\S+""", RegexOption.IGNORE_CASE)
    private val hex = Regex("[0-9A-Fa-f ]*")
    private val token = Regex("[A-Za-z0-9_-]{1,32}")

    private fun clean(text: String, limit: Int) = text.replace(privateText, "").replace(controls, "")
        .take(limit).dropLastWhile { it.isHighSurrogate() }

    private class Fields(val obj: JsonObject, val out: JsonObjectBuilder) {
        fun numbers(vararg keys: String) {
            for (key in keys) {
                val value = obj[key] as? JsonPrimitive ?: continue
                if (!value.isString && (value == JsonNull || value.booleanOrNull != null ||
                        value.doubleOrNull?.isFinite() == true)) out.put(key, value)
            }
        }

        fun text(limit: Int, vararg keys: String) {
            for (key in keys) {
                val v = obj[key] as? JsonPrimitive ?: continue
                if (!v.isString) continue
                val s = clean(v.content, limit)
                if (s.isNotBlank() || key == "name") out.put(key, s)
            }
        }

        fun bytes(vararg keys: String) {
            for (key in keys) {
                val v = obj[key] as? JsonPrimitive ?: continue
                require(v.isString && hex.matches(v.content))
                out.put(key, v)
            }
        }

        fun child(key: String, block: Fields.() -> Unit) {
            when (val v = obj[key]) {
                JsonNull -> out.put(key, JsonNull)
                is JsonObject -> out.put(key, project(v, block))
                else -> Unit
            }
        }

        fun list(key: String, block: Fields.() -> Unit) {
            val values = obj[key] as? JsonArray ?: return
            out.put(key, JsonArray(values.map { project(it.jsonObject, block) }))
        }

        fun band() {
            numbers("i", "f", "g", "q", "enabled")
            text(32, "type")
        }

        fun frame(replay: Boolean) {
            bytes("tx", "rx")
            val op = obj["op"]?.jsonPrimitive?.content
            if (replay) require(op != null && token.matches(op) && "mode" in obj)
            if (op != null && token.matches(op)) out.put("op", op)
            if (!replay) return
            require("tx" in obj || "rx" in obj)
            for (key in listOf("mode", "dir", "transport")) {
                val value = obj[key] ?: continue
                require(value.jsonPrimitive.isString && token.matches(value.jsonPrimitive.content))
                out.put(key, value)
            }
            numbers("gapMs", "elapsedMs", "reportId")
        }
    }

    private fun project(obj: JsonObject, block: Fields.() -> Unit) =
        buildJsonObject { Fields(obj, this).block() }

    fun sanitize(report: JsonObject): JsonObject = project(report) {
        require(obj["v"] == JsonPrimitive(2) && obj["src"] == JsonPrimitive("app"))
        numbers("v")
        text(3, "src")
        child("trial") {
            numbers("build", "sendBuild", "coldBuild", "slot")
            text(32, "ver", "sendFw", "coldFw")
            bytes("unit", "attempt", "before", "test", "back", "restore", "restored", "sendUnit", "coldUnit")
            text(8, "unitCheck")
        }
        child("usb") {
            text(4, "vid", "pid")
            text(64, "name", "maker", "eqControl")
            text(8, "bcd")
            list("ifaces") {
                numbers("n", "alt", "cls", "sub", "pro")
                list("eps") { text(4, "a", "t", "d"); numbers("m") }
            }
            list("hid") { numbers("i"); bytes("desc") }
        }
        child("probe") {
            text(32, "family", "firmware")
            numbers("slot", "preampDb", "bandCount")
            child("slot") { numbers("index") }
            list("bands") { band() }
            list("frames") { frame(false) }
            (obj["notes"] as? JsonArray)?.let { notes ->
                out.put("notes", JsonArray(notes.mapNotNull {
                    (it as? JsonPrimitive)?.takeIf { v -> v.isString }?.let { v ->
                        clean(v.content, 120).takeIf(String::isNotBlank)?.let(::JsonPrimitive)
                    }
                }.take(8)))
            }
        }
        child("verify") {
            text(32, "status")
            child("testBand") { band() }
            numbers("readbackMatch", "replugTested", "persistedAfterReplug", "restoredMatch")
        }
        child("replug") {
            numbers("kept")
            for (key in listOf("sent", "after")) child(key) {
                numbers("slot", "preampDb")
                list("bands") { band() }
            }
            text(120, "note")
        }
        child("answers") { text(80, "model", "makerApp"); text(4, "tone") }
        child("env") {
            text(80, "phone")
            text(16, "android", "channel")
            text(24, "app")
            text(32, "ver")
            numbers("sdk")
        }
        child("replay") {
            require(obj["format"] == JsonPrimitive(WireReplayFormat.FORMAT) && obj["frames"] is JsonArray)
            out.put("format", WireReplayFormat.FORMAT)
            list("frames") { frame(true) }
        }
    }
}
