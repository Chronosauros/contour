package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.devices.GeneratedDevices
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The shared refusal list. A null product name covers just its VID:PID pair. */
class RejectedDevices(json: String) {
    data class Entry(val vid: Int, val pid: Int, val name: String?, val reason: String, val issue: Int)

    internal val entries = Json.parseToJsonElement(json).jsonArray.map { element ->
        val row = element.jsonObject
        val (vid, pid) = row.getValue("usb").jsonPrimitive.content.split(':')
        Entry(vid.toInt(16), pid.toInt(16), row.getValue("name").jsonPrimitive.contentOrNull,
            row.getValue("reason").jsonPrimitive.content, row.getValue("issues").jsonArray.first().jsonPrimitive.int)
    }
    private val byIdentity = entries.associateBy { Triple(it.vid, it.pid, it.name) }

    fun find(vid: Int, pid: Int, name: String?, added: List<AddedDac>): Entry? {
        if (GeneratedDevices.USB_IDS.any { it.matches(vid, pid, name) }) return null
        if (added.any { it.vid == vid && it.pid == pid && it.name == name }) return null
        return byIdentity[Triple(vid, pid, name)] ?: byIdentity[Triple(vid, pid, null)]
    }
}
