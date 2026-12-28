package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import kotlinx.coroutines.*

/** A null receipt means a newer tap replaced this pending one. Once dequeued the
 * gesture belongs to the hub and survives cancellation of its display observer. */
class SettingsQueue internal constructor(private val hub: DeviceHub) {
    private class Tap(
        val id: String, val value: Int, val epoch: Long, val slot: SlotRef?,
        val quiet: Boolean, val explicit: Boolean,
    ) {
        val result = CompletableDeferred<SendResult?>()
    }

    private val pending = linkedMapOf<String, Tap>()
    private var draining = false

    suspend fun write(
        id: String, value: Int, expectedEpoch: Long, explicitUserAction: Boolean,
        quietAudioConfirmed: Boolean = false,
    ): SendResult? {
        val approved = hub.state.value as? HubState.Connected ?: stale()
        if (!explicitUserAction) refuse(PLATFORM_BLOCKED)
        val tap = Tap(id, value, expectedEpoch, approved.dacState?.activeSlot, quietAudioConfirmed, explicitUserAction)
        hub.runner.observe {
            checkTarget(tap, hub.state.value)
            val setting = hub.ui.value.capabilities?.settings?.singleOrNull { it.spec.id == id }
                ?: refuse(SETTING_NOT_WRITABLE)
            if (setting.quietAudioRequired && !quietAudioConfirmed) refuse(PLATFORM_BLOCKED)
            if (!setting.writable) refuse(SETTING_NOT_WRITABLE)
            pending.remove(id)?.result?.complete(null)
            pending[id] = tap
            if (!draining) {
                draining = true
                hub.runner.launch { drain() }
            }
        }
        return tap.result.await()
    }

    private fun checkTarget(tap: Tap, next: HubState) {
        if (next !is HubState.Connected || tap.epoch != next.epoch) stale()
        if (next.dacState == null || tap.slot != next.dacState.activeSlot) refuse(SLOT_MISMATCH)
    }

    internal fun changed(next: HubState) {
        val first = pending.values.firstOrNull() ?: return
        try {
            checkTarget(first, next)
        } catch (error: WriteRefusedException) {
            drop(error)
        }
    }

    private fun drop(error: Exception) {
        val left = pending.values.toList()
        pending.clear()
        left.forEach { it.result.completeExceptionally(error) }
    }

    private suspend fun drain() {
        try {
            while (pending.isNotEmpty()) {
                val epoch = pending.values.first().epoch
                var active: Tap? = null
                try {
                    hub.run(epoch, BusyKind.SETTING) { c ->
                        // Take the last value only after acquiring the I/O mutex.
                        val tap = pending.values.firstOrNull()?.takeIf { it.epoch == epoch } ?: return@run
                        checkTarget(tap, hub.state.value)
                        active = pending.remove(tap.id)
                        fun held() = c.current?.settings?.get(tap.id) == tap.value
                        // As for the EQ ([SendFlow]): another app may have changed the setting since the last read.
                        if (held()) {
                            // The settings alone where they have a read of their own: a full one can lose the number of a SnowSky's slot.
                            val settings = c.current?.takeIf { c.guard.staged }?.let { c.guard.readSettings(it) { false } }
                            if (settings != null) hub.complete(c, settings) else ReadFlow(hub).read(c, cold = false)
                            // The preset row of the gen 1 Moondrops is the active slot itself: another one is what the tap changes back.
                            if (tap.id != "preset") checkTarget(tap, hub.state.value)
                        }
                        val result = if (held()) SendResult.SkippedIdentical
                            else SendFlow(hub).writeSetting(c, tap.id, tap.value, tap.explicit, tap.quiet)
                        tap.result.complete(result)
                        if (result is SendResult.Rejected || result is SendResult.Completed &&
                            result.verification !is VerificationResult.Verified) {
                            drop(WriteRefusedException(FINGERPRINT_MISMATCH, "Previous setting not confirmed"))
                        }
                    }
                } catch (error: Exception) {
                    val failure = if (hub.runner.epoch == epoch) error else
                        WriteRefusedException(EPOCH_MISMATCH, "Connection changed")
                    active?.result?.completeExceptionally(failure)
                    if (pending.values.firstOrNull()?.epoch == epoch) drop(failure)
                    currentCoroutineContext().ensureActive()
                }
                if (active != null && pending.isNotEmpty()) delay(300)
            }
        } finally {
            draining = false
            drop(CancellationException("Settings queue closed"))
        }
    }
}
