package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlinx.serialization.Serializable

@Serializable
enum class PendingKind { PROFILE, SETTING }

@Serializable
data class PendingRoute(val id: String, val usbIds: Set<Long> = emptySet()) {
    internal fun accepts(unit: UnitIdentity, endpoint: AttachedEndpoint): Boolean {
        if (unit.routeId != id) return false
        if (usbIds.isEmpty()) return true
        return usbKey(endpoint.vid ?: return false, endpoint.pid ?: return false) in usbIds
    }
}

/** A comparison target only. Neither commands nor system handles belong on disk. */
@Serializable
data class PendingWriteRecord(
    val recordId: String,
    val routeId: String,
    val slot: Int?,
    val expectedFingerprint: String,
    val kind: PendingKind,
    val startedAtMs: Long,
    val returnWithinMs: Int,
    val settingId: String? = null,
    val settingValue: Int? = null,
    val localUnitKey: String? = null,
    val requiresKey: Boolean = false,
    val returnsAs: Set<PendingRoute> = setOf(PendingRoute(routeId)),
    // Older intents have no evidence of support. Only ancillary queries may be absent.
    val answeredOptional: Set<String> = emptySet(),
) {
    override fun toString() = "PendingWriteRecord($recordId, $routeId, $slot, $kind)"
}

/** Single-writer local storage. write must commit atomically before returning, or throw. */
interface JournalStore {
    fun read(): PendingWriteRecord?
    fun write(record: PendingWriteRecord)
    fun clear()
}

private fun usbKey(vid: Int, pid: Int) = (vid.toLong() shl 16) or pid.toLong()

class PendingWriteJournal(private val store: JournalStore, private val clock: Clock) {
    internal fun begin(
        connection: Connection,
        expected: ExpectedState,
        departure: Departure.Planned?,
        settingId: String? = null,
        settingValue: Int? = null,
    ) {
        val unit = connection.unit
        val endpoint = connection.candidate.endpoint
        val usb = connection.candidate.usb
        val routes = departure?.returnsAs?.flatMap { matcher ->
            val ids = matcher.usbIds.map { (vid, pid) -> usbKey(vid, pid) }.toSet()
            matcher.routeIds.map { PendingRoute(it, ids) }
        }?.toSet() ?: setOf(PendingRoute(unit.routeId, setOfNotNull(usb?.let { usbKey(it.vid, it.pid) })))
        store.write(PendingWriteRecord(
            unit.recordId, unit.routeId, expected.slot, expected.fingerprint,
            if (settingId == null) PendingKind.PROFILE else PendingKind.SETTING,
            clock.nowMs(), departure?.withinMs ?: connection.binding.device.record.timing.returnWithinMs,
            settingId, settingValue, endpoint.localUnitKey, !endpoint.serial.isNullOrBlank(), routes,
            answeredOptional = connection.guard.readbackEvidence.answeredOptional,
        ))
    }

    /** A write still to be compared with the next read, which then has to be complete. */
    internal val open get() = store.read() != null

    internal fun finish() = store.clear()

    internal fun ambiguousReturn(): VerificationResult? {
        if (store.read() == null) return null
        finish()
        return VerificationResult.NotConfirmed("Multiple possible devices on restart")
    }

    /** Called only for a unique cold read. It never has access to a guard or link. */
    fun reconcileOnColdRead(
        state: DacState, endpoint: AttachedEndpoint, evidence: ReadbackEvidence? = null,
    ): VerificationResult? = reconcile(state.unit, endpoint, state, evidence)

    /** A required GET can time out before there is a state to compare. */
    internal fun silentColdRead(unit: UnitIdentity, endpoint: AttachedEndpoint): VerificationResult? =
        reconcile(unit, endpoint, null, null)

    private fun reconcile(
        unit: UnitIdentity, endpoint: AttachedEndpoint, state: DacState?, evidence: ReadbackEvidence?,
    ): VerificationResult? {
        val saved = store.read() ?: return null
        val elapsed = clock.nowMs() - saved.startedAtMs
        val result = when {
            elapsed < 0 || elapsed >= saved.returnWithinMs ->
                VerificationResult.NotConfirmed("Write confirmation expired")
            saved.recordId != unit.recordId || saved.returnsAs.none { it.accepts(unit, endpoint) } ||
                saved.localUnitKey != endpoint.localUnitKey || saved.requiresKey && saved.localUnitKey == null ->
                VerificationResult.NotConfirmed("Cannot identify the previous device")
            state == null || evidence?.silent(saved.answeredOptional, saved.settingId) == true ->
                VerificationResult.NotConfirmed("Missing readback reply", NotConfirmedKind.SILENT)
            saved.kind == PendingKind.SETTING && saved.slot != null && state.activeSlot == null ->
                VerificationResult.NotConfirmed("Slot unavailable")
            saved.slot != state.activeSlot?.index || state.activeSlot?.kind == SlotKind.BYPASS ||
                state.activeSlot?.kind == SlotKind.STOCK && saved.kind != PendingKind.SETTING ->
                VerificationResult.Mismatch("Slot differs", state)
            saved.kind == PendingKind.SETTING -> {
                val id = saved.settingId
                val value = saved.settingValue
                when {
                    id == null || value == null || saved.expectedFingerprint != WriteGuard.settingFingerprint(id, value)
                        || id !in state.settings -> VerificationResult.NotConfirmed("Setting unavailable")
                    state.settings[id] != value -> VerificationResult.Mismatch("Setting differs", state)
                    else -> VerificationResult.Verified(state)
                }
            }
            saved.expectedFingerprint != state.fingerprint -> VerificationResult.Mismatch("Profile differs", state)
            else -> VerificationResult.Verified(state)
        }
        finish()
        return result
    }
}
