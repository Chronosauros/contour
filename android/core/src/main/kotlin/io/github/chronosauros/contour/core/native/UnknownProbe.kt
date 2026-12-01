package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.WalkPlay
import io.github.chronosauros.contour.core.devices.GeneratedDevices

/**
 * The unknown-device check of the report flow (stage 2): which chip family does a USB audio device that Contour does not support answer as? It sends ONE read frame of a family
 * Contour already ships, and only when the device passes the gate of that family: its VID AND the shape of its HID report descriptor. The table [TABLE] is the whole allow-list (and
 * `research/protocol/PROTOCOL.md`, "Unknown-device check (report flow)", says the same in words): a frame that is not built here cannot be sent, every built frame is checked
 * against its row by [validate], and the check never writes.
 *
 * Always allowed besides the table (standard USB, no vendor command): reading the HID report descriptor of each HID interface (the app's job, [Hid]).
 * Never: a frame with a write opcode, a report id other than the row's, report 0x54, any device with an interface of class 0xFE (DFU), VID 0x0A12 (a Bluetooth-chip vendor shared by many
 * brands: descriptor only), claiming an audio interface. At most [MAX_ATTEMPTS] attempts of [REPLY_TIMEOUT_MS] each; silence and errors are results, never retried further.
 * Pure JVM: no USB I/O here.
 */
object UnknownProbe {
    const val MAX_ATTEMPTS = 2
    const val REPLY_TIMEOUT_MS = 500
    /** The shared Bluetooth-chip vendor id: a device with it gets the descriptor read and no frame. */
    const val VID_SHARED_BLUETOOTH = 0x0A12
    /** Interface class of a DFU (firmware update) device: such a device gets no frame at all. */
    const val CLASS_DFU = 0xFE
    /** Report 0x54 (the bootloader unlock of the KT family and the WalkPlay twin) is never sent. */
    const val NEVER_REPORT = 0x54
    /** At most this many bytes of a reply, and of a report descriptor, go into the report. */
    const val MAX_REPLY_BYTES = 64
    const val MAX_DESCRIPTOR_BYTES = 512

    /** The families of the table; [label] is what the person and the report read. */
    enum class Family(val label: String) {
        WALKPLAY("WalkPlay"), KT_MICRO("KT Micro"), FIIO("FiiO"), MOONDROP_GEN1("Moondrop gen 1")
    }

    /**
     * One row of the allow-list. [vids]: the gate's first half. [reportId], [outputDataBytes] (the Output report's size without its ID, as the descriptor declares it) and [vendorPages]
     * (the usage pages the Output items of that report must all sit on, null = any vendor page) or [consumerPage] (gen 1: the Consumer page 0x0C): the gate's second half.
     * [controlPipe]: the frame goes out by SET_REPORT and the reply is GET_REPORT, no interrupt endpoint is used (gen 1). [build] makes the one frame, the [Frame.data] before padding.
     */
    class Row(
        val family: Family,
        val vids: Set<Int>,
        val reportId: Int,
        val outputDataBytes: Set<Int>,
        val vendorPages: Set<Int>?,
        val consumerPage: Boolean = false,
        val undefinedDesktop: Boolean = false,
        val controlPipe: Boolean = false,
        /** The data bytes of the frame that mean something; the rest is zero padding (the report carries them trimmed). */
        val frameBytes: Int,
        val build: () -> ByteArray,
        /** True for an input report (the data after its ID) that answers the frame. */
        val isReply: (ByteArray) -> Boolean,
    )

    private fun u(b: Byte) = b.toInt() and 255

    /** The one WalkPlay VERSION read, `80 0C 00`: identical on the wire to Moondrop's `80 0C`. [WalkPlay.versionRequest] is the builder; its data (after the ID) trimmed to 3 bytes. */
    private fun walkPlayVersion(): ByteArray = WalkPlay.versionRequest().copyOfRange(1, 4)

    /** The one KT Micro register read of 0x24, the EQ switch every KT DAC reads on connect: 10 bytes, op 0x52 (never 0x57 write, 0x53 save, 0x43 clear). */
    private fun ktRead(): ByteArray = KtMicroCodec.readRegister(0x24).payload

    /** The one FiiO slot GET (command 0x16), `bb 0b 00 SEQ 16 00 CRC ee`, from a fresh codec of a shipped FiiO record. */
    private fun fiioSlot(): ByteArray = ProbePlan.fiioFrame(FiioCodec(GeneratedDevices.FIIO_KA15), ProbePlan.FIIO_SLOT).payload()

    /** The one Moondrop gen-1 read of the active preset, CMD 0x5a FLAG 1 [0x5a]. */
    private fun gen1Preset(): ByteArray = MoondropGen1Codec.presetQuery().payload

    /** The whole allow-list. */
    val TABLE: List<Row> = listOf(
        Row(Family.WALKPLAY, setOf(0x3302, 0x35D8), WalkPlay.REPORT_ID, setOf(63), vendorPages = setOf(0xFF01), frameBytes = 3,
            build = ::walkPlayVersion,
            isReply = { p -> p.size >= 3 && u(p[0]) == WalkPlay.READ && u(p[1]) == WalkPlay.CMD_VERSION }),
        Row(Family.KT_MICRO, setOf(0x31B2, 0x3302), KtMicroCodec.REPORT_ID, setOf(KtMicroCodec.PAYLOAD_BYTES), vendorPages = setOf(0xFF01), frameBytes = KtMicroCodec.PAYLOAD_BYTES,
            build = ::ktRead,
            isReply = { p -> p.size >= KtMicroCodec.PAYLOAD_BYTES && u(p[0]) == 0x24 && u(p[4]) == KtMicroCodec.READ }),
        Row(Family.FIIO, setOf(0x2972), GeneratedDevices.FIIO_KA15.reportId, setOf(63, 65), vendorPages = null, undefinedDesktop = true, frameBytes = 8,
            build = ::fiioSlot,
            isReply = { p -> p.size >= 7 && u(p[0]) == 0xBB && u(p[1]) == 0x0B && u(p[4]) == ProbePlan.FIIO_SLOT }),
        Row(Family.MOONDROP_GEN1, setOf(0x35D8), MoondropGen1Codec.REPORT_ID, setOf(MoondropGen1Codec.PAYLOAD_BYTES), vendorPages = null, consumerPage = true, controlPipe = true, frameBytes = 13,
            build = ::gen1Preset,
            isReply = { p -> p.size >= 5 && u(p[3]) == MoondropGen1Codec.CMD_PRESET && u(p[4]) and 0x80 != 0 }),
    )

    /** A HID interface of the device with its report descriptor, as the app read it (standard GET_DESCRIPTOR, no vendor command). */
    class Hid(val id: Int, val descriptor: ByteArray)

    /** The one frame to send: [wire] is the whole report with its ID, padded to the descriptor's Output size; [data] the bytes after the ID that mean something. */
    class Plan internal constructor(val row: Row, val interfaceId: Int, val wire: ByteArray, val inputRawBytes: Int) {
        val family: Family get() = row.family
        /** The bytes after the report ID that the report shows as `tx`, trailing padding left out. */
        val tx: ByteArray get() = wire.copyOfRange(1, 1 + row.frameBytes)
        fun isReply(raw: ByteArray): Boolean = raw.size >= 2 && u(raw[0]) == row.reportId && row.isReply(raw.copyOfRange(1, raw.size))
    }

    /** What the check found: the descriptors it read, the [plan] when a row matched (null = no row), and the reply to its frame ([rx], the whole input report with its ID; null = no answer). */
    class Outcome(val hids: List<Hid>, val plan: Plan?, val rx: ByteArray?) {
        val family: Family? get() = plan?.family
        val answered: Boolean get() = plan != null && rx != null
        /** WalkPlay and Moondrop 0x4B: the version of the VERSION reply ("0.2"), or null. */
        val version: String? get() = if (answered && plan?.family == Family.WALKPLAY) runCatching { WalkPlay.parseVersion(rx!!) }.getOrNull()?.takeIf { it.isNotBlank() } else null
        /** The reply as the report shows it: the bytes after the report ID, at most [MAX_REPLY_BYTES], trailing zero padding left out; "" for no answer. */
        val rxData: ByteArray get() = rx?.let { trimZeros(it.copyOfRange(1, it.size.coerceAtMost(1 + MAX_REPLY_BYTES))) } ?: ByteArray(0)
    }

    private fun trimZeros(b: ByteArray): ByteArray {
        var n = b.size
        while (n > 0 && b[n - 1] == 0.toByte()) n--
        return b.copyOf(n)
    }

    /**
     * The frame to send to a device with [vid] and the HID interfaces [hids], or null when no row of the table matches (the device then gets no vendor frame at all). [hasDfu]: the device has an
     * interface of class 0xFE. The gate is the VID AND the shape of the descriptor of one HID interface; a descriptor that does not parse is no match.
     */
    fun plan(vid: Int, hids: List<Hid>, hasDfu: Boolean): Plan? {
        if (hasDfu || vid == VID_SHARED_BLUETOOTH) return null
        for (row in TABLE) {
            if (vid !in row.vids) continue
            for (h in hids) {
                val plan = runCatching { match(row, h) }.getOrNull() ?: continue
                return plan
            }
        }
        return null
    }

    private fun match(row: Row, h: Hid): Plan? {
        val shape = if (row.consumerPage) NativeHidReports.parseGen1(h.descriptor) else NativeHidReports.parse(h.descriptor, row.undefinedDesktop)
        val outKey = NativeHidReports.Key(row.reportId, NativeHidReports.Kind.OUTPUT)
        val inKey = NativeHidReports.Key(row.reportId, NativeHidReports.Kind.INPUT)
        val outRaw = shape.rawSizes[outKey] ?: return null
        val inRaw = shape.rawSizes[inKey] ?: return null
        if (outRaw - 1 !in row.outputDataBytes) return null
        // Input and Output of the report in one collection, as the sessions of the families require
        if (shape.owners[outKey] != shape.owners[inKey]) return null
        if (row.vendorPages != null && !outputPagesOk(h.descriptor, row.reportId, row.vendorPages)) return null
        val data = row.build()
        val wire = ByteArray(outRaw).also { it[0] = row.reportId.toByte(); data.copyInto(it, 1) }
        validate(row, wire)
        return Plan(row, h.id, wire, inRaw)
    }

    /** True when every Output item of report [id] in [descriptor] sits on one of [pages] (and there is one). */
    private fun outputPagesOk(descriptor: ByteArray, id: Int, pages: Set<Int>): Boolean {
        data class G(val page: Int = 0, val id: Int = 0)
        var g = G(); val stack = ArrayList<G>()
        var seen = false
        var i = 0
        while (i < descriptor.size) {
            val p = u(descriptor[i++])
            if (p == 0xFE) return false
            val n = if (p and 3 == 3) 4 else p and 3
            if (i + n > descriptor.size) return false
            var v = 0
            repeat(n) { v = v or (u(descriptor[i++]) shl (it * 8)) }
            when (p and 0xFC) {
                0x04 -> g = g.copy(page = v)
                0x84 -> g = g.copy(id = v)
                0xA4 -> stack.add(g)
                0xB4 -> if (stack.isEmpty()) return false else g = stack.removeAt(stack.lastIndex)
                0x90 -> if (g.id == id) { if (g.page !in pages) return false; seen = true }
            }
        }
        return seen
    }

    /**
     * The check every built frame passes before it can leave: the report id is the row's (and never 0x54), the frame is exactly the listed one, and no byte of it is a write opcode.
     * Throws [IllegalArgumentException] otherwise; [plan] runs it on every frame it builds, and the app sends nothing it did not get from a [Plan].
     */
    fun validate(row: Row, wire: ByteArray): ByteArray {
        require(row in TABLE) { "Not a row of the allow-list" }
        require(wire.isNotEmpty() && u(wire[0]) == row.reportId && row.reportId != NEVER_REPORT) { "Report id is not the row's" }
        val data = wire.copyOfRange(1, wire.size)
        val listed = row.build()
        require(data.size >= listed.size && data.copyOf(listed.size).contentEquals(listed) && data.drop(listed.size).all { it == 0.toByte() }) { "Not the listed frame of ${row.family}" }
        when (row.family) {
            Family.WALKPLAY -> require(u(data[0]) == WalkPlay.READ && u(data[1]) == WalkPlay.CMD_VERSION) { "WalkPlay/Moondrop: only the read 80 0C" }
            Family.KT_MICRO -> require(u(data[4]) == KtMicroCodec.READ && u(data[0]) == 0x24) { "KT Micro: only the read of register 0x24" }
            Family.FIIO -> require(u(data[0]) == 0xBB && u(data[1]) == 0x0B && u(data[4]) == ProbePlan.FIIO_SLOT && u(data[7]) == 0xEE) { "FiiO: only the GET header and the slot command" }
            Family.MOONDROP_GEN1 -> require(u(data[3]) == MoondropGen1Codec.CMD_PRESET && u(data[4]) == MoondropGen1Codec.FLAG_READ) { "Moondrop gen 1: only the preset read, FLAG 1" }
        }
        return wire
    }
}
