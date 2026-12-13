package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.isShelf

/**
 * Reads and writes a Fosi Audio DS3 through a [NativePort]. The port carries one request as an Output report 1 (the interrupt OUT endpoint when the interface has one, else SET_REPORT) and the reply is read with GET_REPORT Feature 1
 * ([FosiCodec]); the session never talks to the unit except through [FosiAllowListPort], which lets through [FosiCodec.isAllowed] and nothing else, whatever built the frame, whatever the build.
 *
 * A read never selects a slot: it asks for the slots' gain and names, the active slot, and the bands of one slot by slot number. A write goes to one user slot (7, 8 or 9) and only when the unit says it has the layout and the
 * firmware the record names and its upsampling is off; it writes all bands (eight in UAC 1.0, 32 in UAC 2.0, unused ones off at the maker's flat frequencies), each followed by its answer and a read-back of the band, then the overall gain and the
 * slot's own name, selects the slot and stores the choice, switches the EQ on when it was off (a stored profile is silent while the switch is off), and reads the whole slot again: it is VERIFIED only when everything read is what was sent.
 * The answer to a write is noted and not required: the proof of a write is the read after it. A band that reads back different stops the send before the slot is selected.
 */
class FosiSession(val model: FosiCatalog.Model, port: NativePort, private val simulated: Boolean = false) {
    private val port: NativePort = FosiAllowListPort(model, port)
    private val io = NativeIo(this.port)

    /** The slot layout, the firmware, the EQ switch and the unit's slots as the read that opens the last [write] saw them (set before its first mutating frame). */
    var lastBefore: FosiCodec.Snapshot? = null
        private set
    /** The bands the last [write] meant, set before its first mutating frame. */
    var lastPlanned: List<FosiCodec.RawBand>? = null
        private set

    private fun proveDescriptor() {
        val out = port.payloadSize(FosiCodec.REPORT_ID, NativeHidReports.Kind.OUTPUT)
        val feature = port.payloadSize(FosiCodec.REPORT_ID, NativeHidReports.Kind.FEATURE)
        require(out == FosiCodec.PAYLOAD_BYTES && feature == FosiCodec.PAYLOAD_BYTES) {
            "The HID report descriptor does not declare the 63-byte Output and Feature report 1 of a Fosi Audio DS3"
        }
    }

    /** A read: asked again when the unit is silent or still shows an older answer (reads change nothing). */
    private fun ask(frame: FosiCodec.Frame): ByteArray {
        FosiCodec.requireSendable(model, frame.payload)
        return io.retryTimeouts(model.replyAttempts, 40) { io.request(FosiCodec.REPORT_ID, frame.payload, frame::accepts) }
    }

    /**
     * The active slot (`8B FF`), asked TWICE and the second answer taken: the reply of `8B FF` echoes nothing, so a mailbox that still holds the answer to a read of a slot (`8B 9`, or the gain check of the slot just written) looks like
     * the answer; the second request's first GET can only show the first request's answer, which is the right one.
     */
    private fun askActive(): FosiCodec.SlotInfo {
        ask(FosiCodec.slotInfoQuery(FosiCodec.ACTIVE_SLOT))
        return FosiCodec.parseSlotInfo(ask(FosiCodec.slotInfoQuery(FosiCodec.ACTIVE_SLOT)))
    }

    /** A read that may stay unanswered (the DAC page values): null after the attempts, the session goes on. */
    private fun askOrNull(frame: FosiCodec.Frame): ByteArray? = try { ask(frame) } catch (e: java.io.IOException) {
        port.guard()
        if (!io.isReplyTimeout(e)) throw e
        port.log("DS3 ${frame.what}: no valid reply, left unknown")
        null
    }

    /** A write: sent once, never sent again. Its own answer (when one comes) is returned and not required; a silent unit is noted. */
    private fun tell(frame: FosiCodec.Frame): ByteArray? {
        FosiCodec.requireSendable(model, frame.payload)
        return try {
            io.request(FosiCodec.REPORT_ID, frame.payload, frame::accepts)
        } catch (e: java.io.IOException) {
            port.guard()
            if (!io.isReplyTimeout(e)) throw e
            port.log("DS3 ${frame.what}: no answer (the read after it decides)")
            null
        }.also { io.pause(frame.delayAfterMs) }
    }

    // ---- reading -----------------------------------------------------------------------------------------------------------------------------

    /** Keep the bench and write checks byte-for-byte unchanged. Without a slot they read a user slot even on a preset. */
    fun read(slot: Int? = null): FosiCodec.Snapshot = readSlots(slot, model.userSlots)

    /** Connect and slot taps read every name in the picker and the active curve when offered. */
    fun readPicker(): FosiCodec.Snapshot = readSlots(null, model.pickerSlots(simulated))

    private fun readSlots(slot: Int?, names: List<Int>): FosiCodec.Snapshot = io.guarded {
        proveDescriptor()
        require(slot == null || slot in 0 until model.slotsTotal) { "Invalid DS3 slot $slot" }
        val firmware = FosiCodec.parseFirmware(ask(FosiCodec.firmwareQuery()))
        val layout = FosiCodec.parseLayout(ask(FosiCodec.layoutQuery()))
        val switch = FosiCodec.parseSwitch(ask(FosiCodec.switchQuery()))
        val active = askActive()
        val bandSlot = slot ?: active.slot.takeIf { it in names } ?: model.defaultUserSlot
        val requested = if (bandSlot in names) names else names + bandSlot
        val slots = requested.associateWith { s -> FosiCodec.parseSlotInfo(ask(FosiCodec.slotInfoQuery(s)), s) }
        val count = if (bandSlot in model.userSlots && firmware.atLeast(model.minFirmware)) model.bandCount else FosiCodec.PRESET_BANDS
        val bands = List(count) { b -> FosiCodec.parseBand(ask(FosiCodec.bandQuery(bandSlot, b)), bandSlot, b) }
        val usb = modeValue(FosiCodec.usbModeQuery())
        val settings = FosiCodec.DacReads(
            usbMode = usb,
            volume = modeValue(FosiCodec.volumeQuery(), FosiCodec.VOLUME_MAX),
            gain = modeValue(FosiCodec.gainQuery()),
            filter = modeValue(FosiCodec.filterQuery(), FosiCodec.FILTER_COUNT - 1),
            upsampling = modeValue(FosiCodec.upsamplingQuery()),
            led = askOrNull(FosiCodec.ledQuery())?.let(FosiCodec::parseLed),
            ledColour = askOrNull(FosiCodec.ledColourQuery())?.let(FosiCodec::parseLedColour),
            format = askOrNull(FosiCodec.formatQuery())?.let(FosiCodec::parseFormat),
            game = if (usb == 1) modeValue(FosiCodec.gameQuery(), max = 2) else null,
        )
        port.log("DS3 read: firmware ${firmware.text}, slots ${layout.total}/${layout.predefined}, EQ ${if (switch.on) "on" else "off"}, active slot ${active.slot} gain ${active.gainDb} dB, slot $bandSlot ${bands.count { !it.off }}/${bands.size} bands in use")
        FosiCodec.Snapshot(model, firmware, layout, switch, slots, active, bandSlot, bands, settings)
    }

    // ---- writing -----------------------------------------------------------------------------------------------------------------------------

    private fun refuse(before: FosiCodec.Snapshot) {
        before.writeBlocker?.let { throw WriteRefused(it) }
    }

    /**
     * Writes [bands] and the overall gain for [preampDb] to user slot [slot] (null = the user slot the unit is on, else Custom1; see the class text for the steps). The preflight (the ranges of the record, the gain, every frame through
     * [FosiCodec.requireSendable]) and the read before come first: a unit that does not have the layout, the firmware or the upsampling state a write needs gets nothing ([WriteRefused], before any mutating frame). Returns the read after
     * the send; a verified outcome means every band, the gain, the name, the active slot and the EQ switch read back as written. A band that reads back different ends the send at once (the slot is not selected, the switch not touched)
     * with the outcome not verified.
     */
    fun write(slot: Int?, bands: List<Band>, preampDb: Double, explicitHold: Boolean): WriteOutcome<FosiCodec.Snapshot> {
        require(explicitHold) { "HOLD TO SEND required" }
        check(!model.writesBlocked) { FosiCatalog.READ_ONLY_TEXT }
        require(slot == null || slot in model.userSlots) { "Slot $slot is not one of ${model.userSlots.joinToString(", ")}" }
        FosiCodec.issues(model, bands).takeIf { it.isNotEmpty() }?.let { throw FosiCodec.BandRefusal(it) }
        val gain = FosiCodec.gainRegister(preampDb)
        require(preampDb.isFinite() && gain in FosiCodec.gainFloor(model)..model.preampMaxDb) { "Overall gain $preampDb dB is outside ${FosiCodec.gainFloor(model)}..${model.preampMaxDb} dB" }
        // every frame is built and checked after the read and before the first mutating frame: shelf corners and octave widths are held for the rate the unit reports ([FosiPlay]), a band the unit cannot hold is refused there
        return send(slot, gain, activate = true) { target, rateHz ->
            FosiCodec.issues(model, bands, rateHz).takeIf { it.isNotEmpty() }?.let { throw FosiCodec.BandRefusal(it) }
            FosiCodec.plan(model, target, bands, rateHz)
        }
    }

    /**
     * Puts the slot's bands [raw] (exactly as a read returned them: type code, frequency, Q, bandwidth and gain as float32 bit patterns) and the overall gain [gainDb] back into user slot [slot], the name the slot holds kept, and reads the slot
     * again: verified when every band, the gain and the name read back as given. It does NOT select the slot and does NOT touch the EQ switch (the restore of a test puts those back itself: [select], [writeSwitch]). The same refusals as [write]
     * (layout, firmware, upsampling) come before the first mutating frame; every frame is on the allow-list or the call throws before it.
     */
    fun restore(slot: Int, raw: List<FosiCodec.RawBand>, gainDb: Int, explicitUserAction: Boolean): WriteOutcome<FosiCodec.Snapshot> {
        require(explicitUserAction) { "A restore requires an explicit user action" }
        check(!model.writesBlocked) { FosiCatalog.READ_ONLY_TEXT }
        require(slot in model.userSlots) { "Slot $slot is not one of ${model.userSlots.joinToString(", ")}" }
        require(raw.size == model.bandCount && raw.withIndex().all { (i, b) -> b.index == i && b.slot == slot }) { "A restore needs the ${model.bandCount} bands of slot $slot in order" }
        require(gainDb in FosiCodec.gainFloor(model)..model.preampMaxDb) { "Overall gain $gainDb dB is outside ${FosiCodec.gainFloor(model)}..${model.preampMaxDb} dB" }
        raw.forEach { FosiCodec.requireSendable(model, FosiCodec.bandWritePayload(it)) }
        return send(slot, gainDb, activate = false) { _, _ -> raw }
    }

    /** Bench only. Change just the gain of the copied flat peak or put its four words back unchanged. */
    fun probeUac1Band(backup: FosiCodec.RawBand, restore: Boolean): FosiCodec.RawBand {
        require(model.bench && model.uac1 && backup.slot == 7 && backup.index == 0)
        require(backup.nativeType == 2 && backup.gainDb == 0.0 && backup.bandwidth == 1.0 &&
            backup.frequencyHz in model.minFrequencyHz..model.maxFrequencyHz && backup.q in model.minQ..model.maxQ)
        val before = read(7)
        require(before.settings.usbMode == 1 && before.layout == FosiCodec.Layout(model.slotsTotal, model.slotsPredefined) &&
            before.firmware.atLeast(model.minFirmware) && before.settings.upsampling == 0)
        if (!restore) require(before.bands.first() == backup) { "Slot 7 band 0 changed since backup" }
        val wanted = if (restore) backup else backup.copy(gainBits = (-1f).toRawBits())
        tell(FosiCodec.bandWrite(wanted, model.writeGapMs))
        return FosiCodec.parseBand(ask(FosiCodec.bandQuery(7, 0)), 7, 0)
    }

    private fun send(slot: Int?, gain: Int, activate: Boolean, planFor: (Int, Int) -> List<FosiCodec.RawBand>): WriteOutcome<FosiCodec.Snapshot> {
        val gap = model.writeGapMs
        val before = read(slot).also { lastBefore = it }
        refuse(before)
        val target = slot ?: before.slot
        if (activate && before.reportedRateHz == null) port.log("DS3 sample rate unknown (9F gave none): shelf corners and octave widths are held for ${FosiPlay.DEFAULT_RATE_HZ} Hz")
        val planned = planFor(target, before.rateHz)
        val bandFrames = planned.map { FosiCodec.bandWrite(it, gap) }
        bandFrames.forEach { FosiCodec.requireSendable(model, it.payload) }
        lastPlanned = planned
        val info = before.slots.getValue(target)
        val nameBytes = info.nameBytes.copyOf()
        FosiCodec.requireSendable(model, FosiCodec.slotWritePayload(target, gain, nameBytes))
        val problems = ArrayList<String>()

        // 1. every band, each with its answer and a read-back; the first band that reads back different ends the send
        for ((i, frame) in bandFrames.withIndex()) {
            tell(frame)
            val back = FosiCodec.parseBand(ask(FosiCodec.bandQuery(target, i)), target, i)
            io.pause(gap)
            if (back != planned[i]) {
                problems += "band $i ${FosiCodec.describe(model, planned[i])} -> ${FosiCodec.describe(model, back)}"
                break
            }
        }
        if (problems.isEmpty()) {
            // 2. the overall gain and the name the unit holds (kept), checked by a read of the slot
            tell(FosiCodec.slotWrite(target, gain, nameBytes, model.afterGainMs))
            val set = FosiCodec.parseSlotInfo(ask(FosiCodec.slotInfoQuery(target)), target)
            if (set != FosiCodec.SlotInfo(target, gain, nameBytes)) problems += "slot $target gain and name: sent $gain dB, read ${set.gainDb} dB"
        }
        if (activate && problems.isEmpty()) {
            // 3. the slot is selected and the choice stored (RAM and the next power-up), proved by the active slot
            val status = tell(FosiCodec.selectSlot(target, model.afterSelectMs))?.let { it[2].toInt() and 255 }
            if (status != null && status != 0) {
                port.log("DS3 select slot $target: the answer says $status (0 = ok)")
                problems += "the DS3 answered $status to select slot $target"
            }
            val active = confirm { askActive().slot == target }
            if (!active) problems += "the unit did not make slot $target the active slot"
        }
        if (activate && problems.isEmpty()) {
            // 4. a stored profile is silent while the EQ switch is off
            if (!FosiCodec.parseSwitch(ask(FosiCodec.switchQuery())).on) {
                tell(FosiCodec.eqSwitch(true, model.afterSwitchMs))
                if (!confirm { FosiCodec.parseSwitch(ask(FosiCodec.switchQuery())).on }) problems += "the EQ switch stays off"
            }
        }
        // 5. the whole slot again, compared with what was sent
        val back = read(target)
        if (problems.isEmpty()) problems += FosiCodec.mismatches(planned, target, gain, nameBytes, back, activated = activate)
        if (activate && before.rateHz != back.rateHz && planned.any { band ->
                val type = model.typeOf(band.nativeType)
                type?.isShelf == true || type == FilterType.BAND_PASS || type == FilterType.BAND_STOP
            }) problems += "${FamilySettings.SAMPLE_FORMAT} ${before.rateHz} Hz -> ${back.rateHz} Hz"
        port.log("DS3 ${if (activate) "write" else "restore"}: slot $target, ${planned.count { !it.off }} bands in use, overall gain $gain dB, ${if (problems.isEmpty()) "VERIFIED" else "NOT VERIFIED: ${problems.first()}"}")
        return WriteOutcome(problems.isEmpty(), false, problems.joinToString("; ").ifEmpty { null }, back)
    }

    /** [test] is true within a few reads: a reply the mailbox still shows from before the write is not taken for the answer. */
    private fun confirm(test: () -> Boolean): Boolean {
        repeat(3) { i ->
            if (i > 0) io.pause(model.afterSwitchMs)
            if (test()) return true
        }
        return false
    }

    // ---- the DAC page rows that are written ----------------------------------------------------------------------------------------------------

    private fun <T> settingWrite(what: String, explicitUserAction: Boolean, read: () -> T, frame: FosiCodec.Frame, want: T): T {
        require(explicitUserAction) { "$what requires an explicit user action" }
        check(!model.writesBlocked) { FosiCatalog.READ_ONLY_TEXT }
        FosiCodec.requireSendable(model, frame.payload)
        return io.guarded {
            proveDescriptor()
            read() // the unit has to answer before it is written to
            val reply = tell(frame)
            val status = if (frame.payload[1] == FosiCodec.CMD_SELECT.toByte()) reply?.let { it[2].toInt() and 255 } else null
            var got = read()
            var tries = 1
            while (got != want && tries++ < 3) { io.pause(model.afterSwitchMs); got = read() }
            if (status != null && status != 0) throw java.io.IOException("DS3 slot selection failed (status $status)")
            got
        }
    }

    /**
     * Selects slot [slot] (0 until the layout's total: a user slot, or a factory preset to put a unit back on the slot it was found on) and stores the choice (`92`) and returns the slot a read says is active after it; the caller compares it with [slot].
     * It changes no slot's content. The picker also checks the layout and the final read in [selectAndRead].
     */
    fun select(slot: Int, explicitUserAction: Boolean): Int {
        require(slot in 0 until model.slotsTotal) { "Slot $slot is not one of 0-${model.slotsTotal - 1}" }
        return settingWrite("The slot select", explicitUserAction, { askActive().slot }, FosiCodec.selectSlot(slot, model.afterSelectMs), slot)
    }

    /** One explicit picker tap, never a scan. Save the choice once, without changing the EQ switch or any slot contents. */
    fun selectAndRead(slot: Int, explicitUserAction: Boolean): FosiCodec.Snapshot {
        require(explicitUserAction && slot in model.pickerSlots(simulated)) { "No DS3 picker action for slot $slot" }
        check(!model.writesBlocked) { FosiCatalog.READ_ONLY_TEXT }
        proveDescriptor()
        val layout = FosiCodec.parseLayout(ask(FosiCodec.layoutQuery()))
        if (layout != FosiCodec.Layout(model.slotsTotal, model.slotsPredefined)) throw WriteRefused("Unexpected DS3 slot layout")
        val firmware = FosiCodec.parseFirmware(ask(FosiCodec.firmwareQuery()))
        if (!firmware.atLeast(model.minFirmware)) throw WriteRefused("Unsupported DS3 firmware ${firmware.text}")
        fun verify(active: Int) {
            if (active != slot) throw java.io.IOException("Asked for slot $slot, the DAC reports slot $active")
        }
        verify(select(slot, explicitUserAction))
        return readPicker().also { verify(it.active.slot) }
    }

    /** Switches the EQ on or off (`9D`) and returns what a read says after it; the caller compares it with [on]. The slot is not touched. */
    fun writeSwitch(on: Boolean, explicitUserAction: Boolean): Boolean =
        settingWrite("The EQ switch", explicitUserAction, { FosiCodec.parseSwitch(ask(FosiCodec.switchQuery())).on }, FosiCodec.eqSwitch(on, model.afterSwitchMs), on)

    /** Sets the digital filter (`A2`, 0-7) and returns what a read says after it. */
    fun writeFilter(value: Int, explicitUserAction: Boolean): Int =
        settingWrite("The digital filter", explicitUserAction, { FosiCodec.parseByte(ask(FosiCodec.filterQuery()), FosiCodec.CMD_FILTER_READ) }, FosiCodec.digitalFilter(value, model.afterSwitchMs), value)

    /** Sets the output gain (`A0`: 0 low, 1 high) and returns what a read says after it. It raises the output level: the caller says so to the person first. */
    fun writeGain(high: Int, explicitUserAction: Boolean): Int =
        settingWrite("The output gain", explicitUserAction, { FosiCodec.parseByte(ask(FosiCodec.gainQuery()), FosiCodec.CMD_GAIN) }, FosiCodec.gainWrite(high, model.afterSwitchMs), high)

    /** Sets the hardware volume (`93`, 0-60) and returns what a read says after it. */
    fun writeVolume(value: Int, explicitUserAction: Boolean): Int =
        settingWrite("The volume", explicitUserAction, { FosiCodec.parseByte(ask(FosiCodec.volumeQuery()), FosiCodec.CMD_VOLUME) }, FosiCodec.volumeWrite(value, model.afterSwitchMs), value)

    /** Keep the gain as read, leave the slot inactive if it was inactive and compare all 16 bytes. */
    fun rename(slot: Int, name: String, explicitUserAction: Boolean): WriteOutcome<FosiCodec.SlotInfo> {
        require(explicitUserAction && model.canRename(slot, simulated)) { "No DS3 rename action for slot $slot" }
        check(!model.writesBlocked) { FosiCatalog.READ_ONLY_TEXT }
        val bytes = FosiCodec.nameBytes(model, name)
        val before = read(slot).also { lastBefore = it }
        refuse(before)
        val gain = before.slots.getValue(slot).gainDb
        tell(FosiCodec.slotWrite(slot, gain, bytes, model.afterGainMs))
        val back = FosiCodec.parseSlotInfo(ask(FosiCodec.slotInfoQuery(slot)), slot)
        val ok = back == FosiCodec.SlotInfo(slot, gain, bytes)
        return WriteOutcome(ok, false, if (ok) null else "The name or gain of slot $slot differs", back)
    }

    private fun modeValue(frame: FosiCodec.Frame, max: Int = 1): Int? =
        askOrNull(frame)?.let { FosiCodec.parseByte(it, frame.payload[1].toInt() and 255) }?.takeIf { it in 0..max }

    /** The value of a DAC page row now. Leave a missing or inapplicable mode unknown. */
    fun readSetting(id: String): Int? = io.guarded {
        proveDescriptor()
        when (id) {
            FamilySettings.EQ_SWITCH -> askOrNull(FosiCodec.switchQuery())?.let { if (FosiCodec.parseSwitch(it).on) 1 else 0 }
            FamilySettings.FILTER -> modeValue(FosiCodec.filterQuery(), FosiCodec.FILTER_COUNT - 1)
            FamilySettings.LIGHT -> askOrNull(FosiCodec.ledQuery())?.let { if (FosiCodec.parseLed(it)) 1 else 0 }
            FamilySettings.GAIN -> modeValue(FosiCodec.gainQuery())
            FamilySettings.VOLUME -> modeValue(FosiCodec.volumeQuery(), FosiCodec.VOLUME_MAX)
            FamilySettings.USB_MODE -> modeValue(FosiCodec.usbModeQuery())
            FamilySettings.UPSAMPLING -> {
                if (modeValue(FosiCodec.usbModeQuery()) != 0) return@guarded null
                val firmware = askOrNull(FosiCodec.firmwareQuery())?.let(FosiCodec::parseFirmware) ?: return@guarded null
                if (firmware.atLeast(listOf(1, 4, 9))) modeValue(FosiCodec.upsamplingQuery()) else null
            }
            FamilySettings.GAME -> if (modeValue(FosiCodec.usbModeQuery()) == 1) modeValue(FosiCodec.gameQuery(), max = 2) else null
            else -> throw IllegalArgumentException("$id is not a DS3 setting this session reads and writes")
        }
    }

    /** DAC page only. Recheck both switches after queueing. A tap without confirmation may never turn the other one off. */
    fun enableExclusive(id: String, confirmed: Boolean, explicitUserAction: Boolean): Boolean = io.guarded {
        require(explicitUserAction)
        val other = requireNotNull(model.switchesOff(id, 1))
        val eq = id == FamilySettings.EQ_SWITCH
        val gap = model.afterSwitchMs
        val disable = if (eq) FosiCodec.modeWrite(other, 0, gap) else FosiCodec.eqSwitch(false, gap)
        val enable = if (eq) FosiCodec.eqSwitch(true, gap) else FosiCodec.modeWrite(id, 1, gap)
        FosiCodec.requireSendable(model, enable.payload)
        val upBefore = requireMode(FamilySettings.UPSAMPLING)
        val eqBefore = requireMode(FamilySettings.EQ_SWITCH)
        val otherOn = if (eq) upBefore == 1 else eqBefore == 1
        if (otherOn) {
            if (!confirmed) throw WriteRefused("Switching off $other requires confirmation")
            tell(disable)
        }
        tell(enable)
        // The panel reads the displaced switch first. Only reads may repeat.
        fun readEq() = FosiCodec.parseSwitch(ask(FosiCodec.switchQuery())).on
        fun readUpsampling() = modeValue(FosiCodec.upsamplingQuery())
        confirm {
            val off = if (eq) readUpsampling() == 0 else !readEq()
            val on = if (eq) readEq() else readUpsampling() == 1
            off && on
        }
    }

    /** Writes one DAC page row by its id and returns what a read says after it (see [writeSwitch], [writeFilter], [writeLight], [writeGain], [writeVolume]). */
    fun writeSetting(id: String, value: Int, explicitUserAction: Boolean): Int = when (id) {
        FamilySettings.EQ_SWITCH -> {
            require(value in 0..1) { "EQ switch must be 0 or 1" }
            if (writeSwitch(value == 1, explicitUserAction)) 1 else 0
        }
        FamilySettings.FILTER -> writeFilter(value, explicitUserAction)
        FamilySettings.LIGHT -> {
            require(value in 0..1) { "Light must be 0 or 1" }
            if (writeLight(value == 1, explicitUserAction)) 1 else 0
        }
        FamilySettings.GAIN -> writeGain(value, explicitUserAction)
        FamilySettings.VOLUME -> writeVolume(value, explicitUserAction)
        FamilySettings.UPSAMPLING, FamilySettings.USB_MODE, FamilySettings.GAME ->
            settingWrite(id, explicitUserAction, { requireMode(id) }, FosiCodec.modeWrite(id, value, model.afterSwitchMs), value)
        else -> throw IllegalArgumentException("$id is not a DS3 setting this session writes")
    }

    private fun requireMode(id: String): Int = readSetting(id)
        ?: throw WriteRefused("No valid $id reading in the current USB mode and firmware")

    /** For a DAC page change that can end this connection. The controller reads the returned unit and compares the row. */
    fun sendSettingThenLeave(id: String, value: Int, explicitUserAction: Boolean) {
        require(explicitUserAction && (id == FamilySettings.USB_MODE || id == FamilySettings.GAME))
        val frame = FosiCodec.modeWrite(id, value, 0)
        FosiCodec.requireSendable(model, frame.payload)
        val before = requireMode(id)
        if (id == FamilySettings.USB_MODE && before != (if (model.uac1) 1 else 0))
            throw WriteRefused("The DS3 USB mode differs from the attached identity")
        port.guard()
        try {
            port.send(FosiCodec.REPORT_ID, NativeHidReports.Kind.OUTPUT, frame.payload)
        } catch (e: java.io.IOException) {
            // Detach can race the host's transfer result. Never resend. Only the returned DAC can verify the value.
            port.log("DS3 $id delivery unknown: ${e.message}")
        }
    }

    /** Switches the LED on or off (`96`) and returns what a read says after it. */
    fun writeLight(on: Boolean, explicitUserAction: Boolean): Boolean =
        settingWrite("The light", explicitUserAction, { FosiCodec.parseLed(ask(FosiCodec.ledQuery())) }, FosiCodec.led(on, model.afterSwitchMs), on)
}

/**
 * The port a [FosiSession] talks through: it lets through exactly [FosiCodec.isAllowed] and throws before the real port is touched on
 * anything else, in [send] and in [request] alike, whatever the session, the build type or [io.github.chronosauros.contour.core.Proven] says; a frame that changes anything also needs [FosiCatalog.DS3_WRITE].
 */
internal class FosiAllowListPort(private val model: FosiCatalog.Model, private val inner: NativePort) : NativePort by inner {
    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) { FosiCodec.requireSendable(model, payload); inner.send(id, kind, payload) }
    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray { FosiCodec.requireSendable(model, payload); return inner.request(id, payload, matches) }
}
