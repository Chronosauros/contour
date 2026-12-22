package io.github.chronosauros.contour.device

import kotlinx.serialization.json.*

/** Payloads exclude the HID ID, which is an independent field even for an empty payload. */
object WireReplayFormat {
    const val FORMAT = "contour-replay-v1"

    fun encode(entries: List<LogEntry>) = buildJsonObject {
        put("format", FORMAT)
        put("frames", buildJsonArray {
            for (raw in entries) add(buildJsonObject {
                val entry = raw.forReport()
                put("op", entry.op.name)
                put("mode", entry.mode.name)
                put("transport", entry.transport.name)
                entry.reportId?.let { put("reportId", it) }
                put("dir", entry.direction.name)
                put(entry.direction.name.lowercase(), entry.hex)
                put("gapMs", entry.gapMs)
            })
        })
    }

    fun decode(replay: JsonObject): List<LogEntry> {
        require(replay.getValue("format") == JsonPrimitive(FORMAT))
        return replay.getValue("frames").jsonArray.map { element ->
            val frame = element.jsonObject
            fun field(key: String) = frame.getValue(key).jsonPrimitive
            val direction = WireDirection.valueOf(field("dir").content)
            val payload = field(direction.name.lowercase())
            require(payload.isString && payload.content.length % 2 == 0 &&
                payload.content.all { it in '0'..'9' || it in 'A'..'F' })
            val id = frame["reportId"]?.jsonPrimitive?.let { require(!it.isString && it.int in 0..255); it.int }
            val gap = field("gapMs")
            require(!gap.isString && gap.long >= 0)
            LogEntry(direction, TransportKind.valueOf(field("transport").content), id, payload.content,
                FrameClass.valueOf(field("op").content), WireMode.valueOf(field("mode").content), gap.long)
        }
    }
}
