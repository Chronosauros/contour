package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.LibraryEntry
import io.github.chronosauros.contour.core.LibraryRead
import io.github.chronosauros.contour.core.LibrarySaved
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText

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

fun AppModel.rename(id: String, name: String) = update(id) {
    it.copy(name = name.trim().take(AppModel.NAME_MAX).ifEmpty { it.name })
}

fun AppModel.setHeadphones(id: String, sub: String) = update(id) { it.copy(subtitle = sub.trim().take(40)) }

fun AppModel.setIcon(id: String, icon: String) = update(id) { it.copy(icon = icon) }

// ---- library ------------------------------------------------------------------------------------

/** [name] is one this build gives a new profile by itself (PROFILE 4), not one the person chose. */
fun AppModel.isDefaultName(name: String): Boolean = (1..profiles.size + 100).any { names.profile(it) == name }

private fun AppModel.nextDefaultName(): String {
    var n = active.size + 1
    while (profiles.any { it.name == names.profile(n) }) n++
    return names.profile(n)
}

/** New profiles start with an internal EQ checkpoint, independent of the last DAC send. */
fun AppModel.create(bands: List<Band>, preampDb: Double?, name: String? = null, sub: String = "", icon: String = "headphones", open: Boolean = true): Profile {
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

internal fun AppModel.refreshImport(previous: Profile, bands: List<Band>, preampDb: Double?, name: String?): Profile {
    val refreshed = previous.copy(name = name ?: previous.name, bands = bands.map { it.copy(id = bandId()) },
        preampDb = preampDb, updatedAt = System.currentTimeMillis())
    profiles[profiles.indexOf(previous)] = refreshed
    setSent(previous.id, EqState(refreshed))
    scheduleSave(refreshed, previous.id)
    if (currentId == previous.id) clampSelection()
    return refreshed
}

fun AppModel.duplicate(id: String) {
    val src = byId(id) ?: return
    val now = System.currentTimeMillis()
    val ids = src.bands.associate { it.id to bandId() }
    val copy = src.copy(id = newId(), name = src.name.take(AppModel.NAME_MAX - 2) + " 2", bands = src.bands.map { it.copy(id = ids.getValue(it.id)) }, createdAt = now, updatedAt = now)
    profiles.add(profiles.indexOfFirst { it.id == id } + 1, copy)
    // The copy looks like the source: the same SAVED version (band ids carried over) and the same working copy.
    val saved = history[id]?.sent ?: EqState(src)
    setSent(copy.id, saved.copy(bands = saved.bands.map { it.copy(id = ids[it.id] ?: bandId()) }))
    scheduleSave(copy, copy.id)
}

/** Keep the row in place and move selection only when deleting the current profile. */
fun AppModel.setArchived(id: String, archived: Boolean) {
    if (id in pendingDeletes) return
    update(id) { it.copy(archived = archived) }
    if (archived && currentId == id) {
        val i = profiles.indexOfFirst { it.id == id }
        currentId = (profiles.drop(i + 1).firstOrNull { !it.archived }
            ?: profiles.take(i).lastOrNull { !it.archived })?.id
        selectedBand = 0
    }
}

/**
 * REORDER PROFILES (owner 16.11.2026): the active profile [id] moves to place [to] among the active profiles. Archived profiles keep their
 * places in [profiles], so a profile unarchived later comes back where it was. The order is saved with the state (state.order).
 */
fun AppModel.moveActive(id: String, to: Int) {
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
fun AppModel.libraryBackupSnapshot(): List<LibraryEntry>? {
    if (loading || loadError) return null
    return profiles.filterNot { it.id in pendingDeletes }.map { p ->
        val saved = history[p.id]?.sent ?: EqState(p)
        LibraryEntry(p, LibrarySaved(saved.bands, saved.preampDb))
    }
}

/** A profile as RESTORE FROM BACKUP compares it: everything the person sees of it, the band ids left out. */
private data class ProfileShape(val name: String, val subtitle: String, val icon: String, val archived: Boolean, val working: EqState, val saved: EqState)

private fun AppModel.shapeOf(p: Profile, saved: EqState = history[p.id]?.sent ?: EqState(p)) =
    ProfileShape(p.name, p.subtitle, p.icon, p.archived, EqState(p.bands.map { it.copy(id = "") }, p.preampDb),
        EqState(saved.bands.map { it.copy(id = "") }, saved.preampDb))

/**
 * RESTORE FROM BACKUP: adds the profiles of a library file after the existing ones, in the file's order, and says what it did in [notice]. Nothing is removed or replaced: a profile that is
 * already in the library (same name, headphones line, icon, archived flag, working and SAVED EQ, band ids aside) is skipped, so restoring the same backup twice adds nothing. Every added
 * profile and band gets a new id (a reused profile id could be a deleted one, which the next start would delete again), the SAVED version comes with it with the same band ids as the working
 * copy, an archived profile comes back archived. The page, the selected band, ON DAC and the touches stay as they are - only a library with no active
 * profile makes the first added active one current. Nothing here goes near the DAC.
 */
fun AppModel.restoreLibrary(read: LibraryRead.Library) {
    if (loading || loadError || restorePending) return
    val noActive = profiles.none { !it.archived }
    // Match each existing row only once. Two identical rows in one backup are two user profiles.
    val known = profiles.groupingBy { shapeOf(it) }.eachCount().toMutableMap()
    val additions = mutableListOf<Profile>()
    val checkpoints = mutableMapOf<String, ProfileHistory>()
    var already = 0
    var firstActive: Profile? = null
    for (e in read.entries) {
        val src = e.profile
        val ids = src.bands.associate { it.id to bandId() }
        val bands = src.bands.map { it.copy(id = ids.getValue(it.id)) }
        // Preserve imported text even when it exceeds the limits for typing a new name.
        val p = src.copy(id = newId(), bands = bands)
        val saved = e.saved?.let { s -> EqState(s.bands.map { it.copy(id = ids[it.id] ?: bandId()) }, s.preampDb) } ?: EqState(p)
        val shape = shapeOf(p, saved)
        val remaining = known[shape] ?: 0
        if (remaining > 0) {
            known[shape] = remaining - 1
            already++
            continue
        }
        additions.add(p)
        // A file carries no edit steps, so unsaved edits get one: UNDO goes back to SAVED, as after an update in place.
        checkpoints[p.id] = ProfileHistory(undo = if (shape.saved != shape.working) listOf(saved) else emptyList(), sent = saved)
        if (firstActive == null && !p.archived) firstActive = p
    }
    val report = restoreNotice(additions.size, already, read.skipped, read.entries.size)
    if (additions.isEmpty()) notice = report
    else enqueueRestore(LibraryRestore(additions, checkpoints, firstActive?.id?.takeIf { noActive }, report))
}

/** A restore remains private to the writer until the library and its SAVED curves commit. */
internal class LibraryRestore(
    val rows: List<Profile>,
    val history: Map<String, ProfileHistory>,
    val select: String?,
    private val report: Notice,
) {
    fun publish(model: AppModel) {
        val choose = select != null && model.active.isEmpty()
        model.history.putAll(history)
        model.profiles.addAll(rows)
        if (choose) {
            model.currentId = select
            model.selectedBand = 0
        }
        model.notice = report
    }
}

private fun AppModel.restoreNotice(added: Int, already: Int, unreadable: Int, entries: Int): Notice {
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
