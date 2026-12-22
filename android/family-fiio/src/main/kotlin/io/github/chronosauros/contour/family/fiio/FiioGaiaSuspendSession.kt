package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.native.GaiaReply
import io.github.chronosauros.contour.device.*

class GaiaStatusFailure(message: String, val status: Int) : RuntimeException(message)
class GaiaProtocolFailure(message: String) : RuntimeException(message)

/** The unit's own state: whether the EQ is on and the preset it holds ([presetId]: 0xA0-0xA2 USER1-3, 0x00-0x0A a factory voicing; with the EQ off, the last preset it had). */
data class GaiaActive(val eqOn: Boolean, val presetId: Int)

/**
 * The SnowSky RETRO NANO over Bluetooth: [FiioSuspendSession]'s read and write for a FiiO record that has a `bluetooth` block ([FiioBluetooth]), returning the same [FiioReadback] and
 * [FiioWriteResult] as the USB session, so the app treats both alike. GAIA v1 frames travel through a [PacketLink] (the Android RFCOMM socket). What the session sends is what the USB path would plan for
 * the same profile: [FiioCodec.planOnExplicitSend] decides the registers (padding, Q and shelf scaling, tenths of a dB), [FiioCodec.matches] decides the read-back; this class only carries them in GAIA
 * frames. The registers of a band are the USB ones; only the type byte is translated, through the record's type maps.
 *
 * One request is in flight at a time: send, then wait for its reply (the record's `ackTimeoutMs`), never pipeline. The unit answers 30-450 ms late and also sends frames nobody asked for when its
 * state changes from elsewhere (a USB slot change, FiiO Control); a read reply is matched on command, subcommand, slot byte and band index, a write ack on command and subcommand. Every other frame is
 * ignored and written to [log]: nothing is read as state from a frame that is not the reply to the request in flight. Reads that time out are asked again (they change nothing); a write is
 * never repeated.
 *
 * Every frame passes [GaiaCodec.check] right before the port sees it: only the whitelisted commands can be sent.
 *
 * What the unit does with slots over Bluetooth (firmware 6.3 and 6.7, devices/snowsky-retro-nano.json): a band or preamp read or write carries the USER slot byte and does not change the active preset, so
 * a slot is read and written without selecting it, and the write selects the target slot only at the end.
 */
class FiioGaiaSuspendSession(
    val config: FiioConfig,
    private val link: PacketLink,
    private val log: (String) -> Unit = link::note,
    private val guard: () -> Unit = {},
    private val validate: (Profile) -> Unit = {},
) {
    private val bt: FiioBluetooth = requireNotNull(config.bluetooth) { "${config.productName} has no Bluetooth block in its record" }
    private val codec = FiioCodec(config)
    private var framer = GaiaFramer(bt.vendor)
    private val inbox = ArrayDeque<GaiaFrame>()

    /** The record's type map joined by filter type: USB type code -> Bluetooth type byte, and back. */
    private val usbToBt: Map<Int, Int>
    private val btToUsb: Map<Int, Int>
    private val presetToSlot: Map<Int, Int>

    init {
        require(config.maxFilters == GaiaCodec.BANDS) { "${config.productName}: the Bluetooth protocol has ${GaiaCodec.BANDS} bands, the record ${config.maxFilters}" }
        require(bt.userSlotIndex.keys == config.userSlots && bt.presetIds.keys == config.userSlots) { "The Bluetooth slot maps must cover exactly the USER slots ${config.userSlots}" }
        usbToBt = bt.types.entries.associate { (type, btCode) -> (config.typeCodes[type] ?: throw IllegalArgumentException("Bluetooth type $type is not a type of the record")) to btCode }
        btToUsb = usbToBt.entries.associate { (usb, btCode) -> btCode to usb }
        presetToSlot = bt.presetIds.entries.associate { (slot, id) -> id to slot }
    }

    private companion object {
        /** A read that got no reply is asked again this many times in all (reads change nothing). */
        const val READ_ATTEMPTS = 3
        const val RETRY_GAP_MS = 200
        /** After the preset select and the EQ switch, before the read-back (the USB path waits 300 ms after a slot select). */
        const val SETTLE_MS = 300
        const val MAX_DRAIN = 64
        const val MAX_CHUNKS = 128
        const val MAX_IGNORED = 64
    }

    var mutations = 0
        private set
    private var busy = false
    private suspend fun <T> guarded(op: suspend () -> T): T {
        check(!busy) { "GAIA operation already in flight" }
        busy = true
        try {
            guard()
            return op().also { guard() }
        } finally {
            busy = false
        }
    }

    // Progress of a write: every frame answered is a step done, out of the steps [write] planned.
    private var progress: ((done: Int, total: Int) -> Unit)? = null
    private var stepsDone = 0
    private var stepsTotal = 0
    private fun frameDone() { progress?.let { stepsDone++; it(stepsDone, maxOf(stepsTotal, stepsDone + 1)) } }

    // ---- the exchange ---------------------------------------------------------------------------------------------------------------------

    /** The one place a frame reaches the port, and the whitelist stands in front of it (internal so the tests can try to send a frame that is not on the list). */
    suspend fun send(frame: GaiaFrame) = guarded { transmit(frame) }

    private suspend fun transmit(frame: GaiaFrame) {
        GaiaCodec.check(frame)
        guard()
        log("gaia TX ${frame.hex()}")
        if (frame.command == GaiaCodec.WRITE) mutations++
        link.write(frame.encode())
    }

    private fun take(chunk: ByteArray, why: String) {
        val before = framer.discarded
        val frames = framer.feed(chunk)
        if (framer.discarded != before) log("gaia dropped ${framer.discarded - before} byte(s) that are not a frame ($why)")
        inbox += frames
    }

    /** Read until a complete frame arrives or the adapter reports silence. */
    // A platform adapter can enforce one deadline per write. Bound both raw
    // chunks and decoded events here even if a link keeps delivering junk.
    private suspend fun nextFrame(): GaiaFrame? {
        repeat(MAX_CHUNKS) {
            inbox.removeFirstOrNull()?.let { return it }
            val chunk = link.read(bt.ackTimeoutMs) ?: return null
            take(chunk, "while waiting for a reply")
        }
        return inbox.removeFirstOrNull()
    }

    private suspend fun drainStale(verifying: Boolean = false) {
        var reads = 0
        while (reads++ < MAX_DRAIN) {
            val chunk = link.read(0) ?: break
            if (chunk.isEmpty()) break
            take(chunk, "before the request")
        }
        discardDecoded()
        if (reads > MAX_DRAIN) {
            val phase = if (verifying) "verification" else "request"
            throw LinkTimeoutException("GAIA input did not become quiet before $phase")
        }
    }

    private fun discardDecoded() {
        inbox.forEach { log("gaia RX ${it.hex()} (ignored: arrived before the request)") }
        inbox.clear()
        if (framer.pending != 0) framer = GaiaFramer(bt.vendor)
    }

    /**
     * Sends [request] and returns what [pick] makes of the first reply it accepts (null = not the reply to this request). A status other than 0 on this request's command and subcommand throws
     * [GaiaStatusFailure]; no reply within `ackTimeoutMs` throws [LinkTimeoutException]. Frames [pick] does not accept are logged and skipped.
     */
    private suspend fun <T> exchange(request: GaiaFrame, what: String, pick: (GaiaReply) -> T?): T {
        // Bytes following the previous reply arrived before this request.
        discardDecoded()
        transmit(request)
        var ignored = 0
        val sub = if (request.data.isEmpty()) null else request.u(0)
        while (true) {
            val frame = nextFrame() ?: throw LinkTimeoutException("Native request timed out: no reply to $what within ${bt.ackTimeoutMs} ms (${request.hex()})")
            val reply = GaiaCodec.parse(frame)
            if (reply is GaiaReply.Rejected && reply.request == request.command && (sub == null || reply.sub == null || reply.sub == sub))
                throw GaiaStatusFailure("The unit rejected $what with status ${reply.status} (${frame.hex()})", reply.status)
            val picked = reply?.let(pick)
            if (picked == null) {
                log("gaia RX ${frame.hex()} (ignored: not the reply to $what)")
                if (++ignored >= MAX_IGNORED) throw LinkTimeoutException("Native request timed out: excessive unrelated GAIA frames")
                continue
            }
            log("gaia RX ${frame.hex()}")
            guard()
            frameDone()
            return picked
        }
    }

    /** A read: asked again when it times out, never otherwise. */
    private suspend fun <T> readExchange(request: GaiaFrame, what: String, pick: (GaiaReply) -> T?): T {
        var last: LinkTimeoutException? = null
        repeat(READ_ATTEMPTS) { i ->
            try { return exchange(request, what, pick) } catch (e: LinkTimeoutException) {
                last = e
                if (i < READ_ATTEMPTS - 1) link.pause(RETRY_GAP_MS)
            }
        }
        throw requireNotNull(last)
    }

    private fun ack(sub: Int): (GaiaReply) -> Unit? = { r -> if (r is GaiaReply.WriteAck && r.sub == sub) Unit else null }

    // ---- reads ----------------------------------------------------------------------------------------------------------------------------

    private fun slotByte(slot: Int): Int = bt.userSlotIndex[slot] ?: throw IllegalArgumentException("Slot $slot is not a USER slot of ${config.productName} (USER slots: ${bt.userSlotIndex.keys.sorted()})")

    private suspend fun readEqSwitch(): Boolean = readExchange(GaiaCodec.readEqSwitch(), "the EQ switch read") { (it as? GaiaReply.EqSwitch)?.on }
    private suspend fun readPresetId(): Int = readExchange(GaiaCodec.readPreset(), "the preset read") { (it as? GaiaReply.Preset)?.id }

    private suspend fun readActiveBody(): GaiaActive {
        val on = readEqSwitch()
        return GaiaActive(on, readPresetId())
    }

    private fun toRegisters(b: GaiaBand): FiioRegisters {
        val usb = btToUsb[b.typeCode] ?: throw GaiaProtocolFailure("Band ${b.band + 1}: filter type byte ${b.typeCode} is not one the record knows over Bluetooth")
        return FiioRegisters(b.band, b.frequencyHz, b.gainTenths, b.qHundredths, usb)
    }

    private suspend fun readSlotBody(slot: Int, stop: () -> Boolean = { false }): FiioReadback {
        val ss = slotByte(slot)
        val bands = (0 until GaiaCodec.BANDS).map { n ->
            if (stop()) throw VisitStopped()
            toRegisters(readExchange(GaiaCodec.readBand(ss, n), "the read of band ${n + 1}") { r -> (r as? GaiaReply.Band)?.band?.takeIf { it.slotIndex == ss && it.band == n } })
        }
        val preamp = readExchange(GaiaCodec.readPreamp(ss), "the preamp read") { r -> (r as? GaiaReply.Preamp)?.takeIf { it.slotIndex == ss }?.tenths }
        return FiioReadback(codec, FiioSnapshot(config.productName, slot, GaiaCodec.BANDS, preamp, bands))
    }

    /** No bands are read: [slot] is the number the state reports, the registers are inactive zero records and the preamp register 0 (see [read]). */
    private fun noBandsState(slot: Int) = FiioReadback(codec, FiioSnapshot(config.productName, slot, config.maxFilters, 0, List(config.maxFilters) { FiioRegisters(it, 0, 0, 0, 0) }))

    private suspend fun readBody(active: GaiaActive): FiioReadback {
        val slot = presetToSlot[active.presetId]
        return when {
            // EQ off is Close EQ: the USB read of it gives the bypass slot, a preamp of 0 and inactive zero records (FiioCodec.bypassSnapshot); the same here
            !active.eqOn -> noBandsState(requireNotNull(config.bypassSlot) { "${config.productName} has no bypass slot" })
            slot != null -> readSlotBody(slot)
            // a factory voicing: its bands cannot be read over Bluetooth, so the state carries the stock slot number (the id itself) and no bands
            active.presetId in 0..GaiaCodec.PRESET_STOCK_MAX -> noBandsState(active.presetId)
            else -> throw GaiaProtocolFailure("The unit reports preset 0x${active.presetId.toString(16).uppercase().padStart(2, '0')}, which is neither USER1-3 nor a factory voicing" )
        }
    }

    /**
     * The EQ switch and the preset (two requests), nothing else: for a caller that wants the unit's own state without the bands. With the EQ off the preset is the last one the unit had.
     */
    suspend fun readActive(): GaiaActive = guarded { drainStale(); readActiveBody() }

    /**
     * What the unit plays now, as the USB session's read returns it:
     *  - EQ on and a USER preset (A0-A2): [FiioReadback] with `activeSlot` 160-162 (the record's USB slot number), the ten bands and the preamp of that slot, in the USB registers.
     *  - EQ off: Close EQ, `activeSlot` the record's bypass slot (11), preamp register 0 and ten inactive zero records, exactly what the USB read of Close EQ gives; the app reads it as "no EQ active". The unit still
     *    answers the last USER preset, but the EQ is not playing it, so its bands are not the state.
     *  - EQ on and a factory voicing (00-0A): `activeSlot` is the stock slot number (the preset id: Jazz 0 ... sDamp-2 10, the record's `slots.stock`; the id is passed through as it is, also 7, which the record does
     *    not list), preamp 0 and zero records. Over Bluetooth there is no command that reads the bands of a factory voicing, so none are read and none are invented; [FiioReadback.importExact] refuses such a state
     *    (zero frequency) instead of loading a flat curve the unit is not playing.
     * A preset id that is none of these throws [GaiaProtocolFailure].
     */
    suspend fun read(): FiioReadback = guarded { drainStale(); readBody(readActiveBody()) }

    /**
     * A USER [slot] (160-162) as the unit holds it, without selecting it (the band and preamp reads carry the slot byte): its ten bands and preamp with `activeSlot` = [slot], whatever is active. Throws
     * IllegalArgumentException for a slot that is not a USER slot, before anything is sent.
     */
    suspend fun readSlot(slot: Int): FiioReadback = readSlot(slot) { false }

    /** [stop] is asked between complete exchanges and ends the read with [VisitStopped]. */
    internal suspend fun readSlot(slot: Int, stop: () -> Boolean): FiioReadback =
        guarded { slotByte(slot); drainStale(); readSlotBody(slot, stop) }

    /**
     * Makes USER [slot] (160-162) the one the unit plays, as a tap on a slot does over USB: the preset select (A0 + the slot's index), then `04 13 01 01` when the EQ switch reads off (a select
     * leaves the unit on Close EQ otherwise), then the preset and the switch are read back. Returns the slot the unit reports now: [slot] when it took, the bypass slot (11) when the EQ is still off, the
     * preset id as a stock slot for a factory voicing. No band is written. IllegalArgumentException for a slot that is not a USER slot, before anything is sent.
     */
    suspend fun selectSlot(slot: Int): Int = guarded {
        slotByte(slot)
        val presetId = requireNotNull(bt.presetIds[slot])
        drainStale()
        val eqWasOn = readEqSwitch()
        exchange(GaiaCodec.writePreset(presetId), "the preset select", ack(GaiaCodec.SUB_PRESET))
        if (!eqWasOn) exchange(GaiaCodec.writeEqSwitch(true), "the EQ switch write", ack(GaiaCodec.SUB_EQ_SWITCH))
        link.pause(SETTLE_MS)
        val active = readActiveBody()
        if (!active.eqOn) requireNotNull(config.bypassSlot) { "${config.productName} has no bypass slot" } else presetToSlot[active.presetId] ?: active.presetId
    }

    // ---- write ----------------------------------------------------------------------------------------------------------------------------

    private fun btType(usbCode: Int): Int = usbToBt[usbCode] ?: throw IllegalArgumentException("Filter type code $usbCode has no type byte over Bluetooth in the record")

    /**
     * Writes [profile] to the USER slot [targetSlot] (null = the target's fixed destination) and checks it: all ten bands and the preamp of that slot (the active preset is not touched while they are
     * written), then the preset select (A0 + the slot's index), then `04 13 01 01` when the EQ switch read off before the write, then a full read ([read]) compared with what the USB path would have planned
     * for the same profile ([FiioCodec.matches]); [FiioWriteResult.readback] is that read. A slot that is not a USER slot throws IllegalArgumentException before anything is sent. A frame that gets no ack
     * throws [LinkTimeoutException] and is not repeated; the slot may then hold part of the profile, which a read shows. [onProgress] (done, total): the frames answered out of those planned, on the calling thread.
     */
    suspend fun write(profile: Profile, explicitHold: Boolean, targetSlot: Int? = null, onProgress: ((done: Int, total: Int) -> Unit)? = null): FiioWriteResult {
        return guarded { writeBody(profile, explicitHold, targetSlot, onProgress) }
    }

    private suspend fun writeBody(profile: Profile, explicitHold: Boolean, targetSlot: Int?, onProgress: ((done: Int, total: Int) -> Unit)?): FiioWriteResult {
        require(explicitHold) { "HOLD TO SEND required" }
        validate(profile)
        val slot = targetSlot ?: requireNotNull(config.userSlots.minOrNull()) { "No destination slot" }
        val ss = slotByte(slot)
        val presetId = requireNotNull(bt.presetIds[slot])
        // the plan uses GAIA limits and the common register codec; its frames are USB frames and are not used, its registers are
        val plan = codec.planOnExplicitSend(profile.copy(bands = codec.padToDeviceCount(profile.bands), preampDb = profile.effectivePreampDb(config.shelfForm)), slot, true)
        val expected = plan.expected
        require(expected.count == GaiaCodec.BANDS) { "Planned ${expected.count} bands; the unit holds ${GaiaCodec.BANDS} per slot" }
        val bands = expected.bands.sortedBy { it.index }.map { GaiaBand(ss, it.index, it.gainTenths, it.frequencyHz, it.qHundredths, btType(it.typeCode)) }
        progress = onProgress
        stepsDone = 0
        // the EQ switch read, one frame per band, the preamp, the select, the switch on, and the read-back (EQ switch, preset, ten bands, preamp)
        stepsTotal = 1 + bands.size + 1 + 1 + 1 + (2 + GaiaCodec.BANDS + 1)
        onProgress?.invoke(0, stepsTotal)
        return try {
            drainStale()
            val eqWasOn = readEqSwitch()
            if (eqWasOn) stepsTotal -= 1
            bands.forEach { b -> exchange(GaiaCodec.writeBand(b), "the write of band ${b.band + 1}", ack(GaiaCodec.SUB_BAND)) }
            exchange(GaiaCodec.writePreamp(ss, expected.preampTenths), "the preamp write", ack(GaiaCodec.SUB_PREAMP))
            exchange(GaiaCodec.writePreset(presetId), "the preset select", ack(GaiaCodec.SUB_PRESET))
            // the EQ stays off after the select on the unit that was off before: the EQ is on only when the switch says so
            if (!eqWasOn) exchange(GaiaCodec.writeEqSwitch(true), "the EQ switch write", ack(GaiaCodec.SUB_EQ_SWITCH))
            link.pause(SETTLE_MS)
            drainStale(verifying = true)
            val on = readEqSwitch()
            drainStale(verifying = true) // an unsolicited preset can share the switch reply's chunk
            val back = readBody(GaiaActive(on, readPresetId()))
            // the select or the switch did not take (the unit is off, or on another preset): the read-back is not the slot written, say so
            if (back.raw.activeSlot != slot) return FiioWriteResult(false, "The unit reports slot ${back.raw.activeSlot} after the write, not slot $slot; not verified", back)
            val ok = try { codec.matches(expected, back.raw) } catch (e: IllegalArgumentException) {
                return FiioWriteResult(false, "FiiO native register mismatch: ${e.message}", back)
            }
            if (ok) FiioWriteResult(true, null, back) else FiioWriteResult(false, "FiiO native register mismatch", back)
        } finally { progress = null }
    }
}
