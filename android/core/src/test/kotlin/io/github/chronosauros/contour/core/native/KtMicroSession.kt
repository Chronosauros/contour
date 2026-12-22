package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.family.ktmicro.*

typealias KtMicroSaveWait = KtSaveWait

/** Blocking compatibility boundary. Only a terminal SAVE may lose the endpoint on return. */
class KtMicroSession(val model: KtModelSpec, port: NativePort) {
    private val link = NativePortReportLink(port) { model.reconnectAfterSave && KtCodec.isSave(it) }
    private val session = KtSuspendSession(if (Proven.channel != BuildChannel.PERF) model else object : KtModelSpec by model { override val perf = true }, link, port.deviceKey, link::guard, port::log)
    val lastPlan get() = session.lastPlan
    val lastGainBefore get() = session.lastGainBefore

    fun read() = runNative { session.read() }
    fun readGlobalGain() = runNative { session.readGlobalGain() }
    fun plan(profile: Profile, before: KtMicroCodec.Snapshot, eqEnabled: Boolean? = true) =
        session.plan(profile, before, eqEnabled)
    fun write(profile: Profile, explicitHold: Boolean, eqEnabled: Boolean? = true) =
        runNative { session.write(profile, explicitHold, eqEnabled) }.legacy()
    fun writeSwitch(eqEnabled: Boolean, explicitHold: Boolean) =
        runNative { session.writeSwitch(eqEnabled, explicitHold) }.legacy()
    fun writeGlobalGain(step: Int, explicitHold: Boolean, save: Boolean = true) =
        runNative { session.writeGlobalGain(step, explicitHold, save) }.legacy()
    fun captureForReset(explicitUserAction: Boolean, takenAtMs: Long) =
        runNative { session.captureForReset(explicitUserAction, takenAtMs) }
    fun factoryClear(ticket: KtMicroResetTicket, log: (String) -> Unit = {}) =
        runNative { session.factoryClear(ticket.requireConfirmed(), log) }
    fun restoreAfterReset(backup: KtMicroResetBackup, after: KtMicroResetBackup, log: (String) -> Unit = {}) =
        runNative { session.restoreAfterReset(backup, after, log) }

    private fun KtWriteOutcome<KtModelSpec>.legacy() = WriteOutcome(verified, pending, reason, readback)
}
