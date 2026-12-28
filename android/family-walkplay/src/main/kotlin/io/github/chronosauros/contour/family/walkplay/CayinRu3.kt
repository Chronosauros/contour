package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import kotlin.math.*
import kotlinx.serialization.json.JsonPrimitive

/**
 * Cayin RU3 (U2), 2D87:003B, issue #114. It speaks a dialect of the WalkPlay commands on report 0x4B, but `03` is its analog gain (the preamp on WalkPlay),
 * so it shares no frame builder and no frame check with the other DACs here. Nothing was measured or recorded by Contour: PROTOCOL.md, "Cayin RU3 (U2)".
 *
 * Offsets are bytes after the report ID. A band body is bytes 3..35 of a band frame and of its reply: `09 <band> 00 00`, then b0 b1 b2 a1 a2 (LE words),
 * Hz u16, Q x 256 u16, dB x 256 i16 (all LE), the type, `00`, `01`. A frame builder gives only the meaningful bytes; [pad] makes the 63 that go out.
 */
object CayinRu3 {
    const val VARIANT = "cayin-ru3"
    const val VID = 0x2D87
    const val PID = 0x003B
    const val PRODUCT = "Cayin RU3 (U2)"
    /** The only firmware anyone has seen written. */
    const val FIRMWARE = "V1.0.3"
    const val REPORT_ID = 0x4B
    const val PAYLOAD_BYTES = 63
    const val BANDS = 10
    /** The mode that plays the ten bands. It is also the number of their bank. */
    const val CUSTOM_PEQ = 9
    const val BODY_BYTES = 33
    /** One source says that about one read in ten gets no reply. A write or the save is never sent twice. */
    const val READ_ATTEMPTS = 4
    private const val RATE_HZ = 96000.0
    const val PEAK = 2
    private const val FILLER_Q256 = 182
    /** The unused bands of the maker's app: PEAK, 0 dB, Q 182/256. */
    val FILLER_HZ = listOf(32, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

    /** Only [PEAK] is written. 1 was heard on a unit, 3 to 5 stand only in the code of others. 0, a bypassed band there, is not read. */
    val TYPES = mapOf(1 to FilterType.LOW_SHELF, PEAK to FilterType.PEAK, 3 to FilterType.HIGH_SHELF,
        4 to FilterType.LOW_PASS, 5 to FilterType.HIGH_PASS)

    /** The modes by number. 0 is off. */
    val MODES = mapOf(1 to "Jazz", 2 to "Pop", 3 to "Rock", 4 to "Dance", 5 to "R&B", 6 to "Classical", 7 to "Hip-Hop",
        8 to "Custom GEQ", CUSTOM_PEQ to "Custom PEQ")

    /** What a person reads where Contour cannot write: the NEW DAC sheet and the note under HOLD TO SEND. */
    const val CUSTOM_PEQ_OFF = "Custom PEQ is off on this DAC. Turn it on in Cayin Control, then connect again."
    const val UNREADABLE = "Custom PEQ holds a band Contour cannot read."
    fun otherFirmware(firmware: String?) = "Firmware ${firmware.orEmpty().ifEmpty { "unknown" }}: Contour writes this DAC only on $FIRMWARE."

    /** A band as its bytes state it. */
    data class Raw(val type: Int, val hz: Int, val q256: Int, val gain256: Int) {
        val gainDb get() = gain256 / 256.0
        val q get() = q256 / 256.0
    }

    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }
    fun pad(data: ByteArray): ByteArray = data.copyOf(PAYLOAD_BYTES)

    fun versionRead() = frame(0x80, 0x0C, 0x00)
    fun modeRead() = frame(0x80, 0x1A, 0x00)
    fun bandRead(band: Int): ByteArray {
        require(band in 0 until BANDS)
        return frame(0x80, 0x09, 0x21, CUSTOM_PEQ, band, 0x00)
    }
    fun writeFrame(body: ByteArray): ByteArray {
        require(body.size == BODY_BYTES)
        return frame(0x01, 0x09, 0x21) + body
    }
    /** After all ten bands. */
    fun applyAll() = frame(0x01, 0x0A, 0x04, CUSTOM_PEQ, 0x00, 0x00, 0x00)
    /** After one band: TEST EQ. */
    fun applyOne() = frame(0x01, 0x0A, 0x04, CUSTOM_PEQ, 0x00, 0xFF, 0xFF)
    fun save() = frame(0x01, 0x01, 0x00)

    private fun u(p: ByteArray, at: Int) = p[at].toInt() and 255
    private fun u16(p: ByteArray, at: Int) = u(p, at) or (u(p, at + 1) shl 8)

    /** A version or mode reply is told by bytes 0 and 1 only: byte 2 and the padding are not checked. */
    fun isVersion(p: ByteArray) = p.size >= 4 && u(p, 0) == 0x80 && u(p, 1) == 0x0C
    fun isMode(p: ByteArray) = p.size >= 4 && u(p, 0) == 0x80 && u(p, 1) == 0x1A
    fun isBand(p: ByteArray, band: Int) =
        p.size >= 3 + BODY_BYTES && u(p, 0) == 0x80 && u(p, 1) == 0x09 && u(p, 3) == CUSTOM_PEQ && u(p, 4) == band

    /** ASCII from byte 3 to NUL, or "" when it is no text. */
    fun version(p: ByteArray): String {
        val text = (3 until p.size).map { u(p, it) }.takeWhile { it != 0 }
        return if (text.all { it in 0x20..0x7E }) text.map { it.toChar() }.joinToString("") else ""
    }
    fun mode(p: ByteArray) = u(p, 3)
    fun body(p: ByteArray): ByteArray = p.copyOfRange(3, 3 + BODY_BYTES)

    fun raw(body: ByteArray): Raw = Raw(u(body, 30), u16(body, 24), u16(body, 26), u16(body, 28).toShort().toInt())

    /** A band Contour can show. Anything else is never guessed. */
    fun readable(body: ByteArray) = raw(body).let { it.type in TYPES && it.hz > 0 && it.q256 > 0 }

    /** RBJ peak at 96 kHz, b0 b1 b2 a1 a2 over a0, each x 2^31 in 32 bits. The maker writes 0x80000000 as 0x7FFFFFFF. */
    private fun words(hz: Int, q256: Int, gain256: Int): IntArray {
        val a = 10.0.pow(gain256 / 256.0 / 40)
        val w0 = 2 * PI * hz / RATE_HZ
        val alpha = sin(w0) / (2 * (q256 / 256.0))
        val a0 = 1 + alpha / a
        val c = -2 * cos(w0)
        return doubleArrayOf(1 + alpha * a, c, 1 - alpha * a, c, 1 - alpha / a).map {
            val word = floor(it / a0 * 2147483648.0 + 0.5).toLong().toInt()
            if (word == Int.MIN_VALUE) Int.MAX_VALUE else word
        }.toIntArray()
    }

    /** The body of [band] for the quantised fields. The words come from them, so a bank read back and sent again gives the same bytes. */
    fun peak(band: Int, hz: Int, q256: Int, gain256: Int): ByteArray {
        require(band in 0 until BANDS && hz in 1..0xFFFF && q256 in 1..0xFFFF && gain256 in -32768..32767)
        val body = ByteArray(BODY_BYTES)
        body[0] = CUSTOM_PEQ.toByte()
        body[1] = band.toByte()
        fun put(at: Int, value: Int, bytes: Int) { for (i in 0 until bytes) body[at + i] = (value shr (8 * i)).toByte() }
        words(hz, q256, gain256).forEachIndexed { i, word -> put(4 + 4 * i, word, 4) }
        put(24, hz, 2)
        put(26, q256, 2)
        put(28, gain256, 2)
        body[30] = PEAK.toByte()
        body[32] = 1
        return body
    }

    fun encode(band: Int, hz: Double, gainDb: Double, q: Double) =
        peak(band, floor(hz + 0.5).toInt(), floor(q * 256 + 0.5).toInt(), floor(gainDb * 256 + 0.5).toInt())

    fun filler(band: Int) = peak(band, FILLER_HZ[band], FILLER_Q256, 0)

    /** The ten bodies of a send: the active bands in their order, then the fillers. */
    fun compile(bands: List<Band>): List<ByteArray> {
        val active = bands.filter { it.enabled }
        require(active.size <= BANDS)
        return List(BANDS) { i -> active.getOrNull(i)?.let { encode(i, it.freqHz, it.gainDb, it.q) } ?: filler(i) }
    }

    /** The mode and all ten bodies. */
    fun fingerprint(mode: Int, bodies: List<ByteArray>) =
        "$VARIANT:$mode:" + bodies.joinToString("|") { it.toHexString() }

    fun issues(device: CayinRu3BoundDevice, bands: List<Band>): List<String> = buildList {
        val s = device.record.peq.stored
        val active = bands.filter { it.enabled }
        if (active.size > BANDS) add("${device.record.name} takes $BANDS bands")
        active.forEachIndexed { i, b ->
            fun outside(what: String, value: Double, r: RangeBounds, unit: String) {
                if (!value.isFinite() || value !in r.min..r.max) add("Band ${i + 1}: $what $value outside ${r.min}..${r.max}$unit")
            }
            if (b.type != FilterType.PEAK) add("Band ${i + 1}: ${device.record.name} takes PEAK bands only")
            outside("freq", b.freqHz, s.freqHz.value, " Hz")
            outside("gain", b.gainDb, s.gainDb.value, " dB")
            outside("Q", b.q, s.q.value, "")
        }
    }

    /** Null = one of the reads, exactly as built and padded. */
    fun checkRead(p: ByteArray): String? {
        val reads = listOf(versionRead(), modeRead()) + List(BANDS) { bandRead(it) }
        return if (reads.any { p.contentEquals(pad(it)) }) null else "Cayin RU3: not a listed read"
    }

    /**
     * The writes of TEST EQ: the test band on band 0, the one-band apply, and band 0 as it was read ([original]), byte for byte: a
     * DAC may hold a value outside what Contour sends. Never a save.
     */
    fun checkTestWrite(p: ByteArray, original: ByteArray?): String? {
        val test = encode(0, 1000.0, -1.0, 1.0)
        val restore = original?.takeIf { it.size == BODY_BYTES && u(it, 0) == CUSTOM_PEQ && u(it, 1) == 0 && readable(it) }
        return if (p.contentEquals(pad(applyOne())) || p.contentEquals(pad(writeFrame(test))) ||
            restore != null && p.contentEquals(pad(writeFrame(restore)))) null
        else "Cayin RU3: the test writes band 0 only"
    }

    internal fun classify(device: CayinRu3BoundDevice, frame: WireFrame): FrameClass {
        val p = frame.bytes
        if (frame.transport != TransportKind.USB_HID || frame.reportId != REPORT_ID || p.size != PAYLOAD_BYTES) return FrameClass.FORBIDDEN
        if (checkRead(p) == null) return FrameClass.READ
        if (!device.qualified) return FrameClass.FORBIDDEN
        if (p.contentEquals(pad(applyAll())) || p.contentEquals(pad(save()))) return FrameClass.WRITE_PERSISTENT
        val body = body(p)
        return if (p.contentEquals(pad(writeFrame(body))) && device.accepts(body)) FrameClass.WRITE_PERSISTENT else FrameClass.FORBIDDEN
    }
}

/** A user-added RU3. There is no catalogue record, so nothing here is qualified for another DAC. */
class CayinRu3BoundDevice internal constructor(
    override val record: DeviceRecord,
    val unit: UnitIdentity = UnitIdentity(record.id, "usb-hid"),
) : BoundDevice {
    private val route = record.transports.single()
    internal val usb = requireNotNull(route.usb)
    val qualified = !route.readOnly && !usb.readOnly

    init {
        val s = record.peq.stored
        require(record.family == FamilyId.WALKPLAY && record.variant == CayinRu3.VARIANT && RecordV2Validator.validate(record).isValid)
        require(record.id.startsWith("user-added:") && unit.recordId == record.id && unit.routeId.isNotBlank())
        require(route.kind == TransportKind.USB_HID && route.altIds.isEmpty() && usb.nameAliases.isEmpty())
        require(usb.vid == CayinRu3.VID && usb.pid == CayinRu3.PID && usb.productName == CayinRu3.PRODUCT && usb.matchByName)
        require(s.bands.value == CayinRu3.BANDS && s.types.value == setOf(FilterType.PEAK) && s.preamp == null)
        require(record.settings.isEmpty() && record.slots.user == setOf(CayinRu3.CUSTOM_PEQ))
        require(record.persistence.writeMode == WriteMode.EXPLICIT_SAVE)
        require(record.driver["reportId"] == JsonPrimitive(CayinRu3.REPORT_ID) && record.driver["firmware"] == JsonPrimitive(CayinRu3.FIRMWARE))
    }

    fun forUsb(vid: Int, pid: Int, productName: String?, serial: String? = null): CayinRu3BoundDevice {
        require(vid == usb.vid && pid == usb.pid && productName == usb.productName)
        return CayinRu3BoundDevice(record, unit.copy(serial = serial))
    }

    /** The last check of a band body before it leaves: a PEAK inside the limits, the words the encoder's own for its fields. */
    internal fun accepts(body: ByteArray): Boolean {
        if (body.size != CayinRu3.BODY_BYTES || body[1].toInt() !in 0 until CayinRu3.BANDS) return false
        val s = record.peq.stored
        val raw = CayinRu3.raw(body)
        return raw.type == CayinRu3.PEAK && raw.hz.toDouble() in s.freqHz.value.min..s.freqHz.value.max &&
            raw.q in s.q.value.min..s.q.value.max && raw.gainDb in s.gainDb.value.min..s.gainDb.value.max &&
            body.contentEquals(CayinRu3.peak(body[1].toInt(), raw.hz, raw.q256, raw.gain256))
    }
}
