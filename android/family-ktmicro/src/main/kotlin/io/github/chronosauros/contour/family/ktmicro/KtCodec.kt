package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import kotlin.math.floor

/** Pure Kotlin KT register framing, ported from advBeta's KtMicroCodec (devicePEQ 0617f382 ktmicroUsbHidHandler.js L43-107, 181-307
 * and the Allegro Mini capture). Payloads EXCLUDE the report ID. No USB I/O, no implicit enable, no clear (0x43) except [compileClear] with a [KtResetTicket], no preamp
 * (digital DAC gain 0x66 is never written; the analog gain 0x3B only by [compileGlobalGain], never with an EQ write), no firmware or reset command.
 */
object KtCodec {
    // Common protocol bytes. Binding checks each record against these before use.
    const val REPORT_ID = 0x4B
    const val PAYLOAD_BYTES = 10
    const val READ = 0x52
    const val WRITE = 0x57
    const val SAVE = 0x53
    /** The EQ switch of the layout from 0x26 (every record and every ordinary added unit); a model with another map (the S-Link, [KtRegisterMap.kt3016]) has its own: always [KtRegisterMap.enableRegister] in a frame. */
    const val EQ_ENABLE_REGISTER = 0x24
    const val EQ_OFF = 2
    const val EQ_ON = 3
    const val DIGITAL_GAIN_REGISTER = 0x66
    const val CHANNEL_FLAGS_REGISTER = 0x01
    /** The vendor tool's Global Gain (the analog DAC gain): read by the EQ session, written only by [compileGlobalGain]; its layout is not proven on hardware. */
    const val GLOBAL_GAIN_REGISTER = 0x3B
    fun unknownGainWriteBlocker(perf: Boolean): String = if (perf) "KT send blocked: channel layout is unknown (no valid 0x01 reply), and 0x66 does not prove zero digital DAC gain on every possible channel." else "Can't send: Contour can't tell how this DAC's channels are set up."
    /** The vendor's clear-flash command ([KtReset.COMMAND]); built by [compileClear] only. */
    private const val CLEAR = KtReset.COMMAND
    /** The only filter the vendor tool offers for this chip (native type 0); 3 and 4 are shelves another tool may have stored. */
    internal val READ_TYPES = setOf(0, 3, 4)

    fun contradiction(rateHz: Int, registersHz: List<Int>): Int? =
        registersHz.filter { it > rateHz / 2 }.maxOrNull()

    private fun packet(reg: Int, cmd: Int, value: List<Int> = listOf(0, 0, 0, 0)): ByteArray {
        require(reg in 0..255 && value.size == 4 && value.all { it in 0..255 })
        require(cmd != WRITE || reg != DIGITAL_GAIN_REGISTER) { "Digital gain is read only" }
        return byteArrayOf(reg.toByte(), 0, 0, 0, cmd.toByte(), 0,
            value[0].toByte(), value[1].toByte(), value[2].toByte(), value[3].toByte())
    }
    /**
     * One register write frame (op 0x57) for the unknown-DAC write test (`UnknownTest`): that code has its own allow-list table (two band registers of the test band, nothing else) and checks every frame
     * against it right before it is sent. No flash save, no enable switch.
     */
    fun rawRegisterWrite(register: Int, value: List<Int>): ByteArray = packet(register, WRITE, value)
    fun isSave(payload: ByteArray) = payload.contentEquals(packet(0, SAVE))

    fun readRegister(register: Int): KtFrame = KtFrame(packet(register, READ,
        if (register == EQ_ENABLE_REGISTER) listOf(3, 0, 0, 0) else listOf(0, 0, 0, 0)),
        mutating = false, expectsReply = true)
    /** Required EQ state: the enable register, both registers of every band, the digital DAC gain. */
    fun readQueries(model: KtModelSpec): List<KtFrame> =
        listOf(readRegister(model.registers.enableRegister)) + model.registers.bands.flatMap {
            listOf(readRegister(it.gainFrequency), readRegister(it.qType))
        } + readRegister(model.registers.digitalGainRegister)

    /** Caller binds pending request and response to the SAME connection (deviceKey). */
    fun parseRegister(reply: KtReply, deviceKey: String, register: Int, command: Int = READ): KtRegisterValue {
        require(reply.deviceKey == deviceKey && reply.reportId == REPORT_ID) { "Wrong KT device/report ID" }
        require(command == READ || command == WRITE) { "Only correlated register responses" }
        val p = reply.payload
        require(p.size >= PAYLOAD_BYTES && u(p[0]) == register && u(p[4]) == command) { "Wrong KT register/command/length" }
        require(listOf(1, 2, 3, 5).all { p[it] == 0.toByte() }) { "Malformed KT header" }
        return KtRegisterValue(register, (6..9).map { u(p[it]) })
    }
    /** The switch of register 0x24 for [model]: read by bit 0 (0-3) where [KtModelSpec.eqSwitchBit] (every KT record and added DAC: Contour writes 2 and 3, the Kiwi Ears tool 0 and 1); otherwise 2 off, 3 on. */
    fun eqIsOn(model: KtModelSpec, v: Int): Boolean = if (model.eqSwitchBit) v and 1 != 0 else v == EQ_ON
    /** The value that turns the switch ON given what was read: the value read with bit 0 set (0 -> 1, 2 -> 3), or 3 without [KtModelSpec.eqSwitchBit]. */
    fun eqOn(model: KtModelSpec, read: Int): Int = if (model.eqSwitchBit) read or 1 else EQ_ON
    /** The value that turns it OFF: the value read with bit 0 cleared (1 -> 0, 3 -> 2), or 2 without [KtModelSpec.eqSwitchBit]. */
    fun eqOff(model: KtModelSpec, read: Int): Int = if (model.eqSwitchBit) read and 1.inv() else EQ_OFF
    private fun eqValueOk(model: KtModelSpec, v: Int): Boolean = if (model.eqSwitchBit) v in 0..3 else v in setOf(EQ_OFF, EQ_ON)

    fun parseEqControl(value: KtRegisterValue, map: KtRegisterMap = KtRegisterMap.standard, anyBits: Boolean = false): Int {
        require(value.register == map.enableRegister && (if (anyBits) value.value[0] in 0..3 else value.value[0] in setOf(EQ_OFF, EQ_ON))) { "Unqualified KT EQ enable value" }
        return value.value[0]
    }
    fun parseDigitalGain(value: KtRegisterValue, singleDac: Boolean = false): KtDigitalGain {
        require(value.register == DIGITAL_GAIN_REGISTER)
        fun db(at: Int) = value.value[at].toByte().toInt() * 0.5
        return KtDigitalGain(db(0), if (singleDac) null else db(1))
    }
    fun checkWriteAck(reply: KtReply, deviceKey: String, register: Int, map: KtRegisterMap) {
        val value = parseRegister(reply, deviceKey, register, WRITE).value
        require(value == listOf(map.writeAck, 0, 0, 0)) {
            "KT write not acknowledged at 0x${register.toString(16)}: expected 0x${map.writeAck.toString(16)}, received ${value.joinToString { it.toString(16) }}; send stopped"
        }
    }
    fun decodeBand(index: Int, map: KtRegisterMap, gf: KtRegisterValue, qt: KtRegisterValue, type8: Boolean = false): KtRawBand {
        require(index in map.bands.indices)
        require(gf.register == map.bands[index].gainFrequency && qt.register == map.bands[index].qType)
        val gain = le(gf.value, 0).let { if (it > 32767) it - 65536 else it }
        return KtRawBand(index, gain, le(gf.value, 2), le(qt.value, 0), if (type8) type8Code(qt.value[2]) else qt.value[2], qt.value[3])
    }
    /**
     * The type of a type byte that may be "8 + type" ([model.type8ReadEnabled], the WalkPlay page's `8 + (7 and type)`): a byte of 8..15 whose low three bits are a type this codec knows (0, 3, 4) is that type; every other byte
     * is returned as it is, so an unknown code stays the unknown code it was.
     */
    fun type8Code(byte: Int): Int = if (byte in 8..15 && (byte and 7) in READ_TYPES) byte and 7 else byte
    /** Low-level roundtrip preserves all four register bytes, including reserved capture values. */
    fun encodeRawBand(map: KtRegisterMap, band: KtRawBand): List<KtRegisterValue> {
        val pair = map.bands[band.index]
        return listOf(KtRegisterValue(pair.gainFrequency, word(band.gainTenths) + word(band.storedFrequencyHz)),
            KtRegisterValue(pair.qType, word(band.qMilli) + listOf(band.nativeType, band.qReservedByte)))
    }
    /**
     * [type8]: the switch [model.type8ReadEnabled] (the tests give it); it applies to added models and the KT0231H beta variant. The bands carry the type, [KtSnapshot.registers] the bytes as the DAC gave them.
     */
    fun <M : KtModelSpec> snapshot(model: M, deviceKey: String, replies: List<KtReply>, type8: Boolean = model.type8ReadEnabled): KtSnapshot<M> {
        val expected = readQueries(model).map { u(it.payload[0]) }.toSet()
        val flagsReplies = replies.filter { it.payload.firstOrNull()?.let(::u) == CHANNEL_FLAGS_REGISTER }
        val requiredReplies = replies.filterNot { it in flagsReplies }
        require(requiredReplies.size == expected.size) { "KT snapshot needs every register exactly once" }
        val values = requiredReplies.map {
            require(it.payload.isNotEmpty())
            val reg = u(it.payload[0]); require(reg in expected)
            parseRegister(it, deviceKey, reg)
        }
        require(values.map { it.register }.toSet() == expected) { "Missing/duplicate KT register" }
        // Flags are optional metadata, absent from the shipped-device captures. Invalid flags
        // cannot invalidate the required EQ/gain registers or establish a channel layout.
        val flags = flagsReplies.singleOrNull()?.let { runCatching { parseRegister(it, deviceKey, CHANNEL_FLAGS_REGISTER) }.getOrNull() }
        val byReg = values.associateBy { it.register }
        val maskType8 = type8 && (model.added || model.isKt0231h)
        val bands = model.registers.bands.mapIndexed { i, pair ->
            decodeBand(i, model.registers, byReg.getValue(pair.gainFrequency), byReg.getValue(pair.qType), maskType8)
        }
        return KtSnapshot(model, deviceKey, bands, (values + listOfNotNull(flags)).sortedBy { it.register },
            parseEqControl(byReg.getValue(model.registers.enableRegister), model.registers, model.eqSwitchBit),
            flags?.let { parseDigitalGain(byReg.getValue(DIGITAL_GAIN_REGISTER), it.value[1] and 2 != 0) })
    }

    /** Full preflight before ANY frame is returned. [eqEnabled] false writes the EQ switch off (register 0x24 = 2), true on (3); null leaves the switch as
     * [before] found it, so no frame touches register 0x24 (the app's send: the switch on the DAC page is the only way to change it). The bands
     * are written either way. A preamp is not supported: only 0 dB is accepted, never silently dropped. */
    fun <M : KtModelSpec> compile(profile: Profile, before: KtSnapshot<M>, eqEnabled: Boolean? = true): KtPlan<M> {
        val model = before.model
        require(before.writeBlocker == null) { requireNotNull(before.writeBlocker) }
        require(model.qualified) { "Unqualified KT model" }
        val eqControl = when (eqEnabled) { true -> eqOn(model, before.eqControl); false -> eqOff(model, before.eqControl); null -> before.eqControl }
        require(eqValueOk(model, before.eqControl)) { "Only validated KT EQ enable values (${if (model.eqSwitchBit) "0-3, bit 0 the switch" else "2 off, 3 custom"})" }
        require(profile.bands.size <= model.bandCount) { "KT supports ${model.bandCount} bands; no truncation" }
        profile.bands.forEachIndexed { i, b -> validateBand(model, b, i + 1) }
        val requestedPregain = profile.effectivePreampDb(model.shelfForm)
        require(requestedPregain.isFinite() && requestedPregain == 0.0) { "${model.productName} has no preamp: only 0 dB is accepted (its Global Gain is the analog DAC gain, not written)" }
        require(before.hasZeroDigitalGain || model.digitalGainAsFound) { "Nonzero device digital DAC gain is read-only; cannot realize requested 0 dB" }
        val bands = List(model.bandCount) { i ->
            val b = profile.bands.getOrNull(i)
            if (b == null || !b.enabled) KtRawBand(i, 0, 100, 1000, 0)
            else KtRawBand(i, tenthsDown(b.gainDb), quantize(model.registerFrequency(b.freqHz)), quantize(b.q * registerQScale(model, b.type) * 1000), typeCode(model, b.type))
        }
        val encoded = bands.flatMap { encodeRawBand(model.registers, it) }
        val enableValue = enableTail(model, before)
        val writes = mutableListOf<KtFrame>()
        if (before.eqControl != eqControl) writes += KtFrame(packet(model.registers.enableRegister, WRITE, listOf(eqControl) + enableValue),
            mutating = true, expectsReply = true)
        writes += encoded.map { KtFrame(packet(it.register, WRITE, it.value), mutating = true, expectsReply = true) }
        if (model.saveOnSend) writes += KtFrame(packet(0, SAVE), mutating = true, delayAfterMs = 1000)
        val expected = before.registers.map { reg ->
            encoded.singleOrNull { it.register == reg.register }
                ?: if (reg.register == model.registers.enableRegister) KtRegisterValue(reg.register, listOf(eqControl) + reg.value.drop(1)) else reg
        }.sortedBy { it.register }
        return KtPlan(model, before.deviceKey, writes.toList(), expected, bands, eqControl)
    }

    /** Only the EQ switch (register 0x24) and SAVE: the bands on the DAC stay as they are. Refused when the switch already is where [eqEnabled]
     * puts it (nothing to write), with the same blockers as [compile]. */
    fun <M : KtModelSpec> compileSwitch(before: KtSnapshot<M>, eqEnabled: Boolean): KtPlan<M> {
        val model = before.model
        require(before.writeBlocker == null) { requireNotNull(before.writeBlocker) }
        require(model.qualified) { "Unqualified KT model" }
        require(eqValueOk(model, before.eqControl)) { "Only validated KT EQ enable values (${if (model.eqSwitchBit) "0-3, bit 0 the switch" else "2 off, 3 custom"})" }
        val eqControl = if (eqEnabled) eqOn(model, before.eqControl) else eqOff(model, before.eqControl)
        require(before.eqControl != eqControl) { "The EQ on ${model.productName} is already ${if (eqEnabled) "ON" else "OFF"}" }
        val enableValue = enableTail(model, before)
        val writes = buildList {
            add(KtFrame(packet(model.registers.enableRegister, WRITE, listOf(eqControl) + enableValue), mutating = true, expectsReply = true))
            if (model.saveOnSend) add(KtFrame(packet(0, SAVE), mutating = true, delayAfterMs = 1000))
        }
        val expected = before.registers.map { reg ->
            if (reg.register == model.registers.enableRegister) KtRegisterValue(reg.register, listOf(eqControl) + reg.value.drop(1)) else reg
        }.sortedBy { it.register }
        return KtPlan(model, before.deviceKey, writes, expected, before.bands, eqControl)
    }

    /** Bytes 1-3 a switch write sends: what the read held (echoed, Allegro Mini), or zeros where they are device status ([KtModelSpec.eqEnableStatusBytes], JM12). */
    private fun enableTail(model: KtModelSpec, before: KtSnapshot<*>): List<Int> =
        if (model.eqEnableStatusBytes) listOf(0, 0, 0) else before.registers.single { it.register == model.registers.enableRegister }.value.drop(1)

    /** Does [read] hold what [e] expects? Register 0x24 of a model whose bytes 1-3 are status is compared on byte 0 (the switch) only. */
    fun sameRegister(model: KtModelSpec, e: KtRegisterValue, read: KtRegisterValue): Boolean =
        comparableValue(model, e) == comparableValue(model, read)

    internal fun comparableValue(model: KtModelSpec, reg: KtRegisterValue): List<Int> = when {
        reg.register != model.registers.enableRegister -> reg.value
        model.eqSwitchLooseVerify -> listOf(reg.value[0] and 1)
        model.eqEnableStatusBytes -> reg.value.take(1)
        else -> reg.value
    }

    /** The vendor tool's Global Gain steps (register 0x3B, `DacAnaGain_ALL`): 1-15 = -18..+3 dB in 1.5 dB, 13 = 0 dB (the default). Step 0 has no dB in the tool: never written. */
    const val GLOBAL_GAIN_STEP_MIN = 1
    const val GLOBAL_GAIN_STEP_MAX = 15
    const val GLOBAL_GAIN_STEP_DEFAULT = 13
    /** The dB of Global Gain [step] (-18.0 at step 1); refuses step 0 and anything outside 1-15. */
    fun globalGainDb(step: Int): Double {
        requireGlobalGainStep(step)
        return -18.0 + (step - GLOBAL_GAIN_STEP_MIN) * 1.5
    }
    fun requireGlobalGainStep(step: Int) {
        require(step in GLOBAL_GAIN_STEP_MIN..GLOBAL_GAIN_STEP_MAX) {
            if (step == 0) "Global Gain step 0 is unknown in the vendor tool: never written" else "Global Gain step $step is outside $GLOBAL_GAIN_STEP_MIN..$GLOBAL_GAIN_STEP_MAX"
        }
    }
    /** The step a 0x3B read holds, or null when its bytes are not `[step, 0, 0, 0]` with the step in 1-15 (the layout is not proven on hardware; anything else is not written over). */
    fun globalGainStep(value: KtRegisterValue): Int? {
        if (value.register != GLOBAL_GAIN_REGISTER) return null
        return value.value[0].takeIf { it in GLOBAL_GAIN_STEP_MIN..GLOBAL_GAIN_STEP_MAX && value.value.drop(1).all { b -> b == 0 } }
    }

    /**
     * Only the Global Gain (register 0x3B) to [step], and (with [save]) SAVE: the bands and the EQ switch stay. The vendor tool writes the step as a
     * little-endian 32-bit number: `3b 00 00 00 57 00 s 00 00 00` (the step index being that number is an inference to prove on the bench). Refused before any
     * frame exists: step 0 or outside 1-15, a 0x3B [current] read that is not a plain step (the layout would then be wrong), the same step already set,
     * and the blockers of [compile]. [current] is what the DAC reads now, so the restore is the write of its step. Without [save] the write stays in RAM and
     * the session reads 0x3B back at once; with it the DAC leaves the bus and the read after it is back decides ([KtPlan.expectedGlobalGain]).
     */
    fun <M : KtModelSpec> compileGlobalGain(before: KtSnapshot<M>, current: KtRegisterValue, step: Int, save: Boolean = true): KtPlan<M> {
        val model = before.model
        require(model.globalGainUserSteps != null) { "${model.productName} offers no Global Gain: register 0x3B is never written for it" }
        requireGlobalGainStep(step)
        require(before.writeBlocker == null) { requireNotNull(before.writeBlocker) }
        require(model.qualified) { "Unqualified KT model" }
        val now = requireNotNull(globalGainStep(current)) {
            "Global Gain (0x3B) reads ${hexBytes(current.value)}, not a step 1-15: the layout is not the one Contour knows, nothing written"
        }
        require(now != step) { "Global Gain on ${model.productName} is already step $step" }
        val value = listOf(step, 0, 0, 0)
        val writes = mutableListOf(KtFrame(packet(GLOBAL_GAIN_REGISTER, WRITE, value), mutating = true, expectsReply = true))
        if (save) writes += KtFrame(packet(0, SAVE), mutating = true, delayAfterMs = 1000)
        return KtPlan(model, before.deviceKey, writes, before.registers.sortedBy { it.register }, before.bands, before.eqControl, KtRegisterValue(GLOBAL_GAIN_REGISTER, value))
    }

    /**
     * The CLEAR frame (`00 00 00 00 43 00 00 00 00 00`, the vendor's flash clear) from [ticket], which it spends: the only place in this family that builds it. The DAC is expected to echo
     * it (see [clearAck]); there is no SAVE after it.
     */
    fun compileClear(ticket: KtResetTicket): KtFrame {
        ticket.spend()
        return KtFrame(packet(0, CLEAR), mutating = true, expectsReply = true)
    }

    /** True when [payload] is the DAC's answer to CLEAR: register 0 and command 0x43 with a zero header (the match devicePEQ's `sendCommandWithResponse` makes). */
    fun isClearReply(payload: ByteArray): Boolean =
        payload.size >= PAYLOAD_BYTES && u(payload[0]) == 0 && u(payload[4]) == CLEAR && listOf(1, 2, 3, 5).all { payload[it] == 0.toByte() }

    /** The ack value of a CLEAR reply: byte 6, which the vendor tool waits to see as 3 (`writeAck`); anything else is reported, not trusted. */
    fun clearAck(payload: ByteArray, map: KtRegisterMap = KtRegisterMap.standard): Boolean {
        require(isClearReply(payload)) { "Not a CLEAR reply" }
        return u(payload[6]) == map.writeAck
    }

    /**
     * The writes that put the backup's EQ back after a CLEAR: for every register of [KtReset.restorable] (the EQ switch and the ten band registers) that [after] holds
     * differently from [backup], the backup's own four bytes (acknowledged, in register order), then SAVE. Null = nothing differs, nothing to write. No profile is rebuilt: the
     * bytes are what the DAC itself returned, so a band another tool stored (a shelf, a Q reserved byte) is restored byte for byte, and the blockers of [compile] (which guard
     * a NEW EQ) do not apply. The DAC leaves the bus after SAVE ([KtPlan.reconnectAfterSave]); the read after it must show [KtPlan.expectedRegisters] (every restorable register of the backup).
     */
    fun <M : KtModelSpec> compileRestore(backup: KtSnapshot<M>, after: KtSnapshot<M>): KtPlan<M>? {
        val model = backup.model
        require(model.qualified && after.model == model) { "Unqualified KT model" }
        val restorable = KtReset.restorable(model)
        val have = after.registers.associateBy { it.register }
        val want = backup.registers.filter { it.register in restorable }.sortedBy { it.register }
        require(want.size == restorable.size) { "The backup lacks a register the restore writes" }
        val differing = want.filter { have[it.register]?.value != it.value }
        if (differing.isEmpty()) return null
        val writes = differing.map { KtFrame(packet(it.register, WRITE, it.value), mutating = true, expectsReply = true) } +
            KtFrame(packet(0, SAVE), mutating = true, delayAfterMs = 1000)
        return KtPlan(model, after.deviceKey, writes, want, backup.bands, backup.eqControl)
    }

    /** [mismatches] and the Global Gain: when [plan] wrote it, the 0x3B value read after must be the one written ([globalGain] null = it was not read). */
    fun mismatches(plan: KtPlan<*>, back: KtSnapshot<*>, globalGain: KtRegisterValue?): List<String> {
        val out = ArrayList(mismatches(plan, back))
        plan.expectedGlobalGain?.let { e ->
            if (globalGain == null) out += "register 0x${e.register.hexByte()}: not read back"
            else if (globalGain.value != e.value) out += "register 0x${e.register.hexByte()}: wrote ${hexBytes(e.value)}, read ${hexBytes(globalGain.value)}"
        }
        return out
    }

    /** What the read after the DAC is back must show ([KtPlan.expectedRegisters], [KtPlan.expectedEqControl]) against [back]: one line per register that differs; empty = verified. */
    fun mismatches(plan: KtPlan<*>, back: KtSnapshot<*>): List<String> {
        val out = ArrayList<String>()
        val have = back.registers.associateBy { it.register }
        plan.expectedRegisters.forEach { e ->
            val r = have[e.register]
            if (r == null) out += "register 0x${e.register.hexByte()}: not read back"
            else if (!sameRegister(plan.model, e, r)) out += "register 0x${e.register.hexByte()}: wrote ${hexBytes(e.value)}, read ${hexBytes(r.value)}"
        }
        if (if (plan.model.eqSwitchLooseVerify) (back.eqControl xor plan.expectedEqControl) and 1 != 0 else back.eqControl != plan.expectedEqControl) out += "EQ switch: wrote ${plan.expectedEqControl}, read ${back.eqControl}"
        return out
    }
    private fun hexBytes(v: List<Int>) = v.joinToString(" ") { it.hexByte() }

    /** Why [profile] cannot be written to [model] (empty = it can): the same rules as [compile]'s preflight, without a snapshot and
     * without throwing. A missing preamp counts as 0 dB (the DAC has none). */
    fun issues(model: KtModelSpec, profile: Profile): List<String> {
        val out = ArrayList<String>()
        if (profile.bands.size > model.bandCount) out += "KT supports ${model.bandCount} bands; no truncation"
        profile.bands.forEachIndexed { i, b -> runCatching { validateBand(model, b, i + 1) }.exceptionOrNull()?.let { out += it.message ?: "Band ${i + 1} refused" } }
        val pre = profile.preampDb ?: 0.0
        if (!(pre.isFinite() && pre == 0.0)) out += "${model.productName} has no preamp: only 0 dB is accepted (its Global Gain is the analog DAC gain, not written)"
        return out
    }
    private fun validateBand(model: KtModelSpec, b: Band, n: Int) {
        if (!b.enabled) return // compile writes the neutral filler at this position
        require(b.type in model.nativeTypes) { "Band $n: ${model.productName} takes ${typeList(model)} only" }
        require(b.freqHz.isFinite() && b.freqHz in model.minFrequencyHz..model.maxFrequencyHz) { "Band $n: freq ${b.freqHz} Hz outside ${model.minFrequencyHz}-${model.maxFrequencyHz} Hz" }
        // a shelf may have narrower limits than a peak (record peq.shelfGainDb, peq.shelfQ: what the unit was measured to play)
        val gains = model.gainRange(b.type)
        require(b.gainDb.isFinite() && b.gainDb in gains) { "Band $n: gain ${b.gainDb} dB outside ${gains.start}..${gains.endInclusive} dB" + limitNote(model, b.type) }
        // the register Q of a shelf is the intended Q x the model's shelf scale (1.0 on the JM12), so the intended range is the register range divided by it
        val scale = registerQScale(model, b.type)
        val qs = model.qRange(b.type)
        require(b.q.isFinite() && b.q * scale in model.minQ..model.maxQ && b.q in qs.start..qs.endInclusive) { "Band $n: Q ${b.q} outside ${qs.start}-${qs.endInclusive}" + limitNote(model, b.type) }
    }
    /** Said after a refusal that comes from a shelf's own limits rather than the device's. */
    private fun limitNote(model: KtModelSpec, type: FilterType) =
        if (type != FilterType.PEAK && model.hasShelfLimits) " (a shelf on the ${model.name} is limited to what was measured)" else ""
    /** "PEAK bands" for a model that offers PEAK only (the Allegro Mini), otherwise the offered types by name ("PEAK, LOW_SHELF and HIGH_SHELF bands"). */
    private fun typeList(model: KtModelSpec): String {
        val names = listOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF).filter { it in model.nativeTypes }.map { it.name }
        return (if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString(", ") + " and " + names.last()) + " bands"
    }
    /** The register Q of a band is its intended Q times this: the model's shelf scale for a shelf, 1 for a peak. */
    private fun registerQScale(model: KtModelSpec, type: FilterType): Double = if (type == FilterType.PEAK) 1.0 else model.shelfQScale
    /** Band gain in tenths of a dB, rounded DOWN (a cut never gets shallower, a boost never grows); on-grid values unchanged. */
    private fun tenthsDown(gainDb: Double): Int {
        require(gainDb.isFinite() && gainDb * 10 in -32768.0..65535.0)
        return floor(gainDb * 10 + 1e-6).toInt()
    }
    private fun quantize(v: Double): Int {
        require(v.isFinite() && v in -32768.0..65535.0)
        return floor(v + 0.5).toInt() // source Math.round, including negative half-ties
    }
    fun type(code: Int): FilterType = when (code) {
        0 -> FilterType.PEAK; 3 -> FilterType.LOW_SHELF; 4 -> FilterType.HIGH_SHELF
        else -> throw IllegalArgumentException("Unknown KT native type $code")
    }
    /** The native type code of [type] on [model]: PEAK 0, LOW_SHELF 3, HIGH_SHELF 4, and only what the model offers. */
    fun typeCode(model: KtModelSpec, type: FilterType): Int = when {
        type !in model.nativeTypes -> throw IllegalArgumentException("Unsupported KT type $type")
        type == FilterType.PEAK -> 0
        type == FilterType.LOW_SHELF -> 3
        type == FilterType.HIGH_SHELF -> 4
        else -> throw IllegalArgumentException("Unsupported KT type $type")
    }
    private fun u(b: Byte) = b.toInt() and 255
    private fun le(v: List<Int>, at: Int) = v[at] or (v[at + 1] shl 8)
    private fun word(v: Int) = listOf(v and 255, (v ushr 8) and 255)
}
