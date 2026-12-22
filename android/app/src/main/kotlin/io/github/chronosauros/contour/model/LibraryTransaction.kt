package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.platform.storage.child
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * One process, one writer. A pending directory always means rollback, including during
 * recovery itself. Moving the directory to done commits every change at once. Only the
 * temporary names differ from the 1.9 layout. This covers process death, not power loss.
 */
internal class LibraryTransaction(private val root: File, private val checkpoint: (String) -> Unit) {
    private val pending get() = root.child(".library-pending")
    private val done get() = root.child(".library-done")

    // A profile may itself be named state or history. Keep its namespace separate.
    private fun target(key: String): File = when (key) {
        "state.json", "history.json" -> root.child(key)
        else -> {
            require(profileKey.matches(key))
            root.child("profiles").child(key.removePrefix("p-"))
        }
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun contents(dir: File): List<File> =
        (dir.list() ?: throw IOException("Cannot inspect library transaction")).sorted().map {
            dir.child(it).also { file -> if (!file.isFile) throw IOException("Invalid library transaction") }
        }

    private fun discard(dir: File) {
        for (file in contents(dir)) {
            Files.delete(file.toPath())
            checkpoint("discard ${file.name}")
        }
        Files.delete(dir.toPath())
        checkpoint("discard ${dir.name}")
    }

    fun recover() {
        if (!Files.notExists(done.toPath())) discard(done)
        if (Files.notExists(pending.toPath())) return
        for (file in contents(pending)) {
            when {
                file.name.startsWith("old-") -> move(file, target(file.name.removePrefix("old-")))
                file.name.startsWith("absent-") -> Files.deleteIfExists(target(file.name.removePrefix("absent-")).toPath())
                else -> continue // staged bytes may be incomplete
            }
            checkpoint("rollback ${file.name}")
        }
        discard(pending)
    }

    /** Caller holds the process lock and has completed recovery. Null bytes mean delete. */
    fun commit(changes: Map<String, ByteArray?>) {
        if (changes.isEmpty()) return
        if (!pending.mkdir()) throw IOException("Cannot start library transaction")
        try {
            checkpoint("begin")
            for ((key, bytes) in changes) {
                if (bytes == null) continue
                pending.child("new-$key").outputStream().use { out ->
                    checkpoint("open $key")
                    out.write(bytes)
                    checkpoint("write $key")
                    out.fd.sync()
                    checkpoint("sync $key")
                }
                checkpoint("close $key")
            }
            for ((key, bytes) in changes) {
                val file = target(key)
                if (Files.notExists(file.toPath())) {
                    Files.createFile(pending.child("absent-$key").toPath())
                } else {
                    if (!file.isFile) throw IOException("Invalid library file")
                    move(file, pending.child("old-$key"))
                }
                checkpoint("preserved $key")
                if (bytes != null) move(pending.child("new-$key"), file)
                checkpoint("published ${file.name}")
            }
            move(pending, done)
        } catch (e: Exception) {
            recover()
            throw e
        }
        // A cleanup error cannot turn a committed restore into a failure. Retry on next access.
        try {
            checkpoint("committed")
            discard(done)
        } catch (_: IOException) {
            // The old files are no longer live.
        }
    }

    companion object {
        // Startup migration and the model use separate ProfileStore instances.
        val lock = Any()
        private val profileKey = Regex("p-[A-Za-z0-9_-]{1,64}\\.json")
    }
}
