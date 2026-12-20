package io.github.chronosauros.contour.model

import androidx.compose.runtime.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.device.InexactBackupException
import io.github.chronosauros.contour.device.PhysicalEndpointId
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.text

sealed interface ResetUi {
    /** The steps of a reset in progress (the sheet words each; [REPLUG] is the one the owner has to act in, and the sheet words its second line from it). */
    enum class Step { COPY, SEND, REPLUG, WAIT, READ }
    data object Idle : ResetUi
    /** The confirmation sheet is open: nothing has been read or sent. */
    data object Confirm : ResetUi
    data object Captured : ResetUi
    /** [step] is the step in progress. */
    data class Running(val step: Step) : ResetUi
    /** The reset was sent and the DAC was read again: [changes] are what differs from the saved copy (empty = nothing, the reset may not have run); [sentNote] says what is unknown about the frame. */
    data class Result(val changes: List<String>, val sentNote: String?, val backupFile: String) : ResetUi
    data object Restoring : ResetUi
    /** The saved copy was written back, one line per slot and setting; [ok] = every one read back as saved. */
    data class Restored(val lines: List<String>, val ok: Boolean) : ResetUi
    /** Stopped. [sent] = the reset frame had gone out; [canRestore] = a copy is kept and can be written back; [backupFile] = its name. */
    data class Failed(val reason: UiText, val sent: Boolean, val canRestore: Boolean, val backupFile: String?) : ResetUi
}

class ResetActions internal constructor(private val d: AppSession) {
    var ui by mutableStateOf<ResetUi>(ResetUi.Idle)
        private set
    private var epoch = -1L
    private var backup: DeviceBackup? = null
    private var file = ""
    var reopening by mutableStateOf(false)
        private set
    val canReopen get() = d.caps?.canRecoverReset == true && !d.settings.isPreview
    val returned get() = (d.state.hub as? HubState.AwaitingReturn)?.replug
    var needsReplug by mutableStateOf(false)
        private set
    val running get() = ui is ResetUi.Running || ui == ResetUi.Restoring
    val offered get() = d.caps?.canReset == true && !d.settings.isPreview
    val proven get() = d.caps?.resetPolicy?.proven == true
    val enabled get() = offered && d.caps?.resetPolicy?.enabled == true

    var sent by mutableStateOf(false)
        private set

    fun ask() {
        if (!enabled || d.sender.busy || d.abBypassed || ui != ResetUi.Idle) return
        epoch = d.connectionEpoch
        file = "${d.record?.id}.bin"
        needsReplug = d.caps?.resetNeedsReplug == true
        ui = ResetUi.Confirm
    }

    fun reopen(expectedEpoch: Long) {
        if (expectedEpoch != d.connectionEpoch || !canReopen || d.sender.busy || d.abBypassed || ui != ResetUi.Idle) return
        epoch = expectedEpoch
        file = "${d.record?.id}.bin"
        reopening = true
        needsReplug = true
        ui = ResetUi.Running(ResetUi.Step.REPLUG)
        d.actions.run {
            try {
                backup = d.hub.reset.reopen(epoch, explicitUserAction = true)
                observe(d.hub.uiState.value)
            } catch (e: Exception) {
                fail(SessionFailure.from(e).text())
            }
        }
    }

    fun replug(id: PhysicalEndpointId?) {
        if (ui != ResetUi.Running(ResetUi.Step.REPLUG)) return
        d.actions.run { d.hub.confirmResetReturn(epoch, id) }
    }

    fun dismiss() {
        if (running) return
        backup = null
        sent = false
        reopening = false
        ui = ResetUi.Idle
    }

    fun confirm() {
        val capture = ui == ResetUi.Confirm
        if (!capture && ui != ResetUi.Captured) return
        if (d.permission != null) return fail(UiText.res(R.string.reset_failure_no_permission))
        if (epoch != d.connectionEpoch) return fail(UiText.res(R.string.reset_failure_no_dac))
        if (!enabled || d.sender.busy || d.abBypassed)
            return fail(UiText.res(R.string.reset_failure_busy_nothing_sent))
        ui = ResetUi.Running(if (capture) ResetUi.Step.COPY else ResetUi.Step.SEND)
        d.actions.run {
            try {
                if (capture) {
                    backup = d.hub.reset.captureBackup(expectedEpoch = epoch, explicitUserAction = true)
                    ui = ResetUi.Captured
                } else {
                    val copy = requireNotNull(backup)
                    val result = d.hub.reset.factoryClear(copy, expectedEpoch = epoch, explicitUserAction = true,
                        manual = needsReplug)
                    sent = copy.resetSent
                    if (result == ResetState.AwaitingReplug) ui = ResetUi.Running(ResetUi.Step.REPLUG)
                    observe(d.hub.uiState.value)
                }
            } catch (e: Exception) {
                sent = backup?.resetSent == true
                fail(when {
                    sent -> afterResetFailure()
                    e is UnconfirmedBackupSavedException -> UiText.res(R.string.reset_failure_copy_unconfirmed)
                    e is BackupSaveException -> UiText.res(R.string.reset_failure_copy_unsaved)
                    e is InexactBackupException -> UiText.res(R.string.reset_failure_copy_inexact)
                    else -> beforeResetFailure(d.hub.uiState.value, SessionFailure.from(e))
                })
            }
        }
    }

    private fun beforeResetFailure(state: SessionUiState, failure: SessionFailure?): UiText = when {
        state.hub is HubState.NeedsPermission || failure?.code == FailureCode.PERMISSION_REQUIRED ->
            UiText.res(R.string.reset_failure_no_permission)
        state.hub !is HubState.Connected || failure?.code in setOf(FailureCode.LINK_CLOSED, FailureCode.EPOCH_MISMATCH) ->
            UiText.res(R.string.reset_failure_no_dac)
        else -> failure?.text() ?: UiText.res(R.string.reset_failure_busy_nothing_sent)
    }

    private fun afterResetFailure() = UiText.res(
        if (needsReplug && backup?.comparisonStarted != true) R.string.reset_failure_not_replugged
        else R.string.reset_failure_read_after)

    fun restore() {
        val copy = backup ?: return
        if ((!sent && !reopening) || (ui !is ResetUi.Result && ui !is ResetUi.Failed)) return
        val current = d.hub.uiState.value
        if (needsReplug && !copy.comparisonStarted)
            return fail(UiText.res(R.string.reset_failure_not_replugged_kept))
        if ((current.hub as? HubState.Connected)?.epoch != epoch)
            return fail(UiText.res(R.string.reset_failure_not_connected_kept))
        if (current.reset !is ResetState.ReadyToRestore) return fail(FailureCode.FINGERPRINT_MISMATCH.text())
        if (d.sender.busy || d.abBypassed || current.busy != null)
            return fail(UiText.res(R.string.reset_failure_busy_kept))
        ui = ResetUi.Restoring
        d.actions.run {
            try {
                val result = d.hub.reset.restore(copy, expectedEpoch = epoch, explicitUserAction = true)
                ui = ResetUi.Restored(result.lines, result.ok)
            } catch (e: Exception) {
                val state = d.hub.uiState.value
                fail(when {
                    (state.hub as? HubState.Connected)?.epoch != epoch ->
                        UiText.res(R.string.reset_failure_not_connected_kept)
                    state.reset is ResetState.ReadyToRestore -> UiText.res(R.string.reset_failure_busy_kept)
                    else -> SessionFailure.from(e).text()
                })
            }
        }
    }

    private fun fail(reason: UiText) {
        val state = d.hub.uiState.value
        val canRestore = (sent || reopening) && backup != null && state.reset is ResetState.ReadyToRestore &&
            (state.hub as? HubState.Connected)?.epoch == epoch
        ui = ResetUi.Failed(reason, sent, canRestore, file.takeIf { backup != null })
    }

    internal fun observe(next: SessionUiState) {
        if (ui == ResetUi.Confirm && epoch != d.connectionEpoch) {
            fail(beforeResetFailure(next, next.failure))
            return
        }
        val copy = backup ?: return
        if (ui == ResetUi.Restoring || ui is ResetUi.Restored) return
        sent = copy.resetSent
        if (running && next.reset == ResetState.AwaitingReplug && next.hub is HubState.Connecting)
            ui = ResetUi.Running(ResetUi.Step.READ)
        when (val state = next.reset) {
            is ResetState.ReadyToRestore -> {
                val connection = next.hub as? HubState.Connected ?: return
                if (running || ui is ResetUi.Failed && epoch != connection.epoch) {
                    epoch = connection.epoch
                    ui = ResetUi.Result(state.changes, null, file)
                }
            }
            ResetState.Invalidated -> when {
                ui is ResetUi.Result || (ui as? ResetUi.Failed)?.canRestore == true ->
                    fail(if (next.busy != null && (next.hub as? HubState.Connected)?.epoch == epoch)
                        FailureCode.FINGERPRINT_MISMATCH.text() else UiText.res(R.string.reset_failure_not_connected_kept))
                running || ui == ResetUi.Captured ->
                    fail(if (sent || reopening) afterResetFailure() else beforeResetFailure(next, next.failure))
            }
            else -> Unit
        }
    }
}
