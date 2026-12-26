package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.core.DacDsp
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm

data class KtRegisterPair(val gainFrequency: Int, val qType: Int)

data class KtRegisterMap(
    val name: String,
    val bands: List<KtRegisterPair>,
    val enableRegister: Int,
    val writeAck: Int,
    val digitalGainRegister: Int,
) {
    companion object {
        fun linear(name: String, count: Int, base: Int, enable: Int, ack: Int, digital: Int) =
            KtRegisterMap(name, List(count) { KtRegisterPair(base + 2 * it, base + 2 * it + 1) }, enable, ack, digital)

        val standard = linear("KT_0211L", 5, 0x26, KtCodec.EQ_ENABLE_REGISTER, 3, KtCodec.DIGITAL_GAIN_REGISTER)

        // Issue #96. Chorus shares the PID but has a different, five-band layout.
        val kt0231h = linear("KT0231H", 6, 0x35, 0x34, 0x4F, KtCodec.DIGITAL_GAIN_REGISTER)

        // S-Link, devicePEQ usbDeviceConfig.js 0617f382 (0BSD). 0x24 holds text, 0x3E is phantom.
        val kt3016 = KtRegisterMap("KT_3016L", listOf(
            KtRegisterPair(0x37, 0x38), KtRegisterPair(0x3B, 0x3C), KtRegisterPair(0x3D, 0x3F),
            KtRegisterPair(0x39, 0x3A), KtRegisterPair(0x35, 0x36),
        ), enableRegister = 0x34, writeAck = 3, digitalGainRegister = KtCodec.DIGITAL_GAIN_REGISTER)
    }
}

/** Per-unit limits and switches, supplied by a bound v2 record or the transitional catalogue. */
interface KtModelSpec {
    val name: String
    val productName: String
    val registers: KtRegisterMap
    val bandCount get() = registers.bands.size
    val qualified: Boolean
    val added get() = false
    val type8ReadEnabled get() = false
    val perf get() = false
    val readOnlyIssue get() = "$productName is read only in Contour"
    val reconnectAfterSave: Boolean
    val saveOnSend get() = !isKt0231h || reconnectAfterSave
    val isKt0231h get() = registers == KtRegisterMap.kt0231h
    val resetOffered: Boolean
    val eqSwitchBit: Boolean
    val eqSwitchLooseVerify: Boolean
    val eqEnableStatusBytes: Boolean
    val sendTurnsEqOn: Boolean
    val digitalGainAsFound get() = false
    val globalGainUserSteps: IntRange?
    val nativeTypes: Set<FilterType>
    val minFrequencyHz: Double
    val maxFrequencyHz: Double
    val minGainDb: Double
    val maxGainDb: Double
    val minQ: Double
    val maxQ: Double
    val shelfQScale: Double
    val shelfForm: ShelfForm
    /** The rate the DAC computes its filters at while a phone plays ([DacDsp]), for the graph and AUTO only. */
    val curveRateHz: Double get() = Dsp.FS
    val dsp: DacDsp get() = DacDsp(shelfForm, curveRateHz)
    val hasShelfLimits: Boolean
    val designRateHz: Double
    val assumedStreamHz: Double
    fun registerFrequency(intendedHz: Double) = intendedHz * designRateHz / assumedStreamHz
    fun intendedFrequency(register: Int) = register * assumedStreamHz / designRateHz
    fun gainRange(type: FilterType): ClosedFloatingPointRange<Double>
    fun qRange(type: FilterType): ClosedFloatingPointRange<Double>
}
