package io.github.chronosauros.contour.model

import androidx.compose.runtime.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.text
import kotlinx.coroutines.*

/**
 * A tap on a slot never waits for the DAC. The pill moves and a remembered curve opens at once, then the DAC follows to
 * the last slot tapped. Taps during a switch replace each other. HOLD TO SEND waits until the DAC is there.
 */
class SlotFollower internal constructor(private val d: AppSession) {
    /** The slot the pill is on while the DAC is still on its way to it. */
    var wanted by mutableStateOf<Int?>(null)
        private set
    /** How many switches the bar on the button stands for: a tap during a switch adds the time of one more, once. */
    var switches by mutableIntStateOf(1)
        private set
    private var job: Job? = null

    internal fun follow(slot: Int, epoch: Long) {
        wanted = slot
        if (job?.isActive == true) {
            switches = 2
            return
        }
        switches = 1
        job = d.scope.launch {
            try {
                var refused = 0
                while (true) {
                    val target = wanted ?: break
                    val done = try {
                        step(target, epoch)
                    } catch (e: WriteRefusedException) {
                        // The background just learned which slot plays. The tap still counts.
                        if (e.code != WriteRefusalCode.SLOT_MISMATCH || refused++ > 0) throw e
                        d.present()
                        false
                    }
                    if (done && wanted == target) break
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                d.model.notice = Notice((d.hub.uiState.value.failure ?: SessionFailure.from(e)).text(d.abDeviceName))
            } finally {
                wanted = null
                d.present()
            }
        }
    }

    private suspend fun step(slot: Int, epoch: Long): Boolean {
        if ((d.playingSlot ?: d.playingPreset) != slot) {
            val kind = if (slot in d.caps?.selectablePresets.orEmpty()) SlotKind.STOCK else SlotKind.USER
            val result = d.hub.slots.selectSlot(SlotRef(slot, kind), expectedEpoch = epoch, explicitUserAction = true)
            d.present()
            if (wanted != slot) return false
            if (result !is VerificationResult.Verified) {
                d.model.notice = Notice(d.error ?: result.text())
                return true
            }
        }
        val s = d.snapshot?.takeIf { it.slot == slot } ?: return true
        d.profiles.compare(s, epoch, d.libraryProfiles)
        if (wanted == slot && d.snapshot === s) d.editor.arrived(s)
        return true
    }
}
