package io.github.chronosauros.contour.usb

import io.github.chronosauros.contour.DocumentWriter
import io.github.chronosauros.contour.session.TesterReport.Delivery
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The picker can outlive the activity and the process. Keep only the ticket in saved state. */
internal class ReportSave(private val root: File) {
    companion object {
        const val MIME = "application/json"

        // A document write can outlive its activity. Cleanup must claim the same UUID as the writer.
        private val reserved = ConcurrentHashMap.newKeySet<String>()
    }

    private data class Pending(val id: UUID, val size: Int, val uploadUrl: String, val sharing: Boolean)

    private var pending: Pending? = null
    private var busy = false

    fun save(put: (String, String) -> Unit) {
        val ticket = pending ?: return
        put("report.id", ticket.id.toString())
        put("report.size", ticket.size.toString())
        put("report.upload", ticket.uploadUrl)
        put("report.sharing", ticket.sharing.toString())
    }

    fun restore(get: (String) -> String?) {
        val id = get("report.id")?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return
        val size = get("report.size")?.toIntOrNull() ?: return
        val url = get("report.upload") ?: return
        val sharing = get("report.sharing")?.toBooleanStrictOrNull() ?: return
        pending = Pending(id, size, url, sharing)
    }

    /** Only an unavailable picker returns false from create. Cancellation arrives separately in finish. */
    suspend fun start(delivery: Delivery.File, create: (String) -> Boolean, share: (File) -> Unit): Boolean {
        if (busy || pending != null) return true
        // Never reuse a directory covered by an earlier FileProvider read grant.
        val id = UUID.randomUUID()
        val dir = File(root, id.toString())
        val file = File(dir, delivery.fileName)
        if (!reserved.add(dir.name)) return false
        busy = true
        try {
            val size = withContext(Dispatchers.IO) {
                root.listFiles()?.forEach { old ->
                    if (!reserved.add(old.name)) return@forEach
                    try {
                        old.deleteRecursively()
                    } finally {
                        reserved.remove(old.name)
                    }
                }
                check(dir.mkdirs())
                val bytes = delivery.sanitizedJson.toByteArray(Charsets.UTF_8)
                file.writeBytes(bytes)
                bytes.size
            }
            val ticket = Pending(id, size, delivery.uploadUrl, sharing = false)
            pending = ticket
            if (!create(delivery.fileName)) {
                pending = ticket.copy(sharing = true)
                share(file)
            }
            return true
        } catch (e: Exception) {
            pending = null
            withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
            if (e is CancellationException) throw e
            return false
        } finally {
            reserved.remove(dir.name)
            busy = false
        }
    }

    /** Consume once, even on cancellation. A missing or evicted snapshot must never open the page. */
    suspend fun finish(document: DocumentWriter?, result: (Boolean) -> Unit, openPage: (String) -> Unit) {
        val ticket = pending?.takeUnless { it.sharing } ?: return
        val dir = File(root, ticket.id.toString())
        val claimed = reserved.add(dir.name)
        pending = null
        busy = true
        try {
            val ok = try {
                claimed && withContext(Dispatchers.IO) {
                    if (document == null) return@withContext false
                    val bytes = runCatching { dir.listFiles()?.singleOrNull()?.readBytes() }.getOrNull()
                    document.write(bytes?.takeIf { it.size == ticket.size })
                }
            } finally {
                if (claimed) withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
            }
            if (document != null) result(ok)
            if (ok) openPage(ticket.uploadUrl)
        } finally {
            if (claimed) reserved.remove(dir.name)
            busy = false
        }
    }

    /** A share target may still read its grant after returning. Clean up on the next export. */
    fun shared(openPage: (String) -> Unit) {
        val ticket = pending?.takeIf { it.sharing } ?: return
        pending = null
        openPage(ticket.uploadUrl)
    }
}
