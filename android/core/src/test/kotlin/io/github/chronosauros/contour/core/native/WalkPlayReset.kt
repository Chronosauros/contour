package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayResetCodec as Codec
import io.github.chronosauros.contour.family.walkplay.WalkPlayResetBackup as Backup
import io.github.chronosauros.contour.family.walkplay.WalkPlayResetFlow as Flow

typealias WalkPlayResetTicket = io.github.chronosauros.contour.family.walkplay.WalkPlayResetTicket
typealias WalkPlayResetSent = io.github.chronosauros.contour.family.walkplay.WalkPlayResetSent
typealias WalkPlayRestoreResult = io.github.chronosauros.contour.family.walkplay.WalkPlayRestoreResult

object WalkPlayReset {
    val OFFERED get() = Codec.OFFERED
    /** The profile ids whose reset passed on hardware (backup, reset, re-read, restore). Kept with the family codec. */
    val VERIFIED get() = Codec.VERIFIED

    fun offered(profile: WalkPlayProfile): Boolean = Codec.offered(profile.spec())
    /** The app may run it: [offered], and verified on hardware ([VERIFIED]) or a review build ([Proven.on]). */
    fun enabled(profile: WalkPlayProfile): Boolean = offered(profile) && Proven.on(proven(profile))
    /** The reset of this DAC passed on hardware ([VERIFIED]); an open reset that is not proven keeps its "not verified" wording. */
    fun proven(profile: WalkPlayProfile): Boolean = profile.id in VERIFIED

    val PURE_HZ get() = Codec.PURE_HZ
    const val PURE_Q = Codec.PURE_Q
    const val PURE_TAG = Codec.PURE_TAG
    const val PURE_BAND_LEN = Codec.PURE_BAND_LEN
    const val SETTLE_MS = Codec.SETTLE_MS

    val ERASE_NOTE: String get() = "A factory reset puts the EQ back to the manufacturer's flat bands and 0 dB, and may erase more" +
        (if (Proven.channel == BuildChannel.PERF) " (two of its steps are not understood). " else ". ") +
        "Contour saves a copy of all bands, the preamp and every setting it can read first and offers to write them back afterwards."

    internal fun sequence(profile: WalkPlayProfile, ticket: WalkPlayResetTicket) =
        Codec.sequence(profile.spec(), ticket).map { WalkPlay.Step(it.report, it.delayAfterMs) }

    fun diff(before: WalkPlayResetBackup, after: WalkPlayResetBackup, labelOf: (String) -> String = { it },
             valueOf: (String, Int) -> String = { _, v -> v.toString() }) =
        Codec.diff(Proven.channel == BuildChannel.PERF, before.wire(), after.wire(), labelOf, valueOf)
}

internal fun Backup.legacy() = WalkPlayResetBackup(profileId, takenAtMs, firmware, slot, preampDb,
    bands.map { it.legacy() }, settings, unreadSettings)

data class WalkPlayResetBackup(
    val profileId: String,
    val takenAtMs: Long,
    val firmware: String,
    val slot: Int,
    val preampDb: Int,
    val bands: List<WalkPlay.Registers>,
    val settings: Map<String, Int>,
    val unreadSettings: List<String> = emptyList(),
) {
    internal fun wire() = Backup(profileId, takenAtMs, firmware, slot, preampDb, bands.map { it.wire() }, settings, unreadSettings)
    fun writes(rateHz: Double = WalkPlay.DESIGN_FS) = wire().writes(rateHz).map { it.legacy() }
    fun problems(profile: WalkPlayProfile) = wire().problems(profile.spec())
    fun toText() = wire().toText()
    companion object {
        const val HEADER = Backup.HEADER
        fun parse(text: String) = Backup.parse(text).legacy()
    }
}

class WalkPlayResetFlow(profile: WalkPlayProfile) {
    enum class Step { START, BACKED_UP, CONFIRMED, SENT, COMPARED, RESTORED }
    private val flow = Flow(profile.spec())
    val step get() = Step.valueOf(flow.step.name)
    val backup get() = flow.backup?.legacy()
    val after get() = flow.after?.legacy()
    val changes get() = flow.changes
    fun begin(taken: WalkPlayResetBackup) = flow.begin(taken.wire())
    fun confirm(ownerConsent: Boolean) = flow.confirm(ownerConsent)
    fun sent() = flow.sent()
    fun compared(read: WalkPlayResetBackup, labelOf: (String) -> String = { it },
                 valueOf: (String, Int) -> String = { _, v -> v.toString() }) =
        flow.compared(read.wire(), labelOf, valueOf)
    fun restored() = flow.restored()
}
