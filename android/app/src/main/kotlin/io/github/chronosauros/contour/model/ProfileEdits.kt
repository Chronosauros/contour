package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.core.isShelf
import io.github.chronosauros.contour.core.Preamp
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import kotlin.math.ln
import kotlin.math.sqrt
import io.github.chronosauros.contour.session.DeviceEditorSpec
import io.github.chronosauros.contour.model.AppModel.SentChange

// ---- editing --------------------------------------------------------------------------------------

fun AppModel.update(id: String? = currentId, transform: (Profile) -> Profile) {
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

/** A new step: [before] goes on top of UNDO and REDO is gone. */
private fun AppModel.record(id: String, before: EqState) {
    val h = history[id] ?: ProfileHistory()
    history[id] = h.copy(undo = (h.undo + before).takeLast(AppModel.HISTORY_MAX), redo = emptyList())
}

/** A finger went down on Tune: everything it changes until the last finger is up is one step. */
fun AppModel.beginGesture() {
    if (gestureOpen) return
    gestureOpen = true
    gestureRecorded.clear()
}

/** The last finger is up. A drag that came back to where it started leaves no step behind. */
fun AppModel.endGesture() {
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

private fun AppModel.applyEq(id: String, s: EqState) {
    restoring = true
    try {
        update(id) { it.copy(bands = s.bands, preampDb = s.preampDb) }
    } finally {
        restoring = false
    }
    clampSelection()
    scheduleState()
}

fun AppModel.canUndo(p: Profile?): Boolean = p != null && history[p.id]?.undo?.isNotEmpty() == true
fun AppModel.canRedo(p: Profile?): Boolean = p != null && history[p.id]?.redo?.isNotEmpty() == true

/** RESTORE has something to bring back: the working copy (the profile's own EQ) differs from its SAVED version (EDITED). */
fun AppModel.canRevertToSent(p: Profile?): Boolean {
    val s = p?.let { history[it.id]?.sent } ?: return false
    return s != EqState(p)
}

/** The bands of the SAVED version, which is what a Library card draws; the working copy for a profile without one. */
fun AppModel.savedBands(p: Profile): List<Band> = history[p.id]?.sent?.bands ?: p.bands

/** The complete EQ drawn by a Library card, including its saved preamp for DAC matching. */
fun AppModel.savedProfile(p: Profile): Profile = history[p.id]?.sent?.let { p.copy(bands = it.bands, preampDb = it.preampDb) } ?: p

/**
 * The EQ behind [savedProfile] as one object: the SAVED version, or [p] itself while it has none. It is the same object for as long as that EQ stands
 * (an edit of the working copy does not replace it), so an answer that depends on the saved EQ alone can be kept between edits.
 */
fun AppModel.savedEqKey(p: Profile): Any = history[p.id]?.sent ?: p

fun AppModel.undo() {
    val p = current ?: return
    val h = history[p.id] ?: return
    val s = h.undo.lastOrNull() ?: return
    history[p.id] = h.copy(undo = h.undo.dropLast(1), redo = (h.redo + EqState(p)).takeLast(AppModel.HISTORY_MAX))
    applyEq(p.id, s)
}

fun AppModel.redo() {
    val p = current ?: return
    val h = history[p.id] ?: return
    val s = h.redo.lastOrNull() ?: return
    history[p.id] = h.copy(undo = (h.undo + EqState(p)).takeLast(AppModel.HISTORY_MAX), redo = h.redo.dropLast(1))
    applyEq(p.id, s)
}

/** Back to the SAVED version; one UNDO step like any other edit. */
fun AppModel.revertToSent() {
    val p = current ?: return
    if (!canRevertToSent(p)) return
    val s = history[p.id]?.sent ?: return
    record(p.id, EqState(p))
    applyEq(p.id, s)
}

internal fun AppModel.setSent(id: String, sent: EqState?) {
    history[id] = (history[id] ?: ProfileHistory()).copy(sent = sent)
    sentRevision[id] = (sentRevision[id] ?: 0) + 1
}

/** HOLD TO SEND verified [p] on the DAC: it becomes the SAVED version of its profile. */
fun AppModel.markSent(p: Profile) {
    setSent(p.id, EqState(p))
    setLastSent(p.id)
}

/** Save every live profile, including archived ones, as its SAVED version, without a DAC send. */
fun AppModel.saveAllAsSent(): Int {
    if (loading || loadError || deleting || profiles.isEmpty()) return 0
    val snapshots = profiles.associate { it.id to EqState(it) }
    snapshots.forEach { (id, snapshot) -> setSent(id, snapshot) }
    // One queued write for the complete batch; lastSentId still identifies the actual last DAC send.
    saveStateNow()
    return snapshots.size
}

/** What a Library RESTORE / SAVE did: nothing to do, or a change that [Changed.undo] takes back. */
/** Library RESTORE: the EQ of [id] (any row, not only the current profile) back to its SAVED version; one UNDO step like [revertToSent]. */
fun AppModel.restoreSent(id: String): SentChange {
    val p = byId(id) ?: return SentChange.AlreadyThere
    val sent = history[id]?.sent ?: return SentChange.NoCheckpoint
    val before = EqState(p)
    if (sent == before) return SentChange.AlreadyThere
    record(id, before)
    applyEq(id, sent)
    return SentChange.Changed { undoRestoreSent(id, before, sent) }
}

/** The snackbar's UNDO of [restoreSent] (not gated by a newer save: it only puts the EQ back): while the profile still stands as the restore left it, the restore's own step is taken back. */
private fun AppModel.undoRestoreSent(id: String, before: EqState, restored: EqState) {
    val p = byId(id) ?: return
    val h = history[id]
    if (h != null && h.undo.lastOrNull() == before && EqState(p) == restored) history[id] = h.copy(undo = h.undo.dropLast(1))
    else record(id, EqState(p))
    applyEq(id, before)
}

/** Library SAVE: the EQ of [id] as it is now becomes its SAVED version. Only the saved version changes: never the EQ, never [lastSentId]. */
fun AppModel.overwriteSent(id: String): SentChange {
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

/** The gain of an emulated HIGH SHELF stays on the grid of the DAC's preamp ([DeviceEditorSpec.highShelfStepDb]), however the band got here (type switch, node drag, slider, typed value). */
private fun Band.onShelfGrid(protocol: DeviceEditorSpec): Band {
    val step = protocol.highShelfStepDb ?: return this
    return if (type == FilterType.HIGH_SHELF && gainDb.isFinite()) copy(gainDb = Math.round(gainDb / step) * step) else this
}

fun AppModel.setBand(index: Int, band: Band) = update { p ->
    val old = p.bands.getOrNull(index) ?: return@update p
    // Type switches and graph pinches bypass the Q slider. Leave unrelated edits alone.
    val edited = if (band.type.isShelf && (band.type != old.type || band.q != old.q)) {
        val range = protocol.qRange(band.type)
        if (range.start == range.endInclusive) band.copy(q = range.start) else band
    } else band
    p.copy(bands = p.bands.toMutableList().also { it[index] = edited.passGainZero().onShelfGrid(protocol) })
}

/** A drag may finish after a profile switch, band deletion, or another edit. Transform only the live band. */
fun AppModel.transformBandIfCurrent(profileId: String, index: Int, bandId: String, transform: (Band) -> Band) {
    if (currentId != profileId) return
    update(profileId) { p ->
        if (currentId != profileId || p.bands.getOrNull(index)?.id != bandId) p
        else p.copy(bands = p.bands.toMutableList().also { it[index] = transform(it[index]).passGainZero().onShelfGrid(protocol) })
    }
}

/** Adds a PEAK band (Q 1) at [freq] / [gain], or 0 dB in the widest gap; selects it. False when full. */
fun AppModel.addBand(freq: Double? = null, gain: Double = 0.0): Boolean {
    val p = current ?: return false
    if (p.bands.size >= maxBands) return false
    val caps = protocol.caps
    val f = freq ?: widestGapMiddle(p.bands.map { it.freqHz }, caps.freqMinHz, caps.freqMaxHz)
    val band = Band(bandId(), FilterType.PEAK, Math.round(f).toDouble().coerceIn(caps.freqMinHz, caps.freqMaxHz), round1(gain.coerceIn(caps.gainMinDb, caps.gainMaxDb)), 0.71)
    update { it.copy(bands = it.bands + band) }
    selectBand(p.bands.size)
    return true
}

fun AppModel.deleteBand(index: Int) {
    update { p -> p.copy(bands = p.bands.filterIndexed { i, _ -> i != index }) }
    if (selectedBand >= index && selectedBand > 0) selectedBand--
    clampSelection()
    scheduleState()
}

/** CLEAR EQ: back to one flat band and AUTO preamp; one UNDO step like any other edit. */
fun AppModel.clearEq(id: String) {
    update(id) { it.copy(bands = listOf(flatBand()), preampDb = null) }
    if (id == currentId) {
        selectedBand = 0
        scheduleState()
    }
}

/** Already one flat band with AUTO preamp: nothing for CLEAR EQ to do. */
fun AppModel.isClear(p: Profile): Boolean = p.preampDb == null && p.bands.size == 1 &&
    p.bands[0].let { it.enabled && it.gainDb == 0.0 && it.type == FilterType.PEAK }

fun AppModel.toggleBypass(index: Int) = update { p ->
    p.copy(bands = p.bands.mapIndexed { i, b -> if (i == index) b.copy(enabled = !b.enabled) else b })
}

fun AppModel.setType(type: FilterType) {
    val p = current ?: return
    val b = p.bands.getOrNull(selectedBand) ?: return
    if (b.type != type) setBand(selectedBand, b.copy(type = type).passGainZero())
}

/** AUTO off starts manual at the shown (curve-domain) value, so the device register does not change. */
fun AppModel.setPreampAuto(auto: Boolean) {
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
fun AppModel.setPreamp(db: Double): Boolean {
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
fun AppModel.preampAccepted(bands: List<Band>, db: Double): Boolean =
    acceptsStoredPreamp(bands, Preamp.floorTo(db, protocol.preampStep), db)

private fun AppModel.acceptsStoredPreamp(bands: List<Band>, stored: Double, typed: Double = stored): Boolean {
    if (!stored.isFinite()) return false
    if (protocol.usesWalkPlayRules) return protocol.preampFits(bands, stored)
    // Keep the native field's range check even when flooring would hide an out-of-range entry.
    val range = protocol.preampMin..protocol.preampMax
    return typed in range && stored in range
}

/** Why [preampAccepted] says no for [db] (the planner's own refusal text where it has one), or null when it takes it. */
fun AppModel.preampRefusal(bands: List<Band>, db: Double): UiText? {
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
private fun AppModel.nearestAcceptedPreamp(bands: List<Band>, db: Double): Double? {
    val step = protocol.preampStep
    for (k in 1..(40 / step).toInt()) for (s in intArrayOf(1, -1)) {
        val candidate = Preamp.floorTo(db + s * k * step, step)
        if (acceptsStoredPreamp(bands, candidate)) return candidate
    }
    return null
}

/** Why the device would not take the STORED [db] as it is (the planner's own rule, no rounding of it), or null. */
fun AppModel.storedPreampRefusal(bands: List<Band>, db: Double): UiText? =
    protocol.preampRefusal(bands, db)?.let { UiText.Core(it) }
        ?: if (!protocol.usesWalkPlayRules && !(db.isFinite() && db in protocol.preampMin..protocol.preampMax)) UiText.res(R.string.preamp_enter_in_range) else null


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
