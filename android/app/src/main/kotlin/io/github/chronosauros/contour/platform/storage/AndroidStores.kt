package io.github.chronosauros.contour.platform.storage

import io.github.chronosauros.contour.session.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json

/** All callers are single-process. Reject symlinks, including dangling links, before opening. */
internal fun File.child(name: String): File {
    require(name.isNotEmpty() && '/' !in name && name != ".." && name != ".")
    val file = File(this, name)
    require(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile == canonicalFile)
    return file
}

private fun File.replace(bytes: ByteArray, verify: Boolean = false) {
    val directory = requireNotNull(parentFile)
    if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Storage unavailable")
    val temp = File.createTempFile(".$name.", ".tmp", directory)
    try {
        temp.outputStream().use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (verify && !bytes.contentEquals(temp.readBytes())) throw IOException("Backup differs")
        Files.move(temp.toPath(), toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
}

private inline fun <reified T> File.saveJson(value: T) = replace(Json.encodeToString(value).encodeToByteArray())
private inline fun <reified T> File.loadJson(): T? =
    if (Files.notExists(toPath())) null else Json.decodeFromString<T>(readText())

/** Separate installation key so the same serial or address cannot be correlated across installs. */
internal class LocalUnitKeys(private val root: File) {
    private val secret by lazy {
        val key = root.child("unit-key.bin")
        if (Files.notExists(key.toPath())) key.replace(SecureRandom().generateSeed(32))
        SecretKeySpec(key.readBytes().also { require(it.size == 32) }, "HmacSHA256")
    }

    fun digest(identity: String): String = Mac.getInstance("HmacSHA256").run {
        init(secret)
        doFinal(identity.encodeToByteArray()).toHexString()
    }
}

internal class AndroidJournalStore(private val root: File) : JournalStore {
    private val file get() = root.child("pending-write-journal.json")
    override fun read(): PendingWriteRecord? = file.loadJson()
    override fun write(record: PendingWriteRecord) = file.saveJson(record)
    override fun clear() { Files.deleteIfExists(file.toPath()) }
}

internal class AndroidLedgerStore(private val root: File) : LedgerStore {
    private val file get() = root.child("slot-ledger.json")
    private fun all() = file.loadJson<List<SlotLedger>>().orEmpty()

    @Synchronized
    override fun read(recordId: String, routeId: String) =
        all().singleOrNull { it.recordId == recordId && it.routeId == routeId }

    @Synchronized
    override fun write(ledger: SlotLedger) {
        file.saveJson(all().filterNot { it.recordId == ledger.recordId && it.routeId == ledger.routeId } + ledger)
    }
}

internal class AndroidRamNoteStore(private val root: File) : RamNoteStore {
    private val file get() = root.child("dac-ram-notes.json")
    private fun all() = file.loadJson<List<RamNote>>().orEmpty()
    private fun RamNote.of(recordId: String, routeId: String, localUnitKey: String?) =
        this.recordId == recordId && this.routeId == routeId && this.localUnitKey == localUnitKey

    @Synchronized
    override fun read(recordId: String, routeId: String, localUnitKey: String?) =
        all().singleOrNull { it.of(recordId, routeId, localUnitKey) }

    @Synchronized
    override fun write(note: RamNote) {
        file.saveJson(all().filterNot { it.of(note.recordId, note.routeId, note.localUnitKey) } + note)
    }
}

internal class AndroidBackupStore(private val root: File) : BackupStore {
    private fun file(recordId: String, unconfirmed: Boolean = false): File {
        require(recordId.matches(Regex("[a-z0-9][a-z0-9-]*")))
        // The extra dot cannot occur in a record ID. Never fall back between the two files.
        val suffix = if (unconfirmed) ".unconfirmed.bin" else ".bin"
        return root.child("reset-backups").child(recordId + suffix)
    }

    // A later BACKUP can be cancelled. Keep the image approved for reset independently.
    private fun recovery(recordId: String, key: String?): File {
        val dir = requireNotNull(file(recordId).parentFile)
        require(key == null || key.matches(Regex("[a-f0-9]{64}")))
        return dir.child("$recordId.${key ?: "usb"}.restore")
    }

    override fun keepForRestore(recordId: String, key: String?, bytes: ByteArray) {
        recovery(recordId, key).replace(bytes, verify = true)
    }

    override fun readForRestore(recordId: String, key: String?): ByteArray? {
        val saved = recovery(recordId, key).load()
        // Older confirmed .bin files have no unit key. Never open them on a serial-bearing unit.
        if (saved == null && key == null) return read(recordId)
        return saved?.takeIf { it.isNotEmpty() }
    }

    private fun File.load() = if (Files.notExists(toPath())) null else readBytes()

    override fun save(recordId: String, bytes: ByteArray) = file(recordId).replace(bytes)
    override fun saveKeepingPrevious(recordId: String, bytes: ByteArray) {
        val current = file(recordId)
        // Keep the active file intact until both the archive and its replacement are durable.
        val previous = current.load()
        val legacy = recovery(recordId, null)
        if (Files.notExists(legacy.toPath())) legacy.replace(previous ?: byteArrayOf(), verify = true)
        if (previous != null) {
            val archive = requireNotNull(current.parentFile).child("$recordId.${UUID.randomUUID()}.bin")
            archive.replace(previous, verify = true)
        }
        current.replace(bytes, verify = true)
    }

    override fun read(recordId: String) = file(recordId).load()
    override fun saveUnconfirmed(recordId: String, bytes: ByteArray) =
        file(recordId, unconfirmed = true).replace(bytes, verify = true)
    override fun readUnconfirmed(recordId: String) = file(recordId, unconfirmed = true).load()
}

internal class AndroidAbOptInStore(private val root: File) : AbOptInStore {
    private val file get() = root.child("ab-opt-in.json")
    private fun all() = file.loadJson<Set<String>>().orEmpty()
    override fun enabled(recordId: String) = recordId in all()
    @Synchronized
    override fun set(recordId: String, enabled: Boolean) {
        file.saveJson(if (enabled) all() + recordId else all() - recordId)
    }
}

internal class SessionStores(
    val journal: JournalStore,
    val ledger: LedgerStore,
    val backups: BackupStore,
    val optIn: AbOptInStore,
    val ramNotes: RamNoteStore,
) {
    constructor(root: File) : this(AndroidJournalStore(root), AndroidLedgerStore(root),
        AndroidBackupStore(root), AndroidAbOptInStore(root), AndroidRamNoteStore(root))
}
