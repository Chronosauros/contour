package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.family.walkplay.*
import io.github.chronosauros.contour.family.walkplay.WalkPlaySettingsCodec as Codec

internal fun DacSetting.wireRow() = WalkPlayRow(
    id, label, RowKind.valueOf(kind.name), RowEvidence.valueOf(evidence.name),
    options, shortOptions, min, max, unit, scale, group, readCommand,
    when (val r = read) {
        is SettingRead.WalkPlayGet -> RowRead.WalkPlayGet(r.command, r.decode)
        is SettingRead.UacVolume -> RowRead.UacVolume(r.unit)
        else -> null
    }, writeCommand, writeVerified, quietWrite,
)

private fun WalkPlayRow.nativeRow() = DacSetting(
    id, label, SettingKind.valueOf(kind.name), EvidenceRank.valueOf(evidence.name),
    options, shortOptions, min, max, unit = unit, scale = scale, group = group, readCommand = readCommand,
    read = when (val r = read) {
        is RowRead.WalkPlayGet -> SettingRead.WalkPlayGet(r.command, r.decode)
        is RowRead.UacVolume -> SettingRead.UacVolume(r.unit)
        null -> null
    }, writeCommand = writeCommand, writeVerified = writeVerified, quietWrite = quietWrite,
)

object WalkPlaySettings {
    const val CMD_MIC = Codec.CMD_MIC
    const val CMD_DAC_FILTER = Codec.CMD_DAC_FILTER
    const val CMD_BALANCE = Codec.CMD_BALANCE
    const val CMD_GAIN_MODE = Codec.CMD_GAIN_MODE
    const val CMD_WORK_MODE = Codec.CMD_WORK_MODE
    const val CMD_DRE = Codec.CMD_DRE
    const val CMD_VOLUME = Codec.CMD_VOLUME
    const val CMD_VOLUME_SAVE = Codec.CMD_VOLUME_SAVE
    const val CMD_SAVE = Codec.CMD_SAVE
    const val MIC = Codec.MIC
    const val DAC_FILTER = Codec.DAC_FILTER
    const val WORK_MODE = Codec.WORK_MODE
    const val GAIN_MODE = Codec.GAIN_MODE
    const val BALANCE = Codec.BALANCE
    const val DRE = Codec.DRE
    const val VOLUME = Codec.VOLUME
    const val VOLUME_MAX = Codec.VOLUME_MAX
    const val BALANCE_STEPS = Codec.BALANCE_STEPS
    const val MAX_WORK_MODE_VERIFIED = Codec.MAX_WORK_MODE_VERIFIED
    const val MAX_MIC_VERIFIED = Codec.MAX_MIC_VERIFIED
    const val SPACE2_VERIFIED = Codec.SPACE2_VERIFIED
    const val SPACE2_MIC_VERIFIED = Codec.SPACE2_MIC_VERIFIED
    const val SPACE2_DRE_VERIFIED = Codec.SPACE2_DRE_VERIFIED
    const val SPACE2_VOLUME_VERIFIED = Codec.SPACE2_VOLUME_VERIFIED
    const val EMBER_VERIFIED = Codec.EMBER_VERIFIED
    const val EMBER_FILTER_VERIFIED = Codec.EMBER_FILTER_VERIFIED
    const val EMBER_VOLUME_VERIFIED = Codec.EMBER_VOLUME_VERIFIED
    const val EMBER_VOLUME_UNIT = Codec.EMBER_VOLUME_UNIT

    fun of(profile: WalkPlayProfile) = Codec.rows(profile.id).map { it.nativeRow() }
    fun offered(profile: WalkPlayProfile) = of(profile).filter { Proven.on(it.writeVerified) && (it.writeVerified || !it.quietWrite) }
    fun row(profile: WalkPlayProfile, id: String) = Codec.row(profile.spec(), id).nativeRow()
    fun readRequests(s: DacSetting) = Codec.readRequests(s.wireRow())
    fun isReply(s: DacSetting, buf: ByteArray, channel: Int? = null) = Codec.isReply(s.wireRow(), buf, channel)
    fun decode(s: DacSetting, buf: ByteArray) = Codec.decode(s.wireRow(), buf)
    fun balanceChannel(buf: ByteArray) = Codec.balanceChannel(buf)
    fun balanceValue(s: DacSetting, channel0: ByteArray, channel1: ByteArray) = Codec.balanceValue(s.wireRow(), channel0, channel1)
    fun balanceValue(channel0: ByteArray, channel1: ByteArray) = Codec.balanceValue(channel0, channel1)
    fun writeReports(s: DacSetting, value: Int) = Codec.writeReports(s.wireRow(), value)
    fun saveReport() = Codec.saveReport()
    fun saveVolumeReport() = Codec.saveVolumeReport()
}
