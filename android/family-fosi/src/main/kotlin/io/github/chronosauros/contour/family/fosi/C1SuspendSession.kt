package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.C1Codec.RawBand
import io.github.chronosauros.contour.family.fosi.C1Codec.Snapshot

/**
 * Output 1 requests, Feature 1 mailbox replies, on the C1's own commands. A write gets no reply (`B7` alone answers), so it is
 * sent, left [C1BoundDevice.writeGapMs] and proven by a read. A band write has no mode number: it lands in the ACTIVE mode, so
 * the active mode is asked before the first band and after the last one.
 */
class C1SuspendSession(
    val model: C1BoundDevice,
    private val link: ReportLink,
    private val note: (String) -> Unit = {},
) {
    var mutations = 0
        private set
    var lastBefore: Snapshot? = null
        private set
    var lastPlanned: List<RawBand>? = null
        private set
    var lastPreampBits: Int? = null
        private set
    private var firstRead = true
    /** The game this session last sent (`BF`): the unit does not apply a mode record's game by itself and names none. */
    private var sentGame: Pair<Int, Int>? = null
    /** How long the switches read their old state after they were written, summed over one operation. */
    private var lateMs = 0L
    private var lastPreamps: Map<Int, Int> = emptyMap()
    /** The volume found before a change of mode was made quiet: the last read of a send has to show it again. */
    private var volumeOwed: Int? = null

    private suspend fun pause(ms: Long) {
        if (ms > 0) link.pause(ms.toInt())
    }

    private fun proveDescriptor() {
        val out = link.capabilities.payloadSize(FosiCodec.REPORT_ID, ReportKind.OUTPUT)
        val feature = link.capabilities.payloadSize(FosiCodec.REPORT_ID, ReportKind.FEATURE)
        require(out == FosiCodec.PAYLOAD_BYTES && feature == FosiCodec.PAYLOAD_BYTES) {
            "The HID report descriptor does not declare the 63-byte Output and Feature report 1 of a ${model.name}"
        }
    }

    private suspend fun request(frame: FosiCodec.Frame): ByteArray {
        C1FrameAllowList.requireSendable(model, frame.payload)
        if (frame.kind == FosiCodec.Kind.WRITE) mutations++
        return link.request(FosiCodec.REPORT_ID, frame.payload, 200, frame::accepts)
            .also { require(frame.accepts(it)) { "Uncorrelated C1 reply" } }
    }

    /** Only reads are repeated. */
    private suspend fun ask(frame: FosiCodec.Frame): ByteArray {
        require(frame.kind == FosiCodec.Kind.READ)
        repeat(model.replyAttempts - 1) {
            try { return request(frame) } catch (_: LinkTimeoutException) { pause(40) }
        }
        return request(frame)
    }

    /** A write: sent once, no reply awaited. */
    private suspend fun tell(frame: FosiCodec.Frame) {
        require(frame.kind == FosiCodec.Kind.WRITE)
        C1FrameAllowList.requireSendable(model, frame.payload)
        mutations++
        link.send(FosiCodec.REPORT_ID, ReportKind.OUTPUT, frame.payload)
        pause(frame.delayAfterMs)
    }

    /** `B7` is the one write the unit answers; `B8` still decides. */
    private suspend fun tellSelect(mode: Int) {
        val frame = C1Codec.select(mode, model.writeGapMs)
        try {
            request(frame)
        } catch (e: LinkTimeoutException) {
            note("C1 ${frame.what}: no answer (the read after it decides)")
        }
        pause(frame.delayAfterMs)
    }

    private suspend fun byte(frame: FosiCodec.Frame, max: Int = 255): Int {
        val value = C1Codec.parseByte(ask(frame), frame.payload[1].toInt() and 255)
        require(value <= max) { "C1 ${frame.what}: unexpected value $value" }
        return value
    }

    /** The `B8` reply names nothing but the command: two reads in a row have to agree, so a stale mailbox cannot pass. */
    private suspend fun activeMode(): Int {
        var last = byte(C1Codec.modeQuery())
        repeat(3) {
            val next = byte(C1Codec.modeQuery())
            if (next == last) return next
            last = next
        }
        throw LinkTimeoutException("The C1 does not answer the same active mode twice")
    }

    private suspend fun confirm(test: suspend () -> Boolean): Boolean {
        repeat(3) { i ->
            if (i > 0) pause(model.writeGapMs)
            if (test()) return true
        }
        return false
    }

    /** The switches can read their old state for about a second: ask again, never write again. */
    private suspend fun switched(test: suspend () -> Boolean): Boolean {
        repeat((model.gateWaitMs / model.writeGapMs).toInt() + 1) { i ->
            if (i > 0) { pause(model.writeGapMs); lateMs += model.writeGapMs }
            if (test()) return true
        }
        return false
    }

    private suspend fun isActive(mode: Int) = confirm { activeMode() == mode }
    private suspend fun firmware() = FosiCodec.parseFirmware(ask(FosiCodec.firmwareQuery()))
    private suspend fun fpsOn() = byte(C1Codec.fpsQuery(), 1) == 1
    private suspend fun modules() = C1Codec.parseModules(ask(C1Codec.modulesQuery()))
    private suspend fun peq8On() = byte(C1Codec.peq8Query(), 1) == 1

    private suspend fun optional(id: String, frame: FosiCodec.Frame, max: Int): Int? =
        optional(id, frame) { C1Codec.parseByte(it, frame.payload[1].toInt() and 255) }?.takeIf { it <= max }

    private suspend fun optional(id: String, frame: FosiCodec.Frame, parse: (ByteArray) -> Int): Int? = try {
        link.optionalRead(id) { parse(ask(frame)) }
    } catch (e: LinkTimeoutException) {
        note("C1 ${frame.what}: no valid reply, left unknown")
        null
    }

    private suspend fun stepLevel(game: Int): Int =
        C1Codec.parseStepLevel(ask(C1Codec.stepLevelQuery(game)), game).also { require(it <= C1Codec.CONFIG_LEVEL_MAX) }
    private suspend fun limiterLevel() = byte(C1Codec.limiterLevelQuery(), C1Codec.CONFIG_LEVEL_MAX)

    /**
     * Firmware, the active mode, the switches, the names and Pre Gains of the working modes, then the bands of [bandMode]
     * (null: of the active mode, none while a library mode plays), the active mode's kept switches and the settings. Never
     * selects a mode. [checkBoot]: on the session's first read, before any write, an EQ that reads off is asked about again
     * after [C1BoundDevice.bootWaitMs], because a unit just plugged in answers with defaults.
     */
    suspend fun read(bandMode: Int? = null, checkBoot: Boolean = false): Snapshot {
        proveDescriptor()
        require(bandMode == null || bandMode in 0 until model.userModes) { "Mode $bandMode is not a working mode" }
        val firmware = firmware()
        var mode = activeMode()
        var fps = fpsOn()
        var modules = modules()
        var peq8 = peq8On()
        if (checkBoot && firstRead && mutations == 0 && !(fps && modules.eq == 1)) {
            pause(model.bootWaitMs)
            mode = activeMode()
            fps = fpsOn()
            modules = modules()
            peq8 = peq8On()
        }
        firstRead = false
        val names = LinkedHashMap<Int, ByteArray>()
        val preamps = LinkedHashMap<Int, Int>()
        for (m in 0 until model.userModes) {
            names[m] = C1Codec.parseName(ask(C1Codec.nameQuery(m)), m)
            preamps[m] = readPreamp(m)
        }
        val wanted = bandMode ?: mode.takeIf { model.slotOf(it, firmware) != null }
        // A factory mode plays: its Pre Gain is needed to show it. Its name on the unit is Chinese, the record has the labels.
        if (wanted != null && wanted !in preamps) preamps[wanted] = readPreamp(wanted)
        val bands = if (wanted == null) emptyList()
        else List(model.bandCount) { b -> readBand(wanted, b) }
        val supported = model.firmwareRefusal(firmware) == null
        val config = if (model.modeSave && mode < model.userModes && supported) config(mode) else null
        val game = if (supported) config?.let(C1Codec::gameOf) ?: sentGame?.first else null
        val stepLevel = game?.let { optional(C1Controls.STEP_LEVEL, C1Codec.stepLevelQuery(it)) { p -> C1Codec.parseStepLevel(p, it) } }
        val limiterLevel = if (supported) optional(C1Controls.LIMITER_LEVEL, C1Codec.limiterLevelQuery(), C1Codec.CONFIG_LEVEL_MAX) else null
        val volume = optional(C1Controls.VOLUME, C1Codec.volumeQuery(), model.volumeMax)
        val gain = optional(C1Controls.GAIN, C1Codec.gainQuery(), 1)
        val mic = optional(C1Controls.MIC, C1Codec.micQuery(), model.micMax)
        lastPreamps = preamps
        note("C1 read: firmware ${firmware.text}, active mode $mode, FPS ${if (fps) "on" else "off"}, EQ module ${modules.eq}, " +
            "8-band EQ ${if (peq8) "on" else "off"}, mode ${wanted ?: "-"} ${bands.count { it.on }}/${bands.size} bands on")
        return Snapshot(model, firmware, mode, fps, modules, peq8, names, preamps, wanted, bands, volume, gain, mic, config,
            game, stepLevel, limiterLevel)
    }

    private suspend fun config(mode: Int) = C1Codec.parseConfig(ask(C1Codec.configQuery(mode)), mode)

    /**
     * The mode's record takes the switches [modules] plays (`C8`, only where it differs), because the maker's page puts the
     * record back when it connects. A factory or library mode has no record Contour writes. Null when done, else what failed.
     */
    private suspend fun keepSwitches(mode: Int, modules: C1Codec.Modules, game: Int? = null, stepLevel: Int? = null,
                                     limiterLevel: Int? = null): String? {
        if (!model.modeSave || mode >= model.userModes) return null
        val held = config(mode)
        val wanted = C1Codec.withSwitches(held, modules, game, stepLevel, limiterLevel)
        if (held.contentEquals(wanted)) return null
        if (!C1FrameAllowList.isAllowed(model, C1Codec.modeSavePayload(wanted)))
            return "mode $mode holds a game or level Contour does not write back, so its switches are not kept"
        tell(C1Codec.modeSave(wanted, model.writeGapMs))
        return if (confirm { config(mode).contentEquals(wanted) }) null else "the switches of mode $mode were not kept"
    }

    private fun refuseWrite(firmware: FosiCodec.Firmware) {
        model.firmwareRefusal(firmware)?.let { throw FosiWriteRefused(it) }
    }

    /** HOLD TO SEND into a working mode (null: the active one, else the first). Everything is checked before the first write. */
    suspend fun write(mode: Int?, bands: List<Band>, preampDb: Double, explicitHold: Boolean): FosiOutcome<Snapshot> {
        require(explicitHold) { "HOLD TO SEND required" }
        check(!model.writesBlocked) { "${model.name} is read only" }
        require(mode == null || mode in 0 until model.userModes) { "Mode $mode is not a working mode of ${model.name}" }
        C1Codec.issues(model, bands).takeIf { it.isNotEmpty() }?.let { throw C1Codec.BandRefusal(it) }
        val preamp = requireNotNull(C1Codec.preampBits(model, preampDb)) {
            "Preamp $preampDb dB is outside ${model.preampMinDb}..${model.preampMaxDb} dB"
        }
        val before = read().also { lastBefore = it }
        before.writeBlocker?.let { throw FosiWriteRefused(it) }
        val target = mode ?: before.mode.takeIf { it < model.userModes } ?: 0
        return send(target, C1Codec.plan(model, target, bands), preamp, before, gates = true)
    }

    /** The words of an approved plan, sent as planned. */
    internal suspend fun apply(mode: Int, planned: List<RawBand>, preampBits: Int): FosiOutcome<Snapshot> {
        check(!model.writesBlocked) { "${model.name} is read only" }
        val before = read().also { lastBefore = it }
        before.writeBlocker?.let { throw FosiWriteRefused(it) }
        return send(mode, planned, preampBits, before, gates = true)
    }

    /** Put a copy back bit for bit. The mode is selected (a band write needs it); the EQ switches are not touched. */
    suspend fun restore(mode: Int, raw: List<RawBand>, preampBits: Int, explicitUserAction: Boolean): FosiOutcome<Snapshot> {
        require(explicitUserAction) { "A restore requires an explicit user action" }
        check(!model.writesBlocked) { "${model.name} is read only" }
        require(mode in 0 until model.userModes && raw.size == model.bandCount && raw.withIndex().all { (i, b) -> b.index == i && b.mode == mode }) {
            "A restore needs the ${model.bandCount} bands of a working mode in order"
        }
        raw.forEach { C1FrameAllowList.requireSendable(model, C1Codec.bandWritePayload(it)) }
        val before = read().also { lastBefore = it }
        before.writeBlocker?.let { throw FosiWriteRefused(it) }
        return send(mode, raw, preampBits, before, gates = false)
    }

    private suspend fun send(target: Int, planned: List<RawBand>, preamp: Int, before: Snapshot, gates: Boolean): FosiOutcome<Snapshot> {
        val gap = model.writeGapMs
        val frames = planned.map { C1Codec.bandWrite(it, gap) }
        frames.forEach { C1FrameAllowList.requireSendable(model, it.payload) }
        C1FrameAllowList.requireSendable(model, C1Codec.preampPayload(target, preamp))
        lastPlanned = planned
        lastPreampBits = preamp
        val heldUp = link.heldUpMs
        lateMs = 0
        volumeOwed = null
        val problems = ArrayList<String>()

        tellSelect(target)
        if (!isActive(target)) problems += "the C1 did not make mode $target the active one"

        // A lower Pre Gain goes first, a higher one last: a boost never plays without the room it was given.
        suspend fun preGain() {
            tell(C1Codec.preampWrite(target, preamp, gap))
            val back = readPreamp(target)
            if (back != preamp) problems += "mode $target Pre Gain: sent ${C1Codec.shown(preamp)} dB, read ${C1Codec.shown(back)} dB"
        }
        val old = before.preamps[target]?.let(C1Codec::number) ?: model.preampMaxDb
        val preGainFirst = C1Codec.number(preamp) < old
        if (problems.isEmpty() && preGainFirst) preGain()

        if (problems.isEmpty() && !isActive(target)) problems += "the active mode changed before the first band"
        for ((i, frame) in frames.withIndex()) {
            if (problems.isNotEmpty()) break
            tell(frame)
            // Asked of the target mode: a band that went anywhere else shows here.
            val back = readBand(target, i)
            if (back != planned[i]) problems += "band $i ${describe(planned[i])} -> ${describe(back)}"
        }
        if (problems.isEmpty() && !isActive(target)) problems += "the active mode changed while the bands were written"
        if (problems.isEmpty() && !preGainFirst) preGain()
        if (problems.isEmpty() && gates) openGates(target, before, problems)
        if (problems.isEmpty() && !storeWhatWasHeldUp(heldUp, target)) problems += "the C1 did not leave mode $target and come back to store it"

        val back = read(target)
        if (problems.isEmpty()) problems += mismatches(target, planned, preamp, before, back, gates)
        volumeOwed?.let { if (back.volume != it) problems += "the volume was $it before the change of mode and reads ${back.volume}" }
        note("C1 ${if (gates) "write" else "restore"}: mode $target, ${planned.count { it.on }} bands on, Pre Gain ${C1Codec.shown(preamp)} dB, " +
            if (problems.isEmpty()) "VERIFIED" else "NOT VERIFIED: ${problems.first()}")
        return FosiOutcome(problems.isEmpty(), problems.joinToString("; ").ifEmpty { null }, back)
    }

    /**
     * A send leaves the EQ alone on the unit: the 8-band EQ off, then `B5 0 0 1` whatever was on, so StepSense and the limiter
     * go off (the owner's rule: effects come on only by hand) and the FPS switch comes on by itself. The switches are asked
     * until they show it, since a send of new bands can make them read off for a moment.
     */
    private suspend fun openGates(target: Int, before: Snapshot, problems: MutableList<String>) {
        if (before.peq8On) {
            tell(C1Codec.peq8Off(model.writeGapMs))
            if (!switched { !peq8On() }) { problems += "the 8-band EQ stays on"; return }
        }
        tell(C1Codec.modulesWrite(EQ_ALONE, model.writeGapMs))
        if (!switched { fpsOn() && modules() == EQ_ALONE }) { problems += "the EQ stays switched off or an effect stays on"; return }
        keepSwitches(target, EQ_ALONE)?.let { problems += it }
    }

    /**
     * Now and then the unit tidies its memory during a write and holds the host up for seconds. The new EQ then plays and reads
     * back, but part of it is not stored: 4 of 4 power cuts brought old bands back, and sending it again did not help. Leaving
     * the mode and coming back stores it (2 of 2, 29.12.2026). The mode with the lowest Pre Gain plays in between, and where it
     * is the louder one the volume is down meanwhile ([C1QuietChange]). Held up on the way or while the volume goes back up:
     * once more, never a third time.
     */
    private suspend fun storeWhatWasHeldUp(from: Long, target: Int? = null): Boolean {
        var since = from
        repeat(2) {
            if (link.heldUpMs - since + lateMs < HELD_UP_MS) return true
            val mode = target ?: activeMode()
            if (mode >= model.userModes) return true
            lateMs = 0
            val away = (0 until model.userModes).filter { it != mode }.minBy { m -> lastPreamps[m]?.let(C1Codec::number) ?: 0.0 }
            val volume = byte(C1Codec.volumeQuery(), model.volumeMax)
            val quiet = C1QuietChange.volume(model, volume, readPreamp(mode), readPreamp(away), List(model.bandCount) { readBand(away, it) })
            note("C1 held a write up: mode $away and back to $mode to store it" + if (quiet < volume) ", volume $volume down to $quiet" else "")
            if (!quietly(volume, quiet, mode) {
                // A hold while the volume went down is over: what it left is stored by this change.
                since = link.heldUpMs
                tellSelect(away)
                val left = isActive(away)
                comeBack(mode) && left
            }) return false
        }
        return link.heldUpMs - since + lateMs < HELD_UP_MS
    }

    /** [change] of mode with the volume at [quiet]. The volume found goes back whatever happens, if the unit is still there. */
    private suspend fun quietly(volume: Int, quiet: Int, mode: Int, change: suspend () -> Boolean): Boolean {
        if (quiet >= volume) return change()
        volumeOwed = volume
        val done = try {
            if (turn(quiet)) { pause(C1QuietChange.AHEAD_MS); change().also { pause(C1QuietChange.SETTLE_MS) } } else false
        } catch (e: Throwable) {
            // Back in its own mode first: the other one is the louder one.
            try { comeBack(mode); pause(C1QuietChange.SETTLE_MS) } catch (_: Exception) {}
            try { turn(volume) } catch (_: Exception) {}
            throw e
        }
        return turn(volume) && done
    }

    private suspend fun comeBack(mode: Int): Boolean {
        repeat(2) { tellSelect(mode); if (isActive(mode)) return true }
        return false
    }

    private suspend fun turn(volume: Int): Boolean {
        repeat(2) {
            tell(C1Codec.volumeWrite(volume, model.writeGapMs))
            if (confirm { byte(C1Codec.volumeQuery(), model.volumeMax) == volume }) return true
        }
        return false
    }

    private suspend fun readPreamp(mode: Int) = C1Codec.parsePreamp(ask(C1Codec.preampQuery(mode)), mode)
    private suspend fun readBand(mode: Int, index: Int) = C1Codec.parseBand(ask(C1Codec.bandQuery(mode, index)), mode, index)

    private fun describe(b: RawBand) = "${if (b.on) C1Codec.typeOf(b.type)?.name ?: "code ${b.type}" else "off"} " +
        "${C1Codec.shown(b.frequencyBits)} Hz ${C1Codec.shown(b.gainBits)} dB Q ${C1Codec.shown(b.qBits)}"

    private fun mismatches(target: Int, planned: List<RawBand>, preamp: Int, before: Snapshot, back: Snapshot, gates: Boolean): List<String> = buildList {
        if (back.mode != target) add("the active mode is ${back.mode}, not $target")
        if (back.bands != planned) add("the bands of mode $target differ")
        if (back.preamps[target] != preamp) add("the Pre Gain of mode $target differs")
        if (back.names[target]?.contentEquals(before.names.getValue(target)) != true) add("the name of mode $target changed")
        if (gates) {
            if (!back.fpsOn || back.modules.eq != 1) add("the EQ is still switched off")
            if (back.peq8On) add("the 8-band EQ is on")
            if (back.modules != EQ_ALONE) add("StepSense or the blast limiter is still on")
        }
    }

    /** Make a working mode active, its contents untouched. */
    suspend fun select(mode: Int, explicitUserAction: Boolean) {
        require(explicitUserAction && mode in 0 until model.userModes) { "No C1 selection of mode $mode" }
        check(!model.writesBlocked) { "${model.name} is read only" }
        proveDescriptor()
        refuseWrite(firmware())
        tellSelect(mode)
        if (!isActive(mode)) {
            val active = activeMode()
            throw LinkClosedException("Asked for mode $mode, the DAC reports mode $active", SlotMismatchException(active, mode))
        }
    }

    /** The value of a DAC page row now, null for a StepSense game nobody can name. */
    suspend fun readSetting(id: String): Int? {
        proveDescriptor()
        return when (id) {
            C1Controls.EQ_SWITCH -> if (fpsOn() && modules().eq == 1) 1 else 0
            C1Controls.GAIN -> byte(C1Codec.gainQuery(), 1)
            C1Controls.VOLUME -> byte(C1Codec.volumeQuery(), model.volumeMax)
            C1Controls.MIC -> byte(C1Codec.micQuery(), model.micMax)
            C1Controls.STEPSENSE -> modules().footsteps
            C1Controls.GAME -> gameNow(activeMode())
            C1Controls.STEP_LEVEL -> gameNow(activeMode())?.let { stepLevel(it) }
            C1Controls.LIMITER -> modules().limiter
            C1Controls.LIMITER_LEVEL -> limiterLevel()
            else -> throw IllegalArgumentException("$id is not a C1 setting")
        }
    }

    private suspend fun gameNow(mode: Int): Int? =
        (if (model.modeSave && mode < model.userModes) C1Codec.gameOf(config(mode)) else null) ?: sentGame?.first

    /** One DAC page row, read before and after. A change of switch, game or level is also kept in the active mode's record. */
    suspend fun writeSetting(id: String, value: Int, explicitUserAction: Boolean): Int {
        require(explicitUserAction) { "$id requires an explicit user action" }
        check(!model.writesBlocked) { "${model.name} is read only" }
        require(id in model.verifiedSettings) { "$id is not a C1 setting this session writes" }
        val row = C1Controls.rows.single { it.id == id }
        val max = row.max?.invoke(model) ?: (row.options.size - 1)
        require(value in 0..max) { "$id $value is not 0-$max" }
        proveDescriptor()
        refuseWrite(firmware())
        val heldUp = link.heldUpMs
        lateMs = 0
        return change(id, value).also {
            if (!storeWhatWasHeldUp(heldUp)) throw LinkClosedException("The C1 did not store the change of $id")
        }
    }

    private suspend fun change(id: String, value: Int): Int {
        when (id) {
            C1Controls.EQ_SWITCH -> return switchEq(value == 1)
            C1Controls.STEPSENSE -> return switchEffect(steps = true, on = value == 1)
            C1Controls.LIMITER -> return switchEffect(steps = false, on = value == 1)
            C1Controls.GAME -> return setGame(value)
            C1Controls.STEP_LEVEL -> return setStepLevel(value)
            C1Controls.LIMITER_LEVEL -> return setLimiterLevel(value)
        }
        readSetting(id) // the unit has to answer before it is written to
        tell(when (id) {
            C1Controls.GAIN -> C1Codec.gainWrite(value, model.writeGapMs)
            C1Controls.VOLUME -> C1Codec.volumeWrite(value, model.writeGapMs)
            else -> C1Codec.micWrite(value, model.writeGapMs)
        })
        var got: Int? = null
        confirm { got = readSetting(id); got == value }
        return requireNotNull(got)
    }

    private suspend fun setModulesNow(wanted: C1Codec.Modules) {
        tell(C1Codec.modulesWrite(wanted, model.writeGapMs))
        if (!switched { modules() == wanted }) throw LinkClosedException("The C1's switches did not change")
    }

    private suspend fun keep(mode: Int, modules: C1Codec.Modules, game: Int? = null, stepLevel: Int? = null, limiterLevel: Int? = null) {
        keepSwitches(mode, modules, game, stepLevel, limiterLevel)?.let { throw LinkClosedException(it) }
    }

    /**
     * `BF`. The game itself cannot be read, its level is what proves the write. A game that holds [level] already takes
     * another one first: the unit loses a `BF` now and then, and a lost one would read back as done.
     */
    private suspend fun sendGame(game: Int, level: Int) {
        if (stepLevel(game) == level) sendStep(game, if (level > 0) level - 1 else 1)
        sendStep(game, level)
        sentGame = game to level
    }

    /** A lost `BF` never shows later, so it is safe to send it again. */
    private suspend fun sendStep(game: Int, level: Int) {
        repeat(3) {
            tell(C1Codec.stepWrite(game, level, model.writeGapMs))
            if (confirm { stepLevel(game) == level }) return
        }
        throw LinkClosedException("The StepSense level did not change")
    }

    /** StepSense or the limiter. The EQ and the other effect stay as they are; with the FPS switch off `B6` reads all off. */
    private suspend fun switchEffect(steps: Boolean, on: Boolean): Int {
        val mode = activeMode()
        val modules = modules()
        val bit = if (on) 1 else 0
        val wanted = if (steps) modules.copy(footsteps = bit) else modules.copy(limiter = bit)
        val level = if (steps) gameNow(mode)?.let { it to stepLevel(it) } else null
        // The unit does not apply a mode record's game by itself: send it before StepSense comes on.
        if (steps && on && modules.footsteps == 0 && level != null && level != sentGame) sendGame(level.first, level.second)
        if (wanted != modules) setModulesNow(wanted)
        keep(mode, wanted, stepLevel = level?.second, limiterLevel = limiterLevel())
        return bit
    }

    /** A new game under music jumps by up to 8 dB for a moment, so StepSense goes off around it. */
    private suspend fun setGame(game: Int): Int {
        val mode = activeMode()
        val modules = modules()
        val level = stepLevel(game)
        if (modules.footsteps == 1) setModulesNow(modules.copy(footsteps = 0))
        sendGame(game, level)
        if (modules.footsteps == 1) setModulesNow(modules)
        keep(mode, modules, game, level)
        return game
    }

    private suspend fun setStepLevel(level: Int): Int {
        val mode = activeMode()
        val game = gameNow(mode) ?: throw FosiWriteRefused("Pick a game first: the C1 does not say which one it is set to")
        sendGame(game, level)
        keep(mode, modules(), game, level)
        return level
    }

    private suspend fun setLimiterLevel(level: Int): Int {
        val mode = activeMode()
        tell(C1Codec.limiterLevelWrite(level, model.writeGapMs))
        if (!confirm { limiterLevel() == level }) throw LinkClosedException("The limiter level did not change")
        keep(mode, modules(), limiterLevel = level)
        return level
    }

    /**
     * On, by hand: with the FPS switch off `B6` reads zeros although the unit remembers its modules, so `A4 1` brings them back
     * first and `B5` adds the EQ to them. Off: `B5` with EQ 0 where an effect is on, else `A4 0`, so that the button on the
     * unit brings the EQ back. Effects are never touched.
     */
    private suspend fun switchEq(on: Boolean): Int {
        var fps = fpsOn()
        var modules = modules()
        if (on) {
            if (peq8On()) {
                tell(C1Codec.peq8Off(model.writeGapMs))
                if (!switched { !peq8On() }) throw LinkClosedException("The 8-band EQ stays on")
            }
            if (!fps) {
                tell(C1Codec.fpsSwitch(true, model.writeGapMs))
                if (!switched { fpsOn() }) throw LinkClosedException("The FPS switch did not change")
                fps = true
                modules = modules()
            }
            val wanted = modules.copy(eq = 1)
            if (wanted != modules) setModulesNow(wanted)
            if (!switched { fpsOn() && modules() == wanted }) throw LinkClosedException("The EQ did not switch on")
        } else if (fps && modules.eq == 1) {
            tell(if (modules.footsteps == 1 || modules.limiter == 1) C1Codec.modulesWrite(modules.copy(eq = 0), model.writeGapMs)
                else C1Codec.fpsSwitch(false, model.writeGapMs))
            if (!switched { !(fpsOn() && modules().eq == 1) }) throw LinkClosedException("The EQ did not switch off")
        }
        keep(activeMode(), modules())
        return if (on) 1 else 0
    }

    private companion object {
        val EQ_ALONE = C1Codec.Modules(limiter = 0, footsteps = 0, eq = 1)
        const val HELD_UP_MS = 200L
    }
}
