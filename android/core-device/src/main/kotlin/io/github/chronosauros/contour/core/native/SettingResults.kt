package io.github.chronosauros.contour.core.native

data class SettingReading(val id: String, val value: Int?, val note: String?)

/** A settings write and its read-back: [Verified] = the DAC says the value it was given, [Mismatch] = it says [read], [NoReply] = no usable reply in two reads. */
sealed interface SettingWriteOutcome {
    data object Verified : SettingWriteOutcome
    data class Mismatch(val read: Int) : SettingWriteOutcome
    data object NoReply : SettingWriteOutcome
    /** Nothing was sent: the row is only written over an inaudible noise with the music muted (quiet writes), and the phone did not let that run. The app's controller says it, no session does. */
    data object NotQuiet : SettingWriteOutcome
}
