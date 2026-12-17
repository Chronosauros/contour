package io.github.chronosauros.contour.usb

import android.content.Context
import io.github.chronosauros.contour.ContourApplication
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.AddedDacs
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.platform.ContourAppContainer
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import kotlinx.serialization.json.*

/**
 * The DACs the person added after a passed TEST EQ (ADD TO CONTOUR), kept in the app's private files (`files/added-dacs.json`) and handed to [AddedDacs], after matching the session catalogue. An entry that a record of this Contour supports is dropped at load, with no question (the record wins and the TEST mark goes).
 */
object AddedStore {
    private const val FILE = "added-dacs.json"
    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    /** Loads the stored list into [AddedDacs] (the app calls it at start); drops the entries a device record now supports. */
    fun init(context: Context) {
        tryInit(context)
    }

    /** A partial or failed load must not prune reports for entries we could not read. */
    @Volatile internal var canPrune = false
        private set

    fun tryInit(context: Context): Boolean {
        val app = (context.applicationContext as ContourApplication).container
        return tryInit(file(context), app)
    }

    @Synchronized
    internal fun tryInit(file: File, app: ContourAppContainer): Boolean =
        tryInit(file, DeviceResolver(app.catalog), app.channel).also { app.replaceAdded(AddedDacs.list()) }

    @Synchronized
    internal fun tryInit(file: File, resolver: DeviceResolver, channel: ReleaseChannel): Boolean {
        canPrune = false
        val all = read(file) ?: return false
        val kept = all.entries.filterNot {
            val match = resolver.resolveUsb(it.vid, it.pid, it.name, channel) as? UsbResolution.Matched
            match != null && (!AddedDacs.recordsIgnored || channel != ReleaseChannel.REVIEW ||
                match.entry.id == "moondrop-freedsp-mini")
        }
        AddedDacs.set(kept)
        if (kept.size != all.entries.size && !write(file, kept, all.skipped)) return false
        canPrune = all.skipped.isEmpty()
        return true
    }

    fun add(context: Context, a: AddedDac) {
        tryAdd(context, a)
    }

    /** REMOVE FROM CONTOUR: forgets the added DAC; nothing is sent to it. */
    fun remove(context: Context, a: AddedDac) {
        tryRemove(context, a)
    }

    fun tryAdd(context: Context, a: AddedDac): Boolean = change(context, a, add = true)
    fun tryRemove(context: Context, a: AddedDac): Boolean = change(context, a, add = false)

    private fun change(context: Context, a: AddedDac, add: Boolean): Boolean {
        val owner = context.applicationContext as ContourApplication
        val session = owner.session
        val file = if (session?.isSimulated == true) null else file(context)
        return update(file, a, add, session?.app ?: owner.container)
    }

    @Synchronized
    internal fun update(file: File?, a: AddedDac, add: Boolean, app: ContourAppContainer? = null): Boolean {
        // Only an explicit ADD can start a fresh list after a whole-file failure.
        val all = if (file == null) Stored(AddedDacs.list(), emptyList()) else read(file) ?: if (add) Stored(emptyList(), emptyList()) else return false
        val others = all.entries.filterNot { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        val next = if (add) others + a else others
        if (file != null && !write(file, next, all.skipped)) return false
        AddedDacs.set(next)
        app?.replaceAdded(next)
        return true
    }

    internal class Stored(val entries: List<AddedDac>, val skipped: List<JsonElement>)

    /** Read-only entry point also used during an upgrade, without modifying the live registry. */
    internal fun load(file: File): Stored {
        if (!file.exists()) return Stored(emptyList(), emptyList())
        val skipped = mutableListOf<JsonElement>()
        val entries = Json.parseToJsonElement(file.readText()).jsonArray.mapNotNull { row ->
            runCatching {
                val obj = row.jsonObject
                fun text(key: String) = obj.getValue(key).jsonPrimitive.also { require(it.isString) }.content
                // 1.9.9 also accepted decimal integer strings. Never truncate fractions.
                fun number(key: String) = obj.getValue(key).jsonPrimitive.content.toInt()
                val rate = obj["rate"]?.takeUnless { it === JsonNull }?.let { number("rate") }
                AddedDac(AddedDac.Kind.valueOf(text("kind")), number("vid"), number("pid"),
                    text("name"), number("bands"), rate)
            }.onFailure { skipped.add(row) }.getOrNull()
        }
        return Stored(entries, skipped)
    }

    private fun read(file: File): Stored? = runCatching { load(file) }
        .onFailure { UsbLog.line("added DACs: load failed") }.getOrNull()

    internal fun write(file: File, list: List<AddedDac>, skipped: List<JsonElement>): Boolean = runCatching {
        val arr = buildJsonArray {
            for (a in list) addJsonObject {
                put("kind", a.kind.name)
                put("vid", a.vid)
                put("pid", a.pid)
                put("name", a.name)
                put("bands", a.bands)
                a.designRateHz?.let { put("rate", it) }
            }
            skipped.forEach { add(it) }
        }
        val tmp = File.createTempFile("added-", ".tmp", file.absoluteFile.parentFile)
        try {
            tmp.outputStream().use { out ->
                out.write(arr.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            true
        } finally {
            tmp.delete()
        }
    }.getOrDefault(false)
}
