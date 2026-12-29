package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Preamp
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.family.fosi.FosiCodec.Frame
import io.github.chronosauros.contour.family.fosi.FosiCodec.Kind
import kotlin.math.roundToLong

/**
 * The frames of the Fosi Audio C1's 10-band EQ (`research/protocol/PROTOCOL.md`, "Fosi Audio C1"). The report, mailbox and `77 CMD`
 * envelope are the DS3's ([FosiCodec.payload], [FosiCodec.Frame]); the commands are not. Offsets count from `77` = byte 0.
 * What may leave the app is [C1FrameAllowList] and nothing else.
 */
object C1Codec {
    class BandRefusal(val reasons: List<String>) : IllegalArgumentException(reasons.joinToString("; "))

    const val CMD_FIRMWARE = 0xA6
    const val CMD_MODE = 0xB8
    const val CMD_SELECT = 0xB7
    const val CMD_BAND_WRITE = 0xB9
    const val CMD_BAND_READ = 0xBA
    const val CMD_NAME_WRITE = 0xBB
    const val CMD_NAME_READ = 0xBC
    const val CMD_PREAMP_WRITE = 0xC6
    const val CMD_PREAMP_READ = 0xC7
    const val CMD_FPS = 0xA5
    const val CMD_FPS_WRITE = 0xA4
    const val CMD_MODULES = 0xB6
    const val CMD_MODULES_WRITE = 0xB5
    const val CMD_LIMITER_LEVEL = 0xBE
    const val CMD_LIMITER_LEVEL_WRITE = 0xBD
    const val CMD_FOOTSTEP_LEVEL = 0xC0
    const val CMD_FOOTSTEP_WRITE = 0xBF
    const val CMD_PEQ8 = 0x9E
    const val CMD_PEQ8_WRITE = 0x9D
    const val CMD_MODE_CONFIG = 0xC9
    const val CMD_MODE_SAVE = 0xC8
    const val CMD_VOLUME = 0x94
    const val CMD_VOLUME_WRITE = 0x93
    const val CMD_GAIN = 0xA1
    const val CMD_GAIN_WRITE = 0xA0
    const val CMD_MIC = 0x9B
    const val CMD_MIC_WRITE = 0x9A

    /** Modes 0-19 answer `C9` (working and library modes). */
    const val CONFIG_MODES = 20
    const val FOOTSTEP_GAMES = 5
    /** The end of the data of a `C8`, as of a `C9` reply: bytes 2..58. */
    const val CONFIG_END = 59
    /** The highest game, game level and limiter level a mode record may carry. */
    const val CONFIG_LEVEL_MAX = 4
    /** Where a mode record holds the game; its level follows. */
    private const val CONFIG_GAME = 2
    private val factoryName = Regex("fps_eq_\\d+")
    private const val NAME_AT = 3

    /** Codes 5 and 6 (band pass, notch) are drawn by the maker's panel but not offered: read as not editable, never written. */
    val typeCodes = mapOf(FilterType.PEAK to 0, FilterType.LOW_SHELF to 1, FilterType.HIGH_SHELF to 2,
        FilterType.LOW_PASS to 3, FilterType.HIGH_PASS to 4)

    fun typeOf(code: Int): FilterType? = typeCodes.entries.firstOrNull { it.value == code }?.key

    internal fun bits(x: Double): Int = x.toFloat().let { if (it == 0f) 0f else it }.toRawBits()
    internal fun number(bits: Int): Double = Float.fromBits(bits).toDouble()

    /** A stored float32 as the number it was typed as (4 decimals), the same on the JVM and in the browser. */
    internal fun shown(bits: Int): Double = number(bits).let { if (it.isFinite()) (it * 10000).roundToLong() / 10000.0 else it }

    private fun read(cmd: Int, what: String, vararg args: Int): Frame =
        Frame(Kind.READ, FosiCodec.payload(cmd, *args), what, listOf(FosiCodec.MAGIC, cmd) + args.toList())

    private fun write(payload: ByteArray, what: String, delayAfterMs: Long): Frame =
        Frame(Kind.WRITE, payload, what, listOf(FosiCodec.MAGIC, payload[1].toInt() and 255), delayAfterMs = delayAfterMs)

    fun firmwareQuery() = read(CMD_FIRMWARE, "read firmware")
    fun modeQuery() = read(CMD_MODE, "read the active mode")
    fun fpsQuery() = read(CMD_FPS, "read the FPS switch")
    fun modulesQuery() = read(CMD_MODULES, "read the modules")
    fun peq8Query() = read(CMD_PEQ8, "read the 8-band EQ switch")
    fun nameQuery(mode: Int) = read(CMD_NAME_READ, "read mode $mode name", mode)
    fun preampQuery(mode: Int) = read(CMD_PREAMP_READ, "read mode $mode Pre Gain", mode)
    /** `BA` asks for a band of a mode and the reply names both, so a stale mailbox or a wrong mode shows at once. */
    fun bandQuery(mode: Int, band: Int) = read(CMD_BAND_READ, "read mode $mode band $band", band, mode)
    fun volumeQuery() = read(CMD_VOLUME, "read volume")
    fun gainQuery() = read(CMD_GAIN, "read gain")
    fun micQuery() = read(CMD_MIC, "read microphone volume")
    fun configQuery(mode: Int) = read(CMD_MODE_CONFIG, "read the kept switches of mode $mode", mode)
    /** Each game has its own StepSense level. No read names the game the unit is set to. */
    fun stepLevelQuery(game: Int) = read(CMD_FOOTSTEP_LEVEL, "read the StepSense level of game $game", game)
    fun limiterLevelQuery() = read(CMD_LIMITER_LEVEL, "read the limiter level")
    fun stepWrite(game: Int, level: Int, delayAfterMs: Long = 0) =
        write(FosiCodec.payload(CMD_FOOTSTEP_WRITE, game, level), "StepSense game $game, level $level", delayAfterMs)
    fun limiterLevelWrite(level: Int, delayAfterMs: Long = 0) =
        write(FosiCodec.payload(CMD_LIMITER_LEVEL_WRITE, level), "limiter level $level", delayAfterMs)

    /** One band as the unit holds it: the on flag, the type code and the float32 words as their bit patterns. */
    data class RawBand(val mode: Int, val index: Int, val enabled: Int, val type: Int, val frequencyBits: Int, val qBits: Int, val gainBits: Int) {
        val frequencyHz get() = number(frequencyBits)
        val q get() = number(qBits)
        val gainDb get() = number(gainBits)
        val on get() = enabled != 0
    }

    /** The `B9` payload. It has no mode number: the unit writes the band of the ACTIVE mode. */
    fun bandWritePayload(b: RawBand): ByteArray {
        val p = FosiCodec.payload(CMD_BAND_WRITE, b.index, b.enabled, b.type)
        p.putInt(5, b.frequencyBits); p.putInt(9, b.qBits); p.putInt(13, b.gainBits)
        return p
    }

    fun bandWrite(b: RawBand, delayAfterMs: Long = 0) = write(bandWritePayload(b), "write band ${b.index} of the active mode", delayAfterMs)

    fun preampPayload(mode: Int, gainBits: Int) = FosiCodec.payload(CMD_PREAMP_WRITE, mode).apply { putInt(3, gainBits) }
    fun preampWrite(mode: Int, gainBits: Int, delayAfterMs: Long = 0) =
        write(preampPayload(mode, gainBits), "write mode $mode Pre Gain ${shown(gainBits)} dB", delayAfterMs)

    /** A mode name of at most 15 bytes of UTF-8, then zeros. */
    fun namePayload(model: C1BoundDevice, mode: Int, name: String): ByteArray {
        val bytes = name.encodeToByteArray()
        require(name.isNotBlank() && '\u0000' !in name && bytes.decodeToString() == name && bytes.size < model.nameBytes) {
            "A mode name must be nonblank UTF-8 without NUL and fit in ${model.nameBytes - 1} bytes"
        }
        return FosiCodec.payload(CMD_NAME_WRITE, mode).also { bytes.copyInto(it, NAME_AT) }
    }

    fun select(mode: Int, delayAfterMs: Long = 0) = write(FosiCodec.payload(CMD_SELECT, mode), "select mode $mode", delayAfterMs)
    fun peq8Off(delayAfterMs: Long = 0) = write(FosiCodec.payload(CMD_PEQ8_WRITE, 0), "8-band EQ off", delayAfterMs)
    fun fpsSwitch(on: Boolean, delayAfterMs: Long = 0) =
        write(FosiCodec.payload(CMD_FPS_WRITE, if (on) 1 else 0), "FPS switch ${if (on) "on" else "off"}", delayAfterMs)
    fun modulesWrite(m: Modules, delayAfterMs: Long = 0) =
        write(FosiCodec.payload(CMD_MODULES_WRITE, m.limiter, m.footsteps, m.eq), "modules: limiter ${m.limiter}, footsteps ${m.footsteps}, EQ ${m.eq}", delayAfterMs)
    fun volumeWrite(value: Int, delayAfterMs: Long = 0) = write(FosiCodec.payload(CMD_VOLUME_WRITE, value), "volume $value", delayAfterMs)
    fun gainWrite(high: Int, delayAfterMs: Long = 0) = write(FosiCodec.payload(CMD_GAIN_WRITE, high), "gain ${if (high == 1) "high" else "low"}", delayAfterMs)
    fun micWrite(value: Int, delayAfterMs: Long = 0) = write(FosiCodec.payload(CMD_MIC_WRITE, value), "microphone volume $value", delayAfterMs)

    /**
     * What the unit keeps for a mode, bytes 2..58 of a `C9` reply: mode, footsteps, game, game level, limiter, limiter level, EQ,
     * then a tag and a description. `C8` writes the same bytes back.
     */
    fun parseConfig(p: ByteArray, mode: Int): ByteArray = reply(p, CMD_MODE_CONFIG).let { r ->
        require(u(r, 2) == mode) { "Not the kept switches of mode $mode" }
        r.copyOfRange(2, CONFIG_END)
    }

    /** [config] with its three switches as `B6` reads them, and the game and levels where given; everything else as it was. */
    fun withSwitches(config: ByteArray, modules: Modules, game: Int? = null, stepLevel: Int? = null, limiterLevel: Int? = null): ByteArray =
        config.copyOf().also {
            it[1] = modules.footsteps.toByte(); it[4] = modules.limiter.toByte(); it[6] = modules.eq.toByte()
            game?.let { g -> it[CONFIG_GAME] = g.toByte() }
            stepLevel?.let { l -> it[CONFIG_GAME + 1] = l.toByte() }
            limiterLevel?.let { l -> it[5] = l.toByte() }
        }

    /** The game a mode's record names, null when it holds none Contour knows. */
    fun gameOf(config: ByteArray): Int? = u(config, CONFIG_GAME).takeIf { it < FOOTSTEP_GAMES }

    fun parseStepLevel(p: ByteArray, game: Int): Int = reply(p, CMD_FOOTSTEP_LEVEL).let { r ->
        require(u(r, 2) == game) { "Not the level of game $game" }
        u(r, 3)
    }

    fun modeSavePayload(config: ByteArray): ByteArray {
        require(config.size == CONFIG_END - 2) { "A mode record is ${CONFIG_END - 2} bytes" }
        return FosiCodec.payload(CMD_MODE_SAVE).also { config.copyInto(it, 2) }
    }

    fun modeSave(config: ByteArray, delayAfterMs: Long = 0) =
        write(modeSavePayload(config), "keep the switches of mode ${u(config, 0)}", delayAfterMs)

    /** A name the unit came with, or none at all: it says nothing, the app shows its own label. */
    fun isFactoryName(name: String) = name.isBlank() || factoryName.matches(name)

    private fun isReply(p: ByteArray, cmd: Int) = p.size == FosiCodec.PAYLOAD_BYTES && u(p, 0) == FosiCodec.MAGIC && u(p, 1) == cmd
    private fun reply(p: ByteArray, cmd: Int): ByteArray = p.also { require(isReply(it, cmd)) { "Not a C1 reply to 0x${cmd.toString(16)}" } }

    /** A value in byte 2 (`B8`, `A5`, `94`, `A1`, `9B`, the on flag of `9E`). */
    fun parseByte(p: ByteArray, cmd: Int): Int = u(reply(p, cmd), 2)

    /** `B6`: limiter (drc), footsteps (fps) and the EQ module. */
    data class Modules(val limiter: Int, val footsteps: Int, val eq: Int)
    fun parseModules(p: ByteArray): Modules = reply(p, CMD_MODULES).let { r ->
        require((2..4).all { u(r, it) <= 1 }) { "Not a C1 module reply" }
        Modules(u(r, 2), u(r, 3), u(r, 4))
    }

    /** The 16 bytes of a mode's name as held. */
    fun parseName(p: ByteArray, mode: Int): ByteArray = reply(p, CMD_NAME_READ).let { r ->
        require(u(r, 2) == mode) { "Not the name of mode $mode" }
        r.copyOfRange(NAME_AT, NAME_AT + 16)
    }

    fun nameText(bytes: ByteArray): String = bytes.indexOf(0.toByte()).let { n -> bytes.decodeToString(endIndex = if (n < 0) bytes.size else n) }

    fun parsePreamp(p: ByteArray, mode: Int): Int = reply(p, CMD_PREAMP_READ).let { r ->
        require(u(r, 2) == mode) { "Not the Pre Gain of mode $mode" }
        int32(r, 3)
    }

    fun parseBand(p: ByteArray, mode: Int, band: Int): RawBand = reply(p, CMD_BAND_READ).let { r ->
        require(u(r, 2) == band && u(r, 3) == mode) { "Not the reply to a read of mode $mode band $band" }
        RawBand(mode, band, u(r, 4), u(r, 5), int32(r, 6), int32(r, 10), int32(r, 14))
    }

    fun unusedBand(model: C1BoundDevice, mode: Int, index: Int) = RawBand(mode, index, 0, typeCodes.getValue(FilterType.PEAK),
        bits(model.unusedFrequencyHz), bits(model.unusedQ), bits(0.0))

    /** The registers of an enabled band ([C1Play]); a pass filter has no gain. */
    private fun raw(mode: Int, index: Int, b: Band): RawBand {
        val w = C1Play.held(b.type, b.freqHz, b.q, if (b.type.isPass) 0.0 else b.gainDb)
        return RawBand(mode, index, 1, typeCodes.getValue(b.type), bits(w.freqHz), bits(w.q), bits(w.gainDb))
    }

    private fun held(x: Double, range: io.github.chronosauros.contour.device.RangeBounds) =
        x.isFinite() && number(bits(x)).toFloat().let { it >= range.min.toFloat() && it <= range.max.toFloat() }

    /** Why the C1 cannot hold these bands, empty when it can. Checked before any frame that changes the unit. */
    fun issues(model: C1BoundDevice, bands: List<Band>): List<String> {
        val used = bands.filter { it.enabled }
        if (used.size > model.bandCount) return listOf("${used.size} bands; ${model.name} has ${model.bandCount}")
        return bands.withIndex().filter { it.value.enabled }.flatMap { (i, b) ->
            val row = "Band ${i + 1}: "
            if (!model.acceptsType(b.type)) return@flatMap listOf(row + "type unsupported")
            val w = C1Play.held(b.type, b.freqHz, b.q, if (b.type.isPass) 0.0 else b.gainDb)
            buildList {
                if (!held(w.freqHz, model.frequencyHz)) add(row + "freq outside ${model.frequencyHz.min.toInt()}-${model.frequencyHz.max.toInt()} Hz")
                if (!held(w.q, model.q)) add(row + "Q outside ${model.q.min}-${model.q.max.toInt()}")
                if (!held(w.gainDb, model.gainDb)) add(row + "gain outside ${model.gainDb.min.toInt()}..${model.gainDb.max.toInt()} dB")
            }
        }
    }

    /** All bands of a mode as a send writes them: the enabled ones by frequency, then the unused ones. [bands] must have passed [issues]. */
    fun plan(model: C1BoundDevice, mode: Int, bands: List<Band>): List<RawBand> {
        require(mode in 0 until model.userModes) { "Mode $mode is not a working mode of ${model.name}" }
        issues(model, bands).takeIf { it.isNotEmpty() }?.let { throw BandRefusal(it) }
        val used = bands.filter { it.enabled }.sortedBy { it.freqHz }
        return List(model.bandCount) { i -> used.getOrNull(i)?.let { raw(mode, i, it) } ?: unusedBand(model, mode, i) }
    }

    /** The Pre Gain to write for a preamp of [db], never louder than asked. Null when it is outside the record's range. */
    fun preampBits(model: C1BoundDevice, db: Double): Int? {
        if (!db.isFinite()) return null
        // 4 decimals first: -16.1 read back as a float32 is -16.1000004 and must not step down to -16.2.
        val stepped = Preamp.floorTo((db * 10000).roundToLong() / 10000.0, model.preampStepDb)
        return if (stepped < model.preampMinDb || stepped > model.preampMaxDb) null else bits(stepped)
    }

    /** Why a held band cannot be shown in the editor, null when it can. Unused bands are not shown at all. */
    fun importIssue(model: C1BoundDevice, b: RawBand): String? {
        if (!b.on) return null
        val type = typeOf(b.type) ?: return "Band ${b.index + 1} holds filter type code ${b.type}, which Contour does not edit"
        val w = C1Play.heard(type, b.frequencyHz, b.q, b.gainDb)
        val fits = model.acceptsType(type) && held(w.freqHz, model.frequencyHz) && held(w.q, model.q) &&
            (type.isPass && b.gainDb == 0.0 || held(w.gainDb, model.gainDb))
        return if (fits) null else "Band ${b.index + 1} is outside what Contour edits on the ${model.name}"
    }

    fun toBand(model: C1BoundDevice, b: RawBand): Band? {
        if (!b.on || importIssue(model, b) != null) return null
        val type = requireNotNull(typeOf(b.type))
        val w = C1Play.heard(type, shown(b.frequencyBits), shown(b.qBits), shown(b.gainBits))
        return Band("dac${b.index}", type, w.freqHz, w.gainDb, w.q)
    }

    /**
     * What the unit plays for a working mode: the bands, the Pre Gain, the switches that decide whether the EQ plays and the two
     * effects ([effects]: limiter or StepSense on), and [kept]: whether the mode's record holds those switches. A send then
     * writes over an effect that is on, and one whose record write failed is not taken for done.
     */
    fun fingerprint(mode: Int, bands: List<RawBand>, preampBits: Int?, fps: Boolean, eq: Boolean, peq8: Boolean, effects: String, kept: Boolean) = buildString {
        append("c1:$mode:$preampBits:$fps:$eq:$peq8:$effects:$kept")
        for (b in bands) append('|').append(bandWritePayload(b).copyOfRange(2, 17).toHexString())
    }

    /** One read of the unit. [mode] is the active wire mode, [bandMode] the mode whose [bands] were read (null: none). */
    class Snapshot(
        val model: C1BoundDevice, val firmware: FosiCodec.Firmware, val mode: Int, val fpsOn: Boolean, val modules: Modules,
        val peq8On: Boolean, val names: Map<Int, ByteArray>, val preamps: Map<Int, Int>, val bandMode: Int?,
        val bands: List<RawBand>, val volume: Int?, val gain: Int?, val mic: Int?,
        /** The active mode's kept switches, where the firmware and the mode have them. */
        val config: ByteArray?,
        /** The StepSense game: the mode record's, else the one this session set; null when nobody can say. */
        val game: Int?,
        val stepLevel: Int?,
        val limiterLevel: Int?,
    ) {
        /** Limiter and StepSense, as `0` or `1` each. */
        val effects: String get() = "${modules.limiter}${modules.footsteps}"

        val kept: Boolean get() = config == null || config.contentEquals(withSwitches(config, modules))

        /** The app's slot of the active mode: null for a library mode. */
        val slot: Int? get() = model.slotOf(mode, firmware)
        /** Both switches on: what Contour calls EQ on. */
        val eqOn: Boolean get() = fpsOn && modules.eq == 1
        val writeBlocker: String? get() = model.firmwareRefusal(firmware)
            ?: if (model.writesBlocked) "${model.name} is read only: Contour sends nothing to it in this build" else null

        fun name(mode: Int): String? = names[mode]?.let(::nameText)

        fun settingValue(id: String): Int? = when (id) {
            C1Controls.EQ_SWITCH -> if (eqOn) 1 else 0
            C1Controls.GAIN -> gain
            C1Controls.VOLUME -> volume
            C1Controls.MIC -> mic
            C1Controls.STEPSENSE -> modules.footsteps
            C1Controls.GAME -> game
            C1Controls.STEP_LEVEL -> stepLevel
            C1Controls.LIMITER -> modules.limiter
            C1Controls.LIMITER_LEVEL -> limiterLevel
            else -> null
        }
    }
}
