package io.github.chronosauros.contour.usb

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.edit

/**
 * OPEN CONTOUR WHEN A DAC IS PLUGGED IN: whether Android offers to open Contour when a supported DAC is plugged in. The USB filter sits on
 * the activity alias `.UsbAttachLauncher` (AndroidManifest.xml), and this switches that alias on or off. Off = no match for the plug-in,
 * so no "Open Contour to handle ...?" pop-up; Contour opened by hand still finds the DAC and asks for access on TAP TO CONNECT.
 *
 * The person's choice lives only in the package manager (no copy in preferences, so it can never disagree with what Android does). DEFAULT means
 * the manifest's value: on. The one thing kept beside it is the mark of [pause]: off for the length of a save, not by choice.
 */
object AttachOpen {
    /** The alias class as the manifest names it, from the namespace - the same in every build, whatever the package (perf, beta, cn). Never rename it. */
    private const val ALIAS = "io.github.chronosauros.contour.UsbAttachLauncher"

    private const val PAUSED = "paused_by_save"

    private fun component(context: Context) = ComponentName(context.packageName, ALIAS)
    private fun prefs(context: Context) = context.getSharedPreferences("attach_open", Context.MODE_PRIVATE)
    private fun paused(context: Context) = prefs(context).getBoolean(PAUSED, false)

    /** The person's choice, also while a save has it paused. */
    fun isOn(context: Context): Boolean = paused(context) || when (context.packageManager.getComponentEnabledSetting(component(context))) {
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> false
        else -> true
    }

    /** Android itself puts a window up when a DAC is plugged in or comes back from a save. */
    fun answers(context: Context) = isOn(context) && !paused(context)

    @Synchronized fun set(context: Context, on: Boolean) {
        write(context, if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
        prefs(context).edit(commit = true) { remove(PAUSED) }
        UsbLog.line("attach-open ${if (on) "on" else "off"}")
    }

    /**
     * Off while a DAC with a microphone is away to save. It comes back as a new USB device, and Android would lay "Open Contour to handle ...?"
     * over Contour, beside the access Contour has to ask for itself. Android never remembers "Always open" for such a DAC, as Contour has no microphone
     * permission. Any other DAC keeps the alias: off, it would lose a remembered "Always open" and get a question on every save (seen on the JA11).
     *
     * The package manager keeps the state when the app is killed, so the mark is on disk first and [resume] runs at every start.
     */
    @Synchronized fun pause(context: Context) {
        if (paused(context) || !isOn(context)) return
        prefs(context).edit(commit = true) { putBoolean(PAUSED, true) }
        write(context, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
        UsbLog.line("attach-open paused")
    }

    @Synchronized fun resume(context: Context) {
        if (!paused(context)) return
        write(context, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        prefs(context).edit(commit = true) { remove(PAUSED) }
        UsbLog.line("attach-open resumed")
    }

    /** DONT_KILL_APP: always written from inside the running app. */
    private fun write(context: Context, state: Int) =
        context.packageManager.setComponentEnabledSetting(component(context), state, PackageManager.DONT_KILL_APP)
}
