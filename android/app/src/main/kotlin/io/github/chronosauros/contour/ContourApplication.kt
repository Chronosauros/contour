package io.github.chronosauros.contour

import io.github.chronosauros.contour.core.Discovery
import io.github.chronosauros.contour.session.DeviceCatalog
import android.app.Application
import android.content.pm.ApplicationInfo
import androidx.compose.runtime.*
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.RejectedDevices
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.ContourAppContainer
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.usb.DacSimulation
import io.github.chronosauros.contour.usb.UsbLog
import kotlinx.coroutines.*

class ContourApplication : Application() {
    internal val container by lazy { ContourAppContainer(this, Proven.releaseChannel) }
    private val process = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mode: String? = null
    private var startup: Job? = null
    private var startupFailed by mutableStateOf(false)
    internal var session by mutableStateOf<AppSession?>(null)
        private set
    internal val review get() = packageName.endsWith(".perf") ||
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    val rejectedDevices by lazy {
        assets.open("rejected-devices.json").bufferedReader().use { RejectedDevices(it.readText()) }
    }

    override fun onCreate() {
        super.onCreate()
        UsbLog.logcat = { android.util.Log.d(UsbLog.TAG, it) }
        Proven.releaseChannel = Proven.releaseChannelFor(BuildConfig.CHANNEL)
        Discovery.install(DeviceCatalog { path -> assets.open(path).bufferedReader().use { it.readText() } })
        // Review loads the physical store in MainActivity after the intent selects channel and host.
        if (!review) {
            if (resources.getBoolean(R.bool.device_report))
                io.github.chronosauros.contour.usb.AddedStore.tryInit(this)
            startPhysical()
        }
    }

    private suspend fun startPhysicalHost() {
        startupFailed = runCatching { container.start() }.isFailure
        if (startupFailed) session?.model?.notice = Notice(UiText.res(R.string.app_not_saved))
    }
    private fun startPhysical() { startup = process.launch { startPhysicalHost() } }

    internal fun activate(model: AppModel, request: String?) {
        val before = session
        val name = if (review) request?.takeUnless { it == "off" ||
            io.github.chronosauros.contour.usb.UnknownDacSimulation.realAsUnknown(it) } else null
        if (before != null && (name == mode || before.sender.busy || before.abBypassed || before.reset.running)) {
            if (startupFailed && mode == null) startPhysical()
            return
        }
        val oldStart = startup
        val reviewHost = name?.let { DacSimulation.create(it, container, filesDir) }
        if (reviewHost == null && before?.isSimulated == true) {
            // A failed physical load must never leave the simulated identities active.
            io.github.chronosauros.contour.core.AddedDacs.set(emptyList())
            io.github.chronosauros.contour.usb.AddedStore.tryInit(this)
            io.github.chronosauros.contour.usb.TestWatch.init(this)
        }
        val app = reviewHost?.first ?: container
        before?.scope?.cancel()
        mode = name
        session = AppSession(app, model, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), this, reviewHost != null)
        startup = process.launch {
            oldStart?.join()
            if (before?.isSimulated == true) before.app.dispose()
            else if (before != null) container.stop()
            if (reviewHost == null) {
                if (before != null || oldStart == null || startupFailed) startPhysicalHost()
            } else {
                app.start()
                reviewHost.second?.attach(app)
            }
        }
    }
}
