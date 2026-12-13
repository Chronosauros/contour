package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Preamp
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.core.isShelf
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * The frames of the Fosi Audio DS3 and how its replies read. Pure JVM; the transport is the port's (`research/protocol/PROTOCOL.md`, "Fosi Audio DS3"): a request is an Output report 1 and its reply is read with
 * GET_REPORT Feature 1, which is a mailbox that can still hold the previous answer, so a reply counts only when it names the command (and the slot and band the request named).
 *
 * A frame is the report ID 1 and 63 bytes `77 CMD ...`, zero padded, little endian, floats IEEE 754 float32, no checksum. [Frame.payload] is the 63 bytes after the ID (what [NativePort] carries); every offset below counts
 * from `77` = byte 0, the ID not counted:
 *
 *  - read the firmware A6 (bytes 2, 3, 4), the slot layout 91 (total at 2, predefined at 3), the EQ switch 9E (on at 2, slot at 3), a slot's overall gain and name 8B slot (the slot echoed at 2, int32 gain at 3, 16 bytes
 *    of UTF-8 name at 7; slot FF asks for the active slot, which the reply names at 2), a band 8E slot band;
 *  - write a band 8D slot band type f32 frequency, f32 Q, f32 bandwidth, f32 gain (the layout of the 8E reply), the overall gain and name 8C slot int32 gain, 16 bytes of name, select a slot and store the choice 92 slot,
 *    the EQ switch 9D on, the digital filter A2 value, the LED 96 led state, the output gain A0 (0 low, 1 high), the hardware volume 93 (0-60),
 *    upsampling 80 (0 off, 1 on), USB mode 9B (0 UAC 2.0, 1 UAC 1.0) and game effect A4 (0 off, 1 FPS, 2 virtual 7.1, UAC 1.0 only).
 *  - the DAC page reads: 9C USB mode, 94 volume, A1 gain, A3 digital filter, 81 upsampling, 97 and 98 the LED, 9F sample format, A5 game effect.
 *
 * What may leave the app is [isAllowed], and nothing else: a frame that is not on that list is refused whoever built it ([FosiSession] talks through a [FosiAllowListPort]).
 */
object FosiCodec {
    /** The bands the DS3 cannot be given, with what is allowed instead ([issues], [plan]): raised before any frame that changes the unit goes out. */
    class BandRefusal(val reasons: List<String>) : IllegalArgumentException(reasons.joinToString("; "))

    const val REPORT_ID = FosiCatalog.REPORT_ID
    const val PAYLOAD_BYTES = FosiCatalog.PAYLOAD_BYTES
    /** The first byte of every command and reply. */
    const val MAGIC = 0x77
    const val CMD_FIRMWARE = 0xA6
    const val CMD_LAYOUT = 0x91
    const val CMD_SWITCH_READ = 0x9E
    const val CMD_SWITCH_WRITE = 0x9D
    const val CMD_SLOT_INFO = 0x8B
    const val CMD_SLOT_WRITE = 0x8C
    const val CMD_BAND_WRITE = 0x8D
    const val CMD_BAND_READ = 0x8E
    const val CMD_SELECT = 0x92
    const val CMD_UPSAMPLING_WRITE = 0x80
    const val CMD_USB_MODE_WRITE = 0x9B
    const val CMD_GAME_WRITE = 0xA4
    const val CMD_USB_MODE = 0x9C
    const val CMD_VOLUME = 0x94
    const val CMD_GAIN = 0xA1
    const val CMD_FILTER_READ = 0xA3
    const val CMD_FILTER_WRITE = 0xA2
    const val CMD_UPSAMPLING = 0x81
    const val CMD_LED_READ = 0x97
    const val CMD_LED_WRITE = 0x96
    const val CMD_LED_COLOUR = 0x98
    const val CMD_FORMAT = 0x9F
    const val CMD_GAME = 0xA5
    /** The output gain (low or high) and the hardware volume (0-60) writes: they raise the output level, so the app writes them only from their DAC page rows. */
    const val CMD_GAIN_WRITE = 0xA0
    const val CMD_VOLUME_WRITE = 0x93
    const val VOLUME_MAX = 60
    const val PRESET_BANDS = 8
    /** The slot argument of 8B that asks for the active slot. */
    const val ACTIVE_SLOT = 0xFF
    /** The one LED of the DS3. */
    const val LED = 0
    const val FILTER_COUNT = 8

    /** The type code of a band that is off. */
    const val TYPE_OFF = 0

    private fun u(p: ByteArray, i: Int) = p[i].toInt() and 255
    private fun buf(p: ByteArray): ByteBuffer = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
    private fun int32(p: ByteArray, i: Int) = buf(p).getInt(i)

    // ---- frames ------------------------------------------------------------------------------------------------------------------------------

    enum class Kind { READ, WRITE }

    /**
     * One request. [payload] is the 63 bytes after the report ID; [what] is for logs; [reply] is what the answer starts with (`77 CMD`, and the slot and band the request named, null = any byte); [replyRequired] is false for a
     * write, whose own answer is only noted (the proof of a write is the read after it); [delayAfterMs] is the pause before the next request.
     */
    class Frame(val kind: Kind, val payload: ByteArray, val what: String, val reply: List<Int?>, val replyRequired: Boolean = kind == Kind.READ, val delayAfterMs: Long = 0) {
        /** The full report with its ID (64 bytes). */
        val report: ByteArray get() = byteArrayOf(REPORT_ID.toByte()) + payload
        fun accepts(answer: ByteArray): Boolean = answer.size == PAYLOAD_BYTES && reply.withIndex().all { (i, e) -> e == null || u(answer, i) == e }
    }

    /** The payload of a command: `77 CMD` and the argument bytes from byte 2. */
    fun payload(cmd: Int, vararg args: Int): ByteArray {
        require(2 + args.size <= PAYLOAD_BYTES) { "Too many bytes for one report" }
        val p = ByteArray(PAYLOAD_BYTES)
        p[0] = MAGIC.toByte(); p[1] = cmd.toByte()
        args.forEachIndexed { i, a -> p[2 + i] = a.toByte() }
        return p
    }

    private fun read(cmd: Int, what: String, vararg args: Int, echo: Int = args.size): Frame =
        Frame(Kind.READ, payload(cmd, *args), what, listOf(MAGIC, cmd) + args.take(echo))

    fun firmwareQuery() = read(CMD_FIRMWARE, "read firmware")
    fun layoutQuery() = read(CMD_LAYOUT, "read slot layout")
    fun switchQuery() = read(CMD_SWITCH_READ, "read EQ switch")
    /** A slot's overall gain and name: the reply names the slot at byte 2; for [ACTIVE_SLOT] it names the active one, so nothing is echoed. */
    fun slotInfoQuery(slot: Int) = if (slot == ACTIVE_SLOT) read(CMD_SLOT_INFO, "read the active slot", ACTIVE_SLOT, echo = 0) else read(CMD_SLOT_INFO, "read slot $slot gain and name", slot)
    fun bandQuery(slot: Int, band: Int) = read(CMD_BAND_READ, "read slot $slot band $band", slot, band)
    fun usbModeQuery() = read(CMD_USB_MODE, "read USB mode")
    fun volumeQuery() = read(CMD_VOLUME, "read volume")
    fun gainQuery() = read(CMD_GAIN, "read gain")
    fun filterQuery() = read(CMD_FILTER_READ, "read digital filter")
    fun upsamplingQuery() = read(CMD_UPSAMPLING, "read upsampling")
    fun ledQuery() = read(CMD_LED_READ, "read LED state", LED)
    fun ledColourQuery() = read(CMD_LED_COLOUR, "read LED colour", LED)
    fun formatQuery() = read(CMD_FORMAT, "read sample format")
    fun gameQuery() = read(CMD_GAME, "read game effect")

    /**
     * What a read opens with: firmware, layout, EQ switch, the active slot (asked twice, [FosiSession]: its reply echoes nothing, so a stale mailbox could pass for it), then the user slots' gain and name. The active slot comes before the
     * slots on purpose: a stale answer to the first `8B` request is the previous request's, which is not an `8B` reply.
     */
    fun headQueries(model: FosiCatalog.Model): List<Frame> =
        listOf(firmwareQuery(), layoutQuery(), switchQuery(), slotInfoQuery(ACTIVE_SLOT)) + model.userSlots.map { slotInfoQuery(it) }

    /** The bands 0 until [count] of [slot]. */
    fun bandQueries(slot: Int, count: Int): List<Frame> = List(count) { bandQuery(slot, it) }

    /** The DAC page reads after the bands; the game effect only where the unit is in UAC 1.0 ([usbMode] 1). */
    fun settingQueries(usbMode: Int? = 0): List<Frame> =
        listOf(usbModeQuery(), volumeQuery(), gainQuery(), filterQuery(), upsamplingQuery(), ledQuery(), ledColourQuery(), formatQuery()) + if (usbMode == 1) listOf(gameQuery()) else emptyList()

    // ---- writes ------------------------------------------------------------------------------------------------------------------------------

    /** One band as the unit holds it: the type code and the four float32 fields as their bit patterns (what a read-back compares). */
    data class RawBand(val slot: Int, val index: Int, val nativeType: Int, val frequencyBits: Int, val qBits: Int, val bandwidthBits: Int, val gainBits: Int) {
        val frequencyHz: Double get() = Float.fromBits(frequencyBits).toDouble()
        val q: Double get() = Float.fromBits(qBits).toDouble()
        val bandwidth: Double get() = Float.fromBits(bandwidthBits).toDouble()
        val gainDb: Double get() = Float.fromBits(gainBits).toDouble()
        val off: Boolean get() = nativeType == TYPE_OFF
    }

    private fun bits(x: Double): Int = x.toFloat().let { if (it == 0f) 0f else it }.toRawBits()

    /** The `8D` payload of [b]. */
    fun bandWritePayload(b: RawBand): ByteArray {
        require(b.slot in 0..255 && b.index in 0..255 && b.nativeType in 0..255) { "Band field out of a byte" }
        val p = payload(CMD_BAND_WRITE, b.slot, b.index, b.nativeType)
        buf(p).apply { putInt(5, b.frequencyBits); putInt(9, b.qBits); putInt(13, b.bandwidthBits); putInt(17, b.gainBits) }
        return p
    }

    fun bandWrite(b: RawBand, delayAfterMs: Long = 0) =
        Frame(Kind.WRITE, bandWritePayload(b), "write slot ${b.slot} band ${b.index}", listOf(MAGIC, CMD_BAND_WRITE, b.slot, b.index), delayAfterMs = delayAfterMs)

    /** Reject a name a read could not reproduce exactly. Never split a multi-byte character. */
    fun nameBytes(model: FosiCatalog.Model, name: String): ByteArray {
        val bytes = name.encodeToByteArray()
        require(name.isNotBlank() && '\u0000' !in name && bytes.decodeToString() == name && bytes.size <= model.nameBytes) {
            "A slot name must be nonblank UTF-8 without NUL and fit in ${model.nameBytes} bytes"
        }
        return bytes.copyOf(model.nameBytes)
    }

    /** The `8C` payload: the slot, the overall gain as an int32 in whole dB and the slot's name as 16 bytes (the bytes the unit holds: [name] is not re-encoded). */
    fun slotWritePayload(slot: Int, gainDb: Int, name: ByteArray): ByteArray {
        require(name.size == 16) { "A slot name is 16 bytes" }
        val p = payload(CMD_SLOT_WRITE, slot)
        buf(p).putInt(3, gainDb)
        name.copyInto(p, 7)
        return p
    }

    fun slotWrite(slot: Int, gainDb: Int, name: ByteArray, delayAfterMs: Long = 0) =
        Frame(Kind.WRITE, slotWritePayload(slot, gainDb, name), "write slot $slot overall gain $gainDb dB and name", listOf(MAGIC, CMD_SLOT_WRITE, slot), delayAfterMs = delayAfterMs)

    fun selectSlot(slot: Int, delayAfterMs: Long = 0) = Frame(Kind.WRITE, payload(CMD_SELECT, slot), "select slot $slot and store the choice", listOf(MAGIC, CMD_SELECT), delayAfterMs = delayAfterMs)
    fun eqSwitch(on: Boolean, delayAfterMs: Long = 0) = Frame(Kind.WRITE, payload(CMD_SWITCH_WRITE, if (on) 1 else 0), "EQ switch ${if (on) "on" else "off"}", listOf(MAGIC, CMD_SWITCH_WRITE), delayAfterMs = delayAfterMs)
    fun digitalFilter(value: Int, delayAfterMs: Long = 0): Frame {
        require(value in 0 until FILTER_COUNT) { "Digital filter $value is not 0-${FILTER_COUNT - 1}" }
        return Frame(Kind.WRITE, payload(CMD_FILTER_WRITE, value), "digital filter $value", listOf(MAGIC, CMD_FILTER_WRITE), delayAfterMs = delayAfterMs)
    }
    fun gainWrite(high: Int, delayAfterMs: Long = 0): Frame {
        require(high in 0..1) { "Gain $high is not 0 (low) or 1 (high)" }
        return Frame(Kind.WRITE, payload(CMD_GAIN_WRITE, high), "gain ${if (high == 1) "high" else "low"}", listOf(MAGIC, CMD_GAIN_WRITE), delayAfterMs = delayAfterMs)
    }
    fun volumeWrite(value: Int, delayAfterMs: Long = 0): Frame {
        require(value in 0..VOLUME_MAX) { "Volume $value is not 0-$VOLUME_MAX" }
        return Frame(Kind.WRITE, payload(CMD_VOLUME_WRITE, value), "volume $value", listOf(MAGIC, CMD_VOLUME_WRITE), delayAfterMs = delayAfterMs)
    }
    fun led(on: Boolean, delayAfterMs: Long = 0) = Frame(Kind.WRITE, payload(CMD_LED_WRITE, LED, if (on) 1 else 0), "LED ${if (on) "on" else "off"}", listOf(MAGIC, CMD_LED_WRITE, LED), delayAfterMs = delayAfterMs)

    /** The three mode settings of the DS3 web app. Never part of an EQ send. */
    internal fun modeWrite(id: String, value: Int, delayAfterMs: Long): Frame {
        val cmd = when (id) {
            FamilySettings.UPSAMPLING -> CMD_UPSAMPLING_WRITE
            FamilySettings.USB_MODE -> CMD_USB_MODE_WRITE
            FamilySettings.GAME -> CMD_GAME_WRITE
            else -> throw IllegalArgumentException("Unknown DS3 mode $id")
        }
        require(value in 0..(if (cmd == CMD_GAME_WRITE) 2 else 1)) { "Invalid $id value $value" }
        return Frame(Kind.WRITE, payload(cmd, value), "$id $value", listOf(MAGIC, cmd), delayAfterMs = delayAfterMs)
    }

    // ---- the allow-list ----------------------------------------------------------------------------------------------------------------------

    /** The commands that change something: a frame with one of them needs [FosiCatalog.DS3_WRITE]. */
    val MUTATING: Set<Int> = setOf(CMD_BAND_WRITE, CMD_SLOT_WRITE, CMD_SELECT, CMD_SWITCH_WRITE, CMD_FILTER_WRITE, CMD_LED_WRITE, CMD_GAIN_WRITE, CMD_VOLUME_WRITE,
        CMD_UPSAMPLING_WRITE, CMD_USB_MODE_WRITE, CMD_GAME_WRITE)
    private val PLAIN_READS: Set<Int> = setOf(CMD_FIRMWARE, CMD_LAYOUT, CMD_SWITCH_READ, CMD_USB_MODE, CMD_VOLUME, CMD_GAIN, CMD_FILTER_READ, CMD_UPSAMPLING, CMD_FORMAT, CMD_GAME)

    private fun zeroFrom(p: ByteArray, from: Int) = (from until p.size).all { p[it] == 0.toByte() }

    /**
     * The frame [payload] is a command of the DS3 that this driver may send: a read of the list above, or a write of a user slot of [model] (slots 7-9, bands 0-7 or 0-31, an offered type or off, gain -30..0 dB), the EQ switch, a digital filter, the LED,
     * the output gain (0 or 1) or the volume (0-60), or a slot select (`92`) of any slot 0-9: a select changes no slot's content. Presets can be read by number (eight bands).
     * The mode writes also require the specific setting to be released or a bench model. Everything else is refused.
     */
    fun isAllowed(model: FosiCatalog.Model, payload: ByteArray): Boolean {
        if (payload.size != PAYLOAD_BYTES || u(payload, 0) != MAGIC) return false
        val cmd = u(payload, 1)
        val slot = u(payload, 2)
        val userSlot = slot in model.userSlots
        // Keep all other DAC controls read only on the eight-band identity.
        if (model.uac1 && cmd in MUTATING) when (cmd) {
            CMD_BAND_WRITE, CMD_SLOT_WRITE -> if (!model.eqWrites) return false
            CMD_SWITCH_WRITE -> if (!model.allowsSetting(FamilySettings.EQ_SWITCH)) return false
            CMD_SELECT, CMD_USB_MODE_WRITE, CMD_GAME_WRITE -> Unit
            else -> return false
        }
        val preset = slot < model.slotsPredefined
        return when (cmd) {
            in PLAIN_READS -> zeroFrom(payload, 2)
            CMD_SLOT_INFO -> (userSlot || preset || slot == ACTIVE_SLOT) && zeroFrom(payload, 3)
            CMD_BAND_READ -> zeroFrom(payload, 4) && when {
                userSlot -> u(payload, 3) < model.bandCount
                preset -> u(payload, 3) < PRESET_BANDS
                else -> false
            }
            CMD_LED_READ, CMD_LED_COLOUR -> slot == LED && zeroFrom(payload, 3)
            CMD_BAND_WRITE -> userSlot && u(payload, 3) < model.bandCount && (u(payload, 4) == TYPE_OFF || u(payload, 4) in model.typeCodes.values) && zeroFrom(payload, 21) && floatsFinite(payload)
            CMD_SLOT_WRITE -> userSlot && int32(payload, 3) in gainFloor(model)..model.preampMaxDb && zeroFrom(payload, 23)
            CMD_SELECT -> slot < model.slotsTotal && zeroFrom(payload, 3)
            CMD_SWITCH_WRITE -> slot in 0..1 && zeroFrom(payload, 3)
            CMD_FILTER_WRITE -> slot in 0 until FILTER_COUNT && zeroFrom(payload, 3)
            CMD_LED_WRITE -> slot == LED && u(payload, 3) in 0..1 && zeroFrom(payload, 4)
            CMD_GAIN_WRITE -> slot in 0..1 && zeroFrom(payload, 3)
            CMD_VOLUME_WRITE -> slot in 0..VOLUME_MAX && zeroFrom(payload, 3)
            CMD_UPSAMPLING_WRITE -> model.allowsSetting(FamilySettings.UPSAMPLING) && slot in 0..1 && zeroFrom(payload, 3)
            CMD_USB_MODE_WRITE -> model.allowsSetting(FamilySettings.USB_MODE) && slot in 0..1 && zeroFrom(payload, 3)
            CMD_GAME_WRITE -> model.allowsSetting(FamilySettings.GAME) && slot in 0..2 && zeroFrom(payload, 3)
            else -> false
        }
    }

    private fun floatsFinite(p: ByteArray): Boolean = (0 until 4).all { Float.fromBits(int32(p, 5 + 4 * it)).isFinite() }

    /** The lowest overall gain a send writes: the register's own floor, raised to Contour's ([Preamp.FLOOR_DB], -30 dB). */
    fun gainFloor(model: FosiCatalog.Model): Int = maxOf(model.preampMinDb, Preamp.FLOOR_DB.toInt())

    /** Throws before anything is sent when [payload] is not a frame [isAllowed] lets through, or when it changes something and [FosiCatalog.DS3_WRITE] is false. */
    fun requireSendable(model: FosiCatalog.Model, payload: ByteArray) {
        require(isAllowed(model, payload)) { "Not a frame this driver sends to a Fosi Audio DS3: ${payload.copyOf(minOf(payload.size, 8)).joinToString(" ") { "%02x".format(it.toInt() and 255) }}" }
        check(!(u(payload, 1) in MUTATING && model.writesBlocked)) { FosiCatalog.READ_ONLY_TEXT }
    }

    // ---- replies -----------------------------------------------------------------------------------------------------------------------------

    private fun isReply(p: ByteArray, cmd: Int) = p.size == PAYLOAD_BYTES && u(p, 0) == MAGIC && u(p, 1) == cmd

    /** The firmware as the unit says it: three bytes, decoded as the maker's web app does (BCD when both digits of a byte are 0-9, else the number itself). */
    data class Firmware(val raw: List<Int>) {
        val parts: List<Int> get() = raw.map { b -> val hi = b shr 4; val lo = b and 15; if (hi <= 9 && lo <= 9) hi * 10 + lo else b }
        val text: String get() = parts.joinToString(".")
        /** At least [min] (major, minor, patch). */
        fun atLeast(min: List<Int>): Boolean {
            for (i in 0 until 3) { val a = parts.getOrElse(i) { 0 }; val b = min.getOrElse(i) { 0 }; if (a != b) return a > b }
            return true
        }
    }

    fun parseFirmware(p: ByteArray): Firmware { require(isReply(p, CMD_FIRMWARE)) { "Not a DS3 firmware reply" }; return Firmware(listOf(u(p, 2), u(p, 3), u(p, 4))) }

    /** The slot layout: [total] slots, the first [predefined] of them factory presets. */
    data class Layout(val total: Int, val predefined: Int)
    fun parseLayout(p: ByteArray): Layout { require(isReply(p, CMD_LAYOUT)) { "Not a DS3 slot layout reply" }; return Layout(u(p, 2), u(p, 3)) }

    /** The EQ switch and the slot byte of its reply. */
    data class EqSwitch(val on: Boolean, val slot: Int)
    fun parseSwitch(p: ByteArray): EqSwitch {
        require(isReply(p, CMD_SWITCH_READ) && u(p, 2) in 0..1) { "Not a DS3 EQ switch reply" }
        return EqSwitch(u(p, 2) == 1, u(p, 3))
    }

    /** A slot's overall gain (whole dB) and the 16 bytes of its name as the unit holds them. */
    class SlotInfo(val slot: Int, val gainDb: Int, val nameBytes: ByteArray) {
        val name: String get() = nameBytes.indexOf(0.toByte()).let { n -> String(nameBytes, 0, if (n < 0) nameBytes.size else n, Charsets.UTF_8) }
        override fun equals(other: Any?) = other is SlotInfo && slot == other.slot && gainDb == other.gainDb && nameBytes.contentEquals(other.nameBytes)
        override fun hashCode() = (slot * 31 + gainDb) * 31 + nameBytes.contentHashCode()
        override fun toString() = "slot $slot gain $gainDb dB name \"$name\""
    }
    fun parseSlotInfo(p: ByteArray, slot: Int? = null): SlotInfo {
        require(isReply(p, CMD_SLOT_INFO) && (slot == null || u(p, 2) == slot)) { "Not the reply to a read of slot ${slot ?: "(active)"}" }
        return SlotInfo(u(p, 2), int32(p, 3), p.copyOfRange(7, 23))
    }

    fun parseBand(p: ByteArray, slot: Int, band: Int): RawBand {
        require(isReply(p, CMD_BAND_READ) && u(p, 2) == slot && u(p, 3) == band) { "Not the reply to a read of slot $slot band $band" }
        return RawBand(slot, band, u(p, 4), int32(p, 5), int32(p, 9), int32(p, 13), int32(p, 17))
    }

    /** The single value of a one-byte setting read (byte 2); the LED state is byte 3 of its reply ([parseLed]). */
    fun parseByte(p: ByteArray, cmd: Int): Int { require(isReply(p, cmd)) { "Not a reply to command 0x%02x".format(cmd) }; return u(p, 2) }

    /** The LED state (97): the LED echoed at byte 2, on or off at byte 3. */
    fun parseLed(p: ByteArray): Boolean { require(isReply(p, CMD_LED_READ) && u(p, 2) == LED && u(p, 3) in 0..1) { "Not a DS3 LED reply" }; return u(p, 3) == 1 }

    /** The LED colour and state (98): R, G, B at bytes 3-5, the state at byte 6 (0 off, 1 steady, 2 slow blink, 3 fast blink, 4 breathing). */
    data class LedColour(val rgb: Int, val state: Int) {
        val stateText: String get() = listOf("OFF", "STEADY", "SLOW BLINK", "FAST BLINK", "BREATHING").getOrNull(state) ?: "STATE $state"
    }
    fun parseLedColour(p: ByteArray): LedColour { require(isReply(p, CMD_LED_COLOUR) && u(p, 2) == LED) { "Not a DS3 LED colour reply" }; return LedColour((u(p, 3) shl 16) or (u(p, 4) shl 8) or u(p, 5), u(p, 6)) }

    /** The sample format now playing (9F): the rate in Hz (int32 at byte 2), and 0 PCM, 1 DoP, 2 native DSD at byte 6. */
    data class SampleFormat(val rateHz: Int, val format: Int) {
        val formatText: String get() = listOf("PCM", "DoP", "DSD").getOrNull(format) ?: "FORMAT $format"
    }
    fun parseFormat(p: ByteArray): SampleFormat { require(isReply(p, CMD_FORMAT)) { "Not a DS3 sample format reply" }; return SampleFormat(int32(p, 2), u(p, 6)) }

    /** The DAC page values one read holds; a value the unit did not answer for is null. */
    data class DacReads(val usbMode: Int?, val volume: Int?, val gain: Int?, val filter: Int?, val upsampling: Int?, val led: Boolean?, val ledColour: LedColour?, val format: SampleFormat?, val game: Int?)

    // ---- the state ---------------------------------------------------------------------------------------------------------------------------

    /** [slot] is the slot whose bands were read. A picker read follows [active] when the slot is offered, including eight-band presets. */
    class Snapshot(val model: FosiCatalog.Model, val firmware: Firmware, val layout: Layout, val eqSwitch: EqSwitch, val slots: Map<Int, SlotInfo>, val active: SlotInfo, val slot: Int,
                   val bands: List<RawBand>, val settings: DacReads) {
        /** A writable row in the same units as [FosiSession.readSetting], null if the read gave no value. */
        fun settingValue(id: String): Int? = when (id) {
            FamilySettings.EQ_SWITCH -> if (eqSwitch.on) 1 else 0
            FamilySettings.FILTER -> settings.filter
            FamilySettings.LIGHT -> settings.led?.let { if (it) 1 else 0 }
            FamilySettings.GAIN -> settings.gain
            FamilySettings.VOLUME -> settings.volume
            FamilySettings.UPSAMPLING -> settings.upsampling
            FamilySettings.USB_MODE -> settings.usbMode
            FamilySettings.GAME -> settings.game
            else -> null
        }

        /** The unit plays one of the user slots (an EQ written to it is what plays while the EQ switch is on). */
        val onUserSlot: Boolean get() = active.slot in model.userSlots
        val slotInfo: SlotInfo? get() = slots[slot]
        val bandsRead: Int get() = bands.size
        /** The existing send and setting checks read user slots only. Keep the picker metadata across those checks. */
        fun withPickerInfo(previous: Snapshot): Snapshot {
            val samePreset = !onUserSlot && previous.slot == active.slot && slot != active.slot
            return Snapshot(model, firmware, layout, eqSwitch, previous.slots + slots, active,
                if (samePreset) previous.slot else slot, if (samePreset) previous.bands else bands, settings)
        }

        fun withSlotInfo(info: SlotInfo) = Snapshot(model, firmware, layout, eqSwitch, slots + (info.slot to info),
            if (info.slot == active.slot) info else active, slot, bands, settings)

        /** The rate of the stream the unit reported (9F), null when it did not say: shelf corners and octave widths are held and read for it ([FosiPlay]). */
        val reportedRateHz: Int? get() = settings.format?.rateHz?.takeIf { it in 8000..768000 }
        /** The rate for shelf corners and octave widths: the reported one, else [FosiPlay.DEFAULT_RATE_HZ]. */
        val rateHz: Int get() = FosiPlay.rateOr48k(reportedRateHz)
        /** Why a send would be refused for this unit, or null: the layout, the firmware or the DS3's hardware upsampling. */
        val writeBlocker: String? get() = when {
            !model.eqWrites -> UAC1_EQ_READ_ONLY
            settings.usbMode != (if (model.uac1) 1 else 0) -> "The DS3 USB mode differs from the attached identity"
            layout != Layout(model.slotsTotal, model.slotsPredefined) -> "The DS3 reports ${layout.total} slots with ${layout.predefined} presets, not ${model.slotsTotal} and ${model.slotsPredefined}: Contour does not write it"
            !firmware.atLeast(model.minFirmware) -> "The DS3 firmware ${firmware.text} has 8 bands per slot; Contour writes 32-band firmware (${model.minFirmware.joinToString(".")} or newer) only"
            slot !in model.userSlots -> "${slotInfo?.name?.takeIf(String::isNotBlank) ?: model.slotName(slot)} is read only in Contour"
            bands.size != model.bandCount -> "The DS3 did not answer for all ${model.bandCount} bands: nothing is written"
            settings.upsampling == null -> "The DS3 did not say whether upsampling is on: nothing is written"
            settings.upsampling != 0 -> UPSAMPLING_ON
            else -> null
        }
        /** The bands that do something, in the unit's order. */
        val audible: List<RawBand> get() = bands.filter { !it.off }
    }

    const val UAC1_EQ_READ_ONLY = "Switch the DS3 to UAC 2.0 to send EQ"
    const val UPSAMPLING_ON = "The DS3's upsampling is on, so its EQ cannot play: switch upsampling off on the DAC page, then send again"

    /** The text of a type code: the short name of a type Contour offers, `off`, else `code N`. */
    fun typeText(model: FosiCatalog.Model, code: Int): String = if (code == TYPE_OFF) "off" else model.typeOf(code)?.let { shortName(it) } ?: "code $code"
    private fun shortName(t: FilterType) = when (t) {
        FilterType.PEAK -> "PK"
        FilterType.LOW_SHELF -> "LS"
        FilterType.HIGH_SHELF -> "HS"
        FilterType.LOW_PASS -> "LP"
        FilterType.HIGH_PASS -> "HP"
        FilterType.BAND_PASS -> "BP"
        FilterType.ALL_PASS -> "AP"
        FilterType.NOTCH -> "NO"
        FilterType.BAND_STOP -> "BS"
    }

    // ---- planning ----------------------------------------------------------------------------------------------------------------------------

    /** The band a position holds when it is not used: off, Q [FosiCatalog.Model.unusedQ], the record's bandwidth, 0 dB, the frequency of the maker's flat set for that position. */
    fun unusedBand(model: FosiCatalog.Model, slot: Int, index: Int) =
        RawBand(slot, index, TYPE_OFF, bits(model.flatFrequenciesHz[index]), bits(model.unusedQ), bits(model.bandwidth), bits(0.0))

    /** All bands of a slot as a send writes them: the enabled bands sorted by frequency, then the unused ones at their positions. [bands] must have passed [issues]. */
    fun plan(model: FosiCatalog.Model, slot: Int, bands: List<Band>, rateHz: Int = FosiPlay.DEFAULT_RATE_HZ): List<RawBand> {
        require(slot in model.userSlots) { "Slot $slot is not one of ${model.userSlots.joinToString(", ")}" }
        val used = bands.filter { it.enabled }.sortedBy { it.freqHz }
        require(used.size <= model.bandCount) { "${used.size} bands; ${model.name} has ${model.bandCount}" }
        return List(model.bandCount) { i ->
            val b = used.getOrNull(i) ?: return@List unusedBand(model, slot, i)
            val code = model.typeCodes[b.type] ?: throw IllegalArgumentException("${b.type.name} is not a DS3 filter type Contour writes")
            val gain = if (b.type.isPass) 0.0 else b.gainDb
            // Refuse unrepresentable bands first. Only read-back rounding can then take a held value past a limit.
            FosiPlay.refusal(model, bands.indexOfFirst { it === b } + 1, b.type, b.freqHz, b.q, gain, rateHz)?.let { throw BandRefusal(listOf(it)) }
            val held = FosiPlay.held(model, b.type, b.freqHz, b.q, gain, rateHz) ?: throw BandRefusal(listOf("Band ${bands.indexOfFirst { it === b } + 1}: ${b.freqHz} Hz is not below half the sample rate"))
            val freqHz = held.freqHz.coerceIn(model.minFrequencyHz, model.maxFrequencyHz)
            val q = held.q.coerceIn(model.minQ, model.maxQ)
            RawBand(slot, i, code, bits(freqHz), bits(q), bits(held.bandwidth ?: model.bandwidth), bits(gain))
        }
    }

    /** The overall gain register for [preampDb] (the effective preamp of the profile): whole dB, rounded down. */
    fun gainRegister(preampDb: Double): Int = Preamp.floorTo(preampDb, 1.0).toInt()

    /** Why [bands] cannot be sent to [model] (empty = they can): the ranges of the record. The bands are not otherwise judged: the unit plays what it plays (the record's `peq.types` map decides which code a type is written as). */
    fun issues(model: FosiCatalog.Model, bands: List<Band>, rateHz: Int? = null): List<String> = buildList {
        checkBands(model, bands, rateHz) { add(it()) }
    }

    /** Stop at the first issue without building messages for library candidates. */
    internal fun canMatch(model: FosiCatalog.Model, bands: List<Band>, rateHz: Int): Boolean {
        checkBands(model, bands, rateHz) { return false }
        return true
    }

    private inline fun checkBands(model: FosiCatalog.Model, bands: List<Band>, rateHz: Int?, issue: (() -> String) -> Unit) {
        if (bands.size > model.bandCount) {
            issue { "${bands.size} bands; ${model.name} accepts ${model.bandCount}; no truncation" }
            return
        }
        bands.forEachIndexed { i, b ->
            if (!b.enabled) return@forEachIndexed
            val n = i + 1
            if (b.type !in model.types) { issue { "Band $n: type unsupported" }; return@forEachIndexed }
            val freqOk = b.freqHz.isFinite() && b.freqHz in model.minFrequencyHz..model.maxFrequencyHz
            val gainOk = b.type.isPass || (b.gainDb.isFinite() && b.gainDb in model.minGainDb..model.maxGainDb)
            val qOk = b.q.isFinite() && b.q in model.minQ..model.maxQ
            if (!freqOk) issue { "Band $n: freq ${num(b.freqHz)} Hz outside ${num(model.minFrequencyHz)}-${num(model.maxFrequencyHz)} Hz" }
            if (!gainOk) issue { "Band $n: gain ${num(b.gainDb)} dB outside ${num(model.minGainDb)}..${num(model.maxGainDb)} dB" }
            if (!qOk) issue { "Band $n: Q %.2f outside %.2f-%.2f".format(java.util.Locale.ROOT, b.q, model.minQ, model.maxQ) }
            // what the unit would have to hold for this band ([FosiPlay]): only when the band is inside the ranges above; [rateHz] null defers shelf corners and octave widths (the send looks at it with the rate the unit reports)
            if (freqOk && gainOk && qOk) FosiPlay.refusalReason(model, n, b.type, b.freqHz, b.q, if (b.type.isPass) 0.0 else b.gainDb, rateHz)?.let { issue(it) }
        }
    }

    private fun num(x: Double): String = if (x.isFinite() && x == Math.rint(x) && abs(x) < 1e9) x.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, x)

    /** The requests of a send, for its progress: the read before (head, bands, DAC page), per band a write and a read-back, the gain and its check, the select and the active slot, the switch, and the read after. */
    fun plannedRequests(model: FosiCatalog.Model): Int {
        val read = headQueries(model).size + 1 + model.bandCount + settingQueries(if (model.uac1) 1 else 0).size // the active slot is asked twice
        return read + 2 * model.bandCount + 2 + 3 + 3 + read
    }

    // ---- comparing ---------------------------------------------------------------------------------------------------------------------------

    /** What decides the sound of a band: the Q of a shelf and the gain of a pass filter do not play (the unit plays its own shelf Q, [FosiPlay]). */
    private fun key(b: RawBand, model: FosiCatalog.Model): List<Int> {
        val type = model.typeOf(b.nativeType)
        val width = when (type) {
            FilterType.BAND_PASS, FilterType.BAND_STOP -> b.bandwidthBits
            FilterType.LOW_SHELF, FilterType.HIGH_SHELF -> 0
            else -> b.qBits
        }
        val code = if (type == FilterType.PEAK) model.typeCodes.getValue(type) else b.nativeType
        return listOf(code, b.frequencyBits, width, if (type?.isPass == true) 0 else b.gainBits)
    }

    /** [a] and [b] play the same: the same audible bands (type, frequency, effective width and gain), in any order. */
    fun sameSound(model: FosiCatalog.Model, a: List<RawBand>, b: List<RawBand>): Boolean {
        val order = compareBy<List<Int>>({ it[0] }, { it[1] }, { it[2] }, { it[3] })
        return a.filter { !it.off }.map { key(it, model) }.sortedWith(order) == b.filter { !it.off }.map { key(it, model) }.sortedWith(order)
    }

    /** What the unit holds against what a send meant: empty = every band of [planned] (type, frequency, Q, bandwidth and gain as written), the overall gain, the name, the active slot and the EQ switch read back as written. */
    fun mismatches(planned: List<RawBand>, slot: Int, gainDb: Int, nameBytes: ByteArray, back: Snapshot, activated: Boolean = true): List<String> {
        val out = ArrayList<String>()
        val have = back.bands.associateBy { it.index }
        for (b in planned) {
            val r = have[b.index]
            if (r == null) { out += "band ${b.index} was not read"; continue }
            if (r != b) out += "band ${b.index} ${describe(back.model, b)} -> ${describe(back.model, r)}"
        }
        val info = back.slots[slot]
        if (back.slot != slot) out += "the unit was read for slot ${back.slot}, not $slot"
        if (info == null) out += "slot $slot gain and name were not read"
        else {
            if (info.gainDb != gainDb) out += "overall gain $gainDb dB -> ${info.gainDb} dB"
            if (!info.nameBytes.contentEquals(nameBytes)) out += "the name of slot $slot changed"
        }
        if (activated && back.active.slot != slot) out += "the active slot is ${back.active.slot}, not $slot"
        if (activated && !back.eqSwitch.on) out += "the EQ switch reads off"
        return out
    }

    fun describe(model: FosiCatalog.Model, b: RawBand): String =
        if (b.off) "off" else "${typeText(model, b.nativeType)} ${"%.3f".format(java.util.Locale.ROOT, b.frequencyHz)} Hz ${"%.3f".format(java.util.Locale.ROOT, b.gainDb)} dB Q ${"%.3f".format(java.util.Locale.ROOT, b.q)} bw ${"%.3f".format(java.util.Locale.ROOT, b.bandwidth)}"

    private fun unsupportedType(b: RawBand) = "Band ${b.index + 1}: the DS3 holds filter type code ${b.nativeType}, which Contour does not write"

    /** Check the raw fields before rounding and the values the library will actually store after conversion. */
    internal fun importIssue(model: FosiCatalog.Model, b: RawBand, rateHz: Int): String? {
        if (b.off) return null
        val type = model.typeOf(b.nativeType) ?: return unsupportedType(b)
        val n = b.index + 1
        val octave = type == FilterType.BAND_PASS || type == FilterType.BAND_STOP
        if (octave) {
            FosiPlay.octaveIssue(b.frequencyHz, rateHz, b.bandwidth)?.let { return "Band $n: $it" }
        }
        if (!b.bandwidth.isFinite()) return "Band $n: non-finite values"
        bandImportIssue(n, model.name, b.frequencyHz, b.gainDb, b.q)?.let { return it }
        val band = requireNotNull(toBand(model, b, rateHz))
        if (octave && band.q <= 0.0) return "Band $n: cannot derive Q from ${b.bandwidth} octaves at ${b.frequencyHz} Hz"
        return bandImportIssue(n, model.name, band.freqHz, band.gainDb, band.q)
    }

    /**
     * [b] as the editor's band: the type Contour offers for its code, and the frequency, gain and Q the unit PLAYS for what it holds ([FosiPlay.wanted]: including the Q derived from a stored octave width), to 3 decimals; null for an off band. Check [importIssue] before importing. [rateHz] is the rate of the stream ([Snapshot.rateHz]).
     */
    fun toBand(model: FosiCatalog.Model, b: RawBand, rateHz: Int = FosiPlay.DEFAULT_RATE_HZ): Band? {
        if (b.off) return null
        val type = model.typeOf(b.nativeType) ?: throw IllegalArgumentException(unsupportedType(b))
        fun r3(x: Double) = Math.round(x * 1000.0) / 1000.0
        val gain = if (type.isPass) 0.0 else b.gainDb
        val played = FosiPlay.wanted(model, type, b.frequencyHz, b.q, gain, rateHz, b.bandwidth)
        return Band("dac${b.index}", type, r3(played.freqHz), if (type.isPass) 0.0 else r3(gain), r3(played.q))
    }
}
