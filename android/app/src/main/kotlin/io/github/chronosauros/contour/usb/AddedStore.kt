package io.github.chronosauros.contour.usb

import android.content.Context
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.AddedDacs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The DACs the person added after a passed TEST EQ (ADD TO CONTOUR), kept in the app's private files (`files/added-dacs.json`) and handed to [AddedDacs], which [io.github.chronosauros.contour.core.DeviceTarget.findDevice]
 * asks after the device records. An entry that a record of this Contour supports is dropped at load, with no question (the record wins and the TEST mark goes).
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

    @Synchronized
    fun tryInit(context: Context): Boolean {
        canPrune = false
        val all = read(context) ?: return false
        val kept = all.entries.filterNot { AddedDacs.supportedByRecord(it.vid, it.pid, it.name) }
        AddedDacs.set(kept)
        if (all.skipped.isNotEmpty()) return true // A newer build may understand these entries. Leave their reports alone.
        if (kept.size != all.entries.size && !write(context, kept, all.skipped)) return false
        canPrune = true
        return true
    }

    fun add(context: Context, a: AddedDac) {
        tryAdd(context, a)
    }

    /** REMOVE FROM CONTOUR: forgets the added DAC; nothing is sent to it. */
    fun remove(context: Context, a: AddedDac) {
        tryRemove(context, a)
    }

    fun tryAdd(context: Context, a: AddedDac): Boolean = update(context, a, add = true)
    fun tryRemove(context: Context, a: AddedDac): Boolean = update(context, a, add = false)

    @Synchronized
    private fun update(context: Context, a: AddedDac, add: Boolean): Boolean {
        // Only an explicit ADD can start a fresh list after a whole-file failure.
        val all = read(context) ?: if (add) Stored(emptyList(), emptyList()) else return false
        val others = all.entries.filterNot { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        val next = if (add) others + a else others
        if (!write(context, next, all.skipped)) return false
        AddedDacs.set(next)
        return true
    }

    private class Stored(val entries: List<AddedDac>, val skipped: List<Any>)

    private fun read(context: Context): Stored? = runCatching {
        val f = file(context)
        if (!f.exists()) return Stored(emptyList(), emptyList())
        val arr = JSONArray(f.readText())
        val skipped = mutableListOf<Any>()
        val entries = (0 until arr.length()).mapNotNull { i ->
            runCatching {
                val o = arr.getJSONObject(i)
                AddedDac(AddedDac.Kind.valueOf(o.getString("kind")), o.getInt("vid"), o.getInt("pid"), o.getString("name"), o.getInt("bands"), if (o.has("rate")) o.getInt("rate") else null)
            }.onFailure { skipped.add(arr.opt(i) ?: JSONObject.NULL) }.getOrNull()
        }
        Stored(entries, skipped)
    }.onFailure { UsbLog.line("added DACs: load failed") }.getOrNull()

    private fun write(context: Context, list: List<AddedDac>, skipped: List<Any>): Boolean = runCatching {
        val arr = JSONArray()
        list.forEach { a -> arr.put(JSONObject().put("kind", a.kind.name).put("vid", a.vid).put("pid", a.pid).put("name", a.name).put("bands", a.bands).also { o -> a.designRateHz?.let { o.put("rate", it) } }) }
        skipped.forEach { arr.put(it) }
        val f = file(context)
        val tmp = File(f.parentFile, "$FILE.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(f)
    }.getOrDefault(false).also { if (!it) UsbLog.line("added DACs: save failed") }
}
