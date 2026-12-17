package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.fiio.*

/** Contour stable: the native (non-WalkPlay) DACs are FiiO: KA15, K13 R2R, SnowSky Melody and Tiny A. */
sealed interface NativeState {
    val slot: Int
    val preamp: Double?
    fun importExact(): ImportedEq
    fun matches(profile: Profile): Boolean
    fun describe(): String = when (this) {
        is Fiio -> (slotDescription?.let { "$it\n" } ?: "") + "${raw.count} native filters; pregain ${raw.preampTenths}/10 dB\n" + raw.bands.joinToString("\n")
    }
    /** [names]: USER slot -> name read from the DAC (KA15), empty where the device has no names. */
    data class Fiio(val codec: FiioCodec, val raw: FiioSnapshot, val names: Map<Int, String> = emptyMap()) : NativeState {
        override val slot get() = raw.activeSlot
        /** Honest slot text for the SnowSky DACs, whose slot register can be stale on a USER slot; null elsewhere. */
        val slotDescription: String? get() = if (!FiioMelodyExchange.appliesTo(codec.config)) null else when (slot) {
            in codec.config.userSlots -> "${codec.config.slotLabels[slot]} (slot $slot)"
            in 7..9 -> "USER slot (number unknown; DAC reports $slot)"
            in 0..6 -> "Slot unknown (stock preset or USER; DAC reports $slot)"
            240 -> "Close EQ (slot 240)"
            else -> "Slot unknown (DAC reports $slot)"
        }
        override val preamp get() = codec.intendedPreampDb(raw.preampTenths)
        override fun importExact(): ImportedEq = codec.importExact(raw).let { ImportedEq(it.bands, it.preampDb) }
        override fun matches(profile: Profile): Boolean = runCatching {
            codec.matches(codec.planOnExplicitSend(profile.copy(bands = codec.padToDeviceCount(profile.bands), preampDb = profile.effectivePreampDb(codec.config.shelfForm)), slot, true).expected, raw)
        }.getOrDefault(false)
    }
}
typealias WriteTestResult = io.github.chronosauros.contour.family.fiio.WriteTestResult
/**
 * The outcome of a FiiO write. [pending]: the DAC leaves the USB bus on SAVE ([FiioConfig.disconnectOnSave], the JA11), so the session ends at the SAVE frame: nothing is verified and nothing is read back here, [expected] is what the
 * first read after the DAC is back must show ([FiioCodec.matches]); [verified] is false and [readback] null until then.
 */
data class NativeWriteResult(val verified: Boolean, val reason: String?, val readback: NativeState?, val expected: FiioSnapshot? = null, val pending: Boolean = false)


internal fun FiioReadback.native() = NativeState.Fiio(codec, raw, names)
internal fun FiioWriteResult.native() = NativeWriteResult(verified, reason, readback?.native(), expected, pending)

class NativeSession(val target: TestDac, private val port: NativePort) {
    internal companion object {
        const val SELECT_SETTLE_MS = FiioSuspendSession.SELECT_SETTLE_MS
        const val LATE_READBACK_MS = FiioSuspendSession.LATE_READBACK_MS
        const val FILTER_SETTLE_MS = FiioSuspendSession.FILTER_SETTLE_MS
        const val LATE_READBACKS = FiioSuspendSession.LATE_READBACKS
        const val SLOT_CONFIRM_GAP_MS = FiioSuspendSession.SLOT_CONFIRM_GAP_MS
    }

    private val session by lazy {
        val config = requireNotNull(target.fiio) { "Not a FiiO DAC" }
        val link = NativePortReportLink(port, { frame ->
            val cmd = frame.getOrNull(4)?.toInt()?.and(255)
            frame.firstOrNull() == 0xAA.toByte() && (cmd == FiioReset.COMMAND ||
                (config.disconnectOnSave && cmd == config.saveCommand) ||
                config.settings.any { it.writeCommand == cmd && it.reconnectsAfterWrite })
        }, controlInput = false, terminalRequest = true)
        FiioSuspendSession(config.copy(settings = target.settings), link, link::guard, port::log,
            (port as? SettingReplayPort)?.let { replay -> { replay.reconnectedAfterLastFrame } }) {
            require(target.issues(it).isEmpty()) { target.issues(it).joinToString("; ") }
        }
    }

    fun read(): NativeState = runNative { session.read().native() }
    fun readSlot(slot: Int, explicitUserAction: Boolean) = runNative { session.readSlot(slot, explicitUserAction).native() }
    fun selectSlot(slot: Int, explicitUserAction: Boolean) = runNative { session.selectSlot(slot, explicitUserAction) }
    fun selectBypassSlot(explicitUserAction: Boolean) = runNative { session.selectBypassSlot(explicitUserAction) }
    fun renameSlot(slot: Int, name: String, explicitUserAction: Boolean) = runNative { session.renameSlot(slot, name, explicitUserAction) }
    fun readSettings(log: (String) -> Unit = {}) = runNative { session.readSettings(log) }
    fun readSetting(id: String, log: (String) -> Unit = {}) = runNative { session.readSetting(id, log) }
    fun writeSetting(id: String, value: Int, log: (String) -> Unit = {}) = runNative { session.writeSetting(id, value, log) }
    fun sendSettingThenLeave(id: String, value: Int, log: (String) -> Unit = {}) = runNative { session.sendSettingThenLeave(id, value, log) }
    fun writeTest(id: String, to: Int?, log: (String) -> Unit = {}) = runNative { session.writeTest(id, to, log) }
    fun probeFiio(report: ProbeReport, gapMs: Int) = runNative { session.probeFiio(report, gapMs) }

    fun write(profile: Profile, explicitHold: Boolean, targetSlot: Int? = null,
              onProgress: ((done: Int, total: Int) -> Unit)? = null): NativeWriteResult = try {
        runNative { session.write(profile, explicitHold, targetSlot, onProgress).native() }
    } catch (e: FiioSelectionRefused) {
        throw WriteRefused(e.message.orEmpty())
    }

    fun captureForReset(explicitUserAction: Boolean, takenAtMs: Long, log: (String) -> Unit = {}) =
        runNative { session.captureForReset(explicitUserAction, takenAtMs, log) }
    fun factoryReset(ticket: FiioResetTicket, log: (String) -> Unit = {}) = runNative { session.factoryReset(ticket, log) }
    fun restoreAfterReset(backup: FiioResetBackup, log: (String) -> Unit = {}) = runNative { session.restoreAfterReset(backup, log) }
}
