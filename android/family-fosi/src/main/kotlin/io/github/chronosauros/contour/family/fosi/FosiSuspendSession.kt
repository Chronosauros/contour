package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.isShelf
import io.github.chronosauros.contour.device.*

class FosiWriteRefused(message: String) : IllegalStateException(message)
data class FosiOutcome<T>(val verified: Boolean, val reason: String?, val readback: T)

/** Output 1 requests, Feature 1 mailbox replies. Only a readback can verify a write. */
class FosiSuspendSession(
    val model: FosiModelSpec,
    private val link: ReportLink,
    private val simulated: Boolean = false,
    private val guard: () -> Unit = {},
    private val note: (String) -> Unit = {},
) {
    internal var mutations = 0
        private set

    private inline fun <T> guarded(block: () -> T): T {
        guard()
        return block().also { guard() }
    }

    private suspend fun pause(ms: Long) {
        if (ms > 0) link.pause(ms.toInt())
    }

    var lastBefore: FosiCodec.Snapshot? = null
        private set
    var lastPlanned: List<FosiCodec.RawBand>? = null
        private set

    private fun proveDescriptor() {
        val out = link.capabilities.payloadSize(FosiCodec.REPORT_ID, ReportKind.OUTPUT)
        val feature = link.capabilities.payloadSize(FosiCodec.REPORT_ID, ReportKind.FEATURE)
        require(out == FosiCodec.PAYLOAD_BYTES && feature == FosiCodec.PAYLOAD_BYTES) {
            "The HID report descriptor does not declare the 63-byte Output and Feature report 1 of a Fosi Audio DS3"
        }
    }

    private suspend fun request(frame: FosiCodec.Frame): ByteArray {
        FosiCodec.requireSendable(model, frame.payload)
        if (frame.kind == FosiCodec.Kind.WRITE) mutations++
        return link.request(FosiCodec.REPORT_ID, frame.payload, 200, frame::accepts)
            .also { require(frame.accepts(it)) { "Uncorrelated DS3 reply" } }
    }

    /** Only reads are idempotent. Validate again on every retry. */
    private suspend fun ask(frame: FosiCodec.Frame): ByteArray {
        require(frame.kind == FosiCodec.Kind.READ)
        repeat(model.replyAttempts - 1) {
            try { return request(frame) } catch (_: LinkTimeoutException) { pause(40) }
        }
        return request(frame)
    }

    /**
     * The active slot (`8B FF`), asked TWICE and the second answer taken: the reply of `8B FF` echoes nothing, so a mailbox that still holds the answer to a read of a slot (`8B 9`, or the gain check of the slot just written) looks like
     * the answer; the second request's first GET can only show the first request's answer, which is the right one.
     */
    private suspend fun askActive(): FosiCodec.SlotInfo {
        ask(FosiCodec.slotInfoQuery(FosiCodec.ACTIVE_SLOT))
        return FosiCodec.parseSlotInfo(ask(FosiCodec.slotInfoQuery(FosiCodec.ACTIVE_SLOT)))
    }

    /** A read that may stay unanswered (the DAC page values): null after the attempts, the session goes on. */
    private suspend fun askOrNull(frame: FosiCodec.Frame): ByteArray? = try {
        val cmd = frame.payload[1].toInt() and 255
        val row = FosiControls.rows.singleOrNull { it.read == cmd }
        if (row == null) ask(frame) else link.optionalRead(row.id) { ask(frame) }
    } catch (e: LinkTimeoutException) {
        guard()
        note("DS3 ${frame.what}: no valid reply, left unknown")
        null
    }

    /** A write: sent once, never sent again. Its own answer (when one comes) is returned and not required; a silent unit is noted. */
    private suspend fun tell(frame: FosiCodec.Frame): ByteArray? {
        require(frame.kind == FosiCodec.Kind.WRITE)
        return try {
            request(frame)
        } catch (e: LinkTimeoutException) {
            guard()
            note("DS3 ${frame.what}: no answer (the read after it decides)")
            null
        }.also { pause(frame.delayAfterMs) }
    }

    /** Keep the bench and write checks byte-for-byte unchanged. Without a slot they read a user slot even on a preset. */
    suspend fun read(slot: Int? = null): FosiCodec.Snapshot = readSlots(slot, model.userSlots)

    private var firstPickerRead = true

    /** Connect and slot taps read every name in the picker and the active curve when offered. */
    suspend fun readPicker(): FosiCodec.Snapshot = readSlots(null, model.pickerSlots(simulated), firstPickerRead)

    private suspend fun readSlots(slot: Int?, names: List<Int>, checkBoot: Boolean = false): FosiCodec.Snapshot = guarded {
        proveDescriptor()
        require(slot == null || slot in 0 until model.slotsTotal) { "Invalid DS3 slot $slot" }
        val firmware = FosiCodec.parseFirmware(ask(FosiCodec.firmwareQuery()))
        val layout = FosiCodec.parseLayout(ask(FosiCodec.layoutQuery()))
        var switch = FosiCodec.parseSwitch(ask(FosiCodec.switchQuery()))
        var active = askActive()
        // The power-up defaults can outlast the host's initial USB wait.
        if (checkBoot && mutations == 0) {
            firstPickerRead = false
            if (!switch.on && active.slot == 0 && active.gainDb == -6) {
                link.pause(500)
                switch = FosiCodec.parseSwitch(ask(FosiCodec.switchQuery()))
                active = askActive()
            }
        }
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
        note("DS3 read: firmware ${firmware.text}, slots ${layout.total}/${layout.predefined}, EQ ${if (switch.on) "on" else "off"}, active slot ${active.slot} gain ${active.gainDb} dB, slot $bandSlot ${bands.count { !it.off }}/${bands.size} bands in use")
        FosiCodec.Snapshot(model, firmware, layout, switch, slots, active, bandSlot, bands, settings)
    }

    private fun refuse(before: FosiCodec.Snapshot) {
        before.writeBlocker?.let { throw FosiWriteRefused(it) }
    }

    /** Validate twice. Shelf corners and octave widths need the rate read just before sending. */
    suspend fun write(slot: Int?, bands: List<Band>, preampDb: Double, explicitHold: Boolean): FosiOutcome<FosiCodec.Snapshot> {
        require(explicitHold) { "HOLD TO SEND required" }
        check(!model.writesBlocked) { FosiModelSpec.READ_ONLY_TEXT }
        require(slot == null || slot in model.userSlots) { "Slot $slot is not one of ${model.userSlots.joinToString(", ")}" }
        FosiCodec.issues(model, bands).takeIf { it.isNotEmpty() }?.let { throw FosiCodec.BandRefusal(it) }
        val gain = FosiCodec.gainRegister(preampDb)
        require(preampDb.isFinite() && gain in FosiCodec.gainFloor(model)..model.preampMaxDb) { "Overall gain $preampDb dB is outside ${FosiCodec.gainFloor(model)}..${model.preampMaxDb} dB" }
        return send(slot, gain, activate = true) { target, before ->
            val rateHz = before.rateHz
            FosiCodec.issues(model, bands, rateHz).takeIf { it.isNotEmpty() }?.let { throw FosiCodec.BandRefusal(it) }
            FosiCodec.plan(model, target, bands, rateHz)
        }
    }

    /** Restore the exact register words without selecting a slot or changing the EQ switch. */
    suspend fun restore(slot: Int, raw: List<FosiCodec.RawBand>, gainDb: Int, explicitUserAction: Boolean): FosiOutcome<FosiCodec.Snapshot> {
        require(explicitUserAction) { "A restore requires an explicit user action" }
        check(!model.writesBlocked) { FosiModelSpec.READ_ONLY_TEXT }
        require(slot in model.userSlots) { "Slot $slot is not one of ${model.userSlots.joinToString(", ")}" }
        require(raw.size == model.bandCount && raw.withIndex().all { (i, b) -> b.index == i && b.slot == slot }) { "A restore needs the ${model.bandCount} bands of slot $slot in order" }
        require(gainDb in FosiCodec.gainFloor(model)..model.preampMaxDb) { "Overall gain $gainDb dB is outside ${FosiCodec.gainFloor(model)}..${model.preampMaxDb} dB" }
        raw.forEach { FosiCodec.requireSendable(model, FosiCodec.bandWritePayload(it)) }
        return send(slot, gainDb, activate = false) { _, _ -> raw }
    }

    /** Bench only. Change just the gain of the copied flat peak or put its four words back unchanged. */
    suspend fun probeUac1Band(backup: FosiCodec.RawBand, restore: Boolean): FosiCodec.RawBand {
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

    /** Bind the approved bank, name and rate before the first mutating frame. */
    internal suspend fun apply(plan: FosiPlan) = send(plan.ready.slot.index, plan.gain, true) { slot, before ->
        if (!plan.matches(slot, before)) throw FosiWriteRefused("DS3 plan changed since approval")
        plan.bands
    }

    private suspend fun send(
        slot: Int?, gain: Int, activate: Boolean,
        planFor: (Int, FosiCodec.Snapshot) -> List<FosiCodec.RawBand>,
    ): FosiOutcome<FosiCodec.Snapshot> {
        val gap = model.writeGapMs
        val before = read(slot).also { lastBefore = it }
        refuse(before)
        val target = slot ?: before.slot
        if (activate && before.reportedRateHz == null) note("DS3 sample rate unknown (9F gave none): shelf corners and octave widths are held for ${FosiPlay.DEFAULT_RATE_HZ} Hz")
        val planned = planFor(target, before)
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
            pause(gap)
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
                note("DS3 select slot $target: the answer says $status (0 = ok)")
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
            }) problems += "${FosiSettings.SAMPLE_FORMAT} ${before.rateHz} Hz -> ${back.rateHz} Hz"
        note("DS3 ${if (activate) "write" else "restore"}: slot $target, ${planned.count { !it.off }} bands in use, overall gain $gain dB, ${if (problems.isEmpty()) "VERIFIED" else "NOT VERIFIED: ${problems.first()}"}")
        return FosiOutcome(problems.isEmpty(), problems.joinToString("; ").ifEmpty { null }, back)
    }

    /** [test] is true within a few reads: a reply the mailbox still shows from before the write is not taken for the answer. */
    private suspend fun confirm(test: suspend () -> Boolean): Boolean {
        repeat(3) { i ->
            if (i > 0) pause(model.afterSwitchMs)
            if (test()) return true
        }
        return false
    }

    private suspend fun <T> settingWrite(what: String, explicitUserAction: Boolean, read: suspend () -> T, frame: FosiCodec.Frame, want: T): T {
        require(explicitUserAction) { "$what requires an explicit user action" }
        check(!model.writesBlocked) { FosiModelSpec.READ_ONLY_TEXT }
        FosiCodec.requireSendable(model, frame.payload)
        return guarded {
            proveDescriptor()
            read() // the unit has to answer before it is written to
            val reply = tell(frame)
            val status = if (frame.payload[1] == FosiCodec.CMD_SELECT.toByte()) reply?.let { it[2].toInt() and 255 } else null
            var got = read()
            var tries = 1
            while (got != want && tries++ < 3) { pause(model.afterSwitchMs); got = read() }
            if (status != null && status != 0) throw LinkClosedException("DS3 slot selection failed (status $status)")
            got
        }
    }

    /** Store a selection without changing contents. The picker also verifies layout and firmware. */
    suspend fun select(slot: Int, explicitUserAction: Boolean): Int {
        require(slot in 0 until model.slotsTotal) { "Slot $slot is not one of 0-${model.slotsTotal - 1}" }
        return settingWrite("The slot select", explicitUserAction, { askActive().slot }, FosiCodec.selectSlot(slot, model.afterSelectMs), slot)
    }

    /** One explicit picker tap, never a scan. Save the choice once, without changing the EQ switch or any slot contents. */
    suspend fun selectAndRead(slot: Int, explicitUserAction: Boolean): FosiCodec.Snapshot {
        require(explicitUserAction && slot in model.pickerSlots(simulated)) { "No DS3 picker action for slot $slot" }
        check(!model.writesBlocked) { FosiModelSpec.READ_ONLY_TEXT }
        proveDescriptor()
        val layout = FosiCodec.parseLayout(ask(FosiCodec.layoutQuery()))
        if (layout != FosiCodec.Layout(model.slotsTotal, model.slotsPredefined)) throw FosiWriteRefused("Unexpected DS3 slot layout")
        val firmware = FosiCodec.parseFirmware(ask(FosiCodec.firmwareQuery()))
        if (!firmware.atLeast(model.minFirmware)) throw FosiWriteRefused("Unsupported DS3 firmware ${firmware.text}")
        fun verify(active: Int) {
            if (active != slot) throw LinkClosedException("Asked for slot $slot, the DAC reports slot $active", SlotMismatchException(active, slot))
        }
        verify(select(slot, explicitUserAction))
        return readPicker().also { verify(it.active.slot) }
    }

    suspend fun writeSwitch(on: Boolean, explicitUserAction: Boolean): Boolean =
        settingWrite("The EQ switch", explicitUserAction, { FosiCodec.parseSwitch(ask(FosiCodec.switchQuery())).on }, FosiCodec.eqSwitch(on, model.afterSwitchMs), on)

    suspend fun writeFilter(value: Int, explicitUserAction: Boolean): Int =
        settingWrite("The digital filter", explicitUserAction, { FosiCodec.parseByte(ask(FosiCodec.filterQuery()), FosiCodec.CMD_FILTER_READ) }, FosiCodec.digitalFilter(value, model.afterSwitchMs), value)

    suspend fun writeGain(high: Int, explicitUserAction: Boolean): Int =
        settingWrite("The output gain", explicitUserAction, { FosiCodec.parseByte(ask(FosiCodec.gainQuery()), FosiCodec.CMD_GAIN) }, FosiCodec.gainWrite(high, model.afterSwitchMs), high)

    suspend fun writeVolume(value: Int, explicitUserAction: Boolean): Int =
        settingWrite("The volume", explicitUserAction, { FosiCodec.parseByte(ask(FosiCodec.volumeQuery()), FosiCodec.CMD_VOLUME) }, FosiCodec.volumeWrite(value, model.afterSwitchMs), value)

    /** Keep the gain as read, leave the slot inactive if it was inactive and compare all 16 bytes. */
    suspend fun rename(slot: Int, name: String, explicitUserAction: Boolean): FosiOutcome<FosiCodec.SlotInfo> {
        require(explicitUserAction && model.canRename(slot, simulated)) { "No DS3 rename action for slot $slot" }
        check(!model.writesBlocked) { FosiModelSpec.READ_ONLY_TEXT }
        val bytes = FosiCodec.nameBytes(model, name)
        val before = read(slot).also { lastBefore = it }
        refuse(before)
        val gain = before.slots.getValue(slot).gainDb
        tell(FosiCodec.slotWrite(slot, gain, bytes, model.afterGainMs))
        val back = FosiCodec.parseSlotInfo(ask(FosiCodec.slotInfoQuery(slot)), slot)
        val ok = back == FosiCodec.SlotInfo(slot, gain, bytes)
        return FosiOutcome(ok, if (ok) null else "The name or gain of slot $slot differs", back)
    }

    private suspend fun modeValue(frame: FosiCodec.Frame, max: Int = 1): Int? =
        askOrNull(frame)?.let { FosiCodec.parseByte(it, frame.payload[1].toInt() and 255) }?.takeIf { it in 0..max }

    /** The value of a DAC page row now. Leave a missing or inapplicable mode unknown. */
    suspend fun readSetting(id: String): Int? = guarded {
        proveDescriptor()
        when (id) {
            FosiSettings.EQ_SWITCH -> askOrNull(FosiCodec.switchQuery())?.let { if (FosiCodec.parseSwitch(it).on) 1 else 0 }
            FosiSettings.FILTER -> modeValue(FosiCodec.filterQuery(), FosiCodec.FILTER_COUNT - 1)
            FosiSettings.LIGHT -> askOrNull(FosiCodec.ledQuery())?.let { if (FosiCodec.parseLed(it)) 1 else 0 }
            FosiSettings.GAIN -> modeValue(FosiCodec.gainQuery())
            FosiSettings.VOLUME -> modeValue(FosiCodec.volumeQuery(), FosiCodec.VOLUME_MAX)
            FosiSettings.USB_MODE -> modeValue(FosiCodec.usbModeQuery())
            FosiSettings.UPSAMPLING -> {
                if (modeValue(FosiCodec.usbModeQuery()) != 0) return@guarded null
                val firmware = askOrNull(FosiCodec.firmwareQuery())?.let(FosiCodec::parseFirmware) ?: return@guarded null
                if (firmware.atLeast(listOf(1, 4, 9))) modeValue(FosiCodec.upsamplingQuery()) else null
            }
            FosiSettings.GAME -> if (modeValue(FosiCodec.usbModeQuery()) == 1) modeValue(FosiCodec.gameQuery(), max = 2) else null
            else -> throw IllegalArgumentException("$id is not a DS3 setting this session reads and writes")
        }
    }

    /** DAC page only. Recheck both switches after queueing. A tap without confirmation may never turn the other one off. */
    suspend fun enableExclusive(id: String, confirmed: Boolean, explicitUserAction: Boolean): Boolean = guarded {
        require(explicitUserAction)
        val other = requireNotNull(model.switchesOff(id, 1))
        val eq = id == FosiSettings.EQ_SWITCH
        val gap = model.afterSwitchMs
        val disable = if (eq) FosiCodec.modeWrite(other, 0, gap) else FosiCodec.eqSwitch(false, gap)
        val enable = if (eq) FosiCodec.eqSwitch(true, gap) else FosiCodec.modeWrite(id, 1, gap)
        FosiCodec.requireSendable(model, enable.payload)
        val upBefore = requireMode(FosiSettings.UPSAMPLING)
        val eqBefore = requireMode(FosiSettings.EQ_SWITCH)
        val otherOn = if (eq) upBefore == 1 else eqBefore == 1
        if (otherOn) {
            if (!confirmed) throw FosiWriteRefused("Switching off $other requires confirmation")
            tell(disable)
        }
        tell(enable)
        // The panel reads the displaced switch first. Only reads may repeat.
        suspend fun readEq() = FosiCodec.parseSwitch(ask(FosiCodec.switchQuery())).on
        suspend fun readUpsampling() = modeValue(FosiCodec.upsamplingQuery())
        confirm {
            val off = if (eq) readUpsampling() == 0 else !readEq()
            val on = if (eq) readEq() else readUpsampling() == 1
            off && on
        }
    }

    suspend fun writeSetting(id: String, value: Int, explicitUserAction: Boolean): Int = when (id) {
        FosiSettings.EQ_SWITCH -> {
            require(value in 0..1) { "EQ switch must be 0 or 1" }
            if (writeSwitch(value == 1, explicitUserAction)) 1 else 0
        }
        FosiSettings.FILTER -> writeFilter(value, explicitUserAction)
        FosiSettings.LIGHT -> {
            require(value in 0..1) { "Light must be 0 or 1" }
            if (writeLight(value == 1, explicitUserAction)) 1 else 0
        }
        FosiSettings.GAIN -> writeGain(value, explicitUserAction)
        FosiSettings.VOLUME -> writeVolume(value, explicitUserAction)
        FosiSettings.UPSAMPLING, FosiSettings.USB_MODE, FosiSettings.GAME ->
            settingWrite(id, explicitUserAction, { requireMode(id) }, FosiCodec.modeWrite(id, value, model.afterSwitchMs), value)
        else -> throw IllegalArgumentException("$id is not a DS3 setting this session writes")
    }

    private suspend fun requireMode(id: String): Int = readSetting(id)
        ?: throw FosiWriteRefused("No valid $id reading in the current USB mode and firmware")

    /** For a DAC page change that can end this connection. The controller reads the returned unit and compares the row. */
    suspend fun sendSettingThenLeave(id: String, value: Int, explicitUserAction: Boolean) {
        require(explicitUserAction && (id == FosiSettings.USB_MODE || id == FosiSettings.GAME))
        val frame = FosiCodec.modeWrite(id, value, 0)
        FosiCodec.requireSendable(model, frame.payload)
        val before = requireMode(id)
        if (id == FosiSettings.USB_MODE && before != (if (model.uac1) 1 else 0))
            throw FosiWriteRefused("The DS3 USB mode differs from the attached identity")
        guard()
        try {
            FosiCodec.requireSendable(model, frame.payload)
            mutations++
            link.send(FosiCodec.REPORT_ID, ReportKind.OUTPUT, frame.payload)
        } catch (e: RuntimeException) {
            if (e !is LinkClosedException && e !is LinkTimeoutException) throw e
            // Detach can race the host's transfer result. Never resend. Only the returned DAC can verify the value.
            note("DS3 $id delivery unknown: ${e.message}")
        }
    }

    suspend fun writeLight(on: Boolean, explicitUserAction: Boolean): Boolean =
        settingWrite("The light", explicitUserAction, { FosiCodec.parseLed(ask(FosiCodec.ledQuery())) }, FosiCodec.led(on, model.afterSwitchMs), on)
}
