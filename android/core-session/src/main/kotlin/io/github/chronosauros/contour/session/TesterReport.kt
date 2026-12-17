package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.WireReplayFormat
import io.github.chronosauros.contour.device.WireRingLog
import kotlinx.serialization.json.*

object TesterReport {
    const val LINK_MAX = 6000

    sealed interface Delivery {
        data class Url(val url: String) : Delivery
        class File internal constructor(val fileName: String, val sanitizedJson: String, val uploadUrl: String) : Delivery
    }

    /** The platform provides its existing raw-deflate v2 encoder. Never shrink to fit a URL. */
    fun deliver(base: String, report: JsonObject, log: WireRingLog? = null,
                fragment: (JsonObject) -> String): Delivery {
        val safe = ReportSanitizer.sanitize(report)
        val usb = safe.getValue("usb").jsonObject
        fun id(key: String) = usb.getValue(key).jsonPrimitive.content.also {
            require(Regex("[0-9A-Fa-f]{4}").matches(it))
        }
        val name = "contour-report-${id("vid")}-${id("pid")}.json"
        val probe = safe.getValue("probe").jsonObject
        val frames = probe.getValue("frames").jsonArray
        val replays = listOfNotNull(safe["replay"] as? JsonObject, log?.replay())
        // Legacy readers enforce 64 exchanges, 64 bytes per side. Move the entire
        // sequence to replay if it does not fit, without duplicating it in probe.
        val move = frames.size > 64 || frames.any { frame ->
            listOf("tx", "rx").any { frame.jsonObject.getValue(it).jsonPrimitive.content.length > 191 }
        }
        if (!move && replays.isEmpty()) {
            val url = base + fragment(safe)
            if (url.length <= LINK_MAX) return Delivery.Url(url)
        }
        val file = buildJsonObject {
            for ((key, value) in safe) if (key != "replay") put(key, value)
            if (move) put("probe", JsonObject(probe + ("frames" to JsonArray(emptyList()))))
            if (move || replays.isNotEmpty()) put("replay", buildJsonObject {
                put("format", WireReplayFormat.FORMAT)
                put("frames", buildJsonArray {
                    if (move) for (frame in frames) add(buildJsonObject {
                        put("op", frame.jsonObject["op"] ?: JsonPrimitive("READ"))
                        put("mode", "READ_ONLY")
                        for (key in listOf("tx", "rx"))
                            put(key, frame.jsonObject.getValue(key).jsonPrimitive.content.replace(" ", ""))
                    })
                    for (replay in replays) replay.getValue("frames").jsonArray.forEach { add(it) }
                })
            })
        }
        return Delivery.File(name, file.toString(), "$base?upload=1")
    }
}
