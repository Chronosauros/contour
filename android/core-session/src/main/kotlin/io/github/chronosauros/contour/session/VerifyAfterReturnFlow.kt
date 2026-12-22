package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job

internal sealed interface ReturnDecision {
    data object Unchanged : ReturnDecision
    class Await(val missing: Boolean) : ReturnDecision
    class NeedsPermission(val endpoint: AttachedEndpoint) : ReturnDecision
    data object ReturnedDuringTx : ReturnDecision
    class Verify(val candidate: Candidate, val binding: Families.Binding) : ReturnDecision
    class Reject(val reason: String) : ReturnDecision
}

/** Selection excludes pre-existing Bluetooth endpoints. Physical absence uses the full bus. */
internal class ReturnSnapshot(
    val next: Selection,
    val target: Candidate?,
    val originalPresent: Boolean,
    val recordPresent: Boolean,
    val overlay: RuntimeDeviceOverlay,
)

/** Lifetime extends beyond the old physical handle. Only the matching new guard may transmit. */
internal class PendingReturn(
    val previous: Connection,
    val departure: Departure.Planned,
    startedAtMs: Long,
    private val ignoredBluetooth: Set<PhysicalEndpointId>,
    val reset: ResetFlow?,
    val manual: Boolean = false,
) {
    val result = CompletableDeferred<VerificationResult>()
    var timer: Job? = null
    var sawMissing = false
        private set
    private var detaches = 0
    private var attaches = 0
    private var absent = false

    fun missing() {
        if (!absent) detaches++
        absent = true
        sawMissing = true
    }

    fun returned() {
        if (absent) attaches++
        absent = false
    }

    fun evidence() = ReplugEvidence(0, detaches, 0, attaches, sawMissing)

    var transmitted = false
        private set
    var plan: WritePlan.Ready? = null
        private set

    fun markTransmitted(connection: Connection, plan: WritePlan.Ready?) {
        check(previous === connection && !transmitted)
        this.plan = plan
        transmitted = true
    }

    fun timeout(hub: HubState): VerificationResult.NotConfirmed {
        val permission = (hub as? HubState.AwaitingReturn)?.needsPermission != null
        return VerificationResult.NotConfirmed("No unambiguous return in time",
            if (permission) NotConfirmedKind.PERMISSION else NotConfirmedKind.TIMEOUT,
            (departure.withinMs / 1000).coerceAtLeast(1))
    }

    // A USB mode switch can enumerate the DAC while the cable is still connected.
    var startedAtMs = startedAtMs
        private set
    var confirmed: PhysicalEndpointId? = null
        private set
    fun confirm(id: PhysicalEndpointId, nowMs: Long) {
        check(manual && sawMissing && transmitted && confirmed == null)
        confirmed = id
        startedAtMs = nowMs
    }

    fun expired(nowMs: Long) = (!manual || confirmed != null) &&
        nowMs - startedAtMs !in 0L until departure.withinMs.toLong()

    fun snapshot(
        endpoints: List<AttachedEndpoint>, selection: EndpointSelection, target: Candidate?,
    ): ReturnSnapshot {
        val next = selection.choose(endpoints.filterNot {
            it.transport == TransportKind.BT_RFCOMM && it.id in ignoredBluetooth
        })
        val overlay = selection.overlay.value
        val id = previous.unit.recordId
        return ReturnSnapshot(next, target,
            originalPresent = endpoints.any { it.id == previous.candidate.endpoint.id },
            recordPresent = overlay.catalog.entry(id) != null || overlay.record(id, false) != null,
            overlay = overlay)
    }

    /** Pure decision in priority order. Only the hub may record evidence or open a link. */
    fun decide(snapshot: ReturnSnapshot, nowMs: Long): ReturnDecision {
        val next = snapshot.next
        return when {
            !snapshot.recordPresent -> ReturnDecision.Reject("Device removed")
            expired(nowMs) -> ReturnDecision.Reject("Return window expired")
            next is Selection.Ambiguous -> ReturnDecision.Reject("Multiple possible devices")
            transmitted && snapshot.target != null ->
                if (next == snapshot.target) ReturnDecision.Unchanged
                else ReturnDecision.Reject("Device changed during verification")
            next is Selection.None -> ReturnDecision.Await(missing = !snapshot.originalPresent)
            next is Selection.Permission -> ReturnDecision.NeedsPermission(next.endpoint)
            next is Candidate -> decideCandidate(next, snapshot.overlay)
            else -> error("Unknown selection")
        }
    }

    private fun decideCandidate(next: Candidate, overlay: RuntimeDeviceOverlay): ReturnDecision {
        val different = "A different device returned"
        if (next.entry.id != previous.unit.recordId) return ReturnDecision.Reject(different)
        if (!next.endpoint.permitted) return ReturnDecision.NeedsPermission(next.endpoint)
        if (isOriginal(next)) return ReturnDecision.Unchanged

        // The same record is already loaded. Bind its declared route using only the new serial.
        val bound = next.bind(overlay)
        if (!matches(next, bound.unit)) return ReturnDecision.Reject(different)
        if (reset != null && !sawMissing)
            return if (manual) ReturnDecision.Await(missing = false) else ReturnDecision.Reject(different)
        return if (transmitted) ReturnDecision.Verify(next, bound) else ReturnDecision.ReturnedDuringTx
    }

    private fun isOriginal(candidate: Candidate): Boolean {
        val old = previous.candidate
        return !sawMissing && candidate.endpoint.id == old.endpoint.id &&
            candidate.entry.id == old.entry.id && candidate.usb == old.usb &&
            (compatible(candidate) || old.endpoint.serial.isNullOrBlank() && old.endpoint.localUnitKey == candidate.endpoint.localUnitKey)
    }

    private fun compatible(candidate: Candidate): Boolean {
        val before = previous.candidate.endpoint
        val after = candidate.endpoint
        if (before.serial?.takeUnless { it.isBlank() } != after.serial?.takeUnless { it.isBlank() })
            return false
        if (before.localUnitKey != null && after.localUnitKey != null && before.localUnitKey != after.localUnitKey)
            return false
        return true
    }

    fun matches(candidate: Candidate, unit: UnitIdentity): Boolean =
        compatible(candidate) && departure.returnsAs.any {
            it.recordId == unit.recordId && unit.routeId in it.routeIds &&
                (it.usbIds.isEmpty() || candidate.usb?.let { usb -> usb.vid to usb.pid } in it.usbIds)
        }
}

internal object VerifyAfterReturnFlow {
    suspend fun verify(pending: PendingReturn, returned: Connection): VerificationResult {
        val previous = pending.previous
        check(pending.transmitted && returned.epoch == previous.epoch + 1)
        check(pending.matches(returned.candidate, returned.unit))
        val guard = returned.guard
        val plan = pending.plan ?: return guard.verifySettingAfterReturn(previous.guard)
        if (previous.guard.hasReturnVerifier) return guard.verifyAfterReturn(previous.guard, plan)

        val read = guard.session.readState()
        val compared = when {
            read.unit != returned.unit -> VerificationResult.NotConfirmed("Unexpected unit after return")
            read.activeSlot != plan.slot || read.fingerprint != plan.fingerprint ->
                VerificationResult.Mismatch("Slot or profile differs after return", read)
            else -> guard.session.verifyWrite(plan, read)
        }
        return guard.confirmation(compared, previous.guard)
    }
}

internal fun VerificationResult.readBack(): DacState? = when (this) {
    is VerificationResult.Verified -> state
    is VerificationResult.Mismatch -> readBack
    else -> null
}
