package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.fosi.FosiCodec
import io.github.chronosauros.contour.family.moondrop.MoondropModelSpec
import io.github.chronosauros.contour.family.moondrop.MoondropCodec
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec
/** Descriptor sizes include exactly one ID. Input/Output/Feature are independent namespaces. */
object NativeHidReports {
    private const val GEN1_BYTES = Gen1Codec.PAYLOAD_BYTES + 1
    private const val FOSI_BYTES = FosiCodec.PAYLOAD_BYTES + 1
    enum class Kind(val tag: Int, val controlType: Int) { INPUT(0x80, 1), OUTPUT(0x90, 2), FEATURE(0xB0, 3) }
    data class Key(val id: Int, val kind: Kind)
    data class Shape(val rawSizes: Map<Key, Int>, val owners: Map<Key, Int>,
                     val consumerInputs: Set<Int> = emptySet()) {
        fun rawSize(id: Int, kind: Kind): Int = rawSizes[Key(id, kind)] ?: error("Missing $kind report $id")
        fun payloadSize(id: Int, kind: Kind): Int = rawSize(id, kind) - 1
        fun qualifyMoondrop(model: MoondropModelSpec) {
            val frames = MoondropCodec.readQueries(model)
            require(payloadSize(model.reportId, Kind.OUTPUT) >= frames.maxOf { it.minimumDescriptorOutputPayloadBytes }) { "Incomplete Moondrop Output descriptor" }
            require(payloadSize(model.reportId, Kind.INPUT) >= 36) { "Moondrop Input lacks complete coefficient/metadata fields" }
            requireSameOwner(model.reportId, Kind.INPUT, Kind.OUTPUT)
        }
        /**
         * The session check of a Moondrop gen-1 cable (DUSK-SP): Input and Output report 1 are exactly [GEN1_BYTES] raw bytes (61 data bytes and the ID) and sit in one collection.
         * The shape comes from [parseGen1]: the cable declares report 1 on the Consumer page, not a vendor page.
         */
        fun qualifyGen1() {
            for (kind in listOf(Kind.OUTPUT, Kind.INPUT)) {
                val have = rawSize(Gen1Codec.REPORT_ID, kind)
                require(have == GEN1_BYTES) { "Moondrop gen-1 ${kind.name.lowercase()} report 1 is $have bytes with the ID; its protocol needs exactly ${GEN1_BYTES}" }
            }
            requireSameOwner(Gen1Codec.REPORT_ID, Kind.INPUT, Kind.OUTPUT)
        }
        /**
         * The session check of a Fosi Audio DS3 ([FosiCodec.REPORT_ID], vendor page 0xFF83): Output and Feature report 1 are exactly [FOSI_BYTES] raw bytes (63 data bytes and the ID) and sit in one collection. The Input
         * report 1 of the same size is not looked at: the unit answers through the Feature report ([FosiSession]), and nothing is read from the interrupt endpoint.
         */
        fun qualifyFosi() {
            for (kind in listOf(Kind.OUTPUT, Kind.FEATURE)) {
                val have = rawSize(FosiCodec.REPORT_ID, kind)
                require(have == FOSI_BYTES) { "Fosi Audio DS3 ${kind.name.lowercase()} report 1 is $have bytes with the ID; its protocol needs exactly ${FOSI_BYTES}" }
            }
            requireSameOwner(FosiCodec.REPORT_ID, Kind.OUTPUT, Kind.FEATURE)
        }
        /** The Air Link bench replay accepts replies on any sufficiently large Input in the
         * Output's collection. Sizes include the report ID in both directions. */
        fun collectionInputs(id: Int, minBytes: Int): List<Int> {
            val owner = owners[Key(id, Kind.OUTPUT)] ?: return emptyList()
            return rawSizes.filter { (key, size) ->
                key.kind == Kind.INPUT && owners[key] == owner && size >= minBytes
            }.keys.map { it.id }.sorted()
        }

        fun qualifyCollectionReplies(id: Int, minBytes: Int, name: String): List<Int> {
            val have = rawSize(id, Kind.OUTPUT)
            val label = "$name output report 0x${hexWord(id).lowercase()}"
            require(have >= minBytes) { "$label is $have bytes with the ID; its protocol needs at least $minBytes" }
            return collectionInputs(id, minBytes).also {
                require(it.isNotEmpty()) { "$label has no input report of at least $minBytes bytes in its collection" }
            }
        }

        fun requireSameOwner(id: Int, a: Kind, b: Kind) {
            require(owners.getValue(Key(id, a)) == owners.getValue(Key(id, b))) { "Report kinds belong to different collections" }
        }
        fun wire(id: Int, kind: Kind, payload: ByteArray): ByteArray {
            val n = rawSize(id, kind)
            require(id in 1..255 && payload.size <= n - 1) { "Payload exceeds descriptor" }
            return ByteArray(n).also { it[0] = id.toByte(); payload.copyInto(it, 1) }
        }
        fun payload(id: Int, kind: Kind, raw: ByteArray): ByteArray {
            require(raw.size == rawSize(id, kind) && (raw[0].toInt() and 255) == id) { "Raw report ID/length mismatch" }
            return raw.copyOfRange(1, raw.size)
        }
    }
    /** The floor the app has always held for FiiO since the KA15 was proven on a Pixel (04.10.2026); the descriptors seen declare 33 bytes (K13 R2R) and 64 (KA15, SnowSky). Lowering it would weaken that proof. */
    const val FIIO_MINIMUM_RAW_BYTES = 17

    /** Raw scan result: bits per (ID, kind), owning collection and whether every item sits on a vendor usage page. */
    private class Scan(val bits: Map<Key, Int>, val owners: Map<Key, Int>, val vendors: Map<Key, Boolean>,
                       val consumerInputs: Set<Int>)

    /** [undefinedDesktop] (FiiO only): a top-level Application collection on Generic Desktop with the one Usage 0x00
     * (Undefined) counts as a vendor page - the FiiO K13 R2R declares report 7 that way (real descriptor, 10.10.2026). */
    fun parse(descriptor: ByteArray, undefinedDesktop: Boolean = false): Shape {
        val scan = scan(descriptor, undefinedDesktop)
        val owners = scan.owners
        val sizes = scan.bits.filterKeys { it.id != 0 }.filterKeys { scan.vendors[it] == true }.mapValues { (_, b) ->
            require(b % 8 == 0 && b / 8 in 1..1023) { "Unsupported report size" }; 1 + b / 8
        }
        return Shape(sizes, owners.filterKeys { it in sizes }, scan.consumerInputs)
    }

    /**
     * The descriptor of a Moondrop gen-1 cable (DUSK-SP), whose report 1 sits on the Consumer page 0x0C (usage 0x00), not on a vendor page: the reports of that page are the shape. Only the gen-1 check
     * ([Shape.qualifyGen1]) asks for it; [parse] keeps its vendor-page rule for every other family.
     */
    fun parseGen1(descriptor: ByteArray): Shape {
        val scan = scan(descriptor, false, consumerPage = true)
        val sizes = scan.bits.filterKeys { it.id != 0 }.filterKeys { scan.vendors[it] == true }.mapValues { (_, b) ->
            require(b % 8 == 0 && b / 8 in 1..1023) { "Unsupported report size" }; 1 + b / 8
        }
        return Shape(sizes, scan.owners.filterKeys { it in sizes }, scan.consumerInputs)
    }

    /** One declared report as the descriptor states it (diagnostics only; [bytes] counts the report ID, -1 = not whole bytes). */
    data class Declared(val id: Int, val kind: Kind, val bytes: Int, val owner: Int, val vendor: Boolean)

    /** Every report ID the descriptor declares, vendor page or not; never used to authorise I/O. */
    fun inventory(descriptor: ByteArray, undefinedDesktop: Boolean = false): List<Declared> {
        val scan = scan(descriptor, undefinedDesktop)
        return scan.bits.filterKeys { it.id != 0 }.map { (k, b) ->
            Declared(k.id, k.kind, if (b % 8 == 0) 1 + b / 8 else -1, scan.owners.getValue(k), scan.vendors[k] == true)
        }.sortedWith(compareBy({ it.id }, { it.kind.ordinal }))
    }

    private fun scan(descriptor: ByteArray, undefinedDesktop: Boolean, consumerPage: Boolean = false): Scan {
        fun pageIsVendor(page: Int) = page in 0xFF00..0xFFFF || consumerPage && page == 0x0C
        data class Global(val size: Int = 0, val count: Int = 0, val id: Int = 0, val page: Int = 0)
        var g = Global(); val stack = ArrayList<Global>(); val vendorStack = ArrayList<Boolean>()
        val ownerStack = ArrayList<Int>(); var nextOwner = 0
        var usages = 0; var usage = -1 // local Usage items since the last main item
        val bits = HashMap<Key, Int>(); val owners = HashMap<Key, Int>(); val vendors = HashMap<Key, Boolean>()
        val consumerInputs = mutableSetOf<Int>()
        var i = 0
        while (i < descriptor.size) {
            val p = descriptor[i++].toInt() and 255
            require(p != 0xFE) { "Unsupported long descriptor item" }
            val n = if (p and 3 == 3) 4 else p and 3
            require(i + n <= descriptor.size) { "Truncated descriptor" }
            var value = 0; repeat(n) { value = value or ((descriptor[i++].toInt() and 255) shl (it * 8)) }
            when (p and 0xFC) {
                0x04 -> g = g.copy(page = value)
                0x74 -> g = g.copy(size = value)
                0x94 -> g = g.copy(count = value)
                0x84 -> { require(value in 1..255); g = g.copy(id = value) }
                0xA4 -> stack.add(g)
                0xB4 -> { require(stack.isNotEmpty()); g = stack.removeAt(stack.lastIndex) }
                0x08 -> { usages++; usage = if (n <= 2) value else -1 }
                0xA0 -> { ownerStack.add(ownerStack.firstOrNull() ?: ++nextOwner); vendorStack.add(pageIsVendor(g.page) || vendorStack.lastOrNull() == true ||
                    undefinedDesktop && vendorStack.isEmpty() && value == 1 && g.page == 0x01 && usages == 1 && usage == 0) }
                0xC0 -> { require(ownerStack.isNotEmpty()); ownerStack.removeAt(ownerStack.lastIndex); vendorStack.removeAt(vendorStack.lastIndex) }
                0x80, 0x90, 0xB0 -> {
                    // a count of 0 is a padding item that holds no bits (the Fosi Audio DS3 ends its volume-key report with one: `95 00 81 01`, read on a unit 11.12.2026)
                    require(g.size in 1..32 && g.count in 0..8192 && ownerStack.isNotEmpty())
                    val key = Key(g.id, Kind.entries.single { it.tag == (p and 0xFC) })
                    // Data inputs on the Consumer page, excluding constant padding.
                    // Keep them separate from the vendor reports authorised for I/O.
                    if (key.kind == Kind.INPUT && g.page == 0x0C && g.count > 0 && value and 1 == 0)
                        consumerInputs += g.id
                    val owner = ownerStack.first()
                    require(key !in owners || owners[key] == owner) { "Ambiguous report collection" }
                    owners[key] = owner
                    bits[key] = (bits[key] ?: 0) + g.size * g.count
                    vendors[key] = (vendors[key] ?: true) && (vendorStack.last() || g.page in 0xFF00..0xFFFF)
                }
            }
            if ((p and 0xFC) in setOf(0x80, 0x90, 0xB0, 0xA0, 0xC0)) { usages = 0; usage = -1 } // a main item ends the locals
        }
        require(stack.isEmpty() && ownerStack.isEmpty()) { "Unclosed descriptor state" }
        return Scan(bits, owners, vendors, consumerInputs)
    }
}
