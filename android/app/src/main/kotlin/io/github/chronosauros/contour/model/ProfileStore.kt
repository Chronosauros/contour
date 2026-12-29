package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.core.Profile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** filesDir/state.json: everything the library needs besides the profiles themselves. */
@Serializable
data class SavedState(
    val order: List<String> = emptyList(),
    val lastOpen: String? = null,
    val lastBand: Int = 0,
    val lastSent: String? = null,
    val seeded: Boolean = false,
    val deletedIds: Set<String> = emptySet(),
    val undoMigrated: Boolean = false,
)

/** Per-profile JSON and state.json. All methods are invoked by the process-owned IO worker. */
class ProfileStore(filesDir: File) {
    internal var checkpoint: (String) -> Unit = {}
    private val root = filesDir
    private val dir = File(root, "profiles")
    private val stateFile = File(root, "state.json")
    private val historyFile = File(root, "history.json")
    private var historyWritable = false

    /** Profile files the last [loadProfiles] could not read. They stay where they are, so a later build may still open them. */
    internal var unreadable = emptySet<String>()
        private set
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false; encodeDefaults = true }
    private val safeId = Regex("[A-Za-z0-9_-]{1,64}")

    private fun validate(id: String) {
        if (!safeId.matches(id)) throw IOException("Invalid profile id")
    }

    // Check canonical containment as well as the strict single-component id (including symlinked directories/files).
    private fun confined(file: File, parent: File): File {
        if (file.canonicalFile.parentFile != parent.canonicalFile || file.canonicalFile.name != file.name ||
            (parent != root && parent.canonicalFile.parentFile != root.canonicalFile))
            throw IOException("Storage path escapes app directory")
        return file
    }

    private fun profileFile(id: String): File {
        validate(id)
        return confined(File(dir, "$id.json"), dir)
    }

    private val transaction = LibraryTransaction(root) { checkpoint(it) }

    internal fun <T> readLibrary(block: () -> T): T = synchronized(LibraryTransaction.lock) {
        transaction.recover()
        block()
    }

    /**
     * The order may name profiles whose file is gone: one lost file must not close the library (#156), so the caller opens what [loadProfiles] returns.
     * A state.json that cannot be understood is kept beside it (state.unreadable.json) and costs the order and the selection only. A failed read is
     * still an error: it is not evidence of damage.
     */
    fun loadState(): SavedState? = readLibrary { readState() }

    private fun readState(): SavedState? {
        if (!root.isDirectory || root.listFiles() == null) throw IOException("Cannot read app storage")
        val statePath = confined(stateFile, root)
        if (!statePath.exists()) return null
        val bytes = statePath.readBytes()
        return try {
            parseState(bytes.decodeToString())
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Library state not readable; keeping a copy and rebuilding the order", e)
            try {
                atomicWrite(confined(File(root, "state.unreadable.json"), root), bytes)
            } catch (copy: IOException) {
                android.util.Log.w(TAG, "Could not keep the unreadable state", copy)
            }
            SavedState(seeded = true)
        }
    }

    private fun parseState(text: String): SavedState {
        val fields = json.parseToJsonElement(text).jsonObject
        val safe = if (fields["undoMigrated"] == JsonPrimitive(true)) fields else JsonObject(fields - "undoMigrated")
        val state = json.decodeFromJsonElement(SavedState.serializer(), safe)
        (state.order + state.deletedIds + listOfNotNull(state.lastOpen, state.lastSent)).forEach(::validate)
        if (state.order.size != state.order.toSet().size) throw IOException("Duplicate ids in state order")
        return state
    }

    /** Every profile that can be read. The others are left untouched and listed in [unreadable]. */
    fun loadProfiles(deletedIds: Set<String> = emptySet()): List<Profile> {
        deletedIds.forEach(::validate)
        val files = if (dir.exists()) {
            if (dir.canonicalFile.parentFile != root.canonicalFile) throw IOException("Profiles path escapes app directory")
            dir.listFiles() ?: throw IOException("Cannot list profiles")
        } else emptyArray()
        val skipped = mutableSetOf<String>()
        val profiles = files.filter { it.name.endsWith(".json") }.mapNotNull { file ->
            val id = file.name.removeSuffix(".json")
            if (id in deletedIds) return@mapNotNull null
            try {
                val profile = json.decodeFromString(Profile.serializer(), profileFile(id).readText())
                if (profile.id != id) throw IOException("Profile id does not match file $id")
                profile
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Profile file not readable; left in place", e)
                if (safeId.matches(id)) skipped.add(id)
                null
            }
        }
        unreadable = skipped
        return profiles
    }

    fun save(p: Profile) {
        validate(p.id)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create profiles directory")
        atomicWrite(profileFile(p.id), json.encodeToString(Profile.serializer(), p))
    }

    /** Publish one complete editor snapshot, including tombstones and SAVED checkpoints. */
    internal fun commit(
        state: SavedState,
        changes: Map<String, Profile?>,
        history: Map<String, ProfileHistory>?,
        restoring: Boolean = false,
    ) = synchronized(LibraryTransaction.lock) {
        transaction.recover()
        if (restoring && !historyWritable) throw IOException("Cannot store restored checkpoints")
        val files = linkedMapOf<String, ByteArray?>()
        for ((id, profile) in changes) {
            val file = profileFile(id)
            if (profile == null) {
                require(id in state.deletedIds)
                if (!java.nio.file.Files.notExists(file.toPath())) files["p-${file.name}"] = null
            } else {
                require(id == profile.id)
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create profiles directory")
                files["p-${file.name}"] = json.encodeToString(Profile.serializer(), profile).encodeToByteArray()
            }
        }
        (state.order + state.deletedIds + listOfNotNull(state.lastOpen, state.lastSent)).forEach(::validate)
        // Do not seal the migration if history could not be read and safely rewritten.
        val next = json.encodeToString(SavedState.serializer(), if (historyWritable) state else state.copy(undoMigrated = false))
        if (!confined(stateFile, root).isFile || stateFile.readText() != next)
            files[stateFile.name] = next.encodeToByteArray()
        if (history != null && historyWritable) {
            history.keys.forEach(::validate)
            files[historyFile.name] = json.encodeToString(HistoryFile.serializer(), HistoryFile(history)).encodeToByteArray()
        }
        transaction.commit(files)
    }

    fun saveState(s: SavedState) {
        (s.order + s.deletedIds + listOfNotNull(s.lastOpen, s.lastSent)).forEach(::validate)
        atomicWrite(confined(stateFile, root), json.encodeToString(SavedState.serializer(), s))
    }

    /**
     * The edit history is a convenience: an unreadable file never blocks the library. But the file holds every profile's UNDO steps and SAVED version, and
     * the app writes the history it loaded back within a second, so what cannot be read is first kept beside it (history.unreadable.json), and the profiles
     * are then read one by one: an entry this build does not understand (a filter type from a newer version) costs that profile its history, not all of them.
     */
    fun loadHistory(): Map<String, ProfileHistory> = try {
        historyWritable = false
        val file = confined(historyFile, root)
        // A failed read or directory lookup is not evidence that there is no history.
        val files = root.list() ?: throw IOException("Cannot inspect app storage")
        if (file.name !in files) {
            historyWritable = true
            emptyMap()
        } else {
            val bytes = file.readBytes()
            try {
                val text = bytes.decodeToString(throwOnInvalidSequence = true)
                val profiles = json.decodeFromString(HistoryFile.serializer(), text).profiles
                historyWritable = true
                profiles.filterKeys { safeId.matches(it) }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Edit history not readable as a whole; keeping a copy and reading it profile by profile", e)
                val name = if ("history.unreadable.json" !in files) "history.unreadable.json"
                    else "history.unreadable-${java.util.UUID.randomUUID()}.json"
                try {
                    atomicWrite(confined(File(root, name), root), bytes)
                    historyWritable = true
                } catch (copy: IOException) {
                    android.util.Log.w(TAG, "Could not preserve history; keeping the original", copy)
                }
                val entries = (json.parseToJsonElement(bytes.decodeToString()) as? JsonObject)?.get("profiles") as? JsonObject ?: throw e
                entries.mapNotNull { (id, entry) ->
                    if (!safeId.matches(id)) null
                    else runCatching { id to json.decodeFromJsonElement(ProfileHistory.serializer(), entry) }.getOrNull()
                }.toMap()
            }
        }
    } catch (e: Exception) {
        android.util.Log.w(TAG, "Edit history unreadable; starting empty", e)
        emptyMap()
    }

    fun saveHistory(h: Map<String, ProfileHistory>) {
        // Keep the original history untouched while the writer finishes profiles, state and deletes.
        if (!historyWritable) return
        h.keys.forEach(::validate)
        atomicWrite(confined(historyFile, root), json.encodeToString(HistoryFile.serializer(), HistoryFile(h)))
    }

    private fun atomicWrite(target: File, text: String) = atomicWrite(target, text.toByteArray(Charsets.UTF_8))

    /** fsync temp then rename without removing the previous target. Directory rename metadata is not fsynced. */
    private fun atomicWrite(target: File, bytes: ByteArray) {
        if (target.parentFile?.isDirectory != true && target.parentFile?.mkdirs() != true)
            throw IOException("Cannot create storage directory")
        val tmp = confined(File(target.parentFile, ".${target.name}.tmp"), target.parentFile!!)
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("Cannot replace ${target.name}; previous file kept")
        }
    }

    companion object { const val TAG = "ContourStore" }
}
