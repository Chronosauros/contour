package io.github.chronosauros.contour.lab

import android.app.Activity
import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.*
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
import kotlinx.serialization.json.*

private const val PACKAGE = "io.github.chronosauros.contour.perf"
private val token = Regex("[0-9a-f]{32}")

/** Non-debuggable perf has no run-as. Only the shell can deposit a request or collect
 * its result. Neither file content nor device identity travels in an Activity intent. */
class LabFiles : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = requireNotNull(context)
        check(ctx.packageName == PACKAGE && Binder.getCallingUid() == 2000)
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
    private var busy = false
    private var owner = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (packageName != PACKAGE || active || savedInstanceState != null ||
            (application as ContourApplication).session != null) return finish()
        active = true
        owner = true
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
                    withTimeout(60_000) {
                        val lab = session ?: start(request).also { session = it }
                        withContext(Dispatchers.IO) { lab.execute(request) }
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

    private suspend fun start(request: LabRequest): LabSession {
        require(request.action == "read" && container == null)
        val catalog = Discovery.catalog
        val record = catalog.record(request.recordId)
        request.target(record)
        val root = filesDir.child(if (request.simulated) "lab-sim" else "lab-usb")
        val keys = LocalUnitKeys(root)
        val link = if (request.simulated) {
            val name = when (record.id) {
                "crinear-protocol-micro" -> "micro"
                "jcally-jm12" -> "jm12"
                else -> error("No lab simulation")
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
        val app = ContourAppContainer(catalog, channel, SessionStores(root),
            Clock { SystemClock.elapsedRealtime() }, opener = link ?: requireNotNull(usb))
        container = app
        app.start()
        scope.launch {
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
        return LabSession(app, request, keys::digest)
    }

    override fun onDestroy() {
        scope.cancel()
        usb?.stop()
        container?.let { app -> app.scope.launch { app.dispose() } }
        usb?.shutdown()
        if (owner) active = false
        super.onDestroy()
    }
}
