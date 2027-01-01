package io.github.chronosauros.contour.model

import androidx.compose.runtime.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.text
import kotlinx.coroutines.*

internal class SendRejected(val rejection: SendResult.Rejected) : IllegalArgumentException("Invalid profile")

internal suspend fun SendResult.verdict(current: DacState): VerificationResult = when (this) {
    is SendResult.AwaitingReturn -> awaitVerification()
    is SendResult.Completed -> verification
    is SendResult.Rejected -> throw SendRejected(this)
    SendResult.SkippedIdentical -> VerificationResult.Verified(current)
}

/** All jobs belong to the process. A navigation callback can wait for A without cancelling B. */
class Sender internal constructor(private val model: AppModel, private val device: AppSession,
                                  private val scope: CoroutineScope) {
    var sendingId by mutableStateOf<String?>(null)
        private set
    private var timer: SendTimer? = null
    /** The DAC confirmed the running send. Observable, unlike [sendProgress]. */
    var confirmed by mutableStateOf(false)
        private set
    /** Read once per frame while [sendingId] is set. Full only once the DAC has [confirmed] the send. */
    val sendProgress get() = if (confirmed) 1f else timer?.fill ?: 0f
    internal fun waitForPerson(waiting: Boolean) { timer?.waitForPerson(waiting) }
    var failedId by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf<UiText?>(null)
        private set
    private var failedProfile by mutableStateOf<Profile?>(null, referentialEqualityPolicy())
    private var uncertain = false
    val abRestoreFailure get() = model.abRestoreFailure
    fun dismissAbRestoreFailure() { model.abRestoreFailure = null }
    private var footTouches by mutableIntStateOf(0)
    internal fun presetRead() { footTouches = model.touches }
    fun presetFoot(p: Profile) = device.presetLabel?.takeIf { model.touches == footTouches && !failedFor(p) }
    fun failedFor(p: Profile) = failedId == p.id && failedProfile === p && !(uncertain && isOnDac(p))
    private fun fail(p: Profile, text: UiText, notConfirmed: Boolean = false) {
        failedProfile = p
        failedId = p.id
        failure = text
        uncertain = notConfirmed
    }

    private val profiles get() = device.profiles
    // A published preset can be playing even when the only send destination is Custom.
    fun isOnDac(p: Profile): Boolean = device.snapshot?.let {
        (device.destinationActive || it.publishedPreset) && profiles.holds(it, p)
    } == true

    val onDacIds by derivedStateOf {
        model.profiles.filter(::isOnDac).map { it.id }.toSet()
    }

    class OnDacSimplified(val bands: List<Band>, val info: DeviceFit.Simplification)
    fun simplifiedOnDac(p: Profile): OnDacSimplified? {
        val s = device.snapshot ?: return null
        val fit = profiles.fitted(s, p) ?: return null
        return DeviceFit.simplification(p, fit, s.target.dsp)?.let {
            OnDacSimplified(fit.bands.filter { row -> row.enabled }, it)
        }
    }

    /** At the register floor two different preamps can both match. Prefer the verified link. */
    internal fun trimSource(s: DacRead): Profile? {
        // After B the read can be B or a mix of A and B: only an EQ the person sends may be saved then.
        if (device.hub.unsavedRam) return null
        val linked = profiles.link(s)?.let(model::byId)
        if (linked != null) return listOf(linked, model.savedProfile(linked)).firstOrNull { profiles.holds(s, it) }
        return model.profiles.singleOrNull { profiles.holds(s, it) } ?: s.importProfile?.takeIf { profiles.holds(s, it) }
    }

    private var abJob: Job? = null
    var abBusy by mutableStateOf(false)
        private set
    private var foreground = true
    val bypassed get() = device.abBypassed
    val busy get() = device.busy
    fun canAb(p: Profile) = device.caps?.abMode == AbMode.RAM && isOnDac(p)

    private fun abError(e: Exception, epoch: Long): UiText =
        if ((device.hub.state.value as? HubState.Connected)?.epoch != epoch || e is LinkClosedException)
            UiText.res(R.string.reason_dac_detached)
        else SessionFailure.from(e).text(device.abDeviceName)

    fun toggleAb(p: Profile) {
        if (!foreground || busy || !canAb(p)) return
        if (bypassed) { leaveAb(); return }
        val epoch = device.connectionEpoch
        abBusy = true
        failedId = null
        abJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                device.hub.ab.switchRam(true, expectedEpoch = epoch, explicitUserAction = true)
            } catch (e: Exception) {
                fail(p, abError(e, epoch))
            } finally {
                device.present()
                if (abJob === currentCoroutineContext().job) abBusy = false
            }
        }.also { abJob = it; it.start() }
    }

    fun leaveAb(after: (Boolean) -> Unit = {}): Job? {
        val previous = abJob
        if (device.state.ab !is AbState.Active && previous?.isActive != true) {
            after(device.state.ab != AbState.NeedsRead)
            return null
        }
        val epoch = device.connectionEpoch
        abBusy = true
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val restored = try {
                previous?.join()
                device.hub.ab.exit(expectedEpoch = epoch, explicitUserAction = true)
                check((device.hub.state.value as? HubState.Connected)?.epoch == epoch &&
                    device.hub.uiState.value.ab == AbState.Idle)
                dismissAbRestoreFailure()
                true
            } catch (e: Exception) {
                model.abRestoreFailure = abError(e, epoch)
                false
            } finally {
                device.present()
                if (abJob === currentCoroutineContext().job) abBusy = false
            }
            after(restored)
        }
        abJob = job
        job.start()
        return job
    }

    fun onResume() { foreground = true }
    fun onStop() { foreground = false; leaveAb() }

    /** Capture the displayed bank before waiting for A or fitting on a worker. */
    fun send(p: Profile) {
        if (busy) return fail(p, UiText.res(R.string.reason_dac_busy))
        if (device.link == Link.NO_DAC) return fail(p, UiText.res(R.string.reason_no_dac))
        if (device.readOnly) return fail(p, FailureCode.READ_ONLY_TRANSPORT.text())
        val s = device.snapshot ?: return fail(p, FailureCode.LINK_CLOSED.text())
        val epoch = device.connectionEpoch
        val index = device.destinationSlot() ?: return fail(p, FailureCode.SLOT_NOT_USER.text())
        sendingId = p.id
        confirmed = false
        timer = SendTimer(device.app.clock, profiles.sendTime(s) ?: FIRST_SEND_MS)
        failedId = null
        leaveAb { restored ->
            if (!restored) {
                timer = null
                sendingId = null
                return@leaveAb fail(p, model.abRestoreFailure ?: SessionFailure(FailureCode.RAM_AB_NOT_PROVEN).text(device.abDeviceName))
            }
            scope.launch {
                try {
                    val result = write(s, p, index, epoch, s.trim)
                    if (result is VerificationResult.Verified) {
                        confirmed = true
                        dismissAbRestoreFailure()
                        presetRead()
                        model.markSent(p)
                        device.compare(force = true)
                        delay(250)
                    } else fail(p, result.text(), result is VerificationResult.NotConfirmed)
                } catch (e: Exception) {
                    fail(p, sendError(e))
                } finally {
                    timer = null
                    sendingId = null
                }
            }
        }
    }

    private fun sendError(e: Exception): UiText {
        if (e is SendRejected) return e.rejection.failure(BusyKind.SEND).text()
        return if (e is IllegalArgumentException && e !is SlotMismatchException) FailureCode.INVALID_PROFILE.text()
        else SessionFailure.from(e).text()
    }

    internal suspend fun write(s: DacRead, p: Profile, index: Int, epoch: Long, cut: Int): VerificationResult {
        val beforeWrite = timer?.elapsedMs ?: 0 // leaving A/B is not part of the usual time
        val saved = profiles.simplified(s, p)
        val out = withContext(device.planner) {
            if (saved != null && s.target.issues(p).isNotEmpty() && s.target.issues(saved).isEmpty())
                DeviceFit.Out.EnabledOnly(saved)
            else DeviceFit.forSend(s.target, p)
        }
        require(out !is DeviceFit.Out.Refused)
        val wire = requireNotNull(s.forSend(out.profile, cut))
        val active = device.hub.state.value as? HubState.Connected
        // The settings may arrive between the two. Only another EQ, slot or volume trim is another target.
        val shown = device.snapshot
        if (active?.epoch != epoch || active.dacState?.sameEq(s.raw) != true || shown?.raw?.sameEq(s.raw) != true ||
            shown.trim != s.trim) throw LinkClosedException("Target changed during fit")
        val revision = device.state.readRevision
        val sent: SendResult
        val verdict = try {
            sent = device.app.send.send(wire, SlotRef(index, SlotKind.USER), expectedEpoch = epoch,
                explicitUserAction = true)
            sent.verdict(s.raw)
        } catch (e: Exception) {
            if (e !is WriteRefusedException && e !is IllegalArgumentException)
                device.interrupted(sendError(e), revision)
            throw e
        }
        if (verdict is VerificationResult.Verified) {
            device.dismissInterruptedSend()
            if (sent !is SendResult.SkippedIdentical)
                timer?.let { profiles.rememberSendTime(s, it.elapsedMs - beforeWrite) }
            val back = verdict.state
            if (s.target.takesVolumeTrim) {
                if (cut != 0) profiles.rememberCut(back, s.target, cut)
                if (cut != s.trim) device.trims.set(s.target, cut)
            }
            device.present()
            val read = device.snapshot?.takeIf { it.raw.sameEq(back) } ?: return verdict
            if (p.id != "dac") {
                profiles.remember(read, p, out.profile, verified = true, uncertain = false)
                if (sent !is SendResult.SkippedIdentical) device.rememberDestination(read)
                if (out is DeviceFit.Out.Simplified) model.notice = Notice(UiText.res(R.string.send_eq_simplified))
                if (device.slotPicker && (device.localNames || device.caps?.slots?.namesMode == NamesMode.APP)) {
                    runCatching { device.hub.slots.rememberName(back, p.name, device.connectionEpoch) }
                        .onFailure { model.notice = Notice(UiText.res(R.string.failure_note_slot_name)) }
                }
            }
            device.compare(force = true)
        } else if (verdict is VerificationResult.NotConfirmed) {
            device.interrupted(verdict.text(), revision)
            profiles.remember(s, p, out.profile, verified = false, uncertain = true)
        }
        return verdict
    }
}
