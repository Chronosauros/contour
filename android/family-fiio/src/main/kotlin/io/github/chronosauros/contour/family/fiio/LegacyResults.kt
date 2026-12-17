package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.fiio.GaiaBand

sealed interface SettingRead {
    /** FiiO frame `bb 0b SEQ cmd 00 CRC ee` on report 7 (FiiO, SnowSky). [decode] gets the logical reply (see [FiioCodec.settingReply]). */
    data class FiioGet(val command: Int, val decode: (ByteArray) -> Int?, val replyData: Int = 1) : SettingRead
    /** WalkPlay report 0x4B, `d[0]` = 0x80 read (Protocol Micro, Max). No WalkPlay setting has a reader yet: the lists are empty. */
    data class WalkPlayGet(val command: Int, val decode: (ByteArray) -> Int?) : SettingRead
    /**
     * The standard USB Audio Class 2.0 volume of Feature Unit [unit], channels 1 and 2 (AFUL EMBER-01): GET / SET CUR of control 0x02, two bytes, little endian, signed, 1/256 dB, on the control pipe ([NativePort.classRequest]).
     * The row's value is in half dB, the unit's own step.
     */
    data class UacVolume(val unit: Int) : SettingRead
}

sealed interface GaiaReply {
    /** `83 00`: the stock GET_API_VERSION answer, the bytes after the status. */
    data class ApiVersion(val bytes: List<Int>) : GaiaReply
    /** `84 00 00 02 MAJOR MINOR`: the firmware version (`06 07` = v6.7). */
    data class Version(val major: Int, val minor: Int) : GaiaReply
    data class EqSwitch(val on: Boolean) : GaiaReply
    /** The active preset id: 0xA0-0xA2 a USER preset, 0x00-0x0A a factory voicing. */
    data class Preset(val id: Int) : GaiaReply
    data class Band(val band: GaiaBand) : GaiaReply
    data class Preamp(val slotIndex: Int, val tenths: Int) : GaiaReply
    /** `84 13 00 SUB`: a write was taken; the ack carries the subcommand and nothing else (no slot, no band). */
    data class WriteAck(val sub: Int) : GaiaReply
    /** The unit answered a request with a status other than 0; [sub] is the echoed subcommand when the frame has one. */
    data class Rejected(val request: Int, val status: Int, val sub: Int?) : GaiaReply
}

sealed interface FiioVerification {
    data object RegistersMatchPersistenceUnproven : FiioVerification
    data class Pending(val reason: String) : FiioVerification
    data class Mismatch(val reason: String) : FiioVerification
}
