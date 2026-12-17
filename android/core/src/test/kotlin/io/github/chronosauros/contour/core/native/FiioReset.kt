package io.github.chronosauros.contour.core.native

typealias FiioReset = io.github.chronosauros.contour.family.fiio.FiioReset
typealias FiioResetSent = io.github.chronosauros.contour.family.fiio.FiioResetSent
typealias FiioResetBackup = io.github.chronosauros.contour.family.fiio.FiioResetBackup
typealias FiioResetTicket = io.github.chronosauros.contour.family.fiio.FiioResetTicket
typealias FiioSlotBackup = io.github.chronosauros.contour.family.fiio.FiioSlotBackup
typealias FiioRestoreResult = io.github.chronosauros.contour.family.fiio.FiioRestoreResult

/** Keep the nested Step name for callers compiled against the original API. */
class FiioResetFlow(config: FiioConfig) {
    private val flow = io.github.chronosauros.contour.family.fiio.FiioResetFlow(config)
    enum class Step { START, BACKED_UP, CONFIRMED, SENT, COMPARED, RESTORED }
    val step get() = Step.valueOf(flow.step.name)
    val backup get() = flow.backup
    val after get() = flow.after
    val changes get() = flow.changes
    fun begin(taken: FiioResetBackup) = flow.begin(taken)
    fun confirm(ownerConsent: Boolean) = flow.confirm(ownerConsent)
    fun sent() = flow.sent()
    fun compared(read: FiioResetBackup, labelOf: (String) -> String = { it },
                 valueOf: (String, Int) -> String = { _, v -> v.toString() }) = flow.compared(read, labelOf, valueOf)
    fun restored() = flow.restored()
}
