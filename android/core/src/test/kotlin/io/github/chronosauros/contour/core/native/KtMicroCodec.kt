package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.ktmicro.*
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.Proven

/** Source compatibility for the app, the oracle and the bench during the P3 migration. */
object KtMicroCodec {
    typealias Frame = KtFrame
    typealias Reply = KtReply
    typealias RegisterValue = KtRegisterValue
    typealias RawBand = KtRawBand
    typealias DigitalGain = KtDigitalGain
    typealias Snapshot = KtSnapshot<KtModelSpec>
    typealias Plan = KtPlan<KtModelSpec>
    const val REPORT_ID = KtCodec.REPORT_ID
    const val PAYLOAD_BYTES = KtCodec.PAYLOAD_BYTES
    const val READ = KtCodec.READ
    const val WRITE = KtCodec.WRITE
    const val SAVE = KtCodec.SAVE
    const val EQ_ENABLE_REGISTER = KtCodec.EQ_ENABLE_REGISTER
    const val EQ_OFF = KtCodec.EQ_OFF
    const val EQ_ON = KtCodec.EQ_ON
    const val DIGITAL_GAIN_REGISTER = KtCodec.DIGITAL_GAIN_REGISTER
    const val CHANNEL_FLAGS_REGISTER = KtCodec.CHANNEL_FLAGS_REGISTER
    const val GLOBAL_GAIN_REGISTER = KtCodec.GLOBAL_GAIN_REGISTER
    const val GLOBAL_GAIN_STEP_MIN = KtCodec.GLOBAL_GAIN_STEP_MIN
    const val GLOBAL_GAIN_STEP_MAX = KtCodec.GLOBAL_GAIN_STEP_MAX
    const val GLOBAL_GAIN_STEP_DEFAULT = KtCodec.GLOBAL_GAIN_STEP_DEFAULT
    val UNKNOWN_GAIN_WRITE_BLOCKER get() = KtCodec.unknownGainWriteBlocker(Proven.channel == BuildChannel.PERF)

    internal fun rawRegisterWrite(register: Int, value: List<Int>) =
        KtCodec.rawRegisterWrite(register, value)
    fun readRegister(register: Int) =
        KtCodec.readRegister(register)
    fun readQueries(model: KtModelSpec) =
        KtCodec.readQueries(model)
    fun parseRegister(reply: Reply, deviceKey: String, register: Int, command: Int = READ) =
        KtCodec.parseRegister(reply, deviceKey, register, command)
    fun eqIsOn(model: KtModelSpec, v: Int) =
        KtCodec.eqIsOn(model, v)
    fun eqOn(model: KtModelSpec, read: Int) =
        KtCodec.eqOn(model, read)
    fun eqOff(model: KtModelSpec, read: Int) =
        KtCodec.eqOff(model, read)
    fun parseEqControl(value: RegisterValue, map: KtRegisterMap = KtRegisterMap.standard, anyBits: Boolean = false) =
        KtCodec.parseEqControl(value, map, anyBits)
    fun parseDigitalGain(value: RegisterValue, singleDac: Boolean = false) =
        KtCodec.parseDigitalGain(value, singleDac)
    fun checkWriteAck(reply: Reply, deviceKey: String, register: Int, map: KtRegisterMap) =
        KtCodec.checkWriteAck(reply, deviceKey, register, map)
    fun decodeBand(index: Int, map: KtRegisterMap, gf: RegisterValue, qt: RegisterValue, type8: Boolean = false) =
        KtCodec.decodeBand(index, map, gf, qt, type8)
    fun type8Code(byte: Int) =
        KtCodec.type8Code(byte)
    fun encodeRawBand(map: KtRegisterMap, band: RawBand) =
        KtCodec.encodeRawBand(map, band)
    fun snapshot(model: KtModelSpec, deviceKey: String, replies: List<Reply>, type8: Boolean = UnknownProbe.ktType8ReadEnabled) =
        KtCodec.snapshot(model, deviceKey, replies, type8)
    fun compile(profile: Profile, before: Snapshot, eqEnabled: Boolean? = true) =
        KtCodec.compile(profile, before, eqEnabled)
    fun compileSwitch(before: Snapshot, eqEnabled: Boolean) =
        KtCodec.compileSwitch(before, eqEnabled)
    fun sameRegister(model: KtModelSpec, e: RegisterValue, read: RegisterValue) =
        KtCodec.sameRegister(model, e, read)
    fun globalGainDb(step: Int) =
        KtCodec.globalGainDb(step)
    fun requireGlobalGainStep(step: Int) =
        KtCodec.requireGlobalGainStep(step)
    fun globalGainStep(value: RegisterValue) =
        KtCodec.globalGainStep(value)
    fun compileGlobalGain(before: Snapshot, current: RegisterValue, step: Int, save: Boolean = true) =
        KtCodec.compileGlobalGain(before, current, step, save)
    internal fun compileClear(ticket: KtMicroResetTicket) =
        KtCodec.compileClear(ticket.requireConfirmed())
    fun isClearReply(payload: ByteArray) =
        KtCodec.isClearReply(payload)
    fun clearAck(payload: ByteArray, map: KtRegisterMap = KtRegisterMap.standard) =
        KtCodec.clearAck(payload, map)
    fun compileRestore(backup: Snapshot, after: Snapshot) =
        KtCodec.compileRestore(backup, after)
    fun mismatches(plan: Plan, back: Snapshot, globalGain: RegisterValue?) =
        KtCodec.mismatches(plan, back, globalGain)
    fun mismatches(plan: Plan, back: Snapshot) =
        KtCodec.mismatches(plan, back)
    fun issues(model: KtModelSpec, profile: Profile) =
        KtCodec.issues(model, profile)
    fun type(code: Int) =
        KtCodec.type(code)
    fun typeCode(model: KtModelSpec, type: FilterType) =
        KtCodec.typeCode(model, type)
}
