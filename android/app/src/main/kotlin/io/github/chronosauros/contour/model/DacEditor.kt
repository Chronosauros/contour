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
        if (slot == device.chosenSlot && touches == model.touches) device.localSlotTitle else null
    }

    private fun find(s: DacRead, name: String?): String? {
        // Open a factory curve as it plays, even if a saved copy has unsent edits.
        if (!s.publishedPreset) profiles.link(s)?.let { id ->
            if (model.byId(id) != null) return id
        }
        return model.active.filter {
            profiles.holds(s, it) || !s.publishedPreset && profiles.holds(s, model.savedProfile(it))
        }.sortedWith(compareByDescending<Profile> { it.name == name }.thenByDescending { it.updatedAt })
            .firstOrNull()?.id
    }

    private fun open(s: DacRead, navigate: Boolean): Boolean {
        if (model.loading || model.loadError) return false
        val name = when {
            device.slotPicker -> s.slot?.let(device::slotName)
            s.publishedPreset -> s.slot?.let(device.slotLabels::get)
            else -> null
        }
        val id = find(s, name) ?: when (val input = s.importExact()) {
            is DacImport.Rejected -> {
                model.notice = Notice(UiText.res(R.string.from_dac_rejected, s.refusalText(input)))
                return false
            }
            is DacImport.Ready -> {
                val p = model.create(input.eq.bands, input.eq.preampDb, name = name,
                    sub = model.names.fromDac, open = navigate)
                val n = input.eq.bands.size
                model.showOnGraph(if (name == null) UiText.plural(R.plurals.from_dac_notice, n, n)
                    else UiText.plural(R.plurals.from_dac_notice_name, n, name, n))
                p.id
            }
        }
        model.byId(id)?.let { p ->
            if (name != null && p.name != name && p.subtitle == model.names.fromDac && model.isDefaultName(p.name))
                model.rename(id, name)
        }
        model.choose(id, navigate)
        openedSlot = s.slot?.let { it to model.touches }
        profiles.associate(s, id)
        device.compare()
        return true
    }

    internal fun connected(s: DacRead) {
        if (s.bands.isEmpty() || s.raw.activeSlot?.kind == SlotKind.BYPASS) return
        if (device.slotPicker && device.playingSlot == null) return
        open(s, navigate = false)
    }

    fun tapSlot(slot: Int, expectedEpoch: Long = device.connectionEpoch) {
        if (device.busy || slot !in device.pickerSlots || device.connectionEpoch != expectedEpoch) return
        if (device.playingSlot == slot) { openFromDac(); return }
        device.actions.run {
            val result = device.hub.slots.selectSlot(SlotRef(slot, SlotKind.USER),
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
