package io.github.chronosauros.contour.model

import android.util.Log
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.LibraryEntry
import io.github.chronosauros.contour.core.LibraryFile
import io.github.chronosauros.contour.core.LibraryRead
import io.github.chronosauros.contour.core.LibrarySaved
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.core.isShelf
import io.github.chronosauros.contour.core.Preamp
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import java.util.UUID
import kotlin.math.ln
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel

/**
 * The pages of the pager, as logical ids (not positions): Tune | Library, and DAC Settings left of Tune while the connected DAC has
 * settings. The shell maps an id to its place in the pager.
 */
object Page {
    const val TUNE = 0
    const val LIBRARY = 1
    const val DAC = 2
}

/** A one-line message for the snackbar. [long]: it carries a report the person has to be able to read, so it stays longer than a bare message. */
class Notice(val text: UiText, val long: Boolean = false)

/**
 * The words a new profile starts with, given by the app shell from the resources of the build: the three first-run profiles, the name of the n-th new profile, and the headphones line of a
 * profile made from what the DAC holds. They are stored in the profile when it is made, so a library keeps its names whatever the words of the build become later.
 */
class ProfileNames(val seeds: List<String>, val profile: (Int) -> String, val fromDac: String) {
    init { require(seeds.size == 3) }
}

/**
 * The library and the editing state: every profile (active and archived) in the saved order, the current
 * one, the selected band. Every edit replaces the profile (immutable [Profile]) and schedules a debounced
 * atomic save (400 ms); [flush] queues everything pending (onStop). A delete keeps the file until [finishDelete]
 * (snackbar gone, or the app stops), so UNDO can put the row back.
 *
 * Every change to a profile's EQ (bands, preamp) also records the state before it in that profile's history
 * (history.json): [undo] / [redo] step through it and [revertToSent] brings back the SAVED version (the Library's
 * [restoreSent] / [overwriteSent] do the same or replace it for any row).
 * A touch on Tune ([beginGesture] .. [endGesture]) is one step however many values the drag went through.
 */
class AppModel(private val store: ProfileStore, private val scope: CoroutineScope, val names: ProfileNames, private val beforeLoad: () -> Unit = {}) {
    var protocol by mutableStateOf(DeviceTarget.MICRO)
    /** The DAC an import (PASTE, OPEN FILE, a file opened with or shared to Contour) is fitted to: the attached one, else the last one found ([LastDac]), else [protocol]. */
    var importTarget by mutableStateOf(DeviceTarget.MICRO)
    val maxBands: Int get() = LibraryFile.MAX_BANDS
    fun shownPreamp(p: Profile): Double = protocol.shownPreamp(p)
    val profiles = mutableStateListOf<Profile>()
    var currentId by mutableStateOf<String?>(null)
        private set
    var selectedBand by mutableIntStateOf(0)
        private set
    var lastSentId by mutableStateOf<String?>(null)
        private set

    /**
     * Counts what the person does to the EQ they will send: picking a profile in the Library, importing or creating one (all of them [choose] with the page opening) and every change of a band or the preamp
     * (typed, dragged, undone). [Sender.presetFoot] compares it with the count at the last read or send of the DUSK-SP: until it moves, the foot button names the cable's preset instead of offering HOLD TO SEND.
     */
    var touches by mutableIntStateOf(0)
        private set

    /** A page the UI should go to (set by the model or the review hooks, cleared by the pager). */
    var pageRequest by mutableStateOf<Int?>(null)

    /** A one-line message for the snackbar (what an import from a file did); the shell shows it once and clears it. */
    var notice by mutableStateOf<Notice?>(null)

    /** A return to A can finish after the Activity and its Sender have been replaced. */
    internal var abRestoreFailure by mutableStateOf<UiText?>(null)

    /** A short line shown on the Tune graph for a moment, then faded (a profile made from the DAC); a new line restarts it. */
    var graphNotice by mutableStateOf<Pair<UiText, Long>?>(null)
    fun showOnGraph(text: UiText) { graphNotice = text to System.nanoTime() }

    val current: Profile? by derivedStateOf { profiles.firstOrNull { it.id == currentId } }
    val active: List<Profile> by derivedStateOf { profiles.filter { !it.archived } }
    val archived: List<Profile> by derivedStateOf { profiles.filter { it.archived } }

    private var seeded = true
    private val deletedIds = HashSet<String>()
    var loadError by mutableStateOf(false)
        private set
    var saveError by mutableStateOf(false)
        private set
    private var stateJob: Job? = null
    private val dirty = HashMap<String, Profile?>() // null = delete the file
    private data class WriteRequest(val state: SavedState, val changes: Map<String, Profile?>, val history: Map<String, ProfileHistory>, val restore: Boolean)
    private val writes = Channel<WriteRequest>(Channel.UNLIMITED)
    private val pendingDeletes = HashMap<String, () -> Unit>()
    var recentlyDeleted by mutableStateOf<Profile?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var deleting by mutableStateOf(false)
        private set

    /** Deleted rows waiting for their snackbar: id -> (profile, index in [profiles], was current). */
    private val deleted = HashMap<String, Triple<Profile, Int, Boolean>>()
    private val deleteTimers = HashMap<String, Job>()

    init {
        // This scope is process-owned, not Activity-owned. One channel reader serializes writes;
        // initial/retry load completes before it ever enqueues one, and the same model survives recreation.
        scope.launch(Dispatchers.IO) {
            val outstanding = HashMap<String, Profile?>()
            var writtenHistory: Map<String, ProfileHistory>? = null
            var restorePending = false
            for (request in writes) {
                outstanding.putAll(request.changes)
                restorePending = restorePending || request.restore
                var failed = false
                try {
                    // A restart finds even profiles absent from state.order. Stage their SAVED curves first, also on retries.
                    if (restorePending && request.history != writtenHistory) {
                        store.saveHistory(request.history)
                        writtenHistory = request.history
                    }
                    // A state.order entry is never published before its profile file exists.
                    outstanding.filterValues { it != null }.toMap().forEach { (id, p) ->
                        store.save(p!!)
                        outstanding.remove(id)
                    }
                    store.saveState(request.state)
                    restorePending = false
                    if (request.history != writtenHistory) {
                        store.saveHistory(request.history)
                        writtenHistory = request.history
                    }
                    // Physical deletes come only AFTER a durable tombstone, even on retries.
                    outstanding.filterValues { it == null }.keys.toList().forEach { id ->
                        store.delete(id)
                        outstanding.remove(id)
                    }
                } catch (e: Exception) {
                    Log.e(ProfileStore.TAG, "Library save failed", e)
                    failed = true
                }
                withContext(Dispatchers.Main) {
                    if (failed) saveError = true else {
                        request.changes.forEach { (id, value) -> if (dirty.containsKey(id) && dirty[id] == value) dirty.remove(id) }
                        saveError = false
                        request.state.deletedIds.forEach { id -> pendingDeletes.remove(id)?.invoke() }
                        deleting = pendingDeletes.isNotEmpty()
                    }
                }
            }
        }
    }

    // ---- loading ------------------------------------------------------------------------------------

    fun load() {
        if (!loading && !loadError) return
        loading = true
        loadError = false
        scope.launch {
            // Backup, reads and any first-run writes must stay off the main thread.
            val loaded = try {
                withContext(Dispatchers.IO) {
                    beforeLoad()
                    val saved = store.loadState()
                    loadedHistory = store.loadHistory()
                    var list = store.loadProfiles(saved?.deletedIds.orEmpty())
                    if (saved == null && list.size != list.map { it.id }.toSet().size)
                        throw java.io.IOException("Duplicate profile ids; library preserved")
                    if (saved == null && list.all(::isOriginalSeed) && list.size != list.map { it.name }.toSet().size)
                        throw java.io.IOException("Duplicate seed roles; library preserved")
                    if (saved == null && (list.isEmpty() || list.all(::isOriginalSeed))) {
                        // A previous launch may have written one or two seed files then failed. Keep their
                        // ids and finish only missing roles; unrelated pre-state libraries are never seeded.
                        val now = System.currentTimeMillis()
                        val seeds = EXAMPLES.mapIndexed { i, (icon, bands) ->
                            Profile(newId(), names.seeds[i], "", icon, bands.map { it.copy(id = bandId()) }, null, now, now + i)
                        }
                        for (seed in seeds) if (list.none { it.name == seed.name }) {
                            store.save(seed)
                            list = list + seed
                        }
                        list = seeds.map { seed -> list.first { it.name == seed.name } }
                    }
                    saved to list
                }
            } catch (e: Exception) {
                Log.e(ProfileStore.TAG, "Library load failed", e)
                loadError = true
                loading = false
                return@launch
            }
            val (saved, list) = loaded
            deletedIds.clear()
            deletedIds.addAll(saved?.deletedIds.orEmpty())
            val order = saved?.order.orEmpty()
            val sorted = list.sortedWith(compareBy({ order.indexOf(it.id).let { i -> if (i < 0) Int.MAX_VALUE else i } }, { it.createdAt }))
            profiles.clear()
            profiles.addAll(sorted)
            currentId = saved?.lastOpen?.takeIf { id -> sorted.any { it.id == id } } ?: sorted.firstOrNull { !it.archived }?.id
            selectedBand = saved?.lastBand ?: 0
            lastSentId = saved?.lastSent
            seeded = saved?.seeded ?: true
            history.clear()
            history.putAll(loadedHistory.filterKeys { id -> sorted.any { it.id == id } })
            // One-time migration: every profile (archived ones too) has a SAVED version. A LAST SENT checkpoint from before
            // this rule already is the SAVED version; a profile without one starts with its current EQ as SAVED, so it is
            // recoverable from now on and is not shown as EDITED.
            sorted.forEach { p -> if (history[p.id]?.sent == null) history[p.id] = (history[p.id] ?: ProfileHistory()).copy(sent = EqState(p)) }
            clampSelection()
            loading = false
            // Normalize only after all referenced files have been verified/read.
            saveStateNow()
            deletedIds.forEach { id -> dirty[id] = null }
            if (deletedIds.isNotEmpty()) enqueueWrite()
        }
    }

    private fun isOriginalSeed(p: Profile): Boolean {
        if (p.archived || p.preampDb != null) return false
        val shape = p.bands.map { it.copy(id = "") }
        return EXAMPLES.withIndex().any { (i, example) -> p.name == names.seeds[i] && p.subtitle == "" && p.icon == example.first && shape == example.second }
    }

    fun newId(): String = UUID.randomUUID().toString().substring(0, 13)
    fun bandId(): String = "b" + UUID.randomUUID().toString().substring(0, 8)

    /** The band a fresh profile starts with: PEAK 1 kHz, 0 dB, Q 0.71 (flat, ready to drag). */
    fun flatBand() = Band(bandId(), FilterType.PEAK, 1000.0, 0.0, 0.71)

    // ---- persistence ----------------------------------------------------------------------------------

    private fun savedState() = SavedState(profiles.map { it.id }.filterNot { it in pendingDeletes },
        currentId?.takeUnless { it in pendingDeletes }, selectedBand, lastSentId, seeded,
        deletedIds + pendingDeletes.keys)

    private fun enqueueWrite(restore: Boolean = false) {
        if (!loading && !loadError) writes.trySend(WriteRequest(savedState(), dirty.toMap(), history.toMap(), restore))
    }

    private fun scheduleSave(p: Profile?, id: String) {
        dirty[id] = p
        scheduleState()
    }

    private fun scheduleState() {
        stateJob?.cancel()
        stateJob = scope.launch {
            delay(400)
            enqueueWrite()
        }
    }

    /** onStop queues a snapshot in the process-owned writer; never waits for storage on main. */
    fun flush() {
        if (loading || loadError) return
        deleted.keys.toList().forEach(::finishDelete)
        stateJob?.cancel()
        enqueueWrite()
    }

    /** User-initiated single attempt; failed entries stay pending until this or the next onStop. */
    fun retrySave() { stateJob?.cancel(); enqueueWrite() }

    // ---- selection ------------------------------------------------------------------------------------

    /** Library tap: [id] becomes current and, with [open], the app slides to Tune (a DAC read on plug-in does not move the page). */
    fun choose(id: String, open: Boolean = true) {
        if (currentId != id) {
            currentId = id
            selectedBand = 0
            clampSelection()
        }
        if (open) { pageRequest = Page.TUNE; touches++ }
        scheduleState()
    }

    fun selectBand(i: Int) {
        selectedBand = i
        scheduleState()
    }

    private fun clampSelection() {
        val n = current?.bands?.size ?: 0
        selectedBand = if (n == 0) 0 else selectedBand.coerceIn(0, n - 1)
    }

    fun setLastSent(id: String?) {
        lastSentId = id
        scheduleState()
    }

    fun byId(id: String?): Profile? = profiles.firstOrNull { it.id == id }

    // ---- editing --------------------------------------------------------------------------------------

    fun update(id: String? = currentId, transform: (Profile) -> Profile) {
        val i = profiles.indexOfFirst { it.id == id }
        if (i < 0) return
        val old = profiles[i]
        val t = transform(old)
        if (t == old) return
        if (!restoring && (t.bands != old.bands || t.preampDb != old.preampDb) && old.id !in gestureRecorded) {
            val before = EqState(old)
            if (gestureOpen) gestureRecorded[old.id] = before to (history[old.id] ?: ProfileHistory())
            record(old.id, before)
        }
        if (t.bands != old.bands || t.preampDb != old.preampDb) touches++
        val next = t.copy(updatedAt = System.currentTimeMillis())
        profiles[i] = next
        scheduleSave(next, next.id)
    }

    // ---- history ------------------------------------------------------------------------------------

    private val history = mutableStateMapOf<String, ProfileHistory>()
    private var loadedHistory: Map<String, ProfileHistory> = emptyMap()
    private var restoring = false
    private var gestureOpen = false
    private val gestureRecorded = HashMap<String, Pair<EqState, ProfileHistory>>()

    /** A new step: [before] goes on top of UNDO and REDO is gone. */
    private fun record(id: String, before: EqState) {
        val h = history[id] ?: ProfileHistory()
        history[id] = h.copy(undo = (h.undo + before).takeLast(HISTORY_MAX), redo = emptyList())
    }

    /** A finger went down on Tune: everything it changes until the last finger is up is one step. */
    fun beginGesture() {
        if (gestureOpen) return
        gestureOpen = true
        gestureRecorded.clear()
    }

    /** The last finger is up. A drag that came back to where it started leaves no step behind. */
    fun endGesture() {
        if (!gestureOpen) return
        gestureOpen = false
        for ((id, start) in gestureRecorded) {
            val h = history[id] ?: continue
            val p = byId(id) ?: continue
            if (start.first == EqState(p)) {
                history[id] = start.second.copy(sent = h.sent)
                scheduleState()
            }
        }
        gestureRecorded.clear()
    }

    private fun applyEq(id: String, s: EqState) {
        restoring = true
        try {
            update(id) { it.copy(bands = s.bands, preampDb = s.preampDb) }
        } finally {
            restoring = false
        }
        clampSelection()
        scheduleState()
    }

    fun canUndo(p: Profile?): Boolean = p != null && history[p.id]?.undo?.isNotEmpty() == true
    fun canRedo(p: Profile?): Boolean = p != null && history[p.id]?.redo?.isNotEmpty() == true

    /** RESTORE has something to bring back: the working copy (the profile's own EQ) differs from its SAVED version (EDITED). */
    fun canRevertToSent(p: Profile?): Boolean {
        val s = p?.let { history[it.id]?.sent } ?: return false
        return s != EqState(p)
    }

    /** The bands of the SAVED version, which is what a Library card draws; the working copy for a profile without one. */
    fun savedBands(p: Profile): List<Band> = history[p.id]?.sent?.bands ?: p.bands

    /** The complete EQ drawn by a Library card, including its saved preamp for DAC matching. */
    fun savedProfile(p: Profile): Profile = history[p.id]?.sent?.let { p.copy(bands = it.bands, preampDb = it.preampDb) } ?: p

    /**
     * The EQ behind [savedProfile] as one object: the SAVED version, or [p] itself while it has none. It is the same object for as long as that EQ stands
     * (an edit of the working copy does not replace it), so an answer that depends on the saved EQ alone can be kept between edits.
     */
    fun savedEqKey(p: Profile): Any = history[p.id]?.sent ?: p

    fun undo() {
        val p = current ?: return
        val h = history[p.id] ?: return
        val s = h.undo.lastOrNull() ?: return
        history[p.id] = h.copy(undo = h.undo.dropLast(1), redo = (h.redo + EqState(p)).takeLast(HISTORY_MAX))
        applyEq(p.id, s)
    }

    fun redo() {
        val p = current ?: return
        val h = history[p.id] ?: return
        val s = h.redo.lastOrNull() ?: return
        history[p.id] = h.copy(undo = (h.undo + EqState(p)).takeLast(HISTORY_MAX), redo = h.redo.dropLast(1))
        applyEq(p.id, s)
    }

    /** Back to the SAVED version; one UNDO step like any other edit. */
    fun revertToSent() {
        val p = current ?: return
        if (!canRevertToSent(p)) return
        val s = history[p.id]?.sent ?: return
        record(p.id, EqState(p))
        applyEq(p.id, s)
    }

    /**
     * Counts the changes of one profile's SAVED version (send, save-all, creation, SAVE). The snackbar UNDO of a Library SAVE
     * is good only while that profile's count stands where the SAVE left it: a newer save of the same profile is never undone,
     * a save of another profile does not matter. The UNDO of a RESTORE has no such gate (it restores the EQ, not the saved version).
     */
    private val sentRevision = HashMap<String, Int>()

    private fun setSent(id: String, sent: EqState?) {
        history[id] = (history[id] ?: ProfileHistory()).copy(sent = sent)
        sentRevision[id] = (sentRevision[id] ?: 0) + 1
    }

    /** HOLD TO SEND verified [p] on the DAC: it becomes the SAVED version of its profile. */
    fun markSent(p: Profile) {
        setSent(p.id, EqState(p))
        setLastSent(p.id)
    }

    /** Save every live profile, including archived ones, as its SAVED version, without a DAC send. */
    fun saveAllAsSent(): Int {
        if (loading || loadError || deleting || profiles.isEmpty()) return 0
        val snapshots = profiles.associate { it.id to EqState(it) }
        snapshots.forEach { (id, snapshot) -> setSent(id, snapshot) }
        // One queued write for the complete batch; lastSentId still identifies the actual last DAC send.
        saveStateNow()
        return snapshots.size
    }

    /** What a Library RESTORE / SAVE did: nothing to do, or a change that [Changed.undo] takes back. */
    sealed interface SentChange {
        data object NoCheckpoint : SentChange
        data object AlreadyThere : SentChange
        class Changed(val undo: () -> Unit) : SentChange
    }

    /** Library RESTORE: the EQ of [id] (any row, not only the current profile) back to its SAVED version; one UNDO step like [revertToSent]. */
    fun restoreSent(id: String): SentChange {
        val p = byId(id) ?: return SentChange.AlreadyThere
        val sent = history[id]?.sent ?: return SentChange.NoCheckpoint
        val before = EqState(p)
        if (sent == before) return SentChange.AlreadyThere
        record(id, before)
        applyEq(id, sent)
        return SentChange.Changed { undoRestoreSent(id, before, sent) }
    }

    /** The snackbar's UNDO of [restoreSent] (not gated by a newer save: it only puts the EQ back): while the profile still stands as the restore left it, the restore's own step is taken back. */
    private fun undoRestoreSent(id: String, before: EqState, restored: EqState) {
        val p = byId(id) ?: return
        val h = history[id]
        if (h != null && h.undo.lastOrNull() == before && EqState(p) == restored) history[id] = h.copy(undo = h.undo.dropLast(1))
        else record(id, EqState(p))
        applyEq(id, before)
    }

    /** Library SAVE: the EQ of [id] as it is now becomes its SAVED version. Only the saved version changes: never the EQ, never [lastSentId]. */
    fun overwriteSent(id: String): SentChange {
        val p = byId(id) ?: return SentChange.AlreadyThere
        val now = EqState(p)
        val h = history[id] ?: ProfileHistory()
        if (h.sent == now) return SentChange.AlreadyThere
        val previous = h.sent
        setSent(id, now)
        saveStateNow()
        val revision = sentRevision[id]
        return SentChange.Changed {
            // UNDO puts the old saved version back, unless a send, a save-all or another SAVE has changed this profile's since
            if (sentRevision[id] == revision && byId(id) != null) {
                setSent(id, previous)
                saveStateNow()
            }
        }
    }

    /** A pass filter (low, high, band, all) has no gain: it stays 0 however the band got here (type switch, node drag, slider). */
    private fun Band.passGainZero(): Band = if (type.isPass && gainDb != 0.0) copy(gainDb = 0.0) else this

    /** The gain of an emulated HIGH SHELF stays on the grid of the DAC's preamp ([DeviceTarget.highShelfStepDb]), however the band got here (type switch, node drag, slider, typed value). */
    private fun Band.onShelfGrid(): Band {
        val step = protocol.highShelfStepDb ?: return this
        return if (type == FilterType.HIGH_SHELF && gainDb.isFinite()) copy(gainDb = Math.round(gainDb / step) * step) else this
    }

    fun setBand(index: Int, band: Band) = update { p ->
        val old = p.bands.getOrNull(index) ?: return@update p
        // Type switches and graph pinches bypass the Q slider. Leave unrelated edits alone.
        val edited = if (band.type.isShelf && (band.type != old.type || band.q != old.q)) {
            val range = protocol.qRange(band.type)
            if (range.start == range.endInclusive) band.copy(q = range.start) else band
        } else band
        p.copy(bands = p.bands.toMutableList().also { it[index] = edited.passGainZero().onShelfGrid() })
    }

    /** A drag may finish after a profile switch, band deletion, or another edit. Transform only the live band. */
    fun transformBandIfCurrent(profileId: String, index: Int, bandId: String, transform: (Band) -> Band) {
        if (currentId != profileId) return
        update(profileId) { p ->
            if (currentId != profileId || p.bands.getOrNull(index)?.id != bandId) p
            else p.copy(bands = p.bands.toMutableList().also { it[index] = transform(it[index]).passGainZero().onShelfGrid() })
        }
    }

    /** Adds a PEAK band (Q 1) at [freq] / [gain], or 0 dB in the widest gap; selects it. False when full. */
    fun addBand(freq: Double? = null, gain: Double = 0.0): Boolean {
        val p = current ?: return false
        if (p.bands.size >= maxBands) return false
        val caps = protocol.caps
        val f = freq ?: widestGapMiddle(p.bands.map { it.freqHz }, caps.freqMinHz, caps.freqMaxHz)
        val band = Band(bandId(), FilterType.PEAK, Math.round(f).toDouble().coerceIn(caps.freqMinHz, caps.freqMaxHz), round1(gain.coerceIn(caps.gainMinDb, caps.gainMaxDb)), 0.71)
        update { it.copy(bands = it.bands + band) }
        selectBand(p.bands.size)
        return true
    }

    fun deleteBand(index: Int) {
        update { p -> p.copy(bands = p.bands.filterIndexed { i, _ -> i != index }) }
        if (selectedBand >= index && selectedBand > 0) selectedBand--
        clampSelection()
        scheduleState()
    }

    /** CLEAR EQ: back to one flat band and AUTO preamp; one UNDO step like any other edit. */
    fun clearEq(id: String) {
        update(id) { it.copy(bands = listOf(flatBand()), preampDb = null) }
        if (id == currentId) {
            selectedBand = 0
            scheduleState()
        }
    }

    /** Already one flat band with AUTO preamp: nothing for CLEAR EQ to do. */
    fun isClear(p: Profile): Boolean = p.preampDb == null && p.bands.size == 1 &&
        p.bands[0].let { it.enabled && it.gainDb == 0.0 && it.type == FilterType.PEAK }

    fun toggleBypass(index: Int) = update { p ->
        p.copy(bands = p.bands.mapIndexed { i, b -> if (i == index) b.copy(enabled = !b.enabled) else b })
    }

    fun setType(type: FilterType) {
        val p = current ?: return
        val b = p.bands.getOrNull(selectedBand) ?: return
        if (b.type != type) setBand(selectedBand, b.copy(type = type).passGainZero())
    }

    /** AUTO off starts manual at the shown (curve-domain) value, so the device register does not change. */
    fun setPreampAuto(auto: Boolean) {
        update { p ->
            if (auto) {
                if (runCatching { shownPreamp(p.copy(preampDb = null)) }.isSuccess) p.copy(preampDb = null) else p
            } else if (protocol.autoRefusal(p.bands) != null) {
                p // AUTO needs more than the device takes: stay in AUTO (the refusal stays on the screen), never swap in -30
            } else (protocol.manualForAuto(p.bands) // the lowest 0.1 dB value with AUTO's own register
                ?: runCatching { Preamp.floorTo(shownPreamp(p), protocol.preampStep) }.getOrNull())?.let { p.copy(preampDb = it) } ?: p
        }
    }

    /** Manual preamp in the curve domain, on the DAC's grid. Out-of-range input is rejected, never clamped: a clamp would
     * turn a preserved (refused) preamp into an accepted one. Micro/Max ask the planner's own rule for the rounded value. */
    fun setPreamp(db: Double): Boolean {
        var applied = false
        update {
            val stored = Preamp.floorTo(db, protocol.preampStep)
            applied = acceptsStoredPreamp(it.bands, stored, db)
            if (!applied) it
            else it.copy(preampDb = stored)
        }
        return applied
    }

    /** Would [setPreamp] take [db] for these [bands]? The numeric editor asks before it closes. */
    fun preampAccepted(bands: List<Band>, db: Double): Boolean =
        acceptsStoredPreamp(bands, Preamp.floorTo(db, protocol.preampStep), db)

    private fun acceptsStoredPreamp(bands: List<Band>, stored: Double, typed: Double = stored): Boolean {
        if (!stored.isFinite()) return false
        if (protocol.usesWalkPlayRules) return protocol.preampFits(bands, stored)
        // Keep the native field's range check even when flooring would hide an out-of-range entry.
        val range = protocol.preampMin..protocol.preampMax
        return typed in range && stored in range
    }

    /** Why [preampAccepted] says no for [db] (the planner's own refusal text where it has one), or null when it takes it. */
    fun preampRefusal(bands: List<Band>, db: Double): UiText? {
        if (!db.isFinite()) return UiText.res(R.string.preamp_enter_number)
        val stored = Preamp.floorTo(db, protocol.preampStep)
        if (acceptsStoredPreamp(bands, stored, db)) return null
        val wp = protocol.usesWalkPlayRules
        val reason = if (wp) protocol.preampRefusal(bands, stored) else null
        val base: UiText = reason?.let { UiText.Core(it) } ?: UiText.res(R.string.preamp_enter_in_range)
        val near = if (!wp) null else nearestAcceptedPreamp(bands, stored)
        return if (near == null) base else UiText.res(R.string.preamp_refusal_nearest, base, if (near == Math.rint(near)) near.toLong().toString() else near.toString())
    }

    /** The closest accepted step on the storage grid, within 40 dB. */
    private fun nearestAcceptedPreamp(bands: List<Band>, db: Double): Double? {
        val step = protocol.preampStep
        for (k in 1..(40 / step).toInt()) for (s in intArrayOf(1, -1)) {
            val candidate = Preamp.floorTo(db + s * k * step, step)
            if (acceptsStoredPreamp(bands, candidate)) return candidate
        }
        return null
    }

    /** Why the device would not take the STORED [db] as it is (the planner's own rule, no rounding of it), or null. */
    fun storedPreampRefusal(bands: List<Band>, db: Double): UiText? =
        protocol.preampRefusal(bands, db)?.let { UiText.Core(it) }
            ?: if (!protocol.usesWalkPlayRules && !(db.isFinite() && db in protocol.preampMin..protocol.preampMax)) UiText.res(R.string.preamp_enter_in_range) else null

    fun rename(id: String, name: String) = update(id) {
        it.copy(name = name.trim().take(NAME_MAX).ifEmpty { it.name })
    }

    fun setHeadphones(id: String, sub: String) = update(id) { it.copy(subtitle = sub.trim().take(40)) }

    fun setIcon(id: String, icon: String) = update(id) { it.copy(icon = icon) }

    // ---- library ------------------------------------------------------------------------------------

    /** [name] is one this build gives a new profile by itself (PROFILE 4), not one the person chose. */
    fun isDefaultName(name: String): Boolean = (1..profiles.size + 100).any { names.profile(it) == name }

    private fun nextDefaultName(): String {
        var n = active.size + 1
        while (profiles.any { it.name == names.profile(n) }) n++
        return names.profile(n)
    }

    /**
     * A new profile after the last one; it becomes current. [open] = slide to Tune. Its EQ is also its SAVED version (every
     * profile has one), so the card shows it and RESTORE brings it back after CLEAR EQ. That is the saved version only:
     * [lastSentId] (the ON DAC bookkeeping) is set by a verified send alone.
     */
    fun create(bands: List<Band>, preampDb: Double?, name: String? = null, sub: String = "", icon: String = "headphones", open: Boolean = true): Profile {
        val now = System.currentTimeMillis()
        val p = Profile(newId(), name ?: nextDefaultName(), sub, icon, bands.map { it.copy(id = bandId()) }, preampDb, now, now)
        profiles.add(p)
        setSent(p.id, EqState(p))
        scheduleSave(p, p.id)
        currentId = p.id
        selectedBand = 0
        // a new profile opened on Tune (import, NEW PROFILE) is a pick like a Library tap: the DUSK-SP foot turns to HOLD TO SEND
        if (open) { pageRequest = Page.TUNE; touches++ }
        scheduleState()
        return p
    }

    fun duplicate(id: String) {
        val src = byId(id) ?: return
        val now = System.currentTimeMillis()
        val ids = src.bands.associate { it.id to bandId() }
        val copy = src.copy(id = newId(), name = src.name.take(NAME_MAX - 2) + " 2", bands = src.bands.map { it.copy(id = ids.getValue(it.id)) }, createdAt = now, updatedAt = now)
        profiles.add(profiles.indexOfFirst { it.id == id } + 1, copy)
        // The copy looks like the source: the same SAVED version (band ids carried over, so EDITED matches) and the same working copy.
        val saved = history[id]?.sent ?: EqState(src)
        setSent(copy.id, saved.copy(bands = saved.bands.map { it.copy(id = ids[it.id] ?: bandId()) }))
        scheduleSave(copy, copy.id)
    }

    /** ARCHIVE (true) / UNARCHIVE (false). The row keeps its place in the order. */
    fun setArchived(id: String, archived: Boolean) = update(id) { it.copy(archived = archived) }

    /**
     * REORDER PROFILES (owner 16.11.2026): the active profile [id] moves to place [to] among the active profiles. Archived profiles keep their
     * places in [profiles], so a profile unarchived later comes back where it was. The order is saved with the state (state.order).
     */
    fun moveActive(id: String, to: Int) {
        val act = profiles.filter { !it.archived }
        val from = act.indexOfFirst { it.id == id }
        if (from < 0) return
        val t = to.coerceIn(0, act.lastIndex)
        if (t == from) return
        val moved = act.toMutableList().apply { add(t, removeAt(from)) }
        var k = 0
        val next = profiles.map { if (it.archived) it else moved[k++] }
        for (i in next.indices) if (profiles[i].id != next[i].id) profiles[i] = next[i]
        scheduleState()
    }

    // ---- the whole library as one file (BACKUP / RESTORE FROM BACKUP) ----------------------------------

    /** Call on the main thread. Returns null when the library is unavailable. */
    fun libraryBackupSnapshot(): List<LibraryEntry>? {
        if (loading || loadError) return null
        return profiles.filterNot { it.id in pendingDeletes }.map { p ->
            val saved = history[p.id]?.sent ?: EqState(p)
            LibraryEntry(p, LibrarySaved(saved.bands, saved.preampDb))
        }
    }

    /** A profile as RESTORE FROM BACKUP compares it: everything the person sees of it, the band ids left out. */
    private data class ProfileShape(val name: String, val subtitle: String, val icon: String, val archived: Boolean, val working: EqState, val saved: EqState)

    private fun shapeOf(p: Profile, saved: EqState = history[p.id]?.sent ?: EqState(p)) =
        ProfileShape(p.name, p.subtitle, p.icon, p.archived, EqState(p.bands.map { it.copy(id = "") }, p.preampDb),
            EqState(saved.bands.map { it.copy(id = "") }, saved.preampDb))

    /**
     * RESTORE FROM BACKUP: adds the profiles of a library file after the existing ones, in the file's order, and says what it did in [notice]. Nothing is removed or replaced: a profile that is
     * already in the library (same name, headphones line, icon, archived flag, working and SAVED EQ, band ids aside) is skipped, so restoring the same backup twice adds nothing. Every added
     * profile and band gets a new id (a reused profile id could be a deleted one, which the next start would delete again), the SAVED version comes with it with the same band ids as the working
     * copy (so EDITED shows as it did), an archived profile comes back archived. The page, the selected band, ON DAC and the touches stay as they are - only a library with no active
     * profile makes the first added active one current. Nothing here goes near the DAC.
     */
    fun restoreLibrary(read: LibraryRead.Library) {
        if (loading || loadError) return
        val noActive = profiles.none { !it.archived }
        val known = profiles.mapTo(HashSet()) { shapeOf(it) }
        var added = 0
        var already = 0
        var firstActive: Profile? = null
        for (e in read.entries) {
            val src = e.profile
            val ids = src.bands.associate { it.id to bandId() }
            val bands = src.bands.map { it.copy(id = ids.getValue(it.id)) }
            val name = src.name.trim().take(NAME_MAX).ifEmpty { nextDefaultName() }
            val p = Profile(newId(), name, src.subtitle.take(40), src.icon, bands, src.preampDb, src.createdAt, src.updatedAt, src.archived)
            val saved = e.saved?.let { s -> EqState(s.bands.map { it.copy(id = ids[it.id] ?: bandId()) }, s.preampDb) } ?: EqState(p)
            if (!known.add(shapeOf(p, saved))) { already++; continue }
            profiles.add(p)
            history[p.id] = ProfileHistory(sent = saved)
            scheduleSave(p, p.id)
            added++
            if (firstActive == null && !p.archived) firstActive = p
        }
        if (noActive) firstActive?.let { currentId = it.id; selectedBand = 0; clampSelection() }
        if (added > 0) saveStateNow(restore = true)
        notice = restoreNotice(added, already, read.skipped, read.entries.size)
    }

    private fun restoreNotice(added: Int, already: Int, unreadable: Int, entries: Int): Notice {
        val report = listOfNotNull(
            if (already > 0) UiText.plural(R.plurals.restore_already, already, already) else null,
            if (unreadable > 0) UiText.plural(R.plurals.restore_unreadable, unreadable, unreadable) else null,
        )
        return when {
            added > 0 && report.isEmpty() -> Notice(UiText.plural(R.plurals.restore_added, added, added))
            added > 0 -> Notice(UiText.plural(R.plurals.restore_added_report, added, added, UiText.Joined(report)), long = true)
            entries + unreadable == 0 -> Notice(UiText.res(R.string.restore_empty))
            unreadable == 0 -> Notice(UiText.res(R.string.restore_nothing_new))
            else -> Notice(UiText.res(R.string.restore_nothing_report, UiText.Joined(report)), long = true)
        }
    }

    /** Keep the row visible until the tombstone is written; only then announce deletion/UNDO. */
    fun delete(id: String) {
        val i = profiles.indexOfFirst { it.id == id }
        if (i < 0 || id in pendingDeletes) return
        pendingDeletes[id] = {
            commitDelete(id)
        }
        deleting = true
        saveStateNow()
    }

    private fun commitDelete(id: String) {
        val i = profiles.indexOfFirst { it.id == id }
        if (i < 0) return
        val p = profiles.removeAt(i)
        val wasCurrent = currentId == id
        deleted[id] = Triple(p, i, wasCurrent)
        recentlyDeleted = p
        deletedIds.add(id)
        if (wasCurrent) {
            val after = profiles.drop(i).firstOrNull { it.archived == p.archived }
                ?: profiles.take(i).lastOrNull { it.archived == p.archived }
                ?: profiles.firstOrNull { !it.archived }
            currentId = after?.id
            selectedBand = 0
            clampSelection()
        }
        saveStateNow()
        deleteTimers[id]?.cancel()
        deleteTimers[id] = scope.launch {
            delay(UNDO_MS)
            finishDelete(id)
        }
    }

    fun undoDelete(id: String) {
        if (recentlyDeleted?.id != id) return
        deleteTimers.remove(id)?.cancel()
        val (p, i, wasCurrent) = deleted.remove(id) ?: return
        recentlyDeleted = null
        deletedIds.remove(id)
        profiles.add(i.coerceAtMost(profiles.size), p)
        // A file might have been removed by a completed delete; restore it before un-tombstoning.
        dirty[id] = p
        if (wasCurrent) {
            currentId = p.id
            selectedBand = 0
            clampSelection()
        }
        // At once, not after the usual 400 ms: until state.json is written without the tombstone, a process that dies leaves the id listed as deleted with
        // its file still there, and the next start deletes the profile the user has just brought back.
        saveStateNow()
    }

    /** The file goes only after state.json with its tombstone is safely replaced. */
    fun finishDelete(id: String) {
        deleteTimers.remove(id)?.cancel()
        deleted.remove(id) ?: return
        if (recentlyDeleted?.id == id) recentlyDeleted = null
        if (lastSentId == id) lastSentId = null
        history.remove(id)
        dirty[id] = null
        stateJob?.cancel()
        enqueueWrite()
    }

    private fun saveStateNow(restore: Boolean = false) {
        stateJob?.cancel()
        enqueueWrite(restore)
    }

    companion object {
        const val NAME_MAX = 18
        /** The UNDO window of a delete (the snackbar shows as long). */
        const val UNDO_MS = 5000L
        /** Steps of UNDO (and REDO) kept per profile. */
        const val HISTORY_MAX = 100
        /** The first-run library (since 1.6.1): three general profiles, no headphone names (band ids are given when seeded).
         *  Whole-dB shelf gains stay on the Micro's preamp grid; the Allegro Mini, PEAK only, takes SOFTER VOCALS alone. */
        private val EXAMPLES = listOf(
            "speaker" to listOf(Band("", FilterType.LOW_SHELF, 105.0, 5.0, 0.7)),
            "leaf" to listOf(Band("", FilterType.PEAK, 3196.0, -3.0, 0.85), Band("", FilterType.PEAK, 6001.0, -1.2, 2.06)),
            "sun" to listOf(Band("", FilterType.HIGH_SHELF, 7000.0, 4.0, 0.7)),
        )
    }
}

/** Widest gap between existing band frequencies in 20 Hz - 20 kHz (log), its geometric middle; 1 kHz if none. */
fun widestGapMiddle(freqs: List<Double>): Double = widestGapMiddle(freqs, 20.0, 20_000.0)

private fun widestGapMiddle(freqs: List<Double>, minHz: Double, maxHz: Double): Double {
    if (freqs.isEmpty()) return 1000.0
    val pts = (listOf(minHz, maxHz) + freqs.map { it.coerceIn(minHz, maxHz) }).sorted()
    var best = 0.0
    var mid = 1000.0
    for (i in 0 until pts.lastIndex) {
        val g = ln(pts[i + 1] / pts[i])
        if (g > best) {
            best = g
            mid = sqrt(pts[i] * pts[i + 1])
        }
    }
    return mid
}
