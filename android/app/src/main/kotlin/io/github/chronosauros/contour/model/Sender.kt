package io.github.chronosauros.contour.model

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DeviceFit
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.usb.DeviceController
import io.github.chronosauros.contour.usb.DacSnapshot
import io.github.chronosauros.contour.usb.Link
import io.github.chronosauros.contour.usb.SendOutcome
import io.github.chronosauros.contour.usb.UsbLog
import io.github.chronosauros.contour.usb.refused
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One profile's answer to "does the DAC hold its SAVED version": good while the SAVED version is the same object ([AppModel.savedEqKey]) and nothing else of the
 * profile that a device plan could read (its texts, the archive flag) has changed. Only [Profile.updatedAt] is left out: it moves with every edit of the working copy.
 */
internal class SavedMatch(private val eq: Any, private val p: Profile, val on: Boolean) {
    fun stands(eq: Any, p: Profile): Boolean = this.eq === eq && (this.p === p ||
        (this.p.name == p.name && this.p.subtitle == p.subtitle && this.p.icon == p.icon && this.p.archived == p.archived))
}

/**
 * Library badges follow the saved curve, not Tune's working copy. A read belongs only to the active destination. [cache] (by profile id, for this one
 * [snapshot]) keeps each profile's answer: without it every profile of the library was planned for the DAC again on each step of a drag on EQ.
 */
internal fun savedOnDacIds(model: AppModel, snapshot: DacSnapshot?, connected: Boolean,
    destinationActive: Boolean, pendingId: String?, cache: MutableMap<String, SavedMatch>? = null,
    holds: (DacSnapshot, Profile) -> Boolean = { s, p -> s.matches(p) }): Set<String> {
    if (!connected || !destinationActive || snapshot == null) return emptySet()
    return model.profiles.filter { p ->
        if (p.id == pendingId) return@filter false
        if (cache == null) return@filter holds(snapshot, model.savedProfile(p))
        val eq = model.savedEqKey(p)
        val kept = cache[p.id]
        if (kept != null && kept.stands(eq, p)) kept.on
        else holds(snapshot, model.savedProfile(p)).also { cache[p.id] = SavedMatch(eq, p, it) }
    }.map { it.id }.toSet()
}

/**
 * Sending and matching: which profile the DAC holds (its plan produces exactly the registers read back) and
 * the one send the app makes, started by HOLD TO SEND. Every send is an explicit user gesture.
 */
class Sender(private val model: AppModel, private val device: DeviceController, private val scope: CoroutineScope,
    private val abScope: CoroutineScope = scope) {
    /** Profile id being sent by HOLD TO SEND. */
    var sendingId by mutableStateOf<String?>(null)
        private set
    /** How far the running send is, 0..1: the HID frames done out of those planned (the fill of SAVING TO DAC). Only grows during one send. */
    var sendProgress by mutableStateOf(0f)
        private set
    /** Profile id of the last failed send and its reason (FAILED - HOLD TO RETRY; tap = details). */
    var failedId by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf<UiText?>(null)
        private set
    /** The failed send ended at SAVE and could not be proven in time ([SendOutcome.notConfirmed]). */
    private var failureNotConfirmed = false
    private var failedProfile by mutableStateOf<Profile?>(null, referentialEqualityPolicy())
    /** A failed return to A needs a warning even off Tune or after another profile is selected. */
    val abRestoreFailure: UiText? get() = model.abRestoreFailure
    fun dismissAbRestoreFailure() { model.abRestoreFailure = null }

    private val cache = HashMap<String, Pair<Profile, Boolean>>()
    private var cacheSnapshot: Any? = null
    /** [DeviceController.simplifiedRecords] when the caches were filled: a record of a simplified send written after the read-back changes the answers. */
    private var cacheRecords = -1

    /** [AppModel.touches] at the last read or send of the cable: the DUSK-SP foot names its preset until the person touches the EQ after it ([presetFoot]). */
    private var footTouches = 0

    init {
        // eager, so a pick in the Library made while Tune is not composed still counts. The baseline moves when a read shows another cable state (connect, a preset choice, a send that changed the bank)
        // and when a send is verified ([send]); a background read of the same state does not take the foot back from HOLD TO SEND.
        scope.launch { snapshotFlow { (device.snapshot?.familyState as? FamilyState.Dusk)?.describe() }.collect { footTouches = model.touches } }
    }

    /**
     * The foot button of the DUSK-SP when it is not a send control: the cable's active preset in capitals (CUSTOM EQ, DUSK-DEFAULT, ...), shown while the cable is connected and nothing was picked, imported or edited
     * since its last read or send (a preset chosen on the DAC page is a read, so it shows at once; a verified send ends in a read, so it reads CUSTOM EQ). Null for every other DAC, for a cable not read, after a
     * touch (HOLD TO SEND then) and after a failed send of [p] (FAILED - HOLD TO RETRY).
     */
    fun presetFoot(p: Profile): String? {
        val dusk = device.snapshot?.familyState as? FamilyState.Dusk ?: return null
        if (device.link != Link.CONNECTED || model.touches != footTouches || failedFor(p)) return null
        return dusk.footLabel
    }

    /** MAX VOLUME needs the linked profile: distinct preamps can both read back at the register floor. */
    val onDacId: String? get() {
        val s = device.snapshot ?: return null
        val content = device.contentOf(s) ?: return null
        content.slot?.let(device::linkOf)?.let { (id, fingerprint) ->
            val p = if (fingerprint == content.fingerprint) model.byId(id) else null
            if (p != null) {
                // An unsent edit must not redirect a trim resend to a matching twin.
                return id.takeIf { matchesSnapshot(p) || matchesSnapshot(model.savedProfile(p)) }
            }
        }
        return model.profiles.singleOrNull { matchesSnapshot(it) }?.id
    }

    /** A/B keeps its existing first-match eligibility, independently of the trim resend. */
    private val abMatchId: String? by derivedStateOf {
        val s = device.snapshot ?: return@derivedStateOf null
        val records = device.simplifiedRecords
        if (cacheSnapshot !== s || cacheRecords != records) {
            cache.clear()
            cacheSnapshot = s
            cacheRecords = records
        }
        model.profiles.firstOrNull { p ->
            val c = cache[p.id]
            if (c != null && c.first === p) c.second else device.holdsProfile(s, p).also { cache[p.id] = p to it }
        }?.id
    }

    /** The chosen destination holds [p]. Not [abMatchId] == p.id: the library can have twins with the same
     * registers, and the first of them would take ON DAC from the profile on screen. */
    fun isOnDac(p: Profile): Boolean = device.destinationActive && matchesSnapshot(p)

    /** MAX VOLUME follows the slot read from the DAC even when another destination is selected. */
    internal fun matchesSnapshot(p: Profile): Boolean {
        val s = device.snapshot ?: return false
        val records = device.simplifiedRecords
        if (cacheSnapshot !== s || cacheRecords != records) {
            cache.clear()
            cacheSnapshot = s
            cacheRecords = records
        }
        val c = cache[p.id]
        return if (c != null && c.first === p) c.second else device.holdsProfile(s, p).also { cache[p.id] = p to it }
    }

    /** What the DAC plays for a profile ON DAC after a simplified send: the [bands] it holds and how they differ from the profile ([DeviceFit.Simplification]). */
    class OnDacSimplified(val bands: List<Band>, val info: DeviceFit.Simplification)
    private val simplifiedCache = HashMap<String, Pair<Profile, OnDacSimplified?>>()
    private var simplifiedSnapshot: Any? = null
    private var simplifiedRecordsSeen = -1

    /**
     * EQ simplified for [p] ON DAC: what the DAC plays instead of [p] and how far it is from it, or null (the DAC holds [p] as it is, or does not hold it). [p] is the profile as its ON DAC
     * was matched: [AppModel.savedProfile] for a library row, the working copy on Tune. One answer is kept per DAC read, record change and profile object (the screens ask on every composition).
     */
    fun simplifiedOnDac(p: Profile): OnDacSimplified? {
        val s = device.snapshot ?: return null
        if (device.link != Link.CONNECTED) return null
        val records = device.simplifiedRecords
        if (simplifiedSnapshot !== s || simplifiedRecordsSeen != records) {
            simplifiedCache.clear()
            simplifiedSnapshot = s
            simplifiedRecordsSeen = records
        }
        // the same bands list = the same EQ: [AppModel.savedProfile] is a new copy on each call, over the bands of the SAVED version
        simplifiedCache[p.id]?.let { (q, v) -> if (q.bands === p.bands && q.preampDb == p.preampDb) return v }
        val held = device.simplifiedHeld(s, p) ?: device.chosenSlot?.let { device.simplifiedInSlot(it, p) }
        val value = held?.let { v -> DeviceFit.simplification(p, v, device.protocol.shelfForm)?.let { OnDacSimplified(v.bands.filter { it.enabled }, it) } }
        simplifiedCache[p.id] = p to value
        return value
    }

    /** Library "ON DAC" badges: the profiles whose SAVED curve the DAC holds (only for the active destination). */
    private val savedCache = HashMap<String, SavedMatch>()
    private var savedSnapshot: Any? = null
    private var savedRecords = -1
    val savedOnDacIds: Set<String> by derivedStateOf {
        val s = device.snapshot
        val records = device.simplifiedRecords
        if (savedSnapshot !== s || savedRecords != records) {
            savedCache.clear()
            savedSnapshot = s
            savedRecords = records
        }
        savedOnDacIds(model, s, device.link == Link.CONNECTED, device.destinationActive, null, savedCache, device::holdsProfile)
    }

    private var abJob by mutableStateOf<Job?>(null)
    var abBusy by mutableStateOf(false)
        private set
    private var abProfile: Profile? = null
    private var foreground = true
    val bypassed: Boolean get() = device.abBypassed

    val busy: Boolean get() = device.busy || sendingId != null || abBusy

    fun canAb(p: Profile): Boolean = device.protocol.supportsAb && device.link == Link.CONNECTED && abMatchId == p.id

    fun toggleAb(p: Profile) {
        if (!foreground || busy || !canAb(p)) return
        abProfile = p
        failedId = null
        abBusy = true
        abJob = abScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (bypassed) restoreAb() else {
                    val r = device.switchAb(true)
                    if (!r.verified) fail(p, r)
                }
            } finally {
                if (abJob === currentCoroutineContext()[Job]) abBusy = false
            }
        }
        abJob?.start()
    }

    private suspend fun restoreAb(): Boolean {
        if (!bypassed) return true // detach resets B without writing to a replacement device
        val r = device.switchAb(false)
        model.abRestoreFailure = if (r.verified) null else r.reason ?: UiText.res(R.string.send_reason_unknown)
        if (!r.verified) abProfile?.let { fail(it, r) }
        return r.verified
    }

    /** Join an in-flight switch, restore A through RAM, then navigate/edit/send. Never cancel a USB write. */
    fun leaveAb(after: (Boolean) -> Unit = {}): Job? {
        val previous = abJob
        if (!bypassed && previous?.isActive != true) { after(true); return null }
        abBusy = true
        val job = abScope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                after(restoreAb())
            } finally {
                if (abJob === currentCoroutineContext()[Job]) abBusy = false
            }
        }
        abJob = job
        job.start()
        return job
    }

    fun onResume() { foreground = true }
    fun onStop() { foreground = false; leaveAb() }

    /** HOLD TO SEND: writes a snapshot of [p], reads it back and compares. */
    fun send(p: Profile) {
        if (busy) return fail(p, refused(R.string.reason_dac_busy, "DAC BUSY"))
        val epoch = device.connectionEpoch
        sendingId = p.id
        sendProgress = 0f
        failedId = null
        leaveAb { restored ->
            scope.launch {
                if (epoch != device.connectionEpoch) {
                    sendingId = null
                    return@launch fail(p, refused(R.string.reason_dac_detached, "DAC DETACHED"))
                }
                if (!restored) {
                    sendingId = null
                    return@launch
                }
                // The write reports from the USB thread; the state is only touched on the main one.
                val r: SendOutcome = device.send(p) { f -> scope.launch { sendProgress = maxOf(sendProgress, f.coerceIn(0f, 1f)) } }
                if (r.verified) {
                    dismissAbRestoreFailure()
                    sendProgress = 1f
                    footTouches = model.touches // the DUSK-SP foot names the cable's preset again (CUSTOM EQ) until the EQ is touched
                    model.markSent(p)
                    if (r.simplified) model.notice = Notice(UiText.res(R.string.send_eq_simplified)) // EQ simplified: the DAC holds the closest bands it takes, the library profile is as it was
                    delay(PROGRESS_SETTLE_MS) // the fill reaches the end before the button turns ON DAC
                    sendingId = null
                } else {
                    sendingId = null
                    fail(p, r)
                }
            }
        }
    }

    private fun fail(p: Profile, outcome: SendOutcome) {
        failedProfile = p
        failedId = p.id
        failure = outcome.reason ?: UiText.res(R.string.send_reason_unknown)
        failureNotConfirmed = outcome.notConfirmed
        UsbLog.line("HOLD TO SEND failed: ${outcome.log ?: "UNKNOWN"}")
    }

    /**
     * FAILED - HOLD TO RETRY applies to [p] until it is edited. A send that ended NOT VERIFIED (the DAC took longer to come back than the wait, e.g. while the system's
     * USB permission dialog was open) stops failing once a read of the DAC shows exactly [p]; a read-back that does not match leaves it failed.
     */
    fun failedFor(p: Profile): Boolean = failedId == p.id && failedProfile === p && !(failureNotConfirmed && isOnDac(p))

    private companion object {
        const val PROGRESS_SETTLE_MS = 250L
    }
}
