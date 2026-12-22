package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Preamp

/**
 * The frames of the Fosi Audio DS3 and how its replies read. Pure Kotlin; the transport is the port's (`research/protocol/PROTOCOL.md`, "Fosi Audio DS3"): a request is an Output report 1 and its reply is read with
 * GET_REPORT Feature 1, which is a mailbox that can still hold the previous answer, so a reply counts only when it names the command (and the slot and band the request named).
 *
 * A frame is the report ID 1 and 63 bytes `77 CMD ...`, zero padded, little endian, floats IEEE 754 float32, no checksum. [Frame.payload] is the 63 bytes after the ID (what the link carries); every offset below counts
 * from `77` = byte 0, the ID not counted:
 *
 *  - read the firmware A6 (bytes 2, 3, 4), the slot layout 91 (total at 2, predefined at 3), the EQ switch 9E (on at 2, slot at 3), a slot's overall gain and name 8B slot (the slot echoed at 2, int32 gain at 3, 16 bytes
 *    of UTF-8 name at 7; slot FF asks for the active slot, which the reply names at 2), a band 8E slot band;
 *  - write a band 8D slot band type f32 frequency, f32 Q, f32 bandwidth, f32 gain (the layout of the 8E reply), the overall gain and name 8C slot int32 gain, 16 bytes of name, select a slot and store the choice 92 slot,
 *    the EQ switch 9D on, the digital filter A2 value, the LED 96 led state, the output gain A0 (0 low, 1 high), the hardware volume 93 (0-60),
 *    upsampling 80 (0 off, 1 on), USB mode 9B (0 UAC 2.0, 1 UAC 1.0) and game effect A4 (0 off, 1 FPS, 2 virtual 7.1, UAC 1.0 only).
 *  - the DAC page reads: 9C USB mode, 94 volume, A1 gain, A3 digital filter, 81 upsampling, 97 and 98 the LED, 9F sample format, A5 game effect.
 *
 * What may leave the app is [isAllowed], and nothing else: a frame that is not on that list is refused whoever built it ([FosiSuspendSession] checks [requireSendable] on every transfer).
 */
object FosiCodec {
    /** The bands the DS3 cannot be given, with what is allowed instead ([issues], [plan]): raised before any frame that changes the unit goes out. */
    class BandRefusal(val reasons: List<String>) : IllegalArgumentException(reasons.joinToString("; "))

    const val REPORT_ID = 1
    const val PAYLOAD_BYTES = 63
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
     * What a read opens with: firmware, layout, EQ switch, the active slot (asked twice, [FosiSuspendSession]: its reply echoes nothing, so a stale mailbox could pass for it), then the user slots' gain and name. The active slot comes before the
     * slots on purpose: a stale answer to the first `8B` request is the previous request's, which is not an `8B` reply.
     */
    fun headQueries(model: FosiModelSpec): List<Frame> =
        listOf(firmwareQuery(), layoutQuery(), switchQuery(), slotInfoQuery(ACTIVE_SLOT)) + model.userSlots.map { slotInfoQuery(it) }

    /** The bands 0 until [count] of [slot]. */
    fun bandQueries(slot: Int, count: Int): List<Frame> = List(count) { bandQuery(slot, it) }

    /** The DAC page reads after the bands; the game effect only where the unit is in UAC 1.0 ([usbMode] 1). */
    fun settingQueries(usbMode: Int? = 0): List<Frame> =
        listOf(usbModeQuery(), volumeQuery(), gainQuery(), filterQuery(), upsamplingQuery(), ledQuery(), ledColourQuery(), formatQuery()) + if (usbMode == 1) listOf(gameQuery()) else emptyList()

    /** One band as the unit holds it: the type code and the four float32 fields as their bit patterns (what a read-back compares). */
    data class RawBand(val slot: Int, val index: Int, val nativeType: Int, val frequencyBits: Int, val qBits: Int, val bandwidthBits: Int, val gainBits: Int) {
        val frequencyHz: Double get() = Float.fromBits(frequencyBits).toDouble()
        val q: Double get() = Float.fromBits(qBits).toDouble()
        val bandwidth: Double get() = Float.fromBits(bandwidthBits).toDouble()
        val gainDb: Double get() = Float.fromBits(gainBits).toDouble()
        val off: Boolean get() = nativeType == TYPE_OFF
    }

    internal fun bits(x: Double): Int = x.toFloat().let { if (it == 0f) 0f else it }.toRawBits()

    /** The `8D` payload of [b]. */
    fun bandWritePayload(b: RawBand): ByteArray {
        require(b.slot in 0..255 && b.index in 0..255 && b.nativeType in 0..255) { "Band field out of a byte" }
        val p = payload(CMD_BAND_WRITE, b.slot, b.index, b.nativeType)
        p.apply { putInt(5, b.frequencyBits); putInt(9, b.qBits); putInt(13, b.bandwidthBits); putInt(17, b.gainBits) }
        return p
    }

    fun bandWrite(b: RawBand, delayAfterMs: Long = 0) =
        Frame(Kind.WRITE, bandWritePayload(b), "write slot ${b.slot} band ${b.index}", listOf(MAGIC, CMD_BAND_WRITE, b.slot, b.index), delayAfterMs = delayAfterMs)

    /** Reject a name a read could not reproduce exactly. Never split a multi-byte character. */
    fun nameBytes(model: FosiModelSpec, name: String): ByteArray {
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
        p.putInt(3, gainDb)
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
    fun modeWrite(id: String, value: Int, delayAfterMs: Long): Frame {
        val cmd = when (id) {
            FosiSettings.UPSAMPLING -> CMD_UPSAMPLING_WRITE
            FosiSettings.USB_MODE -> CMD_USB_MODE_WRITE
            FosiSettings.GAME -> CMD_GAME_WRITE
            else -> throw IllegalArgumentException("Unknown DS3 mode $id")
        }
        require(value in 0..(if (cmd == CMD_GAME_WRITE) 2 else 1)) { "Invalid $id value $value" }
        return Frame(Kind.WRITE, payload(cmd, value), "$id $value", listOf(MAGIC, cmd), delayAfterMs = delayAfterMs)
    }

    fun isDeparture(payload: ByteArray) = payload.size == PAYLOAD_BYTES && u(payload, 0) == MAGIC &&
        (u(payload, 1) == CMD_USB_MODE_WRITE || u(payload, 1) == CMD_GAME_WRITE)

    val MUTATING get() = FosiFrameAllowList.mutatingCommands
    fun isAllowed(model: FosiModelSpec, payload: ByteArray) = FosiFrameAllowList.isAllowed(model, payload)
    fun requireSendable(model: FosiModelSpec, payload: ByteArray) = FosiFrameAllowList.requireSendable(model, payload)
    fun gainFloor(model: FosiModelSpec): Int = maxOf(model.preampMinDb, Preamp.FLOOR_DB.toInt())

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
        val name: String get() = nameBytes.indexOf(0.toByte()).let { n -> nameBytes.decodeToString(endIndex = if (n < 0) nameBytes.size else n) }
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
    fun parseByte(p: ByteArray, cmd: Int): Int { require(isReply(p, cmd)) { "Not a reply to command 0x${cmd.toString(16).padStart(2, '0')}" }; return u(p, 2) }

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

    /** [slot] is the slot whose bands were read. A picker read follows [active] when the slot is offered, including eight-band presets. */
    class Snapshot(val model: FosiModelSpec, val firmware: Firmware, val layout: Layout, val eqSwitch: EqSwitch, val slots: Map<Int, SlotInfo>, val active: SlotInfo, val slot: Int,
                   val bands: List<RawBand>, val settings: DacReads) {
        /** Use only the reported rate for display, never the default used for filter calculations. */
        fun settingValue(id: String): Int? = when (id) {
            FosiSettings.EQ_SWITCH -> if (eqSwitch.on) 1 else 0
            FosiSettings.FILTER -> settings.filter
            FosiSettings.LIGHT -> settings.led?.let { if (it) 1 else 0 }
            FosiSettings.GAIN -> settings.gain
            FosiSettings.VOLUME -> settings.volume
            FosiSettings.UPSAMPLING -> settings.upsampling
            FosiSettings.USB_MODE -> settings.usbMode
            FosiSettings.GAME -> settings.game
            FosiSettings.LED_COLOUR -> settings.ledColour?.rgb
            FosiSettings.SAMPLE_FORMAT -> reportedRateHz
            else -> null
        }

        fun settingNote(id: String): String? = when (id) {
            FosiSettings.LED_COLOUR -> settings.ledColour?.stateText
            FosiSettings.SAMPLE_FORMAT -> settings.format?.formatText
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
    fun typeText(model: FosiModelSpec, code: Int): String = if (code == TYPE_OFF) "off" else model.typeOf(code)?.let { shortName(it) } ?: "code $code"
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

    fun unusedBand(model: FosiModelSpec, slot: Int, index: Int) =
        FosiPlanning.unusedBand(model, slot, index)
    fun plan(model: FosiModelSpec, slot: Int, bands: List<Band>, rateHz: Int = FosiPlay.DEFAULT_RATE_HZ): List<RawBand> =
        FosiPlanning.plan(model, slot, bands, rateHz)
    fun gainRegister(preampDb: Double): Int =
        FosiPlanning.gainRegister(preampDb)
    fun issues(model: FosiModelSpec, bands: List<Band>, rateHz: Int? = null): List<String> =
        FosiPlanning.issues(model, bands, rateHz)
    fun canMatch(model: FosiModelSpec, bands: List<Band>, rateHz: Int): Boolean =
        FosiPlanning.canMatch(model, bands, rateHz)
    fun plannedRequests(model: FosiModelSpec): Int =
        FosiPlanning.plannedRequests(model)
    fun sameSound(model: FosiModelSpec, a: List<RawBand>, b: List<RawBand>): Boolean =
        FosiPlanning.sameSound(model, a, b)
    fun mismatches(planned: List<RawBand>, slot: Int, gainDb: Int, nameBytes: ByteArray, back: Snapshot, activated: Boolean = true): List<String> =
        FosiPlanning.mismatches(planned, slot, gainDb, nameBytes, back, activated)
    fun describe(model: FosiModelSpec, b: RawBand): String =
        FosiPlanning.describe(model, b)
    fun importIssue(model: FosiModelSpec, b: RawBand, rateHz: Int): String? =
        FosiPlanning.importIssue(model, b, rateHz)
    fun toBand(model: FosiModelSpec, b: RawBand, rateHz: Int = FosiPlay.DEFAULT_RATE_HZ): Band? =
        FosiPlanning.toBand(model, b, rateHz)
}
