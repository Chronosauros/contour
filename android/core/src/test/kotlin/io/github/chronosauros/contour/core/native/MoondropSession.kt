package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.family.moondrop.MoondropCodec
import io.github.chronosauros.contour.family.moondrop.MoondropOutcome
import io.github.chronosauros.contour.family.moondrop.MoondropSuspendSession

typealias WriteRefused = io.github.chronosauros.contour.family.moondrop.WriteRefused

/** Synchronous facade for the app and rig. The native adapter owns timeouts and detach checks. */
class MoondropSession(val model: MoondropBoundDevice, port: NativePort) {
    private val link = NativePortReportLink(if (model.freedspMini) MiniAllowListPort(port) else port)
    private val session = MoondropSuspendSession(model, link, port.deviceKey, link::guard, port::log)
    val lastBefore get() = session.lastBefore
    val lastExpected get() = session.lastExpected
    val lastMiniBefore get() = session.lastMiniBefore
    val lastMiniExpected get() = session.lastMiniExpected

    private fun <T> MoondropOutcome<T>.native() = WriteOutcome(verified, pending, reason, readback)

    fun read(withPreGain: Boolean = false) = runNative { session.read(withPreGain) }
    fun readFirmware() = runNative { session.readFirmware() }
    fun readMini() = runNative { session.readMini() }
    fun selectIndex(index: Int, explicitUserAction: Boolean, persist: Boolean = true) =
        runNative { session.selectIndex(index, explicitUserAction, persist) }
    fun readWritableBank(explicitUserAction: Boolean, withPreGain: Boolean = false) =
        runNative { session.readWritableBank(explicitUserAction, withPreGain) }
    class EnableAllPeqResult(val before: MoondropCodec.Snapshot, val after: MoondropCodec.Snapshot)
    fun enableAllPeq(index: Int, persist: Boolean, explicitUserAction: Boolean) =
        runNative { session.enableAllPeq(index, persist, explicitUserAction) }.let { EnableAllPeqResult(it.before, it.after) }
    fun padBands(bands: List<MoondropCodec.BandWrite>) = session.padBands(bands)
    fun writeGain(register: MoondropCodec.GainRegister, db: Double, explicitHold: Boolean, persist: Boolean = false) =
        runNative { session.writeGain(register, db, explicitHold, persist) }.native()
    fun write(bands: List<MoondropCodec.BandWrite>, preGainDb: Double?, explicitHold: Boolean) =
        runNative { session.write(bands, preGainDb, explicitHold) }.native()
    fun writeMini(bands: List<Band>, explicitHold: Boolean, preGainDb: Double? = null) =
        runNative { session.writeMini(bands, explicitHold, preGainDb) }.native()
}

/** Recheck Mini policy at the native boundary, including the live write switch. */
internal class MiniAllowListPort(private val inner: NativePort, private val writesOn: Boolean = true) : NativePort by inner {
    private fun hex(payload: ByteArray) = payload.joinToString(" ") { "%02x".format(it.toInt() and 255) }
    private fun refuse(id: Int, payload: ByteArray) {
        check(id == FreeDspMiniCodec.REPORT_ID)
        check((writesOn && MoonFixtures.miniWriteEnabled) || payload.isEmpty() || (payload[0].toInt() and 255) != 0x01) { MoonFixtures.FREEDSP_MINI_READ_ONLY_TEXT }
        check(FreeDspMiniCodec.isAllowed(payload)) { "Refused before I/O: not a frame the FreeDSP Mini is sent (${hex(payload.copyOf(minOf(payload.size, 8)))}${if (payload.size > 8) " ..." else ""})" }
    }
    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) { refuse(id, payload); inner.send(id, kind, payload) }
    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray { refuse(id, payload); return inner.request(id, payload, matches) }
}
