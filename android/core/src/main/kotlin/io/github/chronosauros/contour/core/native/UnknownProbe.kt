package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.native.ProbeReadChecks.checkEchoBp
import io.github.chronosauros.contour.core.native.ProbeReadChecks.checkWalkPlay
import io.github.chronosauros.contour.core.native.ProbeReadChecks.checkKt
import io.github.chronosauros.contour.core.native.ProbeReadChecks.checkKtExtended
import io.github.chronosauros.contour.core.native.ProbeReadChecks.checkFiio
import io.github.chronosauros.contour.core.native.ProbeReadChecks.checkGen1
import io.github.chronosauros.contour.core.native.ProbeReadChecks.checkCape
import io.github.chronosauros.contour.core.native.ProbeReadChecks.KT_READ_REGISTERS_EXTENDED
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec as MoondropGen1Codec
import io.github.chronosauros.contour.family.ktmicro.KtCodec as KtMicroCodec
import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import io.github.chronosauros.contour.family.walkplay.CayinRu3
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import io.github.chronosauros.contour.core.Discovery
import io.github.chronosauros.contour.core.FeatureGates

/**
 * The unknown-device check of the report flow: which chip family does a USB audio device that Contour does not support answer as, and what EQ does it hold? It sends only the READ frames of a
 * family Contour already ships, and only when the device passes the gate of that family: its VID AND the shape of its HID report descriptor. The table [TABLE] is the whole allow-list (and
 * `research/protocol/PROTOCOL.md`, "Unknown-device check (report flow)", says the same in words): a frame that does not pass the row's [Row.check] cannot be sent, every built frame is
 * checked against it by [validate], and the check never writes. The frames are the ones the JavaScript twin sends (`docs/shared/webhid-probe.js`, `readEq` of the drivers), no others.
 * [UnknownRead] sends them (family by family, over a [ProbePort]).
 *
 * The Synaptics CAPE row is the one gated by (VID, PID) pairs ([CAPE_PRODUCTS], the CX31993 dongles whose descriptor is the Moondrop MAY's) and by the switch [capeReadEnabled]: with it off, those devices get no frame.
 *
 * Always allowed besides the table (standard USB, no vendor command): reading the HID report descriptor of each HID interface (the app's job, [Hid]).
 * Never: a frame with a write opcode, a report id other than the row's, report 0x54, any device with an interface of class 0xFE (DFU), VID 0x0A12 (a Bluetooth-chip vendor shared by many
 * brands: descriptor only), claiming an audio interface. At most [MAX_ATTEMPTS] attempts of [REPLY_TIMEOUT_MS] each per frame; silence and errors are results, never retried further.
 * Pure JVM: no USB I/O here.
 */
object UnknownProbe {
    internal const val CM991_VID = 0x2B89
    internal val cm991ReadEnabled get() = FeatureGates.isEnabled("cm991-read")
    internal val ru3Enabled get() = FeatureGates.isEnabled("cayin-ru3")
    internal val kt3016Enabled get() = FeatureGates.isEnabled("kt3016")
    internal val ktTextReadEnabled get() = FeatureGates.isEnabled("kt-text-read")
    internal val ktType8ReadEnabled get() = FeatureGates.isEnabled("kt-type8-read")
    internal fun is3016(vid: Int, pid: Int) = vid == 0x31B2 && pid == 0x3016
    private val pj3 get() = Discovery.usb("jcally-pj3")
    internal fun isPj3(vid: Int, pid: Int?) = vid == pj3.vid && pid == pj3.pid
    internal val pj3Enabled get() = pj3Matches(pj3.vid, pj3.pid, pj3.productName)
    internal fun pj3Matches(vid: Int, pid: Int, name: String?) =
        isPj3(vid, pid) && Discovery.resolve(vid, pid, name)?.let { it.entry.id == "jcally-pj3" && !it.readOnly } == true

    private fun isUac2(protocols: List<Int>) = protocols.isNotEmpty() && protocols.all { it == 0x20 }

    const val MAX_ATTEMPTS = 2
    const val REPLY_TIMEOUT_MS = 500
    /** The shared Bluetooth-chip vendor id: a device with it gets the descriptor read and no frame. */
    const val VID_SHARED_BLUETOOTH = 0x0A12
    /** The Moondrop vendor id: on a WalkPlay row it selects the Moondrop band query and the EQ index and pre-gain reads. */
    const val VID_MOONDROP = 0x35D8
    /** The Synaptics vendor id. It is also on laptop touchpads and fingerprint readers, so the CAPE row is never opened for the whole of it, only for the pairs of [CAPE_PRODUCTS]. */
    const val VID_SYNAPTICS = 0x06CB
    /** The TTGK vendor id (Audiocular, KM-HIFI and other CX31993 dongles): also on WalkPlay and KT Micro devices, so the CAPE row is opened for the pairs of [CAPE_PRODUCTS] only. */
    const val VID_TTGK = 0x3302
    /** The JCally JM6 Pro (06CB:1595, CX31993), the first product the CAPE row was opened for. */
    const val PID_JM6_PRO = 0x1595

    /**
     * Whether the Synaptics CAPE row is open: the version, the active preset and the bands 1-9 are READ from the [CAPE_PRODUCTS] (CX31993 dongles with the descriptor of the Moondrop MAY) and the answer goes into the report,
     * nothing else. Decision of the owner (06.12.2026): Contour Beta 1.9.3-test1 is built with `true`, the release 1.9.3 sets `false` (then these devices get no frame at all, family none, only the report, as in 1.9.2).
     * Whoever reports it: the owners of the devices of issues 10, 27, 29 (06CB:1595), 34, 43, 45 (06CB:1594), 31 (3302:33B4), 33 (3302:3395), 40 (3302:3366), 44 (3302:3365) and 47 (3302:33A7). It never writes and
     * never offers TEST EQ or ADD TO CONTOUR. The web probe has its own switch.
     */
    internal val capeReadEnabled: Boolean get() = FeatureGates.isEnabled("cape-read")

    /**
     * Whether the Moondrop Echo-BP row is open (the pair [ECHO_BP_PRODUCTS], https://github.com/Chronosauros/contour/issues/63): the firmware, the 32 bands and the pre-gain are READ with the three queries of [EchoBpCodec] (OP 0x80, the MOONDROP Hub's frames) and the answers go into the
     * report, nothing else; no write of any kind, no TEST EQ, no ADD TO CONTOUR. true = the Beta builds with the row; false = as 1.9.4: such a device gets no frame at all, family none, only the report. The report's `family` is [Family.MOONDROP_GEN2_READ]'s label (see there).
     * Whoever confirms it: the reporter of issue 63, by comparing the bands of the report with the MOONDROP Hub.
     */
    internal val echoBpReadEnabled: Boolean get() = FeatureGates.isEnabled("echo-bp-read")

    /**
     * Whether the MOONDROP Position (the pair [POSITION_PRODUCTS], https://github.com/Chronosauros/contour/issues/66) is read: the WalkPlay row's own Moondrop read frames (the Dawn Pro 2's: `80 0C 00`, `80 03 00`, `80 0F 00`, `80 23 00`, `80 09 18 00 i 00`) go out on
     * its HID interface 3, whose report 0x4B sits on the Consumer page 0x0C (the row asks for the vendor page 0xFF01) and the answers go into the report, nothing else: no write of any kind, no TEST EQ, no ADD TO CONTOUR ([Plan.positionRead]).
     * true = the Beta builds with it; false = as 1.9.4: the device gets no frame at all, family none, only the report. The report's `family` is "WalkPlay" (the label of the row) and the first note says it is the Position read.
     * Whoever confirms it: the reporter of issue 66, by comparing the bands of the report with the MOONDROP Hub.
     */
    internal val positionReadEnabled: Boolean get() = FeatureGates.isEnabled("position-read")

    /** The MOONDROP Position (35D8:0123; HID interface 3, page 0x0C, report 0x4B of 63 bytes): the one pair that [positionReadEnabled] opens. */
    const val PID_POSITION = 0x0123
    val POSITION_PRODUCTS: Set<Pair<Int, Int>> = setOf(VID_MOONDROP to PID_POSITION)

    /** The Moondrop Echo-BP (35D8:0F05; HID interface 2, page 0xFF02, report 0x4B of 63 bytes): the one pair of its row. */
    const val PID_ECHO_BP = 0x0F05
    val ECHO_BP_PRODUCTS: Set<Pair<Int, Int>> = setOf(VID_MOONDROP to PID_ECHO_BP)

    /**
     * The (VID, PID) pairs of the CAPE row, exactly these and no others (a flat set of VIDs times a flat set of PIDs would also open 06CB:33xx and 3302:159x): 06CB:1594 (issues 34, 43, 45), 06CB:1595 (the JCally JM6 Pro,
     * issues 10, 27, 29), 3302:33B4 (Audiocular BEAM, 31), 3302:3395 (Audiocular D07, 33), 3302:3366 (KM-HIFI, 40), 3302:3365 (CX31993 384Khz, 44) and 3302:33A7 (Audiocular Spark, 47).
     */
    val CAPE_PRODUCTS: Set<Pair<Int, Int>> = setOf(
        VID_SYNAPTICS to 0x1594, VID_SYNAPTICS to PID_JM6_PRO,
        VID_TTGK to 0x33B4, VID_TTGK to 0x3395, VID_TTGK to 0x3366, VID_TTGK to 0x3365, VID_TTGK to 0x33A7,
    )
    /** Interface class of a DFU (firmware update) device: such a device gets no frame at all. */
    const val CLASS_DFU = 0xFE
    /** Report 0x54 (the bootloader unlock of the KT family and the WalkPlay twin) is never sent. */
    const val NEVER_REPORT = 0x54
    /** At most this many bytes of a reply, and of a report descriptor, go into the report. */
    const val MAX_REPLY_BYTES = 64
    const val MAX_DESCRIPTOR_BYTES = 512
    /** The most bands one family reads: WalkPlay and Moondrop 0x4B ask index 0-9, FiiO up to 20 (the count the DAC reports), gen 1 has 1-9, KT 5. */
    const val FIIO_MAX_BANDS = 20

    /** The families of the table; [label] is what the person and the report read. */
    enum class Family(val label: String) {
        WALKPLAY("WalkPlay"), KT_MICRO("KT Micro"), FIIO("FiiO"), MOONDROP_GEN1("Moondrop gen 1"),
        /** The command channel of the Conexant / Synaptics chips (fwupd calls it CAPE), whose EQ commands Moondrop's gen-1 cables use. Report only: it says whether the firmware of the DAC has those commands at all. */
        SYNAPTICS_CAPE("Synaptics CAPE"),
        /**
         * The Moondrop Echo-BP (gen 2, its own variant of the 0x4B protocol, [EchoBpCodec]): read only, never a write, never TEST EQ or ADD. Its [label] is "WalkPlay", the label every Moondrop 0x4B device already has in the report, because the page of the report (`docs/shared/webhid-probe.js`
         * `checkProbe`) refuses a `probe.family` outside its five labels and "none", and the label is on the screen too (the chip line of the ADD and REPORT sheets): a new text needs the owner's word and a change of the page. What the family is says the note of the read.
         */
        MOONDROP_GEN2_READ("WalkPlay"),
    }

    /**
     * One row of the allow-list. [vids]: the gate's first half; [products] narrows it to the (VID, PID) pairs listed (null = every product id of the VIDs). [reportId], [outputDataBytes] (the Output report's size without its ID, as the descriptor declares it) and [vendorPages]
     * (the usage pages the Output items of that report must all sit on, null = any vendor page) or [consumerPage] (gen 1: the Consumer page 0x0C): the gate's second half.
     * [controlPipe]: the frame goes out by SET_REPORT and the reply is GET_REPORT, no interrupt endpoint is used (gen 1). [check]: the frames of the row, as bytes after the report ID with the
     * zero padding (and the VID: Moondrop's WalkPlay frames differ), null when the frame is one the row sends and the reason it is not otherwise.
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
        val products: Set<Pair<Int, Int>>? = null,
        val check: (data: ByteArray, vid: Int) -> String?,
        /** The check of a plan that [Plan.ktReadExtended] (KT only): the read frames of [check] and the reads of 0x34-0x3F; null = the row has none. */
        val extendedCheck: ((data: ByteArray, vid: Int) -> String?)? = null,
    )

    internal fun u(b: Byte) = b.toInt() and 255
    /** The version command of the CAPE channel (fwupd `GetVersion` 0x103: CMD 0x03 with the read flag), no argument: `00 0D 00 03 01 00 23 2D B3`. It proves the channel; the gen-1 cables are not asked for it. */
    const val CAPE_VERSION = 0x03
    /** Additional KT identities require an exact product name as well as the usual report shape. */
    private fun ktRow(vid: Int, pid: Int) = Row(Family.KT_MICRO, setOf(vid), KtMicroCodec.REPORT_ID,
        setOf(KtMicroCodec.PAYLOAD_BYTES), vendorPages = setOf(0xFF01), products = setOf(vid to pid),
        check = ::checkKt, extendedCheck = ::checkKtExtended)
    private val allegroBal = KtDesignRates.allegroBal.let { ktRow(it.vid, it.pid) }
    internal val cm991 = ktRow(CM991_VID, 0x7565)
    private val walkPlay = Row(Family.WALKPLAY, setOf(0x3302, VID_MOONDROP), WalkPlay.REPORT_ID, setOf(63), vendorPages = setOf(0xFF01), check = ::checkWalkPlay)
    /** The Cayin RU3 (issue #114) under the WalkPlay label, with frames of its own ([CayinRu3], [ProbeCayinRu3]): nothing of the WalkPlay row is sent to it. */
    internal val ru3 = Row(Family.WALKPLAY, setOf(CayinRu3.VID), CayinRu3.REPORT_ID, setOf(CayinRu3.PAYLOAD_BYTES), vendorPages = setOf(0xFF01),
        products = setOf(CayinRu3.VID to CayinRu3.PID), check = { d, _ -> CayinRu3.checkRead(d) })

    private val allRows = listOf(
        walkPlay,
        Row(Family.KT_MICRO, setOf(0x31B2, 0x3302), KtMicroCodec.REPORT_ID, setOf(KtMicroCodec.PAYLOAD_BYTES), vendorPages = setOf(0xFF01), check = ::checkKt, extendedCheck = ::checkKtExtended),
        allegroBal, cm991, ru3,
        Row(Family.FIIO, setOf(0x2972), 7, setOf(63, 65), vendorPages = null, undefinedDesktop = true, check = ::checkFiio),
        Row(Family.MOONDROP_GEN1, setOf(VID_MOONDROP), MoondropGen1Codec.REPORT_ID, setOf(MoondropGen1Codec.PAYLOAD_BYTES), vendorPages = null, consumerPage = true, controlPipe = true, check = ::checkGen1),
        Row(Family.MOONDROP_GEN2_READ, setOf(VID_MOONDROP), EchoBpCodec.REPORT_ID, setOf(63), vendorPages = setOf(0xFF02), products = ECHO_BP_PRODUCTS, check = ::checkEchoBp),
        Row(Family.SYNAPTICS_CAPE, CAPE_PRODUCTS.map { it.first }.toSet(), MoondropGen1Codec.REPORT_ID, setOf(MoondropGen1Codec.PAYLOAD_BYTES), vendorPages = null, consumerPage = true, controlPipe = true, products = CAPE_PRODUCTS, check = ::checkCape),
    )

    private fun rows(ktRateTester: Boolean, cm991ReadTester: Boolean) = allRows.filterNot {
        (it === allegroBal && !ktRateTester) || (it === cm991 && !cm991ReadTester) || (it === ru3 && !ru3Enabled)
    }

    val TABLE: List<Row> get() = rows(KtDesignRates.ktRateEnabled, cm991ReadEnabled)

    internal fun isProbeRow(row: Row) = row in allRows

    /** A HID interface of the device with its report descriptor, as the app read it (standard GET_DESCRIPTOR, no vendor command). */
    class Hid(val id: Int, val descriptor: ByteArray)

    /**
     * The gate's result: a row, the interface it matched and the sizes of its reports. [wire] makes every report that goes out: the report ID and the data of one frame, zero padded to the
     * descriptor's Output size and checked by [validate] (so nothing outside the allow-list can be built); [vid] is the device's.
     */
    class Plan internal constructor(
        val row: Row, val interfaceId: Int, val vid: Int, val outputRawBytes: Int, val inputRawBytes: Int,
        /** The product id the plan was made for (null = not given). */
        val pid: Int? = null,
        /** The Kiwi Ears S-Link (31B2:3016) while [kt3016Enabled]: its bands and switch are read at the registers of [KtRegisterMap.kt3016] and the test writes band 0 there. */
        val kt3016: Boolean = false,
        /** A KT unit whose registers 0x24-0x2F hold text is asked 0x34-0x3F as well, while [ktTextReadEnabled] (reads only). */
        val ktTextRead: Boolean = false,
        /** The CAPE switch this plan was made with ([capeReadEnabled] unless a test says otherwise): every frame of the CAPE row is refused while it is off. */
        internal val capeRead: Boolean = capeReadEnabled,
        /** The Echo-BP switch this plan was made with ([echoBpReadEnabled] unless a test says otherwise): every frame of the Echo-BP row is refused while it is off. */
        internal val echoBpRead: Boolean = echoBpReadEnabled,
        /** A KT type byte of 8..15 is read as "8 + type" while [ktType8ReadEnabled] (the unknown-DAC read of a KT unit only). */
        val ktType8: Boolean = false,
        /**
         * The MOONDROP Position (35D8:0123) on the WalkPlay row, made by [plan] while [positionReadEnabled] (the Consumer-page gate): the read frames only. Every frame is OP 0x80 ([validate]), and no write frame can be built or can leave: [wireWrite] and [gate] refuse,
         * [UnknownTest] offers no test and [AddedDacs] no ADD. Never true for a plan of any other device.
         */
        val positionRead: Boolean = false,
        private val uac2: Boolean = false,
    ) {
        val family: Family get() = row.family
        /** Applies to the write test, a pending restore and ADD. Moondrop shares the WalkPlay row only for its own protocol. */
        val writeRefusal: String? get() = when {
            positionRead -> UnknownTest.NOT_RESTORABLE
            row === cm991 -> "UGREEN CM991 is read only"
            family == Family.WALKPLAY && vid == 0x3302 && !uac2 -> "WalkPlay requires UAC 2.0"
            else -> null
        }
        val ktMap = when {
            kt3016 -> KtRegisterMap.kt3016
            family == Family.KT_MICRO && isPj3(vid, pid) && pj3Enabled -> KtRegisterMap.kt0231h
            else -> null
        }
        val ktReadExtended: Boolean get() = family == Family.KT_MICRO && (ktMap != null || ktTextRead)
        val ktBand0 get() = ktMap?.bands?.first()?.let { it.gainFrequency to it.qType } ?: (0x26 to 0x27)
        /** The whole report for [data], the bytes after the report ID; throws [IllegalArgumentException] for a frame the row does not send. */
        fun wire(data: ByteArray): ByteArray {
            require(data.size <= outputRawBytes - 1) { "A frame of ${data.size} bytes does not fit the ${outputRawBytes - 1}-byte Output report" }
            val wire = ByteArray(outputRawBytes).also { it[0] = row.reportId.toByte(); data.copyInto(it, 1) }
            return validate(row, wire, vid, ktReadExtended, capeRead, echoBpRead, positionRead, pid)
        }

        /**
         * The write context while the write test runs ([UnknownTest] sets it around its writes and clears it after): what the port's [gate] lets through besides the read frames. Null at all other times, so
         * a port refuses every write frame unless the test is running.
         */
        @Volatile var writeContext: UnknownWriteTable.Context? = null

        /** The whole report for the write-test frame [data], zero padded; checked against the WRITE table of [UnknownWriteTable] with [ctx]. Throws [IllegalArgumentException] for a frame the table does not list. */
        fun wireWrite(data: ByteArray, ctx: UnknownWriteTable.Context): ByteArray {
            writeRefusal?.let { throw IllegalArgumentException(it) }
            require(data.size <= outputRawBytes - 1) { "A frame of ${data.size} bytes does not fit the ${outputRawBytes - 1}-byte Output report" }
            val wire = ByteArray(outputRawBytes).also { it[0] = row.reportId.toByte(); data.copyInto(it, 1) }
            return UnknownWriteTable.validate(row, wire, ctx)
        }

        /** The check a port runs on the very bytes that leave: a read frame of the allow-list, or - while the write test runs ([writeContext]) - a frame of the write table. Throws otherwise. */
        fun gate(wire: ByteArray): ByteArray {
            val ctx = writeContext
            val readError = runCatching { validate(row, wire, vid, ktReadExtended, capeRead, echoBpRead, positionRead, pid) }.exceptionOrNull() ?: return wire
            if (ctx == null || writeRefusal != null) throw readError
            return UnknownWriteTable.validate(row, wire, ctx)
        }
    }

    /** What the check found: the descriptors it read, the [plan] when a row matched (null = no row), and the full read of the device ([read]; null = nothing was sent or the interface could not be used). */
    class Outcome(val hids: List<Hid>, val plan: Plan?, val read: UnknownRead.Result?) {
        val family: Family? get() = plan?.family
        val answered: Boolean get() = plan != null && read?.answered == true
        /** WalkPlay and Moondrop 0x4B: the version of the VERSION reply ("0.2"), or null (the other families' firmware goes into the report, not into this line). */
        val version: String? get() = if (answered && plan?.family == Family.WALKPLAY) read?.firmware?.takeIf { it.isNotBlank() } else null
    }

    /**
     * The frame check for a device with [vid] and the HID interfaces [hids], or null when no row of the table matches (the device then gets no vendor frame at all). [hasDfu]: the device has an
     * interface of class 0xFE. The gate is the VID (on a row with [Row.products] the (VID, PID) pair: without a [pid] such a row never matches) AND the shape of the descriptor of one HID interface; a descriptor that does not
     * parse is no match. The extra KT pairs require their exact [productName] and their respective switch.
     * [audioProtocols] contains only class-1 interface protocols. Missing information keeps added WalkPlay writes off.
     */
    fun plan(
        vid: Int, hids: List<Hid>, hasDfu: Boolean, pid: Int? = null,
        kt3016Tester: Boolean = kt3016Enabled, ktTextReadTester: Boolean = ktTextReadEnabled,
        /** The CAPE switch (the tests give it to see both states on any channel). */
        capeRead: Boolean = capeReadEnabled,
        /** The Echo-BP switch and the KT "8 + type" switch (the tests give them to see both states on any channel). */
        echoBpRead: Boolean = echoBpReadEnabled, ktType8Tester: Boolean = ktType8ReadEnabled,
        /** The MOONDROP Position switch (the tests give it to see both states on any channel). */
        positionReadTester: Boolean = positionReadEnabled,
        productName: String? = null, audioProtocols: List<Int> = emptyList(),
        ktRateTester: Boolean = KtDesignRates.ktRateEnabled, cm991ReadTester: Boolean = cm991ReadEnabled,
    ): Plan? {
        if (hasDfu || vid == VID_SHARED_BLUETOOTH) return null
        for (row in rows(ktRateTester, cm991ReadTester)) {
            if (row.family == Family.SYNAPTICS_CAPE && !capeRead) continue
            if (row.family == Family.MOONDROP_GEN2_READ && !echoBpRead) continue
            if (vid !in row.vids || (row.products != null && (pid == null || (vid to pid) !in row.products))) continue
            if (row === allegroBal && productName !in KtDesignRates.allegroBal.names.orEmpty()) continue
            if (row === cm991 && productName != "UGREEN CM991 USB Audio") continue
            if (row === ru3 && productName != CayinRu3.PRODUCT) continue
            for (h in hids) {
                val plan = runCatching { match(row, h, vid, pid, kt3016Tester, ktTextReadTester, capeRead, echoBpRead, ktType8Tester, isUac2(audioProtocols)) }.getOrNull() ?: continue
                return plan
            }
        }
        // the one pair of POSITION_PRODUCTS, only while its switch is on, and only when no row matched above: the report 0x4B on the Consumer page 0x0C of one HID interface
        if (positionReadTester && pid != null && (vid to pid) in POSITION_PRODUCTS) {
            for (h in hids) {
                val plan = runCatching { matchPosition(h, vid, pid, kt3016Tester, ktTextReadTester, capeRead, echoBpRead, ktType8Tester) }.getOrNull() ?: continue
                return plan
            }
        }
        return null
    }

    /**
     * The gate of the MOONDROP Position (issue 66): the WalkPlay row's shape (report 0x4B, an Output of 63 bytes, Input and Output in one collection) with the Output on the Consumer page 0x0C instead of the vendor page 0xFF01 ([NativeHidReports.parseGen1] reads the Consumer
     * page as the shape). The row is the WalkPlay row itself, so its frames are the WalkPlay/Moondrop reads of [checkWalkPlay] and no others; the plan carries [Plan.positionRead], which refuses every write.
     */
    private fun matchPosition(h: Hid, vid: Int, pid: Int, kt3016Tester: Boolean, ktTextReadTester: Boolean, capeRead: Boolean, echoBpRead: Boolean, ktType8Tester: Boolean): Plan? {
        val row = walkPlay
        if (vid !in row.vids) return null
        val shape = NativeHidReports.parseGen1(h.descriptor)
        val outKey = NativeHidReports.Key(row.reportId, NativeHidReports.Kind.OUTPUT)
        val inKey = NativeHidReports.Key(row.reportId, NativeHidReports.Kind.INPUT)
        val outRaw = shape.rawSizes[outKey] ?: return null
        val inRaw = shape.rawSizes[inKey] ?: return null
        if (outRaw - 1 !in row.outputDataBytes) return null
        if (shape.owners[outKey] != shape.owners[inKey]) return null
        if (!outputPagesOk(h.descriptor, row.reportId, setOf(CONSUMER_PAGE))) return null
        return Plan(row, h.id, vid, outRaw, inRaw, pid, capeRead = capeRead, echoBpRead = echoBpRead, positionRead = true)
    }

    /** The Consumer usage page: where the report 0x4B of the MOONDROP Position sits. */
    private const val CONSUMER_PAGE = 0x0C

    private fun match(row: Row, h: Hid, vid: Int, pid: Int?, kt3016Tester: Boolean, ktTextReadTester: Boolean, capeRead: Boolean, echoBpRead: Boolean, ktType8Tester: Boolean, uac2: Boolean): Plan? {
        val shape = if (row.consumerPage) NativeHidReports.parseGen1(h.descriptor) else NativeHidReports.parse(h.descriptor, row.undefinedDesktop)
        val outKey = NativeHidReports.Key(row.reportId, NativeHidReports.Kind.OUTPUT)
        val inKey = NativeHidReports.Key(row.reportId, NativeHidReports.Kind.INPUT)
        val outRaw = shape.rawSizes[outKey] ?: return null
        val inRaw = shape.rawSizes[inKey] ?: return null
        if (outRaw - 1 !in row.outputDataBytes) return null
        if (row === ru3 && inRaw - 1 != CayinRu3.PAYLOAD_BYTES) return null
        // Input and Output of the report in one collection, as the sessions of the families require
        if (shape.owners[outKey] != shape.owners[inKey]) return null
        if (row.consumerPage && !outputPagesOk(h.descriptor, row.reportId, setOf(CONSUMER_PAGE), consumerCollection = true)) return null
        if (row.vendorPages != null && !outputPagesOk(h.descriptor, row.reportId, row.vendorPages)) return null
        val kt = row.family == Family.KT_MICRO
        return Plan(row, h.id, vid, outRaw, inRaw, pid, kt3016 = kt && kt3016Tester && pid != null && is3016(vid, pid), ktTextRead = kt && ktTextReadTester, capeRead = capeRead, echoBpRead = echoBpRead, ktType8 = kt && ktType8Tester, uac2 = uac2)
    }

    /** True when every Output item of report [id] in [descriptor] sits on one of [pages] (and there is one). */
    private fun outputPagesOk(descriptor: ByteArray, id: Int, pages: Set<Int>, consumerCollection: Boolean = false): Boolean {
        data class G(val page: Int = 0, val id: Int = 0)
        var g = G(); val stack = ArrayList<G>()
        var depth = 0
        var ownerPage = 0
        var usagePage: Int? = null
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
                // parseGen1 also accepts vendor pages. Check the owning collection, even if the page changes inside it.
                0x08 -> if (usagePage == null) usagePage = if (n == 4) v ushr 16 else g.page
                0xA0 -> if (depth++ == 0) ownerPage = usagePage ?: g.page
                0xC0 -> depth--
                0x90 -> if (g.id == id) {
                    if (g.page !in pages || consumerCollection && ownerPage != CONSUMER_PAGE) return false
                    seen = true
                }
            }
            if (p and 0x0C == 0) usagePage = null // a main item clears local usages
        }
        return seen
    }

    /**
     * The check every built frame passes before it can leave: the report id is the row's (and never 0x54), the data is one of the frames the row reads with (the padding after it zero), and no byte
     * of it is a write opcode. [vid] is the device's (the Moondrop frames of the WalkPlay row differ). Throws [IllegalArgumentException] otherwise; [Plan.wire] runs it on every frame it builds, and
     * the app runs it once more on the bytes that go out. The CAPE row is refused while its switch ([capeRead], [capeReadEnabled] unless a test says otherwise) is off.
     */
    fun validate(row: Row, wire: ByteArray, vid: Int, ktReadExtended: Boolean = false, capeRead: Boolean = capeReadEnabled, echoBpRead: Boolean = echoBpReadEnabled, positionRead: Boolean = false, pid: Int? = null): ByteArray {
        require(isProbeRow(row)) { "Not a row of the allow-list" }
        require(row.family != Family.SYNAPTICS_CAPE || capeRead) { "Synaptics CAPE: the read is off in this build" }
        require(row.family != Family.MOONDROP_GEN2_READ || echoBpRead) { "Echo-BP: the read is off in this build" }
        // a Position plan sends the WalkPlay row's reads of the Moondrop VID and nothing but OP 0x80
        require(!positionRead || (row.family == Family.WALKPLAY && vid == VID_MOONDROP && wire.size > 1 && u(wire[1]) == WalkPlay.READ)) { "MOONDROP Position: a read frame (OP 0x80) of the Moondrop VID only" }
        require(wire.isNotEmpty() && u(wire[0]) == row.reportId && row.reportId != NEVER_REPORT) { "Report id is not the row's" }
        require(vid in row.vids && vid != VID_SHARED_BLUETOOTH) { "VID ${hexWord(vid, 4)} is not a VID of ${row.family}" }
        val why = if (ktReadExtended && row.family == Family.KT_MICRO && isPj3(vid, pid) && pj3Enabled)
            checkKt(wire.copyOfRange(1, wire.size), vid, KT_READ_REGISTERS_EXTENDED + 0x40)
        else (if (ktReadExtended) row.extendedCheck ?: row.check else row.check)(wire.copyOfRange(1, wire.size), vid)
        require(why == null) { why!! }
        return wire
    }
}
