package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.fosi.FosiModelSpec
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.family.fosi.FosiCodec
import io.github.chronosauros.contour.family.fosi.FosiOutcome
import io.github.chronosauros.contour.family.fosi.FosiSuspendSession
import io.github.chronosauros.contour.family.fosi.FosiWriteRefused

/** Synchronous compatibility surface for the app, simulator and rig. */
class FosiSession(val model: FosiModelSpec, port: NativePort, simulated: Boolean = false) {
    private val link = NativePortReportLink(FosiAllowListPort(model, port), FosiCodec::isDeparture)
    private val session = FosiSuspendSession(model, link, simulated, link::guard, port::log)
    val lastBefore get() = session.lastBefore
    val lastPlanned get() = session.lastPlanned

    private fun <T> call(block: suspend FosiSuspendSession.() -> T): T = try {
        runNative { session.block() }
    } catch (e: FosiWriteRefused) {
        throw WriteRefused(e.message.orEmpty())
    }

    private fun <T> FosiOutcome<T>.native() = WriteOutcome(verified, false, reason, readback)

    fun read(slot: Int? = null) =
        call { read(slot) }
    fun readPicker() =
        call { readPicker() }
    fun write(slot: Int?, bands: List<Band>, preampDb: Double, explicitHold: Boolean) =
        call { write(slot, bands, preampDb, explicitHold) }.native()
    fun restore(slot: Int, raw: List<FosiCodec.RawBand>, gainDb: Int, explicitUserAction: Boolean) =
        call { restore(slot, raw, gainDb, explicitUserAction) }.native()
    fun probeUac1Band(backup: FosiCodec.RawBand, restore: Boolean) =
        call { probeUac1Band(backup, restore) }
    fun select(slot: Int, explicitUserAction: Boolean) =
        call { select(slot, explicitUserAction) }
    fun selectAndRead(slot: Int, explicitUserAction: Boolean) =
        call { selectAndRead(slot, explicitUserAction) }
    fun writeSwitch(on: Boolean, explicitUserAction: Boolean) =
        call { writeSwitch(on, explicitUserAction) }
    fun writeFilter(value: Int, explicitUserAction: Boolean) =
        call { writeFilter(value, explicitUserAction) }
    fun writeGain(high: Int, explicitUserAction: Boolean) =
        call { writeGain(high, explicitUserAction) }
    fun writeVolume(value: Int, explicitUserAction: Boolean) =
        call { writeVolume(value, explicitUserAction) }
    fun rename(slot: Int, name: String, explicitUserAction: Boolean) =
        call { rename(slot, name, explicitUserAction) }.native()
    fun readSetting(id: String) =
        call { readSetting(id) }
    fun enableExclusive(id: String, confirmed: Boolean, explicitUserAction: Boolean) =
        call { enableExclusive(id, confirmed, explicitUserAction) }
    fun writeSetting(id: String, value: Int, explicitUserAction: Boolean) =
        call { writeSetting(id, value, explicitUserAction) }
    fun sendSettingThenLeave(id: String, value: Int, explicitUserAction: Boolean) =
        call { sendSettingThenLeave(id, value, explicitUserAction) }
    fun writeLight(on: Boolean, explicitUserAction: Boolean) =
        call { writeLight(on, explicitUserAction) }
}

internal class FosiAllowListPort(private val model: FosiModelSpec, private val inner: NativePort) : NativePort by inner {
    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
        require(id == FosiCodec.REPORT_ID && kind == NativeHidReports.Kind.OUTPUT)
        FosiCodec.requireSendable(model, payload)
        inner.send(id, kind, payload)
    }

    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
        require(id == FosiCodec.REPORT_ID)
        FosiCodec.requireSendable(model, payload)
        return inner.request(id, payload, matches)
    }
}
