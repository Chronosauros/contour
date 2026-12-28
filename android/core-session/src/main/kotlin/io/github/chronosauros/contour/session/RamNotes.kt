package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlinx.serialization.Serializable

/**
 * What has to outlive the app about one DAC unit with RAM A/B. [a] and [b]: B, or a send that runs muted, went out of the EQ [a] and nothing
 * has shown [a] since (a read of it, a way back read band by band, a verified send), so the DAC may hold what must not be saved ([b] names
 * what went out). [sent]: the EQ of the last verified send.
 */
@Serializable
data class RamNote(
    val recordId: String,
    val routeId: String,
    val localUnitKey: String? = null,
    val a: String? = null,
    val b: String? = null,
    val sent: String? = null,
)

interface RamNoteStore {
    fun read(recordId: String, routeId: String, localUnitKey: String?): RamNote?
    /** Replaces the unit's note, durably before it returns: the frames it speaks of leave right after. */
    fun write(note: RamNote)
}

class MemoryRamNoteStore : RamNoteStore {
    private val notes = mutableMapOf<Triple<String, String, String?>, RamNote>()
    override fun read(recordId: String, routeId: String, localUnitKey: String?) = notes[Triple(recordId, routeId, localUnitKey)]
    override fun write(note: RamNote) {
        notes[Triple(note.recordId, note.routeId, note.localUnitKey)] = note
    }
}

/** The kept notes, and the DACs this run of the app saw plugged in. Only the runner lane calls it. */
internal class RamNotes(private val store: RamNoteStore) {
    // Enumerations that appeared after the first sighting of the bus, with the EQ first read from each.
    private val plugged = mutableMapOf<PhysicalEndpointId, String?>()
    private var watching = false

    fun observe(before: List<AttachedEndpoint>, now: List<AttachedEndpoint>) {
        val there = before.mapTo(mutableSetOf()) { it.id }
        if (watching) now.forEach { if (it.id !in there) plugged[it.id] = null }
        watching = true
        plugged.keys.retainAll(now.mapTo(mutableSetOf()) { it.id })
    }

    fun close() {
        plugged.clear()
        watching = false
    }

    private fun note(unit: UnitIdentity, endpoint: AttachedEndpoint) =
        store.read(unit.recordId, unit.routeId, endpoint.localUnitKey)
            ?: RamNote(unit.recordId, unit.routeId, endpoint.localUnitKey)

    private fun change(unit: UnitIdentity, endpoint: AttachedEndpoint, edit: (RamNote) -> RamNote) {
        val note = note(unit, endpoint)
        val next = edit(note)
        if (next != note) store.write(next)
    }

    /** The A this unit is still owed, null when nothing is. */
    fun owed(record: DeviceRecord, unit: UnitIdentity, endpoint: AttachedEndpoint) =
        if (kept(record)) note(unit, endpoint).a else null

    /** Before the first frame of B or of a muted send. */
    fun owing(unit: UnitIdentity, endpoint: AttachedEndpoint, a: String, b: String) =
        change(unit, endpoint) { it.copy(a = a, b = b) }

    /** Before the first frame of an EQ that will be saved: until it is verified, nothing is known of how the DAC plays it. */
    fun writing(record: DeviceRecord, unit: UnitIdentity, endpoint: AttachedEndpoint) {
        if (!kept(record)) return
        plugged.remove(endpoint.id)
        change(unit, endpoint) { it.copy(sent = null) }
    }

    /** B is over and the DAC was asked: it holds A again. */
    fun returned(c: Connection) {
        if (kept(c.binding.device.record)) change(c.unit, c.candidate.endpoint) { it.copy(a = null, b = null) }
    }

    fun sent(c: Connection, state: DacState) {
        if (kept(c.binding.device.record))
            change(c.unit, c.candidate.endpoint) { it.copy(a = null, b = null, sent = state.fingerprint) }
    }

    /** Every read the app takes over. */
    fun read(c: Connection, state: DacState) {
        if (!kept(c.binding.device.record)) return
        val id = c.candidate.endpoint.id
        var owed = false
        change(c.unit, c.candidate.endpoint) { note ->
            when {
                state.fingerprint == note.a -> note.copy(a = null, b = null)
                note.a != null -> note.also { owed = true }
                state.fingerprint != note.sent -> note.copy(sent = null)
                else -> note
            }
        }
        if (id !in plugged) return
        // Still not A: the DAC has held what was sent, so this enumeration is no proof of a power-up.
        if (owed) {
            plugged.remove(id)
            return
        }
        when (plugged[id]) {
            null -> plugged[id] = state.fingerprint
            state.fingerprint -> Unit
            // Another EQ than after the plug-in: something has written since.
            else -> plugged.remove(id)
        }
    }

    /**
     * A DAC that takes part of its preamp register into the filters ([takesPreampIn]) plays register and part alike
     * after a plug-in and after a send that ends with band 1. After another order (bands first, the preamp last) they differ, no read
     * shows it, and the first A/B frame would change the level. Known alike only on the EQ of a verified send, or of a plug-in this run
     * saw with nothing else seen on the DAC since.
     */
    fun preampUnsure(c: Connection, read: DacState): Boolean {
        return c.binding.device.record.takesPreampIn && read.fingerprint != plugged[c.candidate.endpoint.id] &&
            read.fingerprint != note(c.unit, c.candidate.endpoint).sent
    }

    private fun kept(record: DeviceRecord) = record.ab.mode == AbMode.RAM
}
