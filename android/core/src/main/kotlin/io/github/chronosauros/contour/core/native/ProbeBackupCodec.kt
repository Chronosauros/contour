package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.native.UnknownTest.Saved
import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import io.github.chronosauros.contour.family.walkplay.CayinRu3
import kotlinx.serialization.json.*

internal object ProbeBackupCodec {
    private fun ints(l: List<Int>) = buildJsonArray { l.forEach { add(JsonPrimitive(it)) } }
    private fun nullable(v: Int?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
    private fun nullable(v: String?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
    private fun nullable(v: Double?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull

    private fun fiioBank(b: UnknownRead.FiioBackup) = buildJsonObject {
        put("slot", b.slot); put("count", b.count); put("preampTenths", nullable(b.preampTenths))
        put("bands", buildJsonArray { b.bands.forEach { add(buildJsonObject { put("i", it.i); put("gainTenths", it.gainTenths); put("freq", it.freq); put("qHundredths", it.qHundredths); put("type", it.type) }) } })
    }

    fun encode(s: Saved): String = buildJsonObject {
        put("v", 1); put("vid", s.vid); put("pid", s.pid); put("name", s.name); put("family", s.family.name)
        put("originalSlot", nullable(s.originalSlot))
        if (s.slotMoved) put("slotMoved", true)
        // A stale slot byte is never a restore target. Keep the playing bank separate from the writable backup.
        s.discoveryBank?.let { put("discoveryBank", fiioBank(it)) }
        put("backup", when (val b = s.backup) {
            null -> JsonNull
            is UnknownRead.WalkPlayBackup -> buildJsonObject {
                put("slot", nullable(b.slot)); put("firmware", nullable(b.firmware)); put("preampDb", nullable(b.preampDb))
                put("bands", buildJsonArray { b.bands.forEach { (i, raw) -> add(buildJsonObject { put("i", i); put("raw", ints(raw.map { it.toInt() and 255 })) }) } })
            }
            is UnknownRead.KtBackup -> buildJsonObject {
                put("firmware", nullable(b.firmware))
                put("registers", buildJsonArray { b.registers.forEach { (reg, v) -> add(buildJsonObject { put("reg", reg); put("value", ints(v)) }) } })
            }
            is UnknownRead.FiioBackup -> fiioBank(b)
            is UnknownRead.Ru3Backup -> buildJsonObject {
                put("mode", b.mode); put("firmware", nullable(b.firmware))
                put("bands", buildJsonArray { b.bands.forEach { body -> add(ints(body.map { it.toInt() and 255 })) } })
            }
            is UnknownRead.Gen1Backup -> buildJsonObject { put("slot", nullable(b.slot)) }
        })
    }.toString()

    fun decode(o: JsonObject): Saved {
        val family = UnknownProbe.Family.valueOf(o.getValue("family").jsonPrimitive.content)
        val vid = o.getValue("vid").jsonPrimitive.int
        fun JsonElement.intOrNullNN() = if (this is JsonNull) null else jsonPrimitive.int
        fun JsonElement.strOrNull() = if (this is JsonNull) null else jsonPrimitive.contentOrNull
        fun JsonElement.byteValue() = jsonPrimitive.int.also { require(it in 0..255) }
        fun bank(j: JsonObject): UnknownRead.FiioBackup {
            val count = j.getValue("count").jsonPrimitive.int
            val bands = j.getValue("bands").jsonArray.map { e -> e.jsonObject.let {
                UnknownRead.FiioRawBand(it.getValue("i").jsonPrimitive.int, it.getValue("gainTenths").jsonPrimitive.int,
                    it.getValue("freq").jsonPrimitive.int, it.getValue("qHundredths").jsonPrimitive.int, it.getValue("type").byteValue())
            } }
            require(count in 1..UnknownProbe.FIIO_MAX_BANDS && bands.size == count)
            bands.forEachIndexed { index, r ->
                require(r.i == index && r.gainTenths in -32768..32767 && r.freq in 0..65535 && r.qHundredths in 0..65535)
            }
            return UnknownRead.FiioBackup(vid, j.getValue("slot").byteValue(), count, j.getValue("preampTenths").jsonPrimitive.int, bands)
        }
        val b = o.getValue("backup")
        val backup: UnknownRead.Backup? = if (b is JsonNull) null else b.jsonObject.let { j ->
            when (family) {
                // the RU3 carries the WalkPlay label and a backup of its own, told apart by its vendor id
                UnknownProbe.Family.WALKPLAY -> if (vid == CayinRu3.VID) UnknownRead.Ru3Backup(vid, j.getValue("mode").jsonPrimitive.int, j.getValue("firmware").strOrNull(),
                    j.getValue("bands").jsonArray.map { e -> e.jsonArray.map { it.byteValue().toByte() }.toByteArray() })
                else UnknownRead.WalkPlayBackup(vid, j.getValue("slot").intOrNullNN(), j.getValue("firmware").strOrNull(),
                    j.getValue("preampDb").let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull?.toDouble() },
                    j.getValue("bands").jsonArray.map { e -> e.jsonObject.getValue("i").jsonPrimitive.int to e.jsonObject.getValue("raw").jsonArray.map { it.byteValue().toByte() }.toByteArray() })
                UnknownProbe.Family.KT_MICRO -> UnknownRead.KtBackup(vid, j.getValue("firmware").strOrNull(),
                    j.getValue("registers").jsonArray.map { e -> e.jsonObject.getValue("reg").byteValue() to e.jsonObject.getValue("value").jsonArray.map { it.byteValue() }.also { require(it.size == 4) } })
                UnknownProbe.Family.FIIO -> bank(j)
                UnknownProbe.Family.MOONDROP_GEN1, UnknownProbe.Family.SYNAPTICS_CAPE, UnknownProbe.Family.MOONDROP_GEN2_READ -> UnknownRead.Gen1Backup(vid, j.getValue("slot").intOrNullNN(), emptyList())
            }
        }
        val name = o.getValue("name").jsonPrimitive
        require(name.isString)
        val saved = Saved(vid, o.getValue("pid").jsonPrimitive.int, name.content, family, backup, o.getValue("originalSlot").intOrNullNN(),
            o["discoveryBank"]?.let { bank(it.jsonObject) })
        require(backup != null || saved.slotMoved)
        if (backup is UnknownRead.WalkPlayBackup) {
            require(backup.slot != null && backup.bands.isNotEmpty())
            backup.bands.forEachIndexed { index, (i, raw) ->
                require(i == index && raw.size in 36..37)
                if (i == 0 || vid == UnknownProbe.VID_MOONDROP) require(UnknownRead.u(raw[35]) == backup.slot)
            }
        }
        if (backup is UnknownRead.Ru3Backup) {
            require(backup.mode == CayinRu3.CUSTOM_PEQ && backup.bands.size == CayinRu3.BANDS)
            backup.bands.forEachIndexed { i, body ->
                require(body.size == CayinRu3.BODY_BYTES && body[0].toInt() == CayinRu3.CUSTOM_PEQ && body[1].toInt() == i)
            }
        }
        if (backup is UnknownRead.KtBackup) {
            val regs = backup.registers.toMap()
            val pair = when {
                UnknownProbe.isPj3(vid, saved.pid) -> KtRegisterMap.kt0231h
                UnknownProbe.is3016(vid, saved.pid) -> KtRegisterMap.kt3016
                else -> KtRegisterMap.standard
            }.bands.first()
            require(regs.size == backup.registers.size && pair.gainFrequency in regs && pair.qType in regs)
        }
        require(!saved.slotMoved || family == UnknownProbe.Family.FIIO)
        require(saved.discoveryBank == null || (backup == null && saved.originalSlot == null))
        o["slotMoved"]?.let { require(it.jsonPrimitive.boolean == saved.slotMoved) }
        return saved
    }
}
