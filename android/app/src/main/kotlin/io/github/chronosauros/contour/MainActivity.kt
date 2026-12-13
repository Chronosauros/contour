package io.github.chronosauros.contour

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.ApoText
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.LibraryFile
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.Backup
import io.github.chronosauros.contour.model.DacEditor
import io.github.chronosauros.contour.model.ImportFile
import io.github.chronosauros.contour.model.Incoming
import io.github.chronosauros.contour.model.Notice
import io.github.chronosauros.contour.model.Page
import io.github.chronosauros.contour.model.ProfileNames
import io.github.chronosauros.contour.model.ProfileStore
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.ui.ContourApp
import io.github.chronosauros.contour.ui.ContourTheme
import io.github.chronosauros.contour.ui.fitDensity
import io.github.chronosauros.contour.ui.kit.latinDigitLocales
import io.github.chronosauros.contour.ui.sheets.Sheet
import io.github.chronosauros.contour.ui.tune.Param
import io.github.chronosauros.contour.usb.DeviceController
import io.github.chronosauros.contour.usb.Link
import io.github.chronosauros.contour.usb.UnknownDacSimulation
import io.github.chronosauros.contour.usb.UnknownDacs
import io.github.chronosauros.contour.usb.UsbLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.UUID

class MainActivity : ComponentActivity() {
    companion object {
        private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var processModel: AppModel? = null
        private var pendingAbCleanup: Job? = null
        private const val KEY_SAVE_ID = "saveTxt.profileId"
        private const val KEY_SAVE_TARGET = "saveTxt.target"
        private const val KEY_IN_ID = "incoming.id"
        private const val KEY_IN_URI = "incoming.uri"
        private const val KEY_IN_TEXT = "incoming.text"
        private const val KEY_IN_SUBJECT = "incoming.subject"
        private const val KEY_IN_LARGE = "incoming.large"
        private var pendingIncoming by mutableStateOf<IncomingRequest?>(null)
    }
    private lateinit var model: AppModel
    private lateinit var device: DeviceController
    private lateinit var sender: Sender
    private lateinit var editor: DacEditor
    /** The USB audio devices Contour does not support (NEW DAC): its own list and receiver, nothing of the DAC link. Null where there is no DAC reporting (R.bool.device_report false: the cn edition). */
    private var unknownDacs: UnknownDacs? = null

    /** Theme override from the launch intent (debug and perf builds only): null = follow the system. */
    private var forcedDark by mutableStateOf<Boolean?>(null)
    private var sheetRequest by mutableStateOf<Sheet?>(null)
    /** SingleTask delivers one current request. Its read and the unanswered dialog survive Activity recreation. */
    private class IncomingRequest(val id: String, val source: ImportFile.Source) {
        var result by mutableStateOf<Incoming?>(null)
        var job: Job? = null
        val large = (source.text?.length ?: 0) + (source.subject?.length ?: 0) > 100_000
    }
    /** Screen emulation from the launch intent (perf and debug only): width in dp and font scale, null = the real screen. */
    private var emulate by mutableStateOf<Pair<Float, Float>?>(null)
    private var initialPage = Page.LIBRARY

    /**
     * SAVE .TXT. The system file dialog's answer must reach code that is always there: after Android kills the process
     * while the dialog is open, no sheet is restored, but the Activity is, and with it this callback, profile id and export target.
     */
    private var pendingSaveId: String? = null
    private var pendingSaveTarget: DeviceTarget? = null
    private val saveTxt = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> finishSaveTxt(uri) }

    private fun startSaveTxt(profileId: String, fileName: String) {
        pendingSaveId = profileId
        pendingSaveTarget = model.protocol
        saveTxt.launch(fileName)
    }

    /** A catalog id covers supported DACs. An added DAC has only its template and USB identity. */
    private fun saveTarget(target: DeviceTarget) = Bundle().apply {
        putString("record", DeviceTarget.recordIdOf(target))
        putBoolean("ds3Uac1", target == DeviceTarget.FOSI_DS3_UAC1)
        target.added?.let { a ->
            putString("kind", a.kind.name)
            putInt("vid", a.vid)
            putInt("pid", a.pid)
            putString("name", a.name)
            putInt("bands", a.bands)
            a.designRateHz?.let { putInt("rate", it) }
        }
    }

    private fun restoreTarget(state: Bundle): DeviceTarget? {
        if (state.getBoolean("ds3Uac1")) return DeviceTarget.FOSI_DS3_UAC1
        state.getString("record")?.let(DeviceTarget::ofRecord)?.let { return it }
        val kind = AddedDac.Kind.entries.firstOrNull { it.name == state.getString("kind") } ?: return null
        return DeviceTarget.forAdded(AddedDac(kind, state.getInt("vid"), state.getInt("pid"),
            state.getString("name") ?: return null, state.getInt("bands"), state.getInt("rate").takeIf { state.containsKey("rate") }))
    }

    private fun finishSaveTxt(uri: Uri?) {
        val id = pendingSaveId
        val capturedTarget = pendingSaveTarget
        pendingSaveId = null
        pendingSaveTarget = null
        if (uri == null) return
        val resolver = contentResolver
        val app = applicationContext
        persistenceScope.launch {
            // after process death the library is still loading: wait for it, "not loaded yet" is not "gone"
            snapshotFlow { model.loading }.first { !it }
            val text = id?.let(model::byId)?.let {
                runCatching { ApoText.fileText(it, capturedTarget ?: model.protocol) }.getOrNull()
            }
            var opened = false
            val ok = text != null && withContext(Dispatchers.IO) {
                runCatching {
                    val out = resolver.openOutputStream(uri, "wt")!!
                    opened = true // "wt" has truncated the document: a half-written file must not stay
                    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }.isSuccess
            }
            // The dialog already created a document. After a failure remove it only if we opened it for writing or it is empty (just created), as BACKUP does:
            // a non-empty document we never opened is a file the person chose to replace and stays as it was (up to 1.9.6 SAVE .TXT deleted it whatever it held).
            if (!ok) withContext(Dispatchers.IO) { if (opened || isEmptyDocument(resolver, uri)) runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
            Toast.makeText(app, app.getString(if (ok) R.string.save_txt_saved else R.string.save_txt_failed), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * BACKUP: the whole library to one file through the system save dialog. Unlike SAVE .TXT there is no payload to remember across process death (the text is made when the dialog
     * answers, from the model that is by then loaded again), so the dialog's answer is all there is.
     */
    private val backupFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> finishBackup(uri) }

    /** RESTORE FROM BACKUP: the system file picker; picking the file is the user's yes. */
    private val restoreFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> finishRestore(uri) }
    /** The Beta's Bluetooth control of the RETRO NANO: the system's Nearby devices dialog for BLUETOOTH_CONNECT. Only a build whose manifest requests it ever gets here ([DeviceController.onBluetoothPermission]). */
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        UsbLog.line("bt: BLUETOOTH_CONNECT ${if (granted) "granted" else "denied"}")
        device.refresh(read = granted)
    }

    private fun startBackup() {
        if (model.loading || model.loadError) return
        backupFile.launch("contour-library-${LocalDate.now()}.json")
    }

    private fun finishBackup(uri: Uri?) {
        if (uri == null) return
        val resolver = contentResolver
        val app = applicationContext
        persistenceScope.launch {
            // after process death the library is still loading: wait for it, "not loaded yet" is not "gone"
            snapshotFlow { model.loading }.first { !it }
            // made now, from the library in memory: the files lag behind it by the save delay
            val exportedAt = System.currentTimeMillis()
            val entries = model.libraryBackupSnapshot()
            val error = withContext(Dispatchers.IO) {
                var opened = false
                val error = runCatching {
                    if (entries == null) return@runCatching R.string.backup_failed
                    val bytes = LibraryFile.encodeBackup(entries, BuildConfig.VERSION_NAME, exportedAt)
                        ?: return@runCatching R.string.backup_too_big
                    val out = resolver.openOutputStream(uri, "wt")!!
                    opened = true // "wt" has truncated the document: a half-written file must not stay
                    out.use { it.write(bytes) }
                    null
                }.getOrElse { R.string.backup_failed }
                // The dialog already created a document. After a failure remove it only if we opened it for writing or it is empty (just created);
                // a non-empty document we never opened is a file the person chose to replace and stays as it was.
                if (error != null && (opened || isEmptyDocument(resolver, uri))) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                error
            }
            val words = textContext(app)
            val n = entries?.size ?: 0
            val message = if (error == null) words.resources.getQuantityString(R.plurals.backup_saved, n, n) else words.getString(error)
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }
    }

    /** True only when one read of [uri] returns no byte; any exception counts as "not empty". Blocking: call off the main thread. */
    private fun isEmptyDocument(resolver: ContentResolver, uri: Uri): Boolean =
        runCatching { resolver.openInputStream(uri)?.use { it.read() == -1 } ?: false }.getOrDefault(false)

    private fun startRestore() {
        if (model.loading || model.loadError) return
        restoreFile.launch(arrayOf("application/json", "application/octet-stream", "text/plain", "*/*"))
    }

    private fun finishRestore(uri: Uri?) {
        if (uri == null) return
        val resolver = contentResolver
        persistenceScope.launch {
            val (library, error) = withContext(Dispatchers.IO) { ImportFile.libraryFromUri(resolver, uri) }
            snapshotFlow { model.loading }.first { !it }
            if (model.loadError) return@launch
            // adding is the model's one write path, on the main thread; the answer goes to the snackbar
            if (library != null) model.restoreLibrary(library) else model.notice = Notice(error ?: ImportFile.UNREADABLE, long = true)
        }
    }

    /** The app's words with Latin digits where the phone's language writes others, as [attachBaseContext] gives the screens, for a text shown from the process scope (a Toast). */
    private fun textContext(app: Context): Context =
        latinDigitLocales(app.resources.configuration)?.let { app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocales(it) }) } ?: app

    private val reviewBuild: Boolean
        get() = packageName.endsWith(".perf") || (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Whether the system is in dark mode now, as [isSystemInDarkTheme] reads it inside the composition. */
    private fun systemDark(): Boolean = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** The system bars' look last applied: [applySystemBars] runs once before the first frame and again only when dark mode flips. */
    private var barsDark: Boolean? = null

    /** Edge to edge with transparent bars whose icons suit [dark]. */
    private fun applySystemBars(dark: Boolean) {
        if (barsDark == dark) return
        barsDark = dark
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    /** Latin digits in the app's own texts on a phone whose language writes others (Arabic, Persian): see [latinDigitLocales]. Nothing changes elsewhere. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        latinDigitLocales(newBase.resources.configuration)?.let { applyOverrideConfiguration(Configuration().apply { setLocales(it) }) }
    }

    /** A failed refresh must not prune unplug reports against an incomplete list. */
    private fun loadAddedDacs(context: Context): Boolean {
        val loaded = io.github.chronosauros.contour.usb.AddedStore.tryInit(context)
        if (!loaded) Toast.makeText(context, R.string.app_not_saved, Toast.LENGTH_LONG).show()
        return loaded
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // First of all: what the build may do depends on the channel, and the core reads it as it runs.
        applyChannelExtra(intent)
        // Backup failure blocks loading and all writes; retry loading retries the copy first.
        val appContext = applicationContext
        // the DACs added after a passed TEST EQ (ADD TO CONTOUR): known before the first look at the bus. Not in the cn edition (device_report false): there is no ADD there, so nothing is loaded and no added DAC can exist
        if (resources.getBoolean(R.bool.device_report)) {
            val loaded = loadAddedDacs(appContext)
            io.github.chronosauros.contour.usb.TestWatch.init(appContext)
            if (loaded) io.github.chronosauros.contour.usb.TestWatch.prune(appContext, io.github.chronosauros.contour.core.AddedDacs.list())
        }
        // The names the model makes (PROFILE 4) are kept in the library: Latin digits there too, as on the screens (see [attachBaseContext]).
        val nameContext = latinDigitLocales(appContext.resources.configuration)
            ?.let { appContext.createConfigurationContext(Configuration(appContext.resources.configuration).apply { setLocales(it) }) } ?: appContext
        val names = ProfileNames(
            listOf(R.string.seed_bass_boost, R.string.seed_softer_vocals, R.string.seed_treble_boost).map { appContext.getString(it) },
            { n -> nameContext.getString(R.string.profile_default_name, n) },
            appContext.getString(R.string.profile_from_dac),
        )
        model = processModel ?: AppModel(ProfileStore(filesDir), persistenceScope, names) {
            Backup.beforeV1(appContext)
        }.also { processModel = it; it.load() }
        device = DeviceController(this, lifecycleScope)
        device.onBluetoothPermission = ::askBluetoothPermission
        // A/B restoration must survive ON_STOP and Activity destruction long enough to release HID.
        sender = Sender(model, device, lifecycleScope, persistenceScope)
        // MAX VOLUME sends the library profile ON DAC again under its new value (DeviceController.runTrimWrite)
        device.onDacProfile = {
            sender.onDacId?.let(model::byId)?.let { p -> if (sender.matchesSnapshot(p)) p else model.savedProfile(p) }
        }
        editor = DacEditor(model, device, lifecycleScope)
        device.start()
        unknownDacs = if (resources.getBoolean(R.bool.device_report)) UnknownDacs(this).also { it.start() } else null
        applyReviewExtras(intent, first = true)
        // Not again when the system recreates the Activity and hands it the launch intent a second time.
        if (savedInstanceState == null) runProbe(intent)
        // Not again when the system recreates the Activity and hands it the launch intent a second time.
        pendingSaveId = savedInstanceState?.getString(KEY_SAVE_ID)
        pendingSaveTarget = savedInstanceState?.getBundle(KEY_SAVE_TARGET)?.let(::restoreTarget)
        if (savedInstanceState == null) {
            clearIncoming(pendingIncoming)
            readIncoming(intent)
        } else restoreIncoming(savedInstanceState)
        // Edge to edge before the first frame: on Android 14 and older a call from the composition came after the first frame, which was
        // then laid out once more with the bars' insets; the call here also stays visible to Google Play's edge-to-edge check (proguard-rules.pro).
        applySystemBars(forcedDark ?: systemDark())

        setContent {
            LaunchedEffect(model.loading) {
                if (!model.loading && !model.loadError) applyReviewExtras(intent, first = false)
            }
            val dark = forcedDark ?: isSystemInDarkTheme()
            // the theme changes in place (uiMode is in configChanges): only a change of dark re-applies the bars
            LaunchedEffect(dark) { applySystemBars(dark) }
            val widthPx = LocalWindowInfo.current.containerSize.width
            val screen = emulate?.let { (widthDp, fontScale) -> Density(widthPx / widthDp, fontScale) } ?: LocalDensity.current
            CompositionLocalProvider(LocalDensity provides fitDensity(screen, widthPx)) {
                ContourTheme(dark) {
                    val request = pendingIncoming
                    ContourApp(
                        model, device, sender, editor, initialPage, sheetRequest, onSheetRequestTaken = { sheetRequest = null },
                        incoming = request?.result, onIncomingDone = { clearIncoming(request) },
                        onSaveTxt = ::startSaveTxt,
                        onBackup = ::startBackup,
                        onRestoreBackup = ::startRestore,
                        unknownDacs = unknownDacs,
                    )
                }
            }
        }
    }

    /**
     * Review hooks for screenshots and scripted checks (perf and debug builds only, never release):
     * `--es theme light|dark`, `--es screen tune|library|dac`, `--es sheet edit|new|value|band`,
     * `--es probe <label>` (the DAC probe: reads only, see [runProbe]),
     * `--es dac tinya|melody|ka15|off` (the DAC Settings page for that DAC's list and the values its hardware showed, while no attached DAC has
     * a list - controls move locally, nothing touches USB - or back to the real DAC),
     * `--es simulate micro|max|trn|ka15|k13|melody|tinya|dawn|allegro|ad1pro|airlink|echo|off` (the app behaves as if that DAC were attached and connected: read, send, slots, settings and resets run
     * on a simulated DAC, nothing touches USB; `off` = the real bus; see [DeviceController.simulate]),
     * `--es simulate keyx|keyx-fail|keyx-silent|keyx-owed|newchip|plain` (a USB audio device Contour does not support is attached, no DAC: the NEW DAC / USB AUDIO pill, the card and the ADD sheet; see [UnknownDacSimulation]),
     * `--es simulate unknown-real` (the REAL supported DAC that is attached is shown as an unknown device and CHECK runs the real chip check on it; the DAC session stays as it is),
     * `--es testcard kept|lost|both` (the Library card of an added DAC after the unplug test: EQ STAYED AFTER UNPLUGGING / EQ LOST AFTER UNPLUGGING),
     * `--es undertest <vid:pid hex>` (a real supported DAC counts as under test: see [io.github.chronosauros.contour.usb.TestWatch.armReview]),
     * `--es testsheet unplug|kept|lost|kept-tone` (the sheet of the same test: UNPLUG THE DAC AND PLUG IT BACK IN, or the result with the questions of the report and REPORT; `kept` and `lost` bring the card too; `kept-tone` = EQ STAYED with the
     * tone-check band as the read-back, so the tone check stands in the sheet and its tones play to the default output, perf channel only),
     * `--es channel release|review` (what a release build gates and says, or what a review build runs: [Proven.channel]; applied first, best as a cold start, `am start -S`),
     * `--es writetest <id> [--ei to <v>]` (the DAC write self-test, see [runWriteTest]: onNewIntent only).
     * No other mutating or exporting intent extras: this activity is exported for USB attachment (through the alias UsbAttachLauncher).
     */
    private fun applyReviewExtras(i: Intent?, first: Boolean) {
        if (i == null || !reviewBuild || model.loadError) return
        // before "simulate": whether a DAC may write, and what its screens say, depends on the channel
        applyChannelExtra(i)
        // `--es emulate 320x1.3`: a narrow / zoomed phone (width in dp, font scale); `--es emulate off` = the real screen
        i.getStringExtra("emulate")?.let { e ->
            val parts = e.split("x")
            emulate = parts.getOrNull(0)?.toFloatOrNull()?.let { w -> w to (parts.getOrNull(1)?.toFloatOrNull() ?: 1f) }
        }
        when (i.getStringExtra("theme")) {
            "light" -> forcedDark = false
            "dark" -> forcedDark = true
        }
        // before "dac" and "screen": the DAC pages exist only while a DAC (the simulated one included) is connected
        i.getStringExtra("simulate")?.let { value ->
            // a comma list (`micro,keyx`) combines a simulated DAC with a simulated unknown device; keyx, plain and unknown-real are unknown devices (no DAC link), every other name is a simulated DAC or `off`
            val names = value.split(',').map { it.trim() }
            // a simulated unknown device that has been ADDED (a process started again with its stored entry) is a TEST DAC on the simulated port, as a real one is: no unknown device any more
            val simulatedUnknown = names.firstNotNullOfOrNull { UnknownDacSimulation.open(it) }
            val addedAgain = simulatedUnknown?.mapNotNull { d -> io.github.chronosauros.contour.core.AddedDacs.find(d.vid, d.pid, d.name) }?.firstOrNull()
            val unknown = if (addedAgain != null) null else simulatedUnknown
            val real = names.any { UnknownDacSimulation.realAsUnknown(it) }
            // `unknown-real` turns the device records off (perf builds only: the release and beta stub does nothing); turning it off brings them back and drops what was added meanwhile
            val wasReal = io.github.chronosauros.contour.core.AddedDacs.recordsIgnored
            UnknownDacSimulation.applyRealHardware(real)
            if (wasReal && !real && loadAddedDacs(applicationContext)) {
                io.github.chronosauros.contour.usb.TestWatch.prune(applicationContext, io.github.chronosauros.contour.core.AddedDacs.list())
            }
            unknownDacs?.simulate(unknown)
            unknownDacs?.treatRealAsUnknown(real)
            if (wasReal != real) device.refresh(read = !real)
            val dacName = names.firstOrNull { UnknownDacSimulation.open(it) == null && !UnknownDacSimulation.realAsUnknown(it) }
            device.simulate(dacName?.takeIf { it != "off" })
            if (addedAgain != null) io.github.chronosauros.contour.core.DeviceTarget.forAdded(addedAgain)?.let { device.simulateAdded(it) }
        }
        // `--es testcard kept|lost|both`: the card of the Library for an added DAC after the unplug test (EQ STAYED / EQ LOST AFTER UNPLUGGING)
        i.getStringExtra("testcard")?.let { v ->
            val base = UnknownDacSimulation.open("keyx")?.firstOrNull()
            if (base != null) {
                val payload = io.github.chronosauros.contour.usb.DeviceReport.payloadJson(base, io.github.chronosauros.contour.usb.DeviceReport.Env.current(), null, io.github.chronosauros.contour.core.native.UnknownTest.Outcome(io.github.chronosauros.contour.core.native.UnknownTest.Status.PASSED, true, true, null, false))
                fun demo(name: String, pid: Int, kept: Boolean) = io.github.chronosauros.contour.usb.TestWatch.simulateCard(applicationContext,
                    io.github.chronosauros.contour.core.AddedDac(io.github.chronosauros.contour.core.AddedDac.Kind.WALKPLAY_ECHO, 0x3302, pid, name, 8), payload, kept)
                if (v == "kept" || v == "both") demo("KEYX KEPT DEMO", 0x4341, true)
                if (v == "lost" || v == "both") demo("KEYX LOST DEMO", 0x4342, false)
            }
        }
        // `--es undertest 3302:43E8` (perf channel only): the supported DAC with these USB ids (hex vid:pid) counts as under test until the process ends: record at its read, the sheet after a verified send, the verdict after a real replug
        i.getStringExtra("undertest")?.let { v ->
            val ids = v.split(':').mapNotNull { it.trim().toIntOrNull(16) }
            if (ids.size == 2) io.github.chronosauros.contour.usb.TestWatch.armReview(ids[0], ids[1])
        }
        // `--es testsheet unplug|kept|lost|kept-tone`: the sheet after a verified send on a DAC under test (UNPLUG THE DAC AND PLUG IT BACK IN) or after the verdict (EQ STAYED / LOST AFTER UNPLUGGING, REPORT), no DAC needed
        i.getStringExtra("testsheet")?.let { v ->
            val base = UnknownDacSimulation.open("keyx")?.firstOrNull()
            if (base != null && v in listOf("unplug", "kept", "lost", "kept-tone")) {
                val payload = io.github.chronosauros.contour.usb.DeviceReport.payloadJson(base, io.github.chronosauros.contour.usb.DeviceReport.Env.current(), null, io.github.chronosauros.contour.core.native.UnknownTest.Outcome(io.github.chronosauros.contour.core.native.UnknownTest.Status.PASSED, true, true, null, false))
                io.github.chronosauros.contour.usb.TestWatch.simulateGuide(applicationContext,
                    io.github.chronosauros.contour.core.AddedDac(io.github.chronosauros.contour.core.AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x4343, "KEYX SHEET DEMO", 8), payload, when (v) { "kept", "kept-tone" -> true; "lost" -> false; else -> null }, tone = v == "kept-tone")
            }
        }
        // `--es reportpage none|page` (perf channel only): a REPORT treats the page as not opened, so the link goes to the share menu (1.9.6), or back to the browser
        i.getStringExtra("reportpage")?.let { v -> io.github.chronosauros.contour.usb.ReportLink.reviewNoPage = v == "none" }
        // before "screen": the DAC page exists only while the preview (or a DAC with settings) is there
        when (i.getStringExtra("dac")) {
            "tinya" -> device.dacPreview = io.github.chronosauros.contour.core.DeviceTarget.TINY_A
            "melody" -> device.dacPreview = io.github.chronosauros.contour.core.DeviceTarget.MELODY
            "ka15" -> device.dacPreview = io.github.chronosauros.contour.core.DeviceTarget.KA15
            "off" -> device.dacPreview = null
        }
        val page = when (i.getStringExtra("screen")) {
            "tune" -> Page.TUNE
            "library" -> Page.LIBRARY
            "dac" -> Page.DAC
            else -> null
        }
        val sheet = when (i.getStringExtra("sheet")) {
            "edit" -> model.currentId?.let { Sheet.Edit(it) }
            "new" -> Sheet.New
            "value" -> Sheet.Value(Param.FREQ)
            "band" -> Sheet.BandActions(model.selectedBand)
            else -> null
        }
        val sheetPage = when (sheet) {
            is Sheet.Value, is Sheet.BandActions -> Page.TUNE
            Sheet.New -> Page.LIBRARY
            else -> null
        }
        (page ?: sheetPage)?.let { if (first) initialPage = it else model.pageRequest = it }
        if (sheet != null) sheetRequest = sheet
    }

    /**
     * `--es channel release|review` (perf and debug builds only): sets [Proven.channel] for this process, so the screens show what a release build gates and says (release) or what a
     * review build runs (review). The core reads it live, but a screen that has already been drawn keeps what it drew until something redraws it: the reliable way is a cold start
     * (`am start -S ... --es channel release`). It stays for the process; the next cold start is the build's own channel again.
     */
    private fun applyChannelExtra(i: Intent?) {
        if (i == null || !reviewBuild) return
        when (i.getStringExtra("channel")) {
            "release" -> Proven.channel = BuildChannel.RELEASE
            "review" -> Proven.channel = BuildChannel.PERF
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            UsbLog.line("attached")
            unknownDacs?.refresh()
            refreshDevice()
        }
        applyReviewExtras(intent, first = false)
        runProbe(intent)
        runWriteTest(intent)
        runQuietTest(intent)
        readIncoming(intent)
    }

    /** `--es quiettest <seconds> [--es quietlevel <dBFS, at most -80>]` (perf and debug builds only, onNewIntent only): the noise of a quiet settings write without the write, see [DeviceController.quietTest]. */
    private fun runQuietTest(i: Intent?) {
        if (reviewBuild) i?.getStringExtra("quietskip")?.let { device.reviewSkipQuiet = it == "on"; UsbLog.line("quiet skip: ${device.reviewSkipQuiet}") }
        val seconds = i?.getStringExtra("quiettest")?.toIntOrNull() ?: return
        if (reviewBuild) device.quietTest(seconds, i.getStringExtra("quietlevel")?.toFloatOrNull())
    }

    /**
     * `--es probe <label>` (perf and debug builds only): one read-only pass over everything Contour may read from the attached DAC, logged
     * as `PROBE <label> ...` under the tag ContourUsb and appended to `<external files>/probe/<label>.txt`. On a running app this is
     * onNewIntent: no cold start, no slot scan, no read for the app.
     */
    private fun runProbe(i: Intent?) {
        val label = i?.getStringExtra("probe")?.takeIf { it.isNotBlank() } ?: return
        if (reviewBuild) device.probe(label)
    }

    /**
     * `--es writetest <setting id> [--ei to <value>]` (perf and debug builds only, and only here in onNewIntent, never on a cold start): the DAC
     * write self-test on the attached DAC - read, write, echo, read back, restore, read back - see [DeviceController.writeTest]. It is the one review
     * hook that writes to a DAC, so it is run by hand on a running app; it refuses USB AUDIO and a setting that is not in the model's list.
     */
    private fun runWriteTest(i: Intent?) {
        val id = i?.getStringExtra("writetest")?.takeIf { it.isNotBlank() } ?: return
        if (!reviewBuild) return
        device.writeTest(id, if (i.hasExtra("to")) i.getIntExtra("to", 0) else null)
    }

    /**
     * Open with Contour (VIEW) and Share to Contour (SEND) of a text file or text. This Activity is exported, so nothing
     * is created here: the file is only parsed, and the user confirms in a dialog. No storage permission: the URI
     * carries the read grant.
     */
    private fun readIncoming(i: Intent?) {
        if (i?.action != Intent.ACTION_VIEW && i?.action != Intent.ACTION_SEND) return
        // Reopened from Recents, a task that began with "Open with Contour" or a share is started with that same intent again: the file was answered
        // the first time, and asking again made a second copy of the profile (or CANNOT IMPORT once the read grant was gone).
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
            // After process death the read grant may be gone. Only restore a dialog for a readable EQ.
            if (restored && result.eq == null) clearIncoming(request) else request.result = result
        }
    }

    private fun clearIncoming(request: IncomingRequest?) {
        if (request == null || request !== pendingIncoming) return
        pendingIncoming = null
        request.job?.cancel()
        if (request.large) getSharedPreferences(KEY_IN_LARGE, MODE_PRIVATE).edit().clear().apply()
    }

    /** Reuse the in-process read. After process death read the saved source, even if the first read never finished. */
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
        pendingSaveId?.let { outState.putString(KEY_SAVE_ID, it) }
        pendingSaveTarget?.let { outState.putBundle(KEY_SAVE_TARGET, saveTarget(it)) }
        pendingIncoming?.let { request ->
            outState.putString(KEY_IN_ID, request.id)
            val source = request.source
            outState.putString(KEY_IN_URI, source.uri)
            if (request.large) {
                // Keep one large share outside the saved-state transaction, only until answered or superseded.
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
        device.bluetoothForeground(true)
    }

    /**
     * TAP TO CONNECT on the RETRO NANO over Bluetooth: the system dialog for BLUETOOTH_CONNECT. Once it was refused for good (the system no longer shows it: it was asked before and gives no rationale) the tap opens
     * this app's page in the system settings instead. After either, [onResume] / the dialog's answer read the unit.
     */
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
        // A recreated Activity must not read B before the old one restores A and releases HID.
        val cleanup = pendingAbCleanup
        lifecycleScope.launch {
            cleanup?.join()
            if (pendingAbCleanup === cleanup) pendingAbCleanup = null
            // onResume runs this at once, while the lifecycle still says STARTED (ON_RESUME comes after onResume): with RESUMED here
            // a cold start with a DAC plugged in stayed on NO DAC until a tap (owner, 14.10.2026). Already connected: no re-read.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) device.refresh(read = device.link != Link.CONNECTED)
        }
    }

    override fun onStop() {
        io.github.chronosauros.contour.usb.TestWatch.appOnTop = false
        device.bluetoothForeground(false) // the control channel is released, so FiiO Control works while Contour is closed
        sender.onStop()
        model.flush()
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) clearIncoming(pendingIncoming)
        unknownDacs?.stop()
        val previous = pendingAbCleanup
        pendingAbCleanup = sender.leaveAb { device.stop() } ?: previous?.takeIf { it.isActive }
        super.onDestroy()
    }
}
