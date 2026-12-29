package io.github.chronosauros.contour.ui

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

/**
 * How FREQ and the graph work together on the EQ page, three switches among the settings of the Library in any combination: NEW FREQ SLIDER, GRAPH ZOOM (AUTO = the graph zooms in around
 * the frequency by itself) and, with AUTO, KEEP ZOOM AFTER DRAG. It starts with the new slider, AUTO, and the graph goes back after the drag (owner 29.12.2026). Everything off is the
 * page of 2.0.2.
 */
internal object TuneOptions {
    private const val KEY_SLIDER = "newFreqSlider"
    private const val KEY_ZOOM = "graphZoom"
    private const val KEY_KEEP = "keepZoom"
    /** AUTO as the betas stored it. Their 1 was BUTTONS, which is gone and reads as AUTO. */
    private const val AUTO = 2

    private fun prefs(context: Context) = context.getSharedPreferences("ui", Context.MODE_PRIVATE)

    // Compose state over the stored values: the EQ page stays composed beside the Library and has to see a change at once
    private var sliderState: MutableState<Boolean>? = null
    private var zoomState: MutableState<Boolean>? = null
    private var keepState: MutableState<Boolean>? = null

    fun newSlider(context: Context): MutableState<Boolean> = sliderState ?: mutableStateOf(prefs(context).getBoolean(KEY_SLIDER, true)).also { sliderState = it }

    /** GRAPH ZOOM is on AUTO. */
    fun autoZoom(context: Context): MutableState<Boolean> = zoomState ?: mutableStateOf(prefs(context).getInt(KEY_ZOOM, AUTO) != 0).also { zoomState = it }

    fun keepZoom(context: Context): MutableState<Boolean> = keepState ?: mutableStateOf(prefs(context).getBoolean(KEY_KEEP, false)).also { keepState = it }

    fun setNewSlider(context: Context, on: Boolean) {
        newSlider(context).value = on
        prefs(context).edit().putBoolean(KEY_SLIDER, on).apply()
    }

    fun setAutoZoom(context: Context, on: Boolean) {
        autoZoom(context).value = on
        prefs(context).edit().putInt(KEY_ZOOM, if (on) AUTO else 0).apply()
    }

    fun setKeepZoom(context: Context, on: Boolean) {
        keepZoom(context).value = on
        prefs(context).edit().putBoolean(KEY_KEEP, on).apply()
    }
}
