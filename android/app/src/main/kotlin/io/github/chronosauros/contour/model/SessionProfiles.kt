package io.github.chronosauros.contour.model

import android.content.SharedPreferences
import androidx.compose.runtime.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.nameDigest
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.CoreText
import io.github.chronosauros.contour.ui.UiText
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json

/** Immutable presentation of a read. Never pass a reconstructed read back to a driver. */
class DacRead internal constructor(val raw: DacState, val target: DeviceEditorSpec, val trim: Int, val underCut: Boolean = false) {
    /** What the DAC page shows for MAX VOLUME. A register above the cut was not written under it (another tool, a reset): 0, while [trim] stays for the next send. */
    val shownTrim get() = if (raw.preampDb?.let { it > trim } == true) 0 else trim
    val slot get() = raw.activeSlot?.index
    val fingerprint get() = raw.fingerprint
    val publishedPreset get() = raw.activeSlot?.kind == SlotKind.STOCK && raw.playback != null
    val bands get() = raw.playback?.bands ?: raw.bands
    // A high shelf that this DAC reports is one it plays, so nothing of it is in the preamp. Only the SchemeNo11 DACs never hold one of Contour's.
    private val shelfOffset = if (target.highShelfStepDb == null) 0.0 else target.shelfOffset(bands)
    // The cut comes out of the preamp only on the read-back of a send verified under it ([underCut]). Any other register comes back as it is:
    // one at or below the cut can as well be another tool's own preamp, and taking the cut off it would raise the level of the next send.
    private val preamp = raw.playback?.preampDb ?: raw.preampDb?.let { it - shelfOffset - if (underCut) trim else 0 }
    private val imported = if (raw.importIssues.isNotEmpty()) DacImport.Rejected(raw.importIssues)
    else if (bands.size !in 1..LibraryFile.MAX_BANDS ||
        bands.distinctBy { it.id }.size != bands.size || bands.any {
            !it.freqHz.isFinite() || it.freqHz <= 0 || !it.gainDb.isFinite() || !it.q.isFinite() || it.q <= 0
        } || preamp?.isFinite() == false)
        DacImport.Rejected(listOf("Incomplete read"))
    else DacImport.Ready(ImportedEq(bands, preamp))

    fun describe() = (listOf("slot $slot, preamp ${raw.preampDb} dB") + bands.mapIndexed { i, b ->
        "${i + 1}  ${b.type}  ${b.freqHz} Hz  ${b.gainDb} dB  Q ${b.q}"
    }).joinToString("\n")

    fun importExact(): DacImport = imported
    fun refusalText(reason: DacImport.Rejected): UiText {
        reason.issues.firstNotNullOfOrNull(CoreText::ds3ImportRefusal)?.let { return it }
        if (Proven.releaseChannel == ReleaseChannel.REVIEW) reason.issues.firstOrNull()?.let { return UiText.Core(it) }
        return UiText.res(R.string.dac_import_not_exact)
    }

    /** Restore the DAC's register offset only at send/compare time, including AUTO and the floor. */
    fun forSend(profile: Profile, cut: Int = trim): Profile? {
        val active = profile.forDeviceWrite() ?: return null
        if (cut == 0) return active
        return target.trimmed(active, cut)
    }

    val importProfile get() = (imported as? DacImport.Ready)?.eq?.let {
        Profile("dac", "", bands = it.bands, preampDb = it.preampDb, createdAt = 0, updatedAt = 0)
    }
}

/** Existing slot_records namespace. Neither a link nor a saved simplification proves a match. */
internal class SessionProfiles(
    private val hub: DeviceHub,
    private val prefs: SharedPreferences?,
    private val simulated: Boolean,
    private val planner: CoroutineDispatcher,
) {
    private val memory = mutableMapOf<String, String>()
    private fun key(read: DacRead, kind: String, slot: Int) = key(read.raw, read.target, kind, slot)
    private fun key(raw: DacState, target: DeviceEditorSpec, kind: String, slot: Int?) = buildString {
        append("$kind:")
        if (simulated) append("sim:")
        if (raw.unit.routeId == "usb-hid-uac1") append("uac1:")
        append("${target.caps.name}:$slot")
    }

    private fun get(key: String) = if (prefs == null) memory[key] else prefs.getString(key, null)
    private fun put(key: String, value: String?) {
        if (prefs != null) prefs.edit().putString(key, value).apply()
        else if (value == null) memory.remove(key) else memory[key] = value
    }

    // MAX VOLUME: the cut and the read-back of the last send verified under it, per slot.
    private fun cutKey(raw: DacState, target: DeviceEditorSpec) = key(raw, target, "cut", raw.activeSlot?.index)
    fun rememberCut(back: DacState, target: DeviceEditorSpec, cut: Int) = put(cutKey(back, target), "$cut\n${back.fingerprint}")
    fun underCut(raw: DacState, target: DeviceEditorSpec, cut: Int) = get(cutKey(raw, target)) == "$cut\n${raw.fingerprint}"

    // A link alone can refer to a manually imported or sent profile.
    private fun stamp(p: Profile) = p.id + ":" + nameDigest(Json.encodeToString(Profile.serializer(), p))

    fun rememberImport(key: String, p: Profile) = put(key, stamp(p))

    fun untouchedImport(key: String, model: AppModel): Profile? {
        val original = get(key) ?: return null
        return model.byId(original.substringBefore(':'))?.takeIf {
            !it.archived && it.id !in model.pendingDeletes && model.savedProfile(it) == it && stamp(it) == original
        }
    }

    fun rememberDestination(bank: String, slot: Int) = put("destination:$bank", slot.toString())
    fun destination(bank: String) = get("destination:$bank")?.toIntOrNull()

    private fun sendTimeKey(s: DacRead) =
        "send-ms:${if (simulated) "sim:" else ""}${s.raw.unit.recordId}:${s.raw.unit.routeId}"
    /** The usual time of a send to this DAC model on this route, null before the first one. */
    fun sendTime(s: DacRead): Long? = get(sendTimeKey(s))?.toLongOrNull()
    /** One number per model and route, moved halfway to each verified send. A single slow one counts as at most double. */
    fun rememberSendTime(s: DacRead, ms: Long) {
        val usual = sendTime(s)
        put(sendTimeKey(s), (if (usual == null) ms else (usual + ms.coerceAtMost(2 * usual)) / 2).coerceAtLeast(1).toString())
    }

    fun link(s: DacRead): String? {
        if (!s.raw.canMatchProfile) return null
        val slot = s.raw.activeSlot?.takeIf { it.kind == SlotKind.USER }?.index ?: return null
        val legacy = s.raw.legacyProfileLink
        val current = get(key(s, "link", slot))
        // Never revive an old tag if a newer association exists, even after a mismatch.
        val record = current ?: legacy?.takeIf { it.slot != slot }?.let { get(key(s, "link", it.slot)) } ?: return null
        val comparison = record.substringAfter('\n', "")
        if (comparison.isEmpty()) return null
        if (current != null && comparison == s.fingerprint ||
            legacy != null && (current == null || legacy.slot == slot) && comparison == legacy.comparison)
            return record.substringBefore('\n')
        return null
    }

    fun associate(s: DacRead, id: String) {
        if (s.raw.canMatchProfile && s.raw.activeSlot?.kind == SlotKind.USER)
            put(key(s, "link", requireNotNull(s.slot)), "$id\n${s.fingerprint}")
    }

    private fun simplifiedKey(s: DacRead) = key(s, "simplified",
        if (s.target.perSlot) s.slot ?: 0 else 0)

    fun simplified(s: DacRead, p: Profile): Profile? = get(simplifiedKey(s))?.let { decode(it, p) }

    private fun decode(data: String, p: Profile): Profile? {
        if (data.substringBefore('\n') != DeviceFit.contentKey(p)) return null
        return runCatching {
            val fit = Json.decodeFromString(Profile.serializer(), data.substringAfter('\n'))
            p.copy(bands = fit.bands)
        }.getOrNull()
    }

    fun remember(s: DacRead, original: Profile, fitted: Profile, verified: Boolean, uncertain: Boolean) {
        val changed = original != fitted
        if (changed && (verified || uncertain)) put(simplifiedKey(s), DeviceFit.contentKey(original) +
            "\n" + Json.encodeToString(Profile.serializer(), fitted))
        else if (verified) put(simplifiedKey(s), null)
        if (verified) {
            confirmed = s to DeviceFit.contentKey(fitted)
            associate(s, original.id)
        }
    }

    // A verified send can contain more words than the DAC exposes on a plain GET.
    // Bind that receipt to the exact read object and editor content, never to a label or profile ID.
    private var confirmed: Pair<DacRead, String>? = null
    private var matchedRead by mutableStateOf<DacRead?>(null)
    private var matches by mutableStateOf<Map<Profile, Profile>>(emptyMap())
    fun compared(s: DacRead, p: Profile) = s === matchedRead && p in answers
    fun holds(s: DacRead, p: Profile) = s === matchedRead && p in matches
    fun fitted(s: DacRead, p: Profile) = if (s === matchedRead) matches[p]?.takeUnless { it == p } else null

    /** Plan only changed profiles. A slider move never acquires a write token or touches the transport. */
    suspend fun compare(s: DacRead, epoch: Long, profiles: List<Profile>, force: Boolean = false) {
        val prior = if (!force && s === matchedRead) answers else emptyMap()
        val inputs = (profiles + listOfNotNull(s.importProfile)).distinct()
        val missing = inputs.filterNot { it in prior }
        val receipt = confirmed?.takeIf { it.first === s }?.second
        val data = get(simplifiedKey(s))
        val (candidates, plans, held) = withContext(planner) {
            val choices = missing.associateWith { listOfNotNull(it, data?.let { raw -> decode(raw, it) }) }
            val pairs = choices.values.flatten().distinct().mapNotNull { p -> s.forSend(p)?.let { p to it } }
            val verified = mutableSetOf<Profile>()
            if (receipt != null) pairs.forEach { (p, _) ->
                if (DeviceFit.contentKey(p) == receipt) verified.add(p)
            }
            Triple(choices, pairs, verified)
        }
        for (batch in plans.chunked(24)) {
            val result = hub.matches(s.raw, batch.map { it.second }, epoch)
            batch.forEachIndexed { index, pair -> if (result[index]) held.add(pair.first) }
        }
        val connected = hub.state.value as? HubState.Connected ?: return
        if (connected.epoch != epoch || connected.dacState?.sameEq(s.raw) != true) return
        val next = inputs.associateWith { p ->
            if (p in prior) prior[p] else candidates[p]?.firstOrNull { it in held }
        }
        answers = next
        matchedRead = s
        matches = next.mapNotNull { (p, value) -> value?.let { p to it } }.toMap()
    }
    private var answers = emptyMap<Profile, Profile?>()

    /** The settings arrived after the EQ. Every answer about the EQ still stands. */
    fun carry(from: DacRead, to: DacRead) {
        if (!from.raw.sameEq(to.raw) || from.trim != to.trim || from.target != to.target) return
        confirmed = confirmed?.let { if (it.first === from) to to it.second else it }
        if (matchedRead === from) matchedRead = to
    }

    // The other slots as last read on this DAC. They mark and open a slot at once. The DAC's own answer replaces them.
    private var banks by mutableStateOf<Map<Int, DacRead>>(emptyMap())
    private var bankAnswers by mutableStateOf<Map<Int, Map<Profile, Boolean>>>(emptyMap())
    fun bank(slot: Int) = banks[slot]
    fun bankHolds(slot: Int, p: Profile) = bankAnswers[slot]?.get(p) == true
    fun bankCompared(slot: Int, p: Profile) = bankAnswers[slot]?.containsKey(p) == true

    /** True when a bank changed and has to be compared again. */
    fun remember(memory: Map<Int, DacState>, target: DeviceEditorSpec, trim: Int): Boolean {
        val next = memory.mapValues { (slot, raw) ->
            val underCut = underCut(raw, target, trim)
            banks[slot]?.takeIf { it.raw == raw && it.target == target && it.trim == trim && it.underCut == underCut }
                ?: DacRead(raw, target, trim, underCut)
        }
        if (next == banks) return false
        bankAnswers = bankAnswers.filterKeys { next[it] === banks[it] }
        banks = next
        return true
    }

    suspend fun compareBanks(epoch: Long, profiles: List<Profile>) {
        val inputs = profiles.distinct()
        for ((slot, read) in banks) {
            val prior = bankAnswers[slot].orEmpty()
            val missing = inputs.filterNot { it in prior }
            val plans = withContext(planner) { missing.mapNotNull { p -> read.forSend(p)?.let { p to it } } }
            val held = mutableSetOf<Profile>()
            for (batch in plans.chunked(24)) {
                val result = hub.slots.matchesRemembered(slot, batch.map { it.second }, epoch)
                batch.forEachIndexed { index, pair -> if (result[index]) held.add(pair.first) }
            }
            if (banks[slot] !== read) continue
            bankAnswers = bankAnswers + (slot to inputs.associateWith { prior[it] ?: (it in held) })
        }
    }
}
