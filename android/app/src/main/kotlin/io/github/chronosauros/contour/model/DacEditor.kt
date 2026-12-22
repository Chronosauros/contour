package io.github.chronosauros.contour.model

import androidx.compose.runtime.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.text

class DacEditor internal constructor(private val model: AppModel, private val device: AppSession) {
    private val profiles get() = device.profiles
    private var openedSlot by mutableStateOf<Pair<Int, Int>?>(null)
    val openedSlotName get() = openedSlot?.let { (slot, touches) ->
        if (slot == device.playingSlot && touches == model.touches) device.localSlotTitle else null
    }

    private fun find(s: DacRead, name: String?): Profile? {
        // Open a factory curve as it plays, even if a saved copy has unsent edits.
        val linked = if (s.publishedPreset) null else profiles.link(s)?.let(model::byId)
        if (linked != null && !linked.archived) return linked
        fun matches(p: Profile) = profiles.holds(s, p) ||
            !s.publishedPreset && profiles.holds(s, model.savedProfile(p))
        return model.active.filter(::matches)
            .minWithOrNull(compareByDescending<Profile> { it.name == name }.thenByDescending { it.updatedAt })
            ?: linked ?: model.archived.firstOrNull(::matches)
    }

    private fun open(s: DacRead, navigate: Boolean): Boolean {
        if (model.loading || model.loadError) return false
        val name = when {
            device.slotPicker -> s.slot?.let(device::slotName)
            s.publishedPreset -> s.slot?.let(device.slotLabels::get)
            else -> null
        }
        val key = s.raw.activeSlot?.let { slot ->
            device.bankKey(s)?.let { "auto:$it:${slot.kind}:${slot.index}" }
        }
        val match = find(s, name)
        if (match?.archived == true) return false
        // A manual tap can precede the background comparison of a newly archived curve.
        if (match == null && model.archived.any {
            !profiles.compared(s, it) || !s.publishedPreset && !profiles.compared(s, model.savedProfile(it))
        }) return false
        val id = match?.id ?: when (val input = s.importExact()) {
            is DacImport.Rejected -> {
                model.notice = Notice(UiText.res(R.string.from_dac_rejected, s.refusalText(input)))
                return false
            }
            is DacImport.Ready -> {
                // A preset opened again reuses its untouched import, also while the DAC cannot confirm a match.
                val automatic = key?.takeUnless { navigate && device.playingPreset == null }
                val previous = automatic?.let { profiles.untouchedImport(it, model) }
                val p = if (previous != null) model.refreshImport(previous, input.eq.bands, input.eq.preampDb, name)
                else model.create(input.eq.bands, input.eq.preampDb, name = name, sub = model.names.fromDac, open = navigate)
                if (automatic != null) profiles.rememberImport(automatic, p)
                val n = input.eq.bands.size
                model.showOnGraph(if (name == null) UiText.plural(R.plurals.from_dac_notice, n, n)
                    else UiText.plural(R.plurals.from_dac_notice_name, n, name, n))
                p.id
            }
        }
        model.byId(id)?.let { p ->
            if (name != null && p.name != name && model.isDefaultName(p.name) &&
                key != null && profiles.untouchedImport(key, model) == p) {
                model.rename(id, name)
                model.byId(id)?.let { profiles.rememberImport(key, it) }
            }
        }
        model.choose(id, navigate)
        openedSlot = s.slot?.let { it to model.touches }
        profiles.associate(s, id)
        device.compare()
        return true
    }

    internal fun connected(s: DacRead) {
        if (s.bands.isEmpty() || s.raw.activeSlot?.kind == SlotKind.BYPASS) return
        // A preset opens only where the pill is on it. With a remembered destination the screen keeps the profile to send.
        val preset = device.playingPreset?.takeIf { it == device.chosenSlot }
        if (device.slotPicker && device.playingSlot == null && preset == null) return
        open(s, navigate = false)
    }

    fun tapSlot(slot: Int, expectedEpoch: Long = device.connectionEpoch) {
        if (device.busy || slot !in device.pickerSlots || device.connectionEpoch != expectedEpoch) return
        device.leaveFoundPreset()
        if ((device.playingSlot ?: device.playingPreset) == slot) { openFromDac(); return }
        val kind = if (slot in device.caps?.selectablePresets.orEmpty()) SlotKind.STOCK else SlotKind.USER
        device.actions.run {
            val result = device.hub.slots.selectSlot(SlotRef(slot, kind),
                expectedEpoch = expectedEpoch, explicitUserAction = true)
            device.present()
            if (result !is VerificationResult.Verified) model.notice = Notice(device.error ?: result.text())
            else device.snapshot?.takeIf { it.raw == result.state }?.let { s ->
                profiles.compare(s, expectedEpoch, model.profiles.flatMap { listOf(it, model.savedProfile(it)) })
                if (device.snapshot === s) open(s, navigate = true)
            }
        }
    }

    fun openFromDac(): Boolean = device.snapshot?.let { open(it, navigate = true) } ?: false
}
