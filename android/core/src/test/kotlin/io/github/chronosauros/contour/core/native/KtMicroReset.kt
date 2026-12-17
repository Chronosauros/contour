package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.ktmicro.*

typealias KtMicroReset = KtReset
typealias KtMicroResetBackup = KtResetBackup<KtModelSpec>
typealias KtMicroResetSent = KtResetSent
typealias KtMicroRestoreResult = KtRestoreResult

/** A timestamp alone (legacy internal constructor) never authorizes CLEAR. */
class KtMicroResetTicket internal constructor(val backupTakenAtMs: Long, private val ticket: KtResetTicket? = null) {
    internal fun requireConfirmed() = requireNotNull(ticket) { "No confirmed reset to send" }
}

class KtMicroResetFlow(model: KtModelSpec) {
    private val flow = KtResetFlow(model)
    typealias Step = KtResetFlow.Step
    val step get() = flow.step
    val backup get() = flow.backup
    val after get() = flow.after
    val changes get() = flow.changes
    fun begin(taken: KtMicroResetBackup) = flow.begin(taken)
    fun confirm(ownerConsent: Boolean): KtMicroResetTicket =
        flow.confirm(ownerConsent).let { KtMicroResetTicket(it.backupTakenAtMs, it) }
    fun sent() = flow.sent()
    fun compared(read: KtMicroResetBackup) = flow.compared(read)
    fun restored() = flow.restored()
}
