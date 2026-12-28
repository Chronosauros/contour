package io.github.chronosauros.contour.ui

import android.content.Context

/** SHOW BAND BYPASS NOTICE at the foot of the Library: whether holding a band names what happened on the graph (BAND 4 BYPASSED). On by default. */
internal object BypassNotice {
    private const val KEY = "bypassNotice"

    private fun prefs(context: Context) = context.getSharedPreferences("ui", Context.MODE_PRIVATE)

    fun isOn(context: Context): Boolean = prefs(context).getBoolean(KEY, true)

    fun set(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY, on).apply()
}
