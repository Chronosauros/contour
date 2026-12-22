package io.github.chronosauros.contour.family.ktmicro

internal fun Int.hexByte() = toString(16).padStart(2, '0')

class KtFrame internal constructor(bytes: ByteArray, val mutating: Boolean,
                                 val delayAfterMs: Int = 0, val expectsReply: Boolean = false) {
    private val bytes = bytes.copyOf()
    val payload: ByteArray get() = bytes.copyOf()
    val reportId: Int get() = KtCodec.REPORT_ID
}
data class KtReply(val deviceKey: String, val reportId: Int, val payload: ByteArray)
data class KtRegisterValue(val register: Int, val value: List<Int>) {
    init { require(register in 0..255 && value.size == 4 && value.all { it in 0..255 }) }
}
data class KtRawBand(val index: Int, val gainTenths: Int, val storedFrequencyHz: Int,
                   val qMilli: Int, val nativeType: Int, val qReservedByte: Int = 0) {
    init {
        require(index in 0..5 && gainTenths in Short.MIN_VALUE..Short.MAX_VALUE)
        require(storedFrequencyHz in 0..65535 && qMilli in 0..65535 && qReservedByte in 0..255)
        require(nativeType in KtCodec.READ_TYPES) { "Unknown KT native type $nativeType" }
    }
}
data class KtDigitalGain(val leftDb: Double, val rightDb: Double?) {
    val commonDb: Double? get() = leftDb.takeIf { rightDb == null || rightDb == it }
    val isZero: Boolean get() = leftDb == 0.0 && (rightDb == null || rightDb == 0.0)
    fun describe(): String = if (rightDb == null) "digital DAC gain $leftDb dB (single DAC; read-only)"
        else "digital DAC gain L $leftDb dB / R $rightDb dB (read-only)"
}
class KtSnapshot<out M : KtModelSpec>(val model: M, val deviceKey: String,
    val bands: List<KtRawBand>, val registers: List<KtRegisterValue>, val eqControl: Int,
    val digitalGain: KtDigitalGain?) {
    val eqEnabled: Boolean get() = KtCodec.eqIsOn(model, eqControl)
    // With no flags, both candidate channel bytes must be zero before a send can be safe.
    val hasZeroDigitalGain: Boolean get() = digitalGain?.isZero ?: registers.singleOrNull {
        it.register == KtCodec.DIGITAL_GAIN_REGISTER
    }?.value?.take(2)?.all { it == 0 } ?: false
    val writeBlocker: String? get() = if (digitalGain == null && !hasZeroDigitalGain) KtCodec.unknownGainWriteBlocker(model.perf)
        // A shared PID is not proof of the #96 layout. Chorus has Q in the sixth frequency register.
        else if (model.isKt0231h && (bands.size != model.bandCount || bands.any {
            it.storedFrequencyHz !in 10..24000 || it.qMilli !in 1..20000 || it.gainTenths !in -300..300
        })) model.readOnlyIssue
        else if ((model.added || model.isKt0231h) && KtCodec.contradiction(model.designRateHz.toInt(), bands.map { it.storedFrequencyHz }) != null) model.readOnlyIssue else null
}
class KtPlan<out M : KtModelSpec> internal constructor(val model: M, val deviceKey: String,
    val frames: List<KtFrame>, val expectedRegisters: List<KtRegisterValue>,
    val expectedBands: List<KtRawBand>, val expectedEqControl: Int,
    /** A Global Gain write ([compileGlobalGain]): the 0x3B value the read after it must show (not part of [expectedRegisters]: the EQ read does not include 0x3B). */
    val expectedGlobalGain: KtRegisterValue? = null) {
    /** True when the plan ends at SAVE and the DAC leaves the bus after it (no SAVE: the write stays in RAM and is read back in the same session). */
    val reconnectAfterSave: Boolean get() = model.reconnectAfterSave && frames.any { (it.payload[4].toInt() and 255) == KtCodec.SAVE }
}
