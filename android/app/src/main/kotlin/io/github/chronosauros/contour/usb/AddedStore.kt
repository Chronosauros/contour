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
    @Synchronized
    fun init(context: Context) {
        val all = read(context)
        val kept = all.filterNot { AddedDacs.supportedByRecord(it.vid, it.pid, it.name) }
        if (kept.size != all.size) write(context, kept)
        AddedDacs.set(kept)
    }

    @Synchronized
    fun add(context: Context, a: AddedDac) {
        val next = read(context).filterNot { it.vid == a.vid && it.pid == a.pid && it.name == a.name } + a
        write(context, next)
        AddedDacs.set(next)
    }

    /** REMOVE FROM CONTOUR: forgets the added DAC; nothing is sent to it. */
    @Synchronized
    fun remove(context: Context, a: AddedDac) {
        val next = read(context).filterNot { it.vid == a.vid && it.pid == a.pid && it.name == a.name }
        write(context, next)
        AddedDacs.set(next)
    }

    private fun read(context: Context): List<AddedDac> = runCatching {
        val arr = JSONArray(file(context).takeIf { it.isFile }?.readText() ?: return emptyList())
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            runCatching {
                AddedDac(AddedDac.Kind.valueOf(o.getString("kind")), o.getInt("vid"), o.getInt("pid"), o.getString("name"), o.getInt("bands"), if (o.has("rate")) o.getInt("rate") else null)
            }.getOrNull()
        }
    }.getOrDefault(emptyList())

    private fun write(context: Context, list: List<AddedDac>) {
        val arr = JSONArray()
        list.forEach { a -> arr.put(JSONObject().put("kind", a.kind.name).put("vid", a.vid).put("pid", a.pid).put("name", a.name).put("bands", a.bands).also { o -> a.designRateHz?.let { o.put("rate", it) } }) }
        val f = file(context)
        val tmp = File(f.parentFile, "$FILE.tmp")
        tmp.writeText(arr.toString())
        check(tmp.renameTo(f)) { "added DACs not saved" }
    }
}
