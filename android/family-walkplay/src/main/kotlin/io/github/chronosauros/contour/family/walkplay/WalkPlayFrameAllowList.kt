package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.FrameClass.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import io.github.chronosauros.contour.family.walkplay.WalkPlaySettingsCodec as WalkPlaySettings
import io.github.chronosauros.contour.family.walkplay.WalkPlayVariant as DeviceProtocol

/**
 * The WalkPlay frames that are never sent, whatever a caller asks (walkplay-plan.md, "Lista zakazow"). [WalkPlaySuspendSession] checks every request and every
 * send against this single list before the port sees it, so a frame that is on it cannot leave through the session whoever built it.
 *
 * Refused in every context:
 *  - the unresolved reset and probe candidates of other WalkPlay classes: `05 01 02 00 FF`, `05 01 01 00 FF` (MT2000), `02 00 00 01 FF` (CB1100AU), `80 00 00 00 FF`;
 *  - the CB1300D frames (`01 60`, `80 DA 00`, `01 22`, `01 D3`, `01 24`, `80 22`, `80 D3`, `80 24`, `80 26`, `80 25`) and the firmware update (`01 FF`);
 *  - the noise-reduction write `01 1B` (disabled for class CB; never on the TRN).
 *
 * Refused outside a ticketed factory reset ([Context.RESET], see [WalkPlayResetCodec]):
 *  - `01 05 01` .. `01 05 04` (meaning unknown; the vendor sends them only inside its reset). `01 05 xx` with any other `xx` is refused too;
 *  - `01 05 00` and `01 17 00` on the TRN (its write never sends them). On the Micro and the Echo-A they are steps of [WalkPlay.COMMIT_SEQUENCE]
 *    (devicePEQ's commit, hardware-proven on the Micro): they stay allowed there, as part of that commit, and nowhere else is one built;
 *  - a POSITIVE preamp (`01 03 02 00 g`, g above 0) unless the profile's [WalkPlayModelSpec.registerMax] is above 0 (model-specific limits, including independent Micro and Echo-A gates; the Max's register goes to +5 to give back its own cut, [OwnCutHeadroom]).
 *
 * Refused in every context on the Protocol Max and the Space II: `01 05 xx` and `01 17 00`. A send with them once left a Max at factory settings (dac-lab run 2026-12-24-crinear-protocol-max) and once reset the preamp of a Space II
 * (run 2026-12-15-space-2-005659-mac-desk-scaled-16481).
 *
 * Settings writes follow the tabs WalkPlay shows for the scheme: `01 11`, `01 16` and `01 1D` on the TRN and the Protocol Max (SchemeNo16, the DAC Filter tab, see
 * [WalkPlaySettings]), `01 19` (gain mode) on the TRN and the Tanchjim Space II only (the Max has a physical Eco / Boost switch that wins after every replug; the Space II kept LOW over a replug); `01 02` (mic) on TRN, Max, SPACE II and EMBER-01 (the Max
 * exposes no audio input, its row is vendor parity); `01 32` (DRE) and `01 85` (the DAC's own volume) on the Tanchjim Space II only; nothing else. `01 01 00` (the flash save after a mic write) goes to the Max only in [Context.MIC_SAVE]: there `01 01 x` is also the EQ enable / flash frame.
 * The Truthear KEYX has an allow-list of writes of its own ([keyxWriteRefusal]).
 * An added WalkPlay DAC (TEST) gets an allow-list of writes in every context ([addedWriteRefusal]): its band frames, the preamp up to 0 dB and its two commit frames.
 * `01 04` (the flash save after a Space II volume write) goes to the Space II only in [Context.VOLUME_SAVE]; the Micro, the Max and the Echo-A never get it. The TRN's own write sequence ends with a `01 04 00` of its
 * own (offset and preamp flash, [WalkPlay.trnWriteSequence], proven on its unit): that one stays allowed on the TRN, which has no volume row.
 */
object WalkPlayFrameAllowList {
    /** [MIC_SAVE]: the flash save `01 01 00` right after a mic write ([WalkPlaySuspendSession.writeSetting]); the one place a Max may be sent it. */
    enum class Context { NORMAL, RESET, MIC_SAVE, VOLUME_SAVE }

    // [VOLUME_SAVE]: the flash save `01 04` right after a Space II volume write ([WalkPlaySuspendSession.writeSetting]); the one place anything is sent it.

    private val CANDIDATES: List<List<Int>> = listOf(
        listOf(0x05, 0x01, 0x02, 0x00, 0xFF), listOf(0x05, 0x01, 0x01, 0x00, 0xFF), listOf(0x02, 0x00, 0x00, 0x01, 0xFF), listOf(0x80, 0x00, 0x00, 0x00, 0xFF),
    )
    private val CB1300D_WRITES = setOf(0x60, 0x22, 0xD3, 0x24)
    private val CB1300D_READS = setOf(0xDA, 0x22, 0xD3, 0x24, 0x26, 0x25)

    private fun hexByte(i: Int) = i.toString(16).padStart(2, '0')
    private fun u(p: ByteArray, i: Int) = if (i < p.size) p[i].toInt() and 255 else 0
    private fun zerosFrom(p: ByteArray, from: Int) = (from until p.size).all { p[it].toInt() == 0 }

    /**
     * The EPZ TP65 (tester entry, issue #6) gets an allow-list instead, in every context: the reads its owner saw answered on the unit (version `80 0C 00`, the slot byte `80 09 00`,
     * band `80 09 00 00 i 00`, the preamp `80 03 01`) and the two writes validated on it, a band frame `01 09 18 00 i 00 00` (i 0..9) and the RAM apply `01 0A 04 00 00 FF FF`.
     * Anything else (the preamp write, `01 05`, `01 17`, the flash `01 01 x`, `01 04`, every setting, reset and probe frame) never leaves for it.
     */
    private fun tp65Refusal(p: ByteArray, profile: WalkPlayModelSpec): String? {
        val op = u(p, 0)
        val cmd = u(p, 1)
        if (op == WalkPlay.WRITE && profile.readOnly) return "${profile.name} is read only"
        val bands = profile.bands
        val ok = when (op) {
            WalkPlay.READ -> when (cmd) {
                WalkPlay.CMD_VERSION -> zerosFrom(p, 2)
                // band i: 80 09 00 00 i 00; the slot byte request 80 09 00 is band 0's, byte for byte (zero padded)
                WalkPlay.CMD_PEQ -> u(p, 2) == 0 && u(p, 3) == 0 && u(p, 4) in 0 until bands && zerosFrom(p, 5)
                WalkPlay.CMD_GLOBAL_GAIN -> u(p, 2) == 0x01 && zerosFrom(p, 3)
                else -> false
            }
            WalkPlay.WRITE -> when (cmd) {
                WalkPlay.CMD_PEQ -> u(p, 2) == WalkPlay.BAND_LEN && u(p, 3) == 0 && u(p, 4) in 0 until bands && u(p, 5) == 0 && u(p, 6) == 0
                0x0A -> p.contentEquals(WalkPlay.TP65_APPLY.copyOfRange(1, WalkPlay.REPORT_SIZE))
                else -> false
            }
            else -> false
        }
        return if (ok) null else "${hex(p.take(7).map { it.toInt() and 255 })} is not a frame validated on the ${profile.name} (only its band reads and writes, the version, the slot byte, the preamp read 80 03 01 and the RAM apply 01 0A leave for it): never sent"
    }

    /**
     * An added WalkPlay DAC (no unit of Contour's, [WalkPlayModelSpec.added]): the only writes that leave for it are the frames of [WalkPlay.addedWriteSequence] - a band frame `01 09 18 00 i 00 00` (i below its band count), the preamp
     * `01 03 02 00 g` with g up to 0 and the commit `01 0A 04 00 00 FF FF`, `01 01 01` - in every context. `01 05`, `01 17`, `01 01 00`, `01 04`, every setting, reset and probe write is refused.
     */
    private fun addedWriteRefusal(p: ByteArray, profile: WalkPlayModelSpec): String? {
        val ok = when (u(p, 1)) {
            WalkPlay.CMD_PEQ -> u(p, 2) == WalkPlay.BAND_LEN && u(p, 3) == 0 && u(p, 4) in 0 until profile.bands && u(p, 5) == 0 && u(p, 6) == 0
            WalkPlay.CMD_GLOBAL_GAIN -> u(p, 2) == 2 && u(p, 3) == 0 && p[4] <= 0 && zerosFrom(p, 5)
            else -> WalkPlay.ADDED_COMMIT.any { p.contentEquals(it.copyOfRange(1, WalkPlay.REPORT_SIZE)) }
        }
        return if (ok) null else "${hex(p.take(7).map { it.toInt() and 255 })} is not a frame of the ${profile.name} write (its bands, the preamp up to 0 dB, 01 0A and 01 01 01): never sent"
    }

    /**
     * The only class requests that ever leave on the control pipe ([NativePort.classRequest]): GET and SET CUR of the volume of the EMBER-01's Feature Unit 0x0A on channels 1 and 2, two bytes, and a SET holds -80 to 0 dB in
     * steps of 0.5 dB, what the unit says it takes (RANGE, dac-lab run 2026-12-05-aful-ember-01-30-mac-controls). Every other request, unit, control, channel, value and DAC is refused. Null = it may leave.
     */
    fun classRefusal(profile: WalkPlayModelSpec, toDevice: Boolean, request: Int, value: Int, entity: Int, data: ByteArray): String? {
        val raw = if (data.size == 2) (data[0].toInt() and 255) or (data[1].toInt() shl 8) else null
        val ok = (!toDevice || !profile.readOnly) && profile.protocol == DeviceProtocol.EMBER_01 && request == 0x01 && value in 0x0201..0x0202 && entity == WalkPlaySettings.EMBER_VOLUME_UNIT && raw != null &&
            (!toDevice || (raw in -80 * 256..0 && raw % 128 == 0))
        return if (ok) null else "class request ${if (toDevice) "21" else "a1"} ${hexByte(request)} ${value.toString(16).padStart(4, '0')} ${hexByte(entity)} on the ${profile.name} is not its volume: never sent"
    }

    /**
     * The AFUL EMBER-01 (SchemeNo18): the writes of an added DAC ([addedWriteRefusal]: bands, the preamp up to 0 dB, `01 0A` and `01 01 01`) and its settings rows - the filter `01 11 01 t` (t 1-6), the balance
     * `01 16 04 c 00 a 00`, the mic gain `01 02 02 lsb msb` and the flash save `01 01 00` right after a mic write ([Context.MIC_SAVE]). `01 05`, `01 17`, `01 04`, the gain mode `01 19` and everything else never leave for it.
     */
    private fun emberWriteRefusal(p: ByteArray, profile: WalkPlayModelSpec, context: Context): String? {
        val ok = when (u(p, 1)) {
            WalkPlaySettings.CMD_DAC_FILTER -> u(p, 2) == 1 && u(p, 3) in 1..6 && zerosFrom(p, 4)
            WalkPlaySettings.CMD_BALANCE -> u(p, 2) == 4 && u(p, 3) in 0..1 && u(p, 4) == 0 && zerosFrom(p, 6)
            WalkPlaySettings.CMD_MIC -> u(p, 2) == 2 && zerosFrom(p, 5)
            WalkPlaySettings.CMD_SAVE -> if (u(p, 2) == 0) context == Context.MIC_SAVE && zerosFrom(p, 2) else return addedWriteRefusal(p, profile)
            else -> return addedWriteRefusal(p, profile)
        }
        return if (ok) null else "${hex(p.take(7).map { it.toInt() and 255 })} is not a frame of the ${profile.name} settings: never sent"
    }

    /**
     * The Truthear KEYX: the writes of an added DAC ([addedWriteRefusal]: bands, the preamp up to 0 dB, `01 0A` and `01 01 01`) and its settings rows - the filter `01 11 01 t` (t 1-5), the work mode `01 1D 01 t`
     * (0, 1), the gain mode `01 19 01 m` (0-2), the balance `01 16 04 c 00 a 00` (18 steps), the mic gain `01 02 02 lsb msb` and the flash save `01 01 00` right after a mic write ([Context.MIC_SAVE]).
     * `01 05`, `01 17`, `01 04`, DRE, the volume, the LED and everything else never leave for it.
     */
    private fun keyxWriteRefusal(p: ByteArray, profile: WalkPlayModelSpec, context: Context): String? {
        val one = u(p, 2) == 1 && zerosFrom(p, 4)
        val ok = when (u(p, 1)) {
            WalkPlaySettings.CMD_DAC_FILTER -> one && u(p, 3) in 1..5
            WalkPlaySettings.CMD_WORK_MODE -> one && u(p, 3) in 0..1
            WalkPlaySettings.CMD_GAIN_MODE -> one && u(p, 3) in 0..2
            WalkPlaySettings.CMD_BALANCE -> u(p, 2) == 4 && u(p, 3) in 0..1 && u(p, 4) == 0 && (u(p, 5) == 0 || u(p, 5) >= 256 - WalkPlaySettings.KEYX_BALANCE_STEPS) && zerosFrom(p, 6)
            WalkPlaySettings.CMD_MIC -> u(p, 2) == 2 && zerosFrom(p, 5)
            WalkPlaySettings.CMD_SAVE -> if (u(p, 2) == 0) context == Context.MIC_SAVE && zerosFrom(p, 2) else return addedWriteRefusal(p, profile)
            else -> return addedWriteRefusal(p, profile)
        }
        return if (ok) null else "${hex(p.take(7).map { it.toInt() and 255 })} is not a frame of the ${profile.name} settings: never sent"
    }

    /** Why [payload] (the bytes after the report id, `d[0]` first) must not leave in [context] for [profile], or null. */
    fun refusal(payload: ByteArray, profile: WalkPlayModelSpec, context: Context): String? {
        if (payload.size != 63) return "Invalid WalkPlay report length"
        if (profile.readOnly && u(payload, 0) == WalkPlay.WRITE) return "${profile.name} is read only"
        if (profile.protocol == DeviceProtocol.EPZ_TP65) return tp65Refusal(payload, profile)
        val op = u(payload, 0)
        val cmd = u(payload, 1)
        if (profile.protocol == DeviceProtocol.OCTAVE && op == WalkPlay.WRITE)
            return if (Octave.allows(payload)) null else "Unverified Octave write"
        if (profile.id == TP35_PRO && op == WalkPlay.WRITE) {
            fun word(i: Int) = u(payload, i) or (payload[i + 1].toInt() shl 8)
            val ok = when (cmd) {
                WalkPlay.CMD_PEQ -> u(payload, 2) == WalkPlay.BAND_LEN && u(payload, 3) == 0 &&
                    u(payload, 4) < profile.bands && word(5) == 0 && zerosFrom(payload, 34) &&
                    (word(27) in 20..20000 || u(payload, 4) == 0 && word(27) == 23500 &&
                        u(payload, 33) == WalkPlay.TYPE_LSQ && word(29) == 182 && word(31) <= 0) &&
                    word(29) in 26..2560 && when (u(payload, 33)) {
                        1, 3 -> word(31) in -3840..1536
                        2 -> word(31) in -3072..3072
                        4, 5 -> word(31) == 0
                        else -> false
                    }
                WalkPlay.CMD_GLOBAL_GAIN -> u(payload, 2) == 2 && u(payload, 3) == 0 &&
                    (payload[4].toInt() in -31..-1 || payload[4].toInt() == profile.muteRegister) && zerosFrom(payload, 5)
                0x0A -> payload.contentEquals(WalkPlay.TP65_APPLY.copyOfRange(1, WalkPlay.REPORT_SIZE))
                0x01 -> zerosFrom(payload, 2)
                0x11 -> u(payload, 2) == 1 && u(payload, 3) in 1..5 && zerosFrom(payload, 4)
                0x19, 0x1D -> u(payload, 2) == 1 && u(payload, 3) <= 1 && zerosFrom(payload, 4)
                0x16 -> u(payload, 2) == 4 && u(payload, 3) <= 1 && u(payload, 4) == 0 &&
                    payload[5].toInt() in -15..0 && zerosFrom(payload, 6)
                2 -> u(payload, 2) == 2 && word(3) in -3840..3840 && word(3) % 384 == 0 && zerosFrom(payload, 5)
                else -> false
            }
            return if (ok) null else "Outside the TP35 Pro Custom EQ sequence"
        }
        if (profile.added && op == WalkPlay.WRITE) return addedWriteRefusal(payload, profile)
        if (profile.protocol == DeviceProtocol.EMBER_01 && op == WalkPlay.WRITE) return emberWriteRefusal(payload, profile, context)
        if (profile.protocol == DeviceProtocol.KEYX && op == WalkPlay.WRITE) return keyxWriteRefusal(payload, profile, context)
        for (c in CANDIDATES) if (c.indices.all { u(payload, it) == c[it] }) return "reset/probe candidate of another WalkPlay class (${hex(c)}): never sent"
        if (op == WalkPlay.WRITE) {
            if (cmd in CB1300D_WRITES) return "0x${hexByte(cmd)} is a CB1300D frame: never sent"
            if (cmd == 0xFF) return "01 FF is the firmware update: never sent"
            if (cmd == 0x1B) return "01 1B (noise reduction) is disabled for class CB: never sent"
            val trn = profile.protocol == DeviceProtocol.TRN
            // the Tanchjim Space II is held to the Max's rules (the stricter of the two SchemeNo16 DACs) for 01 01 00 (only as a mic save); its gain mode is a real setting (it kept LOW over a replug, 13.11.2026)
            val maxLike = profile.protocol == DeviceProtocol.MAX || profile.protocol == DeviceProtocol.SPACE_2
            val schemeNo16 = trn || maxLike
            // after a send with them a Protocol Max once read register 0 and factory filter, work mode and balance, and a Space II register 0 with -6 held and written (cause not proven)
            if (maxLike && (cmd == 0x05 || cmd == 0x17)) return "01 ${hexByte(cmd)} is not a step of ${profile.name}'s write"
            when (cmd) {
                0x05 -> {
                    val sub = u(payload, 2)
                    if (sub in 1..4) { if (!profile.canReset || context != Context.RESET) return "01 05 0$sub is the factory reset's: sent only inside a confirmed reset" }
                    else if (sub != 0 || (trn && context != Context.RESET)) return "01 05 ${hexByte(sub)} is not a step of ${profile.name}'s write"
                }
                0x17 -> if (u(payload, 2) != 0 || (trn && context != Context.RESET)) return "01 17 is not a step of ${profile.name}'s write"
                WalkPlay.CMD_GLOBAL_GAIN -> {
                    val g = payload.getOrNull(4)?.toInt() ?: 0
                    if (g > profile.registerMax) return "a positive preamp ($g dB) is not verified on a unit: never sent"
                }
                WalkPlaySettings.CMD_GAIN_MODE ->
                    if (!trn && profile.protocol != DeviceProtocol.SPACE_2) return "0x${hexByte(cmd)} (gain mode) is not a setting of ${profile.name}: " + if (profile.protocol == DeviceProtocol.MAX) "its physical Eco / Boost switch sets it and wins after every replug" else "WalkPlay shows it for SchemeNo16 only"
                WalkPlaySettings.CMD_DRE, WalkPlaySettings.CMD_VOLUME ->
                    if (profile.protocol != DeviceProtocol.SPACE_2) return "0x${hexByte(cmd)} is a setting of the Tanchjim Space II only, not of ${profile.name}"
                WalkPlaySettings.CMD_VOLUME_SAVE ->
                    if (!trn && (profile.protocol != DeviceProtocol.SPACE_2 || context != Context.VOLUME_SAVE)) return "01 04 is sent to the Tanchjim Space II only as the flash save right after its volume write (the TRN's write sequence has its own); never to ${profile.name} otherwise"
                WalkPlaySettings.CMD_DAC_FILTER, WalkPlaySettings.CMD_WORK_MODE, WalkPlaySettings.CMD_BALANCE ->
                    if (!schemeNo16) return "0x${hexByte(cmd)} is not a setting of ${profile.name} (WalkPlay shows it for SchemeNo16 only)"
                // the vendor's flash save after a mic write: on a Max `01 01 x` is also the EQ enable / flash frame, so `01 01 00` goes out only as that save (it kept the mic over a replug and left the EQ alone, dac-lab run 2026-11-11-crinear-protocol-max-23)
                0x01 -> if (maxLike && u(payload, 2) == 0 && context != Context.MIC_SAVE) return "01 01 00 is sent to ${profile.name} only as the flash save after a mic write: its `01 01 x` is also the EQ enable / flash frame"
            }
        } else if (op == WalkPlay.READ && cmd in CB1300D_READS) return "0x${hexByte(cmd)} is a CB1300D read: never sent"
        return null
    }

    private fun hex(b: List<Int>) = b.joinToString(" ") { hexByte(it).uppercase() }

    private fun control(profile: WalkPlayModelSpec, b: ByteArray): FrameClass {
        if (b.size != 8 && b.size != 10) return FORBIDDEN
        val out = u(b, 0) == 0x21
        if (!out && u(b, 0) != 0xa1 || b.size != (if (out) 10 else 8)) return FORBIDDEN
        if (u(b, 4) != 0 || u(b, 6) != 2 || u(b, 7) != 0) return FORBIDDEN
        val data = if (out) b.copyOfRange(8, 10) else ByteArray(2)
        if (classRefusal(profile, out, u(b, 1), u(b, 2) or (u(b, 3) shl 8), u(b, 5), data) != null)
            return FORBIDDEN
        return if (out) WRITE_PERSISTENT else READ
    }

    /** Classify exact wire shapes. Context-dependent saves also pass refusal at the sending site. */
    fun classify(profile: WalkPlayModelSpec, frame: WireFrame): FrameClass {
        if (frame.transport != TransportKind.USB_HID) return FORBIDDEN
        val b = frame.bytes
        if (frame.reportId == null) return control(profile, b)
        if (frame.reportId != WalkPlay.REPORT_ID || b.size != 63) return FORBIDDEN
        val op = u(b, 0)
        val cmd = u(b, 1)
        val sub = u(b, 2)
        val trn = profile.protocol == DeviceProtocol.TRN
        val context = when {
            cmd == 5 || cmd == 0x17 -> Context.RESET
            cmd == 1 -> Context.MIC_SAVE
            cmd == 4 -> Context.VOLUME_SAVE
            else -> Context.NORMAL
        }
        if (refusal(b, profile, context) != null) return FORBIDDEN
        fun matches(report: ByteArray) = b.contentEquals(report.copyOfRange(1, 64))
        if (op == WalkPlay.READ) {
            val ok = when (cmd) {
                0x0c -> matches(WalkPlay.versionRequest())
                9 -> u(b, 4) < profile.bands && matches(WalkPlay.bandRequest(u(b, 4)))
                3 -> matches(profile.preampRequest())
                0x16 -> zerosFrom(b, 2) || sub == 2 && u(b, 3) <= 1 && zerosFrom(b, 4)
                0x11, 0x19, 0x1b, 0x1d, 2 -> zerosFrom(b, 2)
                0x32, 0x85 -> profile.protocol == DeviceProtocol.SPACE_2 && zerosFrom(b, 2)
                else -> false
            }
            return if (ok) READ else FORBIDDEN
        }
        if (op != WalkPlay.WRITE) return FORBIDDEN
        val ram = profile.ram && !profile.added
        val bandClass = if (ram) TEMP_RAM else WRITE_PERSISTENT
        return when (cmd) {
            9 -> when {
                profile.protocol == DeviceProtocol.OCTAVE -> WRITE_PERSISTENT // Octave.allows already checked the complete payload
                u(b, 3) != 0 || u(b, 4) >= profile.bands || u(b, 5) != 0 || u(b, 6) != 0 ||
                    u(b, 34) != 0 || !zerosFrom(b, 36) -> FORBIDDEN
                trn && sub == WalkPlay.BAND_LEN && WalkPlayResetCodec.pureBands().any(::matches) -> RESET_FACTORY
                sub == (if (trn) WalkPlay.TRN_BAND_LEN else WalkPlay.BAND_LEN) -> bandClass
                else -> FORBIDDEN
            }
            // The latch is a RAM frame only where the record says the DAC needs it. Elsewhere it belongs to the saving write alone.
            0x0a -> when {
                !matches(WalkPlay.TP65_APPLY) -> FORBIDDEN
                ram && !profile.ramLatch -> WRITE_PERSISTENT
                else -> bandClass
            }
            // Below the preamp's floor only the mute of a send (WalkPlayModelSpec.muteRegister).
            3 -> if (sub == 2 && u(b, 3) == 0 && zerosFrom(b, 5) && (b[4].toInt() in (profile.preampMin + profile.trimReference)..profile.registerMax ||
                    b[4].toInt() == profile.muteRegister || profile.id == TP35_PRO && b[4].toInt() == -31)) WRITE_PERSISTENT else FORBIDDEN
            5, 0x17 -> when {
                !zerosFrom(b, 3) -> FORBIDDEN
                sub in 1..4 || trn -> if (profile.canReset) RESET_FACTORY else FORBIDDEN
                sub == 0 -> WRITE_PERSISTENT
                else -> FORBIDDEN
            }
            1 -> if (sub in 0..1 && zerosFrom(b, 3) && !(trn && sub == 1)) WRITE_PERSISTENT else FORBIDDEN
            4 -> if (zerosFrom(b, 2)) WRITE_PERSISTENT else FORBIDDEN
            else -> {
                val row = WalkPlaySettings.of(profile).singleOrNull { it.writeCommand == cmd && it.read is RowRead.WalkPlayGet }
                    ?: return FORBIDDEN
                val range = when (row.kind) {
                    RowKind.BALANCE -> -row.max..row.max
                    RowKind.LEVEL -> row.min..row.max
                    else -> row.options.indices
                }
                if (range.any { WalkPlaySettings.writeReports(row, it).any(::matches) }) WRITE_PERSISTENT else FORBIDDEN
            }
        }
    }
}
