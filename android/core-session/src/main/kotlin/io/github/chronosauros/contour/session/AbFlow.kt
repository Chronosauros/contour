package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

interface AbOptInStore {
    fun enabled(recordId: String): Boolean
    fun set(recordId: String, enabled: Boolean)
}

class MemoryAbOptInStore : AbOptInStore {
    private val opted = mutableSetOf<String>()
    override fun enabled(recordId: String) = recordId in opted
    override fun set(recordId: String, enabled: Boolean) {
        if (enabled) opted.add(recordId) else opted.remove(recordId)
    }
}

sealed interface AbState {
    data object Idle : AbState
    data class Active(val mode: AbMode, val playingB: Boolean) : AbState
    data object NeedsRead : AbState
}

class AbFlow internal constructor(private val hub: DeviceHub, private val optIn: AbOptInStore) {
    private var reference: DacState? = null
    private var pair: SlotComparison? = null
    private var state: AbState
        get() = hub.ui.value.ab
        set(value) { hub.ui.value = hub.ui.value.copy(ab = value) }

    internal fun disconnected() {
        reference = null
        pair = null
        state = AbState.Idle
    }

    internal fun changed(c: Connection, read: DacState?) {
        if (reference != null && reference != read) {
            disconnected()
            state = AbState.NeedsRead
        } else if (pair != null && pair?.matches(c, read) != true) {
            disconnected()
        } else if (state == AbState.NeedsRead && read != null) state = AbState.Idle
    }

    /** Use the DAC's exact curve, never the editor. No read can prove temporary RAM. */
    suspend fun switchRam(playingB: Boolean, expectedEpoch: Long, explicitUserAction: Boolean): VerificationResult =
        hub.run(expectedEpoch, BusyKind.AB) { c ->
            if (!explicitUserAction) refuse(PLATFORM_BLOCKED)
            if (hub.ui.value.capabilities?.abMode != AbMode.RAM) refuse(RAM_AB_NOT_PROVEN)
            val a = reference ?: c.current?.takeIf { playingB } ?: refuse(SLOT_MISMATCH)
            val bands = a.bands.toList()
            if (playingB == (state as? AbState.Active)?.playingB) refuse(SLOT_MISMATCH)
            val target = if (playingB) bands.flattened() else bands
            val token = hub.token(c, ExpectedState(a.activeSlot?.index, WriteGuard.tempFingerprint(target)),
                explicitUserAction)
            hub.reset.disconnected()
            try {
                val out = c.guard.writeTempRam(token, c.epoch, c.unit, c.candidate.route, target, c.guard.session,
                    comparison = c.current ?: refuse(SLOT_MISMATCH))
                if (!playingB && out.readBack) hub.ram.returned(c)
                currentCoroutineContext().ensureActive()
                reference = a.copy(bands = bands)
                state = AbState.Active(AbMode.RAM, playingB)
                VerificationResult.UnverifiedTempRam.also { hub.ui.verdict(it, BusyKind.AB) }
            } catch (error: Exception) {
                if (hub.runner.epoch == c.epoch) {
                    reference = null
                    state = AbState.NeedsRead
                    hub.forgetRead(c)
                }
                throw error
            }
        }

    suspend fun setSlotOptIn(enabled: Boolean, expectedEpoch: Long, explicitUserAction: Boolean) =
        hub.run(expectedEpoch, BusyKind.AB) { c ->
            if (!explicitUserAction || enabled && hub.ui.value.capabilities?.abMode != AbMode.SLOT_OPT_IN)
                refuse(PLATFORM_BLOCKED)
            if (pair != null) refuse(SLOT_MISMATCH)
            optIn.set(c.unit.recordId, enabled)
        }

    suspend fun prepareSlots(expectedEpoch: Long, explicitUserAction: Boolean, unusedSlotConfirmed: Boolean) =
        hub.run(expectedEpoch, BusyKind.AB) { c ->
            if (hub.ui.value.capabilities?.abMode != AbMode.SLOT_OPT_IN) refuse(PLATFORM_BLOCKED)
            if (pair != null) refuse(TOKEN_USED)
            pair = SlotComparison.prepare(hub, c, c.binding.device.record, optIn, explicitUserAction, unusedSlotConfirmed)
            state = AbState.Active(AbMode.SLOT_OPT_IN, true)
        }

    suspend fun switchSlot(playingB: Boolean, expectedEpoch: Long, explicitUserAction: Boolean) =
        hub.run(expectedEpoch, BusyKind.AB) { c ->
            val active = pair ?: refuse(SLOT_MISMATCH)
            active.switch(hub, c, playingB, explicitUserAction)
            state = AbState.Active(AbMode.SLOT_OPT_IN, playingB)
        }

    suspend fun exit(expectedEpoch: Long, explicitUserAction: Boolean) {
        val active = hub.uiState.value.ab as? AbState.Active ?: return
        if (!explicitUserAction) refuse(PLATFORM_BLOCKED)
        if (active.playingB) {
            if (active.mode == AbMode.RAM) switchRam(false, expectedEpoch, explicitUserAction)
            else switchSlot(false, expectedEpoch, explicitUserAction)
        }
        hub.run(expectedEpoch, BusyKind.AB) {
            if ((state as? AbState.Active)?.playingB == false) disconnected()
        }
    }
}

/** B must be explicitly released by the user AND freshly read as a neutral bank.
 * A non-neutral bank is never erased, even if opt-in survived a device change. */
internal class SlotComparison private constructor(
    private val owner: Connection, private val a: DacState, private val b: DacState, private val optIn: AbOptInStore,
) {
    fun matches(c: Connection, read: DacState?) = owner === c &&
        listOf(a, b).any { it.activeSlot == read?.activeSlot && it.fingerprint == read?.fingerprint }

    suspend fun switch(hub: DeviceHub, c: Connection, playingB: Boolean, explicit: Boolean) {
        if (!matches(c, c.current) || !optIn.enabled(c.unit.recordId)) refuse(SLOT_MISMATCH)
        val target = if (playingB) b else a
        val read = hub.slots.visit(c, requireNotNull(target.activeSlot), explicit)
        if (read.fingerprint != target.fingerprint) refuse(FINGERPRINT_MISMATCH)
    }

    companion object {
        suspend fun prepare(
            hub: DeviceHub, c: Connection, record: DeviceRecord, optIn: AbOptInStore,
            explicit: Boolean, unusedSlotConfirmed: Boolean,
        ): SlotComparison {
            if (!explicit || !unusedSlotConfirmed || !optIn.enabled(c.unit.recordId) ||
                record.ab.mode != AbMode.SLOT_OPT_IN || record.slots.user.size < 3 ||
                record.id != c.unit.recordId || !Families.canVisit(c)) refuse(PLATFORM_BLOCKED)
            val a = c.current ?: refuse(SLOT_MISMATCH)
            val start = a.activeSlot ?: refuse(SLOT_MISMATCH)
            val last = SlotRef(record.slots.user.max(), SlotKind.USER)
            if (start.kind != SlotKind.USER || start == last || a.preampDb == null) refuse(SLOT_MISMATCH)
            val fresh = ReadFlow(hub).read(c, cold = false)
            if (fresh.activeSlot != start || fresh.fingerprint != a.fingerprint) refuse(FINGERPRINT_MISMATCH)
            val blank = hub.slots.visit(c, last, explicit)
            val neutral = blank.bands.isNotEmpty() && blank.bands.all { it.type == FilterType.PEAK && it.gainDb == 0.0 }
            val flat = Profile("ab", "", bands = blank.bands, preampDb = a.preampDb, createdAt = 0, updatedAt = 0)
            val plan = c.guard.session.planWrite(flat, last, blank) as? WritePlan.Ready
            if (!neutral || plan == null || plan.plannedDeparture != null ||
                blank.preampDb != 0.0 && blank.fingerprint != plan.fingerprint) {
                hub.slots.visit(c, start, explicit)
                refuse(FINGERPRINT_MISMATCH)
            }
            val result = SendFlow(hub).send(c, flat, last, explicit)
            val b = when (result) {
                SendResult.SkippedIdentical -> blank
                is SendResult.Completed -> (result.verification as? VerificationResult.Verified)?.state
                else -> null
            } ?: refuse(FINGERPRINT_MISMATCH)
            return SlotComparison(c, a, b, optIn)
        }
    }
}
