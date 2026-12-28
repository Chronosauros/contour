package io.github.chronosauros.contour.lab

import android.app.Activity
import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.*
import android.view.WindowManager
import io.github.chronosauros.contour.ContourApplication
import io.github.chronosauros.contour.core.Discovery
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.ContourAppContainer
import io.github.chronosauros.contour.platform.storage.*
import io.github.chronosauros.contour.platform.usb.AndroidUsbHost
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.DacSimulation
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*

/** The perf build, also under a name of its own (-Pcontour.perfName). */
private val PACKAGE = Regex("io\\.github\\.chronosauros\\.contour(\\.[a-z][a-z0-9]*)?\\.perf")
private val token = Regex("[0-9a-f]{32}")

/** Non-debuggable perf has no run-as. Only the shell can deposit a request or collect
 * its result. Neither file content nor device identity travels in an Activity intent. */
class LabFiles : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = requireNotNull(context)
        check(PACKAGE.matches(ctx.packageName) && Binder.getCallingUid() == 2000)
        val (kind, id) = uri.pathSegments.also { require(it.size == 2) }
        require(token.matches(id))
        val root = ctx.cacheDir
        if (kind == "request" && mode == "w") {
            val file = root.child("lab-$id.in")
            check(file.createNewFile())
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)
        }
        require(kind == "result" && mode == "r")
        val file = root.child("lab-$id.out")
        if (!file.exists()) {
            val empty = root.child("lab-pending")
            empty.createNewFile()
            return ParcelFileDescriptor.open(empty, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also { file.delete() }
    }

    override fun getType(uri: Uri) = "application/json"
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
}

/** One foreground owner per transaction. An unexpected Activity recreation loses approval. */
class LabActivity : Activity() {
    internal companion object {
        var active = false
            private set
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var usb: AndroidUsbHost? = null
    private var container: ContourAppContainer? = null
    private var session: LabSession? = null
    private var prompts: Job? = null
    private val tone by lazy { LabTone(this) }
    private var busy = false
    private var owner = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!PACKAGE.matches(packageName) || active || savedInstanceState != null ||
            (application as ContourApplication).session != null) return finish()
        active = true
        owner = true
        // The host drives it with the screen off or locked. The activity shows nothing.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        submit(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (owner) submit(intent)
    }

    private fun submit(intent: Intent) {
        val id = intent.getStringExtra("request")?.takeIf(token::matches) ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = runCatching {
                    val request = withContext(Dispatchers.IO) {
                        val input = cacheDir.child("lab-$id.in")
                        try {
                            require(input.length() in 1..131072)
                            Json.decodeFromString<LabRequest>(input.readText())
                        } finally {
                            input.delete()
                        }
                    }
                    when (request.action) {
                        // Playback belongs to the activity, not to a DAC session.
                        "play" -> tone.play(request)
                        "stop" -> buildJsonObject {
                            put("action", "stop")
                            put("result", "stopped")
                            put("wasPlaying", tone.stop())
                        }
                        else -> withTimeout(60_000) {
                            val lab = lab(request)
                            withContext(Dispatchers.IO) { lab.execute(request) }
                        }
                    }
                }.getOrElse { buildJsonObject { put("error", "lab action refused or unverified") } }
                withContext(Dispatchers.IO) {
                    val tmp = cacheDir.child("lab-$id.tmp")
                    tmp.writeText(result.toString())
                    Files.move(tmp.toPath(), cacheDir.child("lab-$id.out").toPath(), ATOMIC_MOVE)
                }
            } finally {
                busy = false
            }
        }
    }

    /** A transaction keeps its session. A live action or a read of another DAC or slot gets a new one,
     * which also drops any backup, and so does a live action after a hub error. */
    private suspend fun lab(request: LabRequest): LabSession {
        session?.let {
            val keep = when (request.action) {
                in LIVE_ACTIONS -> it.serves(request)
                "read" -> it.targets(request)
                else -> true
            }
            if (keep) return it
        }
        release()
        return start(request).also { session = it }
    }

    private suspend fun release() {
        session = null
        prompts?.cancel()
        usb?.stop()
        container?.dispose()
        usb?.shutdown()
        usb = null
        container = null
    }

    private suspend fun start(request: LabRequest): LabSession {
        require((request.action == "read" || request.action in LIVE_ACTIONS) && container == null)
        val catalog = Discovery.catalog
        val record = catalog.record(request.recordId)
        request.target(record)
        val root = filesDir.child(if (request.simulated) "lab-sim" else "lab-usb")
        val keys = LocalUnitKeys(root)
        val link = if (request.simulated) {
            val name = when (record.id) {
                "crinear-protocol-micro" -> "micro"
                "jcally-jm12" -> "jm12"
                // They do not say which USER slot plays.
                "snowsky-melody" -> "melody-cold"
                "snowsky-tiny-a" -> "tinya-cold"
                "fiio-jiezi" -> "jiezi-cold"
                else -> record.id
            }
            requireNotNull(DacSimulation.open(name, catalog))
        } else null
        val channel = ReleaseChannel.REVIEW
        val overlay = RuntimeDeviceOverlay(catalog, channel)
        val ids = record.transports.filter { it.kind == TransportKind.USB_HID }
            .flatMap { listOfNotNull(it.usb) + it.altIds }
        // Scope this host to the requested catalogue entry. Preserve duplicate and
        // unresolved candidates for the hub's ambiguity and permission checks.
        if (link == null) usb = AndroidUsbHost(this, { overlay }, keys::digest) { rows ->
            val selected = rows.filter { e ->
                ids.any { it.vid == e.vid && it.pid == e.pid } &&
                    ((!e.permitted && e.productName.isNullOrBlank()) || when (val match = overlay.resolveUsb(e)) {
                        is UsbResolution.Matched -> match.entry.id == record.id
                        is UsbResolution.Ambiguous -> match.candidates.any { it.id == record.id }
                        UsbResolution.NotFound -> false
                    })
            }
            container?.simulate(TransportKind.USB_HID, selected)
        }
        // As in the app: the settings follow the first read, the other USER banks are read only while this is true.
        val quiet = MutableStateFlow(false)
        val app = ContourAppContainer(catalog, channel, SessionStores(root),
            Clock { SystemClock.elapsedRealtime() }, opener = link ?: requireNotNull(usb), quiet = quiet)
        container = app
        app.start()
        prompts = scope.launch {
            app.hub.state.collect { state ->
                when (state) {
                    is HubState.NeedsPermission -> usb?.requestPermission(state.endpoint)
                    is HubState.AwaitingReturn -> state.needsPermission?.let { usb?.requestPermission(it) }
                    else -> Unit
                }
            }
        }
        usb?.start()
        link?.attach(app)
        return LabSession(app, request, keys::digest, quiet = quiet, quietly = { write ->
            val host = usb
            if (host == null) write() else host.quietWrite { write() }
        })
    }

    override fun onDestroy() {
        if (owner) tone.stop()
        scope.cancel()
        usb?.stop()
        container?.let { app -> app.scope.launch { app.dispose() } }
        usb?.shutdown()
        if (owner) active = false
        super.onDestroy()
    }
}
