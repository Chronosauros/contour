package io.github.chronosauros.contour

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.device.TransportKind
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.Backup
import io.github.chronosauros.contour.model.ImportFile
import io.github.chronosauros.contour.model.Incoming
import io.github.chronosauros.contour.model.Page
import io.github.chronosauros.contour.model.ProfileNames
import io.github.chronosauros.contour.model.ProfileStore
import io.github.chronosauros.contour.platform.usb.AndroidUsbHost
import io.github.chronosauros.contour.ui.ContourApp
import io.github.chronosauros.contour.ui.ContourTheme
import io.github.chronosauros.contour.ui.ReportPageChoice
import io.github.chronosauros.contour.ui.fitDensity
import io.github.chronosauros.contour.ui.kit.latinDigitLocales
import io.github.chronosauros.contour.ui.sheets.Sheet
import io.github.chronosauros.contour.usb.AttachOpen
import io.github.chronosauros.contour.usb.ReportFileExport
import io.github.chronosauros.contour.usb.UnknownDacs
import io.github.chronosauros.contour.usb.UsbLog
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    companion object {
        private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var processModel: AppModel? = null
        /** Android's window stood on the screen 0.25 s after the DAC came back (Nothing Phone (2), Android 16). */
        private const val SYSTEM_WINDOW_MS = 1000L
        private const val KEY_IN_ID = "incoming.id"
        private const val KEY_IN_URI = "incoming.uri"
        private const val KEY_IN_TEXT = "incoming.text"
        private const val KEY_IN_SUBJECT = "incoming.subject"
        private const val KEY_IN_LARGE = "incoming.large"
        private var pendingIncoming by mutableStateOf<IncomingRequest?>(null)
    }
    internal lateinit var model: AppModel
    internal val app get() = application as ContourApplication
    internal val device get() = requireNotNull(app.session)
    private val sender get() = device.sender
    private val editor get() = device.editor
    internal var unknownDacs: UnknownDacs? = null
    internal var forcedDark by mutableStateOf<Boolean?>(null)
    internal var sheetRequest by mutableStateOf<Sheet?>(null)
    private class IncomingRequest(val id: String, val source: ImportFile.Source) {
        var result by mutableStateOf<Incoming?>(null)
        var job: Job? = null
        val large = (source.text?.length ?: 0) + (source.subject?.length ?: 0) > 100_000
    }
    internal var emulate by mutableStateOf<Pair<Float, Float>?>(null)
    internal var initialPage = Page.LIBRARY
    private val documents = LibraryDocuments(this, persistenceScope) { model }
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        UsbLog.line("bt: BLUETOOTH_CONNECT ${if (granted) "granted" else "denied"}")
        device.app.bt?.refresh()
    }
    internal val reportFiles = ReportFileExport(this, persistenceScope)
    internal val reviewBuild: Boolean
        get() = app.review

    private fun systemDark(): Boolean = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private var barsDark: Boolean? = null

    private fun applySystemBars(dark: Boolean) {
        if (barsDark == dark) return
        barsDark = dark
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        latinDigitLocales(newBase.resources.configuration)?.let { applyOverrideConfiguration(Configuration().apply { setLocales(it) }) }
    }

    internal fun loadAddedDacs(context: Context): Boolean {
        val loaded = io.github.chronosauros.contour.usb.AddedStore.tryInit(context)
        if (!loaded) Toast.makeText(context, R.string.app_not_saved, Toast.LENGTH_LONG).show()
        return loaded
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (reviewHostBusy()) return finish()
        applyChannelExtra(intent)
        val appContext = applicationContext
        if (resources.getBoolean(R.bool.device_report) && app.session?.isSimulated != true &&
            !(reviewBuild && intent.hasExtra("simulate") && intent.getStringExtra("simulate") !in setOf("off", "unknown-real"))) {
            val loaded = loadAddedDacs(appContext)
            io.github.chronosauros.contour.usb.TestWatch.init(appContext)
            if (loaded) io.github.chronosauros.contour.usb.TestWatch.prune(appContext, io.github.chronosauros.contour.core.AddedDacs.list())
        }
        val nameContext = latinDigitLocales(appContext.resources.configuration)
            ?.let { appContext.createConfigurationContext(Configuration(appContext.resources.configuration).apply { setLocales(it) }) } ?: appContext
        val names = ProfileNames(
            listOf(R.string.seed_bass_boost, R.string.seed_softer_vocals, R.string.seed_treble_boost).map { appContext.getString(it) },
            { n -> nameContext.getString(R.string.profile_default_name, n) },
            appContext.getString(R.string.profile_from_dac),
        )
        model = processModel ?: AppModel(ProfileStore(filesDir), persistenceScope, names, app.container.editors) {
            Backup.beforeV1(appContext)
        }.also { processModel = it; it.load() }
        if (app.session == null || savedInstanceState == null && intent.hasExtra("simulate"))
            app.activate(model, intent.getStringExtra("simulate"))
        unknownDacs = if (resources.getBoolean(R.bool.device_report)) UnknownDacs(this).also { it.start() } else null
        applyReviewExtras(intent, first = true)
        if (savedInstanceState == null) runReviewChecks(intent)
        documents.restore(savedInstanceState)
        reportFiles.restore(savedInstanceState)
        if (savedInstanceState == null) {
            clearIncoming(pendingIncoming)
            readIncoming(intent)
        } else restoreIncoming(savedInstanceState)
        applySystemBars(forcedDark ?: systemDark())
        setContent {
            val current = device
            DisposableEffect(current) {
                val ask: (io.github.chronosauros.contour.session.AttachedEndpoint) -> Unit = { endpoint ->
                    if (endpoint.transport == TransportKind.USB_HID) askUsbAccess(current.app.usb, endpoint)
                    else current.app.bt?.requestPermission(endpoint) { askBluetoothPermission() }
                }
                current.onPermission = ask
                onDispose { if (current.onPermission === ask) current.onPermission = null }
            }
            LaunchedEffect(model.loading) {
                if (!model.loading && !model.loadError) applyReviewExtras(intent, first = false)
            }
            val dark = forcedDark ?: isSystemInDarkTheme()
            LaunchedEffect(dark) { applySystemBars(dark) }
            val widthPx = LocalWindowInfo.current.containerSize.width
            val screen = emulate?.let { (widthDp, fontScale) -> Density(widthPx / widthDp, fontScale) } ?: LocalDensity.current
            CompositionLocalProvider(LocalDensity provides fitDensity(screen, widthPx)) {
                // A host handover must retire remembered gestures and callbacks from the old hub.
                key(current) {
                    ContourTheme(dark) {
                        val request = pendingIncoming
                        ContourApp(
                            model, device, sender, editor, initialPage, sheetRequest, onSheetRequestTaken = { sheetRequest = null },
                            incoming = request?.result, onIncomingDone = { clearIncoming(request) },
                            onSaveTxt = documents::startSaveTxt,
                            onBackup = documents::startBackup,
                            onRestoreBackup = documents::startRestore,
                            unknownDacs = unknownDacs,
                        )
                        reportFiles.pageChoice?.let { choice ->
                            key(choice) { ReportPageChoice(choice::answer) }
                        }
                    }
                }
            }
        }
    }

    /**
     * A DAC back from a save needs access again, and Android shows its own "Open Contour to handle ...?" for it, which grants the same. Asked at once, the
     * two windows lay on top of each other. So Android goes first, and Contour asks only when nothing came: its own Activity is still in front.
     */
    private fun askUsbAccess(usb: AndroidUsbHost?, endpoint: io.github.chronosauros.contour.session.AttachedEndpoint) {
        val left = SYSTEM_WINDOW_MS - (usb?.ageMs(endpoint) ?: return)
        if (left <= 0 || !AttachOpen.answers(this)) return usb.requestPermission(endpoint)
        lifecycleScope.launch {
            delay(left)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) usb.requestPermission(endpoint)
        }
    }

    internal fun applyChannelExtra(i: Intent?) {
        if (i == null || !reviewBuild) return
        Proven.releaseChannel = when (i.getStringExtra("channel")) {
            "release" -> ReleaseChannel.RELEASE
            "beta" -> ReleaseChannel.BETA
            "review" -> ReleaseChannel.REVIEW
            else -> return
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            UsbLog.line("attached")
            unknownDacs?.refresh()
            refreshDevice()
        }
        applyChannelExtra(intent)
        if (reviewBuild && intent.hasExtra("simulate")) {
            app.activate(model, intent.getStringExtra("simulate"))
            setIntent(intent)
        }
        applyReviewExtras(intent, first = false)
        runReviewChecks(intent)
        readIncoming(intent)
    }

    private fun readIncoming(i: Intent?) {
        if (i?.action != Intent.ACTION_VIEW && i?.action != Intent.ACTION_SEND) return
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val source = ImportFile.sourceOf(i) ?: return
        clearIncoming(pendingIncoming)
        startIncoming(IncomingRequest(UUID.randomUUID().toString(), source))
    }

    private fun startIncoming(request: IncomingRequest, restored: Boolean = false) {
        pendingIncoming = request
        val resolver = applicationContext.contentResolver
        request.job = persistenceScope.launch {
            val result = withContext(Dispatchers.IO) { request.source.read(resolver) }
            if (pendingIncoming?.id != request.id) return@launch
            if (restored && result.eq == null) clearIncoming(request) else request.result = result
        }
    }

    private fun clearIncoming(request: IncomingRequest?) {
        if (request == null || request !== pendingIncoming) return
        pendingIncoming = null
        request.job?.cancel()
        if (request.large) getSharedPreferences(KEY_IN_LARGE, MODE_PRIVATE).edit().clear().apply()
    }

    private fun restoreIncoming(state: Bundle) {
        val id = state.getString(KEY_IN_ID) ?: return
        if (pendingIncoming != null) return
        val uri = state.getString(KEY_IN_URI)
        val source = if (state.getBoolean(KEY_IN_LARGE)) {
            val prefs = getSharedPreferences(KEY_IN_LARGE, MODE_PRIVATE)
            if (prefs.getString(KEY_IN_ID, null) != id) return
            ImportFile.Source(null, prefs.getString(KEY_IN_TEXT, null), prefs.getString(KEY_IN_SUBJECT, null))
        } else ImportFile.Source(uri, state.getString(KEY_IN_TEXT), state.getString(KEY_IN_SUBJECT))
        startIncoming(IncomingRequest(id, source), restored = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        documents.save(outState)
        reportFiles.save(outState)
        pendingIncoming?.let { request ->
            outState.putString(KEY_IN_ID, request.id)
            val source = request.source
            outState.putString(KEY_IN_URI, source.uri)
            if (request.large) {
                outState.putBoolean(KEY_IN_LARGE, true)
                getSharedPreferences(KEY_IN_LARGE, MODE_PRIVATE).edit().putString(KEY_IN_ID, request.id)
                    .putString(KEY_IN_TEXT, source.text).putString(KEY_IN_SUBJECT, source.subject).apply()
            } else {
                outState.putString(KEY_IN_TEXT, source.text)
                outState.putString(KEY_IN_SUBJECT, source.subject)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        io.github.chronosauros.contour.usb.TestWatch.appOnTop = true
        device.requestReplugPermission()
    }

    private fun askBluetoothPermission() {
        val prefs = getSharedPreferences("bluetooth", MODE_PRIVATE)
        if (!prefs.getBoolean("asked", false) || shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
            prefs.edit().putBoolean("asked", true).apply()
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    override fun onResume() {
        super.onResume()
        sender.onResume()
        unknownDacs?.refresh()
        refreshDevice()
    }

    private fun refreshDevice() {
        device.app.usb?.refresh()
        device.app.bt?.refresh()
    }

    override fun onStop() {
        io.github.chronosauros.contour.usb.TestWatch.appOnTop = false
        sender.onStop()
        model.flush()
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) clearIncoming(pendingIncoming)
        unknownDacs?.stop()
        super.onDestroy()
    }
}
