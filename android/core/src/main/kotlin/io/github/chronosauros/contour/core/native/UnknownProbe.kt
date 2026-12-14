package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.WalkPlay
import io.github.chronosauros.contour.core.devices.GeneratedDevices

/**
 * The unknown-device check of the report flow: which chip family does a USB audio device that Contour does not support answer as, and what EQ does it hold? It sends only the READ frames of a
 * family Contour already ships, and only when the device passes the gate of that family: its VID AND the shape of its HID report descriptor. The table [TABLE] is the whole allow-list (and
 * `research/protocol/PROTOCOL.md`, "Unknown-device check (report flow)", says the same in words): a frame that does not pass the row's [Row.check] cannot be sent, every built frame is
 * checked against it by [validate], and the check never writes. The frames are the ones the JavaScript twin sends (`docs/shared/webhid-probe.js`, `readEq` of the drivers), no others.
 * [UnknownRead] sends them (family by family, over a [ProbePort]).
 *
 * The Synaptics CAPE row is the one gated by (VID, PID) pairs ([CAPE_PRODUCTS], the CX31993 dongles whose descriptor is the Moondrop MAY's) and by the switch [CAPE_READ_TESTER]: with it off, those devices get no frame.
 *
 * Always allowed besides the table (standard USB, no vendor command): reading the HID report descriptor of each HID interface (the app's job, [Hid]).
 * Never: a frame with a write opcode, a report id other than the row's, report 0x54, any device with an interface of class 0xFE (DFU), VID 0x0A12 (a Bluetooth-chip vendor shared by many
 * brands: descriptor only), claiming an audio interface. At most [MAX_ATTEMPTS] attempts of [REPLY_TIMEOUT_MS] each per frame; silence and errors are results, never retried further.
 * Pure JVM: no USB I/O here.
 */
object UnknownProbe {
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
     * never offers TEST EQ or ADD TO CONTOUR. The twin on the page is `CAPE_READ_TESTER` in `docs/shared/webhid-probe.js`; both are found by `grep -rn "_TESTER = "` / `grep -rn "CAPE_READ_TESTER"`.
     */
    const val CAPE_READ_TESTER = false

    /**
     * Whether the Moondrop Echo-BP row is open (the pair [ECHO_BP_PRODUCTS], https://github.com/Chronosauros/contour/issues/63): the firmware, the 32 bands and the pre-gain are READ with the three queries of [EchoBpCodec] (OP 0x80, the MOONDROP Hub's frames) and the answers go into the
     * report, nothing else; no write of any kind, no TEST EQ, no ADD TO CONTOUR. true = the Beta builds with the row; false = as 1.9.4: such a device gets no frame at all, family none, only the report. The report's `family` is [Family.MOONDROP_GEN2_READ]'s label (see there).
     * Whoever confirms it: the reporter of issue 63, by comparing the bands of the report with the MOONDROP Hub.
     */
    const val ECHO_BP_READ_TESTER = true

    /**
     * Whether the MOONDROP Position (the pair [POSITION_PRODUCTS], https://github.com/Chronosauros/contour/issues/66) is read: the WalkPlay row's own Moondrop read frames (the Dawn Pro 2's: `80 0C 00`, `80 03 00`, `80 0F 00`, `80 23 00`, `80 09 18 00 i 00`) go out on
     * its HID interface 3, whose report 0x4B sits on the Consumer page 0x0C (the row asks for the vendor page 0xFF01) and the answers go into the report, nothing else: no write of any kind, no TEST EQ, no ADD TO CONTOUR ([Plan.positionRead]).
     * true = the Beta builds with it; false = as 1.9.4: the device gets no frame at all, family none, only the report. The report's `family` is "WalkPlay" (the label of the row) and the first note says it is the Position read.
     * Whoever confirms it: the reporter of issue 66, by comparing the bands of the report with the MOONDROP Hub.
     */
    const val POSITION_READ_TESTER = true

    /** The MOONDROP Position (35D8:0123; HID interface 3, page 0x0C, report 0x4B of 63 bytes): the one pair that [POSITION_READ_TESTER] opens. */
    const val PID_POSITION = 0x0123
    val POSITION_PRODUCTS: Set<Pair<Int, Int>> = setOf(VID_MOONDROP to PID_POSITION)

    /** The Moondrop Echo-BP (35D8:0F05; HID interface 2, page 0xFF02, report 0x4B of 63 bytes): the one pair of its row. */
    const val PID_ECHO_BP = 0x0F05
    val ECHO_BP_PRODUCTS: Set<Pair<Int, Int>> = setOf(VID_MOONDROP to PID_ECHO_BP)

    /**
     * The Echo-BP reads, exactly the three of [EchoBpCodec]: the version `80 0C 00`, a band `80 09 02 00 i` (i 0-31) and the pre-gain `80 23 00`, zero padded. OP 0x01 (every write) and any other command is refused.
     */
    private fun checkEchoBp(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int): String? {
        if (g(d, 0) == WalkPlay.WRITE) return "Echo-BP: 01 xx is a write opcode, never sent"
        return if (EchoBpCodec.isRead(d)) null else "Echo-BP: %02X %02X is not a listed read".format(g(d, 0), g(d, 1))
    }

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

    private fun u(b: Byte) = b.toInt() and 255
    private fun g(d: ByteArray, i: Int): Int = if (i < d.size) u(d[i]) else 0
    private fun zerosFrom(d: ByteArray, from: Int): Boolean { for (i in from until d.size) if (d[i] != 0.toByte()) return false; return true }
    private fun zerosAt(d: ByteArray, vararg at: Int): Boolean = at.all { g(d, it) == 0 }

    /** CRC-8/MAXIM (poly 0x31 reflected, init 0) over `d[0, to)`: written out here again, so the check on a FiiO frame is not the builder's own arithmetic. */
    private fun crc8Maxim(d: ByteArray, to: Int): Int {
        var crc = 0
        for (i in 0 until to) { crc = crc xor u(d[i]); repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 } }
        return crc
    }

    /**
     * WalkPlay and Moondrop 0x4B reads, the ones `walkplay.readEq` sends: VERSION `80 0C 00`, preamp `80 03 00`; on a Moondrop VID also the EQ index `80 0F 00`, the pre-gain `80 23 00` and the band
     * query `80 09 18 00 i 00` (i 0-9); on any other VID the bulk PEQ read `80 09 00` (the slot) and the band query `80 09 00 00 i 00` (i 0-9). Anything after the frame is zero.
     */
    private fun checkWalkPlay(d: ByteArray, vid: Int): String? {
        val moondrop = vid == VID_MOONDROP
        val op = g(d, 0); val cmd = g(d, 1)
        if (op == WalkPlay.WRITE) return "WalkPlay/Moondrop: 01 xx is a write opcode"
        if (op != WalkPlay.READ) return "WalkPlay/Moondrop: opcode %02X is not a listed read".format(op)
        val ok = when (cmd) {
            WalkPlay.CMD_VERSION, WalkPlay.CMD_GLOBAL_GAIN -> g(d, 2) == 0 && zerosFrom(d, 3)
            MoondropCodec.CMD_EQ_ACTIVE, MoondropCodec.CMD_PRE_GAIN -> moondrop && g(d, 2) == 0 && zerosFrom(d, 3)
            WalkPlay.CMD_PEQ ->
                if (moondrop) g(d, 2) == MOONDROP_BAND_LEN && g(d, 3) == 0 && g(d, 4) < 10 && g(d, 5) == 0 && zerosFrom(d, 6)
                else g(d, 2) == 0 && g(d, 3) == 0 && g(d, 4) < 10 && g(d, 5) == 0 && zerosFrom(d, 6)
            else -> false
        }
        return if (ok) null else "WalkPlay/Moondrop: 80 %02X is not a listed read".format(cmd)
    }

    /** The length byte of the Moondrop band query (`80 09 18 00 i 00`): 24, what [MoondropCodec.bandQuery] sends. */
    private const val MOONDROP_BAND_LEN = 0x18

    /** The KT registers the read asks: the EQ switch 0x24, the five bands' 0x26-0x2F, the firmware 0x04, the digital gain 0x66 and the channel flags 0x01 (read, never written). */
    private val KT_READ_REGISTERS: Set<Int> = setOf(0x24, 0x04, 0x66, 0x01) + (0x26..0x2F)

    /** The reads of 0x34-0x40 (the S-Link's and the PJ3's switch and bands, and what a text unit holds there; 0x40 is the last band register of the KT0231H, only that plan asks it): allowed only for a plan that [Plan.ktReadExtended]. Register 0x34 is read with plain zeros, as every register but 0x24. */
    private val KT_READ_REGISTERS_EXTENDED: Set<Int> = KT_READ_REGISTERS + (0x34..0x40)

    private fun checkKt(d: ByteArray, vid: Int): String? = checkKt(d, vid, KT_READ_REGISTERS)

    private fun checkKtExtended(d: ByteArray, vid: Int): String? = checkKt(d, vid, KT_READ_REGISTERS_EXTENDED)

    private fun checkKt(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int, registers: Set<Int>): String? {
        if (d.size < KtMicroCodec.PAYLOAD_BYTES) return "KT Micro: frames are ${KtMicroCodec.PAYLOAD_BYTES} bytes"
        if (!zerosAt(d, 1, 2, 3, 5)) return "KT Micro: bytes 1-3 and 5 are 0"
        val op = g(d, 4); val reg = g(d, 0)
        if (op == KtMicroCodec.WRITE || op == KtMicroCodec.SAVE || op == KtMicroReset.COMMAND) return "KT Micro: op %02X is a write, never sent".format(op)
        if (op != KtMicroCodec.READ) return "KT Micro: op %02X is not the read".format(op)
        if (reg !in registers) return "KT Micro: register %02X is not a listed read".format(reg)
        val tail = if (reg == KtMicroCodec.EQ_ENABLE_REGISTER) g(d, 6) == 3 && zerosAt(d, 7, 8, 9) else zerosAt(d, 6, 7, 8, 9)
        return if (tail && zerosFrom(d, KtMicroCodec.PAYLOAD_BYTES)) null else "KT Micro read: value bytes and padding"
    }

    /** The FiiO GET frames: slot 0x16, count 0x18, preamp 0x17 (no data) and band 0x15 (one data byte, the index below 20), `BB 0B 00 SEQ CMD LEN data CRC EE`, CRC-8/MAXIM, then zero padding. */
    private fun checkFiio(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int): String? {
        if (d.size < 8) return "FiiO: frame shorter than 8 bytes"
        if (g(d, 0) == 0xAA && g(d, 1) == 0x0A) return "FiiO: AA 0A is a write header"
        if (g(d, 0) != 0xBB || g(d, 1) != 0x0B || g(d, 2) != 0) return "FiiO: header is BB 0B 00"
        val len = g(d, 5)
        val end = 6 + len + 1
        if (end >= d.size) return "FiiO: frame shorter than its length byte says"
        if (g(d, end) != 0xEE) return "FiiO: the frame ends in EE"
        if (g(d, 6 + len) != crc8Maxim(d, 6 + len)) return "FiiO: CRC-8/MAXIM mismatch"
        if (!zerosFrom(d, end + 1)) return "FiiO: frame padding"
        val cmd = g(d, 4)
        return when (cmd) {
            FiioCodec.SLOT, FiioCodec.COUNT, FiioCodec.PREAMP -> if (len == 0) null else "FiiO read: no data bytes"
            FiioCodec.BAND -> if (len == 1 && g(d, 6) < FIIO_MAX_BANDS) null else "FiiO band read: LEN 1 and an index below $FIIO_MAX_BANDS"
            else -> "FiiO: command %02X is not a listed read".format(cmd)
        }
    }

    /** The Moondrop gen-1 reads: the active preset (CMD 0x5a FLAG 1 [0x5a]) and band n (CMD 0xdd FLAG 1 [n], n 1-9), `00 0D 00 CMD 01 00 23 2D B3` and one dword. */
    private fun checkGen1(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int): String? = checkGen1Read(d, "Moondrop gen 1", version = false)

    /** The version command of the CAPE channel (fwupd `GetVersion` 0x103: CMD 0x03 with the read flag), no argument: `00 0D 00 03 01 00 23 2D B3`. It proves the channel; the gen-1 cables are not asked for it. */
    const val CAPE_VERSION = 0x03

    /**
     * The Synaptics CAPE reads: the version and the two gen-1 reads. The same channel carries the firmware update (0xC8, 0xC9, 0xCA), the reset (0xAF) and the gen-1 write (0xDC): none of them is one of the three commands, with
     * either flag, so none can be built.
     */
    private fun checkCape(d: ByteArray, @Suppress("UNUSED_PARAMETER") vid: Int): String? = checkGen1Read(d, "Synaptics CAPE", version = true)

    private fun checkGen1Read(d: ByteArray, name: String, version: Boolean): String? {
        if (d.size < 13) return "$name: a read is at least 13 bytes"
        val head = intArrayOf(0x00, 0x0D, 0x00)
        for (i in head.indices) if (g(d, i) != head[i]) return "$name: 00 0D 00"
        if (g(d, 6) != 0x23 || g(d, 7) != 0x2D || g(d, 8) != 0xB3 || g(d, 5) != 0) return "$name: 00 23 2D B3"
        if (g(d, 4) != MoondropGen1Codec.FLAG_READ) return "$name: FLAG 0 is a write, never sent"
        val cmd = g(d, 3)
        val arg = g(d, 9) or (g(d, 10) shl 8) or (g(d, 11) shl 16) or (g(d, 12) shl 24)
        when {
            version && cmd == CAPE_VERSION -> if (arg != 0) return "$name version read: no argument"
            cmd == MoondropGen1Codec.CMD_PRESET -> if (arg != MoondropGen1Codec.CMD_PRESET) return "$name preset read: argument 5A"
            cmd == MoondropGen1Codec.CMD_BAND_READ -> if (arg !in 1..9) return "$name band read: band 1-9"
            else -> return "$name: command %02X is not a listed read".format(cmd)
        }
        return if (zerosFrom(d, 13)) null else "$name read padding"
    }

    /** Additional KT identities require an exact product name as well as the usual report shape. */
    private fun ktRow(vid: Int, pid: Int) = Row(Family.KT_MICRO, setOf(vid), KtMicroCodec.REPORT_ID,
        setOf(KtMicroCodec.PAYLOAD_BYTES), vendorPages = setOf(0xFF01), products = setOf(vid to pid),
        check = ::checkKt, extendedCheck = ::checkKtExtended)
    private val allegroBal = KtDesignRates.allegroBal.let { ktRow(it.vid, it.pid) }
    internal val cm991 = ktRow(KtMicroCatalog.CM991_VID, 0x7565)

    private val allRows = listOf(
        Row(Family.WALKPLAY, setOf(0x3302, VID_MOONDROP), WalkPlay.REPORT_ID, setOf(63), vendorPages = setOf(0xFF01), check = ::checkWalkPlay),
        Row(Family.KT_MICRO, setOf(0x31B2, 0x3302), KtMicroCodec.REPORT_ID, setOf(KtMicroCodec.PAYLOAD_BYTES), vendorPages = setOf(0xFF01), check = ::checkKt, extendedCheck = ::checkKtExtended),
        allegroBal, cm991,
        Row(Family.FIIO, setOf(0x2972), GeneratedDevices.FIIO_KA15.reportId, setOf(63, 65), vendorPages = null, undefinedDesktop = true, check = ::checkFiio),
        Row(Family.MOONDROP_GEN1, setOf(VID_MOONDROP), MoondropGen1Codec.REPORT_ID, setOf(MoondropGen1Codec.PAYLOAD_BYTES), vendorPages = null, consumerPage = true, controlPipe = true, check = ::checkGen1),
        Row(Family.MOONDROP_GEN2_READ, setOf(VID_MOONDROP), EchoBpCodec.REPORT_ID, setOf(63), vendorPages = setOf(0xFF02), products = ECHO_BP_PRODUCTS, check = ::checkEchoBp),
        Row(Family.SYNAPTICS_CAPE, CAPE_PRODUCTS.map { it.first }.toSet(), MoondropGen1Codec.REPORT_ID, setOf(MoondropGen1Codec.PAYLOAD_BYTES), vendorPages = null, consumerPage = true, controlPipe = true, products = CAPE_PRODUCTS, check = ::checkCape),
    )

    private fun rows(ktRateTester: Boolean, cm991ReadTester: Boolean) = allRows.filterNot {
        (it === allegroBal && !ktRateTester) || (it === cm991 && !cm991ReadTester)
    }

    val TABLE = rows(KtDesignRates.KT_RATE_TESTER, KtMicroCatalog.CM991_READ_TESTER)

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
        /** The Kiwi Ears S-Link (31B2:3016) while [KtMicroCatalog.KT3016_TESTER]: its bands and switch are read at the registers of [KtMicroCatalog.kt3016Map] and the test writes band 0 there. */
        val kt3016: Boolean = false,
        /** The JCALLY PJ3 (31B2:1132) while [KtMicroCatalog.KT1132_TESTER]: its bands and switch are read at the registers of [KtMicroCatalog.kt1132Map] (0x34-0x40) and the test writes band 0 there (0x35 and 0x36). */
        val kt1132: Boolean = false,
        /** A KT unit whose registers 0x24-0x2F hold text is asked 0x34-0x3F as well, while [KtMicroCatalog.KT_TEXT_READ_TESTER] (reads only). */
        val ktTextRead: Boolean = false,
        /** The CAPE switch this plan was made with ([CAPE_READ_TESTER] unless a test says otherwise): every frame of the CAPE row is refused while it is off. */
        internal val capeRead: Boolean = CAPE_READ_TESTER,
        /** The Echo-BP switch this plan was made with ([ECHO_BP_READ_TESTER] unless a test says otherwise): every frame of the Echo-BP row is refused while it is off. */
        internal val echoBpRead: Boolean = ECHO_BP_READ_TESTER,
        /** A KT type byte of 8..15 is read as "8 + type" while [KtMicroCatalog.KT_TYPE8_READ_TESTER] (the unknown-DAC read of a KT unit only). */
        val ktType8: Boolean = false,
        /**
         * The MOONDROP Position (35D8:0123) on the WalkPlay row, made by [plan] while [POSITION_READ_TESTER] (the Consumer-page gate): the read frames only. Every frame is OP 0x80 ([validate]), and no write frame can be built or can leave: [wireWrite] and [gate] refuse,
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
        /** The register map this plan reads and tests with: the S-Link's ([KtMicroCatalog.kt3016Map]) or the PJ3's ([KtMicroCatalog.kt1132Map]); null = the layout from 0x26. */
        val ktMap: KtMicroCatalog.RegisterMap? get() = when {
            kt3016 -> KtMicroCatalog.kt3016Map
            kt1132 -> KtMicroCatalog.kt1132Map
            else -> null
        }
        /** The read frames may name 0x34-0x40: the map of the S-Link or the PJ3 and the extra read of a text unit. */
        val ktReadExtended: Boolean get() = family == Family.KT_MICRO && (ktMap != null || ktTextRead)
        /** The two registers of band 0 the write test uses and puts back: 0x26 and 0x27, the S-Link's 0x37 and 0x38, or the PJ3's 0x35 and 0x36. */
        val ktBand0: Pair<Int, Int> get() = ktMap?.bands?.get(0)?.let { it.gainFrequency to it.qType } ?: (0x26 to 0x27)
        /** The whole report for [data], the bytes after the report ID; throws [IllegalArgumentException] for a frame the row does not send. */
        fun wire(data: ByteArray): ByteArray {
            require(data.size <= outputRawBytes - 1) { "A frame of ${data.size} bytes does not fit the ${outputRawBytes - 1}-byte Output report" }
            val wire = ByteArray(outputRawBytes).also { it[0] = row.reportId.toByte(); data.copyInto(it, 1) }
            return validate(row, wire, vid, ktReadExtended, capeRead, echoBpRead, positionRead)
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
            val readError = runCatching { validate(row, wire, vid, ktReadExtended, capeRead, echoBpRead, positionRead) }.exceptionOrNull() ?: return wire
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
        kt3016Tester: Boolean = KtMicroCatalog.KT3016_TESTER, ktTextReadTester: Boolean = KtMicroCatalog.KT_TEXT_READ_TESTER,
        /** The CAPE switch (the tests give it to see both states whatever the constant is). */
        capeRead: Boolean = CAPE_READ_TESTER,
        /** The Echo-BP switch and the KT "8 + type" switch (the tests give them to see both states whatever the constants are). */
        echoBpRead: Boolean = ECHO_BP_READ_TESTER, ktType8Tester: Boolean = KtMicroCatalog.KT_TYPE8_READ_TESTER,
        /** The MOONDROP Position switch (the tests give it to see both states whatever the constant is). */
        positionReadTester: Boolean = POSITION_READ_TESTER,
        productName: String? = null, audioProtocols: List<Int> = emptyList(),
        ktRateTester: Boolean = KtDesignRates.KT_RATE_TESTER, cm991ReadTester: Boolean = KtMicroCatalog.CM991_READ_TESTER,
        /** The PJ3 switch (the tests give it to see both states whatever the constant is). */
        kt1132Tester: Boolean = KtMicroCatalog.KT1132_TESTER,
    ): Plan? {
        if (hasDfu || vid == VID_SHARED_BLUETOOTH) return null
        for (row in rows(ktRateTester, cm991ReadTester)) {
            if (row.family == Family.SYNAPTICS_CAPE && !capeRead) continue
            if (row.family == Family.MOONDROP_GEN2_READ && !echoBpRead) continue
            if (vid !in row.vids || (row.products != null && (pid == null || (vid to pid) !in row.products))) continue
            if (row === allegroBal && productName !in KtDesignRates.allegroBal.names.orEmpty()) continue
            if (row === cm991 && productName != "UGREEN CM991 USB Audio") continue
            for (h in hids) {
                val plan = runCatching { match(row, h, vid, pid, kt3016Tester, kt1132Tester, ktTextReadTester, capeRead, echoBpRead, ktType8Tester, DeviceTarget.isUac2(audioProtocols)) }.getOrNull() ?: continue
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
        val row = TABLE.single { it.family == Family.WALKPLAY }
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

    private fun match(row: Row, h: Hid, vid: Int, pid: Int?, kt3016Tester: Boolean, kt1132Tester: Boolean, ktTextReadTester: Boolean, capeRead: Boolean, echoBpRead: Boolean, ktType8Tester: Boolean, uac2: Boolean): Plan? {
        val shape = if (row.consumerPage) NativeHidReports.parseGen1(h.descriptor) else NativeHidReports.parse(h.descriptor, row.undefinedDesktop)
        val outKey = NativeHidReports.Key(row.reportId, NativeHidReports.Kind.OUTPUT)
        val inKey = NativeHidReports.Key(row.reportId, NativeHidReports.Kind.INPUT)
        val outRaw = shape.rawSizes[outKey] ?: return null
        val inRaw = shape.rawSizes[inKey] ?: return null
        if (outRaw - 1 !in row.outputDataBytes) return null
        // Input and Output of the report in one collection, as the sessions of the families require
        if (shape.owners[outKey] != shape.owners[inKey]) return null
        if (row.consumerPage && !outputPagesOk(h.descriptor, row.reportId, setOf(CONSUMER_PAGE), consumerCollection = true)) return null
        if (row.vendorPages != null && !outputPagesOk(h.descriptor, row.reportId, row.vendorPages)) return null
        val kt = row.family == Family.KT_MICRO
        return Plan(row, h.id, vid, outRaw, inRaw, pid, kt3016 = kt && kt3016Tester && pid != null && KtMicroCatalog.is3016(vid, pid), kt1132 = kt && kt1132Tester && pid != null && KtMicroCatalog.is1132(vid, pid), ktTextRead = kt && ktTextReadTester, capeRead = capeRead, echoBpRead = echoBpRead, ktType8 = kt && ktType8Tester, uac2 = uac2)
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
     * the app runs it once more on the bytes that go out. The CAPE row is refused while its switch ([capeRead], [CAPE_READ_TESTER] unless a test says otherwise) is off.
     */
    fun validate(row: Row, wire: ByteArray, vid: Int, ktReadExtended: Boolean = false, capeRead: Boolean = CAPE_READ_TESTER, echoBpRead: Boolean = ECHO_BP_READ_TESTER, positionRead: Boolean = false): ByteArray {
        require(isProbeRow(row)) { "Not a row of the allow-list" }
        require(row.family != Family.SYNAPTICS_CAPE || capeRead) { "Synaptics CAPE: the read is off in this build" }
        require(row.family != Family.MOONDROP_GEN2_READ || echoBpRead) { "Echo-BP: the read is off in this build" }
        // a Position plan sends the WalkPlay row's reads of the Moondrop VID and nothing but OP 0x80
        require(!positionRead || (row.family == Family.WALKPLAY && vid == VID_MOONDROP && wire.size > 1 && u(wire[1]) == WalkPlay.READ)) { "MOONDROP Position: a read frame (OP 0x80) of the Moondrop VID only" }
        require(wire.isNotEmpty() && u(wire[0]) == row.reportId && row.reportId != NEVER_REPORT) { "Report id is not the row's" }
        require(vid in row.vids && vid != VID_SHARED_BLUETOOTH) { "VID %04X is not a VID of ${row.family}".format(vid) }
        val why = (if (ktReadExtended) row.extendedCheck ?: row.check else row.check)(wire.copyOfRange(1, wire.size), vid)
        require(why == null) { why!! }
        return wire
    }
}
