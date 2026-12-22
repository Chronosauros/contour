package io.github.chronosauros.contour.model

import androidx.compose.runtime.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.text
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class DacEditor internal constructor(private val model: AppModel, private val device: AppSession) {
    private val profiles get() = device.profiles
    private var openedSlot by mutableStateOf<Pair<Int, Int>?>(null)
    val openedSlotName get() = openedSlot?.let { (slot, touches) ->
        if (slot == device.playingSlot && touches == model.touches) device.localSlotTitle else null
    }

    /** The profile a tap opened from memory, until the DAC says what the slot holds now. */
    private var early: Triple<Int, Int, String>? = null

    private fun find(s: DacRead, name: String?, inMemory: Boolean): Profile? {
        // Open a factory curve as it plays, even if a saved copy has unsent edits.
        val linked = if (s.publishedPreset) null else profiles.link(s)?.let(model::byId)
        if (linked != null && !linked.archived) return linked
        fun holds(p: Profile) = if (inMemory) profiles.bankHolds(requireNotNull(s.slot), p) else profiles.holds(s, p)
        fun matches(p: Profile) = holds(p) || !s.publishedPreset && holds(model.savedProfile(p))
        return model.active.filter(::matches)
            .minWithOrNull(compareByDescending<Profile> { it.name == name }.thenByDescending { it.updatedAt })
            ?: linked ?: model.archived.firstOrNull(::matches)
    }

    /** [inMemory]: [s] is a remembered bank. [refresh]: it opened early and the DAC now holds something else. */
    private fun open(s: DacRead, navigate: Boolean, inMemory: Boolean = false, refresh: Boolean = false): Boolean {
        if (model.loading || model.loadError) return false
        val name = when {
            device.slotPicker -> s.slot?.let(device::slotName)
            s.publishedPreset -> s.slot?.let(device.slotLabels::get)
            else -> null
        }
        val key = s.raw.activeSlot?.let { slot ->
            device.bankKey(s)?.let { "auto:$it:${slot.kind}:${slot.index}" }
        }
        val match = find(s, name, inMemory)
        if (match?.archived == true) {
            // It stays deleted and no copy is made; a tap says where the EQ is, once the DAC plays that slot.
            if (navigate && !inMemory) model.notice = Notice(UiText.res(R.string.library_in_deleted, match.name), long = true)
            return false
        }
        // A manual tap can precede the background comparison of a newly archived curve.
        fun compared(p: Profile) = if (inMemory) profiles.bankCompared(requireNotNull(s.slot), p) else profiles.compared(s, p)
        if (match == null && (if (inMemory) device.libraryProfiles else model.archived).any {
            !compared(it) || !s.publishedPreset && !compared(model.savedProfile(it))
        }) return false
        val id = match?.id ?: when (val input = s.importExact()) {
            is DacImport.Rejected -> {
                model.notice = Notice(UiText.res(R.string.from_dac_rejected, s.refusalText(input)))
                return false
            }
            is DacImport.Ready -> {
                // A preset opened again reuses its untouched import, also while the DAC cannot confirm a match.
                val automatic = key?.takeUnless { navigate && !inMemory && !refresh && device.playingPreset == null }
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
        if (inMemory) return true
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
        if (!device.canTapSlot || slot !in device.pickerSlots || device.connectionEpoch != expectedEpoch) return
        device.leaveFoundPreset()
        if (device.follower.wanted == null && (device.playingSlot ?: device.playingPreset) == slot) { openFromDac(); return }
        early = null
        device.follower.follow(slot, expectedEpoch)
        if (openEarly(slot) || device.remembered(slot) == null) return
        // A profile changed a moment ago and is not compared yet. This takes no turn on the DAC.
        val touches = model.touches
        device.scope.launch {
            runCatching { profiles.compareBanks(expectedEpoch, device.libraryProfiles) }
                .onFailure { currentCoroutineContext().ensureActive() }
            if (device.follower.wanted == slot && early == null && model.touches == touches) openEarly(slot)
        }
    }

    private fun openEarly(slot: Int): Boolean {
        val bank = device.remembered(slot) ?: return false
        if (!open(bank, navigate = true, inMemory = true)) return false
        early = model.current?.let { Triple(slot, model.touches, it.id) }
        return true
    }

    /** The DAC plays the slot tapped last. */
    internal fun arrived(s: DacRead) {
        val shown = early?.takeIf { it.first == s.slot }
        early = null
        if (shown != null) {
            // The person moved on, or already works on this curve.
            if (model.touches != shown.second || model.current?.id != shown.third) return device.compare()
            val p = model.current
            if (p != null && (profiles.holds(s, p) || profiles.holds(s, model.savedProfile(p)))) {
                profiles.associate(s, p.id)
                return device.compare()
            }
        }
        open(s, navigate = true, refresh = shown != null)
    }

    fun openFromDac(): Boolean = device.snapshot?.let { open(it, navigate = true) } ?: false
}
