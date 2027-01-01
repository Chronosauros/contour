package io.github.chronosauros.contour.platform.usb

import io.github.chronosauros.contour.core.native.NativeHidReports as Reports
import io.github.chronosauros.contour.core.native.NativeHidReports.Kind
import io.github.chronosauros.contour.core.native.NativeHidReports.Key
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import kotlinx.serialization.json.*

/** Android transport rules from HidTransport. Sizes here include the report ID. */
internal class HidLayout(
    val id: Int,
    val shape: Reports.Shape,
    val inputs: Set<Int>,
    val control: Kind? = null,
    val waitMs: Int = 0,
    val fixed: Boolean = false,
    /** How long one output report may take before the send counts as broken. */
    val outputWaitMs: Int = 1000,
) {
    // Some control mailboxes (gen 1) themselves use the Consumer page.
    // Fixed WalkPlay routes bypass descriptor parsing and can carry remote keys.
    val shareHid = fixed || shape.consumerInputs.any { it != id }
    val output = shape.rawSize(id, Kind.OUTPUT)
    val input = inputs.maxOfOrNull { shape.rawSize(it, Kind.INPUT) } ?: 0
    val capabilities = LinkCapabilities(control == Kind.INPUT, true,
        shape.rawSizes.keys.associate { it.id to shape.payloadSize(it.id, it.kind) }) { number, kind ->
        shape.rawSizes[Key(number, Kind.valueOf(kind.name))]?.minus(1)
    }

    companion object {
        fun walkPlay(id: Int): HidLayout {
            val keys = listOf(Key(id, Kind.INPUT), Key(id, Kind.OUTPUT))
            return HidLayout(id, Reports.Shape(keys.associateWith { 64 }, keys.associateWith { 1 }),
                setOf(id), fixed = true)
        }

        fun parse(bytes: ByteArray, record: DeviceRecord?, collectionInputs: Boolean): HidLayout {
            val family = record?.family
            val shape = if (family == FamilyId.MOONDROP_GEN1) Reports.parseGen1(bytes)
                else Reports.parse(bytes, undefinedDesktop = true)
            // Unknown USB probe: only one unambiguous in/out pair, never a sweep.
            val id = record?.reportId() ?: shape.rawSizes.keys.single {
                it.kind == Kind.OUTPUT && Key(it.id, Kind.INPUT) in shape.rawSizes
            }.id
            when (family) {
                FamilyId.MOONDROP_GEN1 -> {
                    shape.qualifyGen1()
                    return HidLayout(id, shape, emptySet(), Kind.INPUT, 12)
                }
                FamilyId.FOSI -> {
                    shape.qualifyFosi()
                    // A C1 tidies its memory every few sends and keeps the switch write (B5) waiting for 2-3 s, once for 5.
                    return HidLayout(id, shape, emptySet(), Kind.FEATURE, 20,
                        outputWaitMs = if (record.id == "fosi-audio-c1") 15_000 else 1000)
                }
                else -> Unit
            }
            val (minIn, minOut) = when (family) {
                FamilyId.KTMICRO -> 11 to 11
                FamilyId.MOONDROP -> 37 to 38
                FamilyId.WALKPLAY -> 64 to 64
                else -> Reports.FIIO_MINIMUM_RAW_BYTES to Reports.FIIO_MINIMUM_RAW_BYTES
            }
            require(shape.rawSize(id, Kind.OUTPUT) >= minOut)
            val owner = shape.owners.getValue(Key(id, Kind.OUTPUT))
            val replies = shape.rawSizes.filter { (key, size) ->
                key.kind == Kind.INPUT && (collectionInputs || key.id == id) &&
                    shape.owners[key] == owner && size >= minIn
            }.keys.map { it.id }.toSet()
            require(replies.isNotEmpty())
            return HidLayout(id, shape, replies)
        }

        /** usbfs reports every configuration. The second K13 configuration repeats the first. */
        fun descriptorLength(raw: ByteArray, id: Int, alternate: Int): Int {
            fun u(i: Int) = raw[i].toInt() and 255
            var i = 0
            var configs = 0
            var match = false
            val lengths = mutableListOf<Int>()
            while (i < raw.size) {
                val n = u(i)
                require(n >= 2 && i + n <= raw.size)
                when (u(i + 1)) {
                    2 -> if (++configs > 1) break
                    4 -> {
                        require(n >= 9)
                        match = u(i + 2) == id && u(i + 3) == alternate
                    }
                    0x21 -> if (match) {
                        require(n >= 6 && 6 + u(i + 5) * 3 <= n)
                        repeat(u(i + 5)) {
                            val offset = i + 6 + it * 3
                            if (u(offset) == 0x22) lengths += u(offset + 1) or (u(offset + 2) shl 8)
                        }
                    }
                }
                i += n
            }
            return lengths.single().also { require(it in 1..8192) }
        }
    }
}

internal fun DeviceRecord.reportId() = driver.getValue("reportId").jsonPrimitive.int
