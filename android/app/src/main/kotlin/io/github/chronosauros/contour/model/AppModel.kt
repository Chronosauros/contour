package io.github.chronosauros.contour.model

import android.util.Log
import io.github.chronosauros.contour.session.DeviceEditors
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.LibraryFile
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.R
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel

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
class AppModel(private val store: ProfileStore, private val scope: CoroutineScope, val names: ProfileNames,
               val editors: DeviceEditors,
               private val storage: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
               private val beforeLoad: () -> Unit = {}) {
    internal val roundedPreamp get() = protocol.usesWalkPlayRules
    internal fun legacyHint(p: Profile) = p.name == "DUSK"
    var protocol by mutableStateOf(editors.default)
    /** The DAC an import (PASTE, OPEN FILE, a file opened with or shared to Contour) is fitted to: the attached one, else the last one found ([LastDac]), else [protocol]. */
    var importTarget by mutableStateOf(editors.default)
    val maxBands: Int get() = LibraryFile.MAX_BANDS
    fun shownPreamp(p: Profile): Double = protocol.shownPreamp(p)
    val profiles = mutableStateListOf<Profile>()
    var currentId by mutableStateOf<String?>(null)
        internal set
    var selectedBand by mutableIntStateOf(0)
        internal set
    var lastSentId by mutableStateOf<String?>(null)
        private set

    /**
     * Counts what the person does to the EQ they will send: picking a profile in the Library, importing or creating one (all of them [choose] with the page opening) and every change of a band or the preamp
     * (typed, dragged, undone). [Sender.presetFoot] compares it with the count at the last read or send of the DUSK-SP: until it moves, the foot button names the cable's preset instead of offering HOLD TO SEND.
     */
    var touches by mutableIntStateOf(0)
        internal set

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
    private data class WriteRequest(val state: SavedState, val changes: Map<String, Profile?>, val history: Map<String, ProfileHistory>, val restore: LibraryRestore?)
    internal var restorePending = false
        private set
    private var saveAfterRestore = false
    private val writes = Channel<WriteRequest>(Channel.UNLIMITED)
    internal val pendingDeletes = HashMap<String, () -> Unit>()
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
        scope.launch(storage) {
            var writtenHistory: Map<String, ProfileHistory>? = null
            for (request in writes) {
                val restore = request.restore
                val failed = try {
                    // Dirty entries remain on the main thread until the whole batch commits.
                    val previous = writtenHistory ?: loadedHistory
                    store.commit(request.state, request.changes, request.history.takeUnless { it == previous }, restore != null)
                    writtenHistory = request.history
                    false
                } catch (e: Exception) {
                    if (restore == null) Log.e(ProfileStore.TAG, "Library save failed", e)
                    true
                }
                withContext(Dispatchers.Main) {
                    if (restore != null) {
                        restorePending = false
                        if (failed) notice = Notice(UiText.res(R.string.app_not_saved), long = true)
                        else restore.publish(this@AppModel)
                    }
                    if (failed) {
                        if (restore == null || dirty.isNotEmpty()) saveError = true
                    } else {
                        request.changes.forEach { (id, value) -> if (dirty.containsKey(id) && dirty[id] == value) dirty.remove(id) }
                        saveError = false
                        request.state.deletedIds.forEach { id -> pendingDeletes.remove(id)?.invoke() }
                        deleting = pendingDeletes.isNotEmpty()
                    }
                    if (restore != null && saveAfterRestore) {
                        saveAfterRestore = false
                        enqueueWrite()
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
                withContext(storage) {
                    store.readLibrary { beforeLoad() }
                    var saved = store.loadState()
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
                        val missing = seeds.filter { seed -> list.none { it.name == seed.name } }
                        list = list + missing
                        list = seeds.map { seed -> list.first { it.name == seed.name } }
                        saved = SavedState(list.map { it.id }, list.first().id, seeded = true)
                        val initial = list.associate { p ->
                            val old = loadedHistory[p.id] ?: ProfileHistory()
                            p.id to old.copy(sent = old.sent ?: EqState(p))
                        }
                        store.commit(saved, missing.associateBy { it.id }, initial)
                        loadedHistory = initial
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
            deletedIds.forEach { id -> dirty[id] = null }
            if (deletedIds.isNotEmpty() || savedState() != saved || history != loadedHistory) saveStateNow()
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

    private fun enqueueWrite() {
        if (loading || loadError) return
        // Edits can continue while storage is busy. Take their snapshot after restore
        // resolves so a queued flush cannot drop the new rows or revive a failed batch.
        if (restorePending) saveAfterRestore = true
        else writes.trySend(WriteRequest(savedState(), dirty.toMap(), history.toMap(), null))
    }

    internal fun enqueueRestore(batch: LibraryRestore) {
        val state = savedState()
        val additions = batch.rows.associateBy { it.id }
        val next = state.copy(order = state.order + additions.keys,
            lastOpen = batch.select ?: state.lastOpen, lastBand = if (batch.select != null) 0 else state.lastBand)
        restorePending = true
        writes.trySend(WriteRequest(next, dirty + additions, history + batch.history, batch))
    }

    internal fun scheduleSave(p: Profile?, id: String) {
        dirty[id] = p
        scheduleState()
    }

    internal fun scheduleState() {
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

    internal fun clampSelection() {
        val n = current?.bands?.size ?: 0
        selectedBand = if (n == 0) 0 else selectedBand.coerceIn(0, n - 1)
    }

    fun setLastSent(id: String?) {
        lastSentId = id
        scheduleState()
    }

    fun byId(id: String?): Profile? = profiles.firstOrNull { it.id == id }

    internal val history = mutableStateMapOf<String, ProfileHistory>()
    private var loadedHistory: Map<String, ProfileHistory> = emptyMap()
    internal var restoring = false
    internal var gestureOpen = false
    internal val gestureRecorded = HashMap<String, Pair<EqState, ProfileHistory>>()

    /**
     * Counts the changes of one profile's SAVED version (send, save-all, creation, SAVE). The snackbar UNDO of a Library SAVE
     * is good only while that profile's count stands where the SAVE left it: a newer save of the same profile is never undone,
     * a save of another profile does not matter. The UNDO of a RESTORE has no such gate (it restores the EQ, not the saved version).
     */
    internal val sentRevision = HashMap<String, Int>()

    sealed interface SentChange {
        data object NoCheckpoint : SentChange
        data object AlreadyThere : SentChange
        class Changed(val undo: () -> Unit) : SentChange
    }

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

    internal fun saveStateNow() {
        stateJob?.cancel()
        enqueueWrite()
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
