package io.github.chronosauros.contour.session

import kotlin.io.path.*
import kotlinx.serialization.json.Json

/** The crashed process loses access before stack unwinding can clear its intent.
 * A new process opens the same file, without sharing a store or an in-memory record. */
internal class InterruptionJournal(path: String) : JournalStore {
    private val file = Path(path)
    var crashed = false

    override fun read(): PendingWriteRecord? =
        if (file.exists()) Json.decodeFromString(file.readText()) else null

    override fun write(record: PendingWriteRecord) {
        check(!crashed)
        val temp = file.resolveSibling("pending.tmp")
        temp.writeText(Json.encodeToString(record))
        temp.moveTo(file, overwrite = true)
    }

    override fun clear() {
        if (!crashed) file.deleteIfExists()
    }
}
