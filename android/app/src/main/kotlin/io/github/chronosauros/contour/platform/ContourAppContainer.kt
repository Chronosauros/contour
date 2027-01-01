package io.github.chronosauros.contour.platform

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.AddedDacs
import io.github.chronosauros.contour.core.runtimeRecord
import io.github.chronosauros.contour.device.*
import java.security.MessageDigest
import io.github.chronosauros.contour.platform.bt.AndroidBtHost
import io.github.chronosauros.contour.platform.bt.SystemBtRadio
import io.github.chronosauros.contour.platform.storage.*
import io.github.chronosauros.contour.platform.usb.AndroidUsbHost
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.AttachOpen
import io.github.chronosauros.contour.usb.TestWatch
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The application owns the scope. A simulated opener has no Android callbacks or physical hosts. */
internal class ContourAppContainer(
    val catalog: DeviceCatalog,
    val channel: ReleaseChannel,
    val stores: SessionStores,
    val clock: Clock,
    opener: LinkOpener? = null,
    private val app: Application? = null,
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    bluetooth: AndroidBtHost? = null,
    /** Playback on a simulated host. Null reads nothing in the background. */
    quiet: StateFlow<Boolean>? = null,
) {
    constructor(app: Application, channel: ReleaseChannel) : this(
        io.github.chronosauros.contour.core.Discovery.catalog,
        channel, SessionStores(app.filesDir), Clock { SystemClock.elapsedRealtime() }, app = app,
    )

    val editors = DeviceEditors(catalog, channel) { hub.overlay }
    @Volatile private var added = emptyMap<String, AddedDac>()
    fun addedDac(id: String) = added[id]

    fun pendingAdded(e: AttachedEndpoint): AddedDac? {
        if (!e.productName.isNullOrBlank()) {
            val hit = hub.overlay.resolveUsb(e) as? UsbResolution.Matched ?: return null
            return added[hit.entry.id]
        }
        return added.values.singleOrNull { it.vid == e.vid && it.pid == e.pid }
    }

    fun replaceAdded(list: List<AddedDac>) {
        val features = catalog.enabledFeatures(channel)
        val pairs = list.distinctBy { Triple(it.vid, it.pid, it.name) }.mapNotNull { dac ->
            dac.runtimeRecord(features, nameDigest(dac.name))?.let { it to dac }
        }
        added = pairs.associate { (r, a) -> r.id to a }
        snapshots.replaceOverlay(RuntimeDeviceOverlay(catalog, channel, pairs.map { it.first },
            channel == ReleaseChannel.REVIEW && AddedDacs.recordsIgnored))
        usb?.refresh()
    }
    private val lifecycle = Mutex()
    private val snapshots = Snapshots()
    private val physical = app?.takeIf { opener == null }
    private val keys = physical?.let { LocalUnitKeys(it.filesDir) }
    private fun usbSnapshot(rows: List<AttachedEndpoint>) {
        snapshots.replace(TransportKind.USB_HID, rows)
        bt?.usbChanged(rows.isNotEmpty())
    }

    val usb = physical?.let {
        AndroidUsbHost(it, { hub.overlay }, requireNotNull(keys)::digest) { rows ->
            usbSnapshot(rows)
        }
    }
    /** See [AndroidUsbHost.unitKey]. A simulated host supplies its own. */
    internal var unitKey: (vid: Int, pid: Int, name: String) -> String? = { vid, pid, name -> usb?.unitKey(vid, pid, name) }
    val bt = physical?.let {
        AndroidBtHost(catalog, channel, scope, SystemBtRadio(it), requireNotNull(keys)::digest) { rows ->
            snapshots.replace(TransportKind.BT_RFCOMM, rows)
        }
    } ?: bluetooth
    private val links = opener ?: LinkOpener {
        when (it.transport) {
            TransportKind.USB_HID -> requireNotNull(usb).open(it)
            TransportKind.BT_RFCOMM -> requireNotNull(bt).open(it)
            else -> throw LinkClosedException("Unsupported transport")
        }
    }
    private val silence = physical?.let { PlaybackSilence(it, scope) }
    val hub: DeviceHub = DeviceHub(catalog, channel, "android", links, clock, stores.journal, scope,
        stores.ledger, stores.backups, stores.optIn, TestWatch::reviewArmed, silence?.state ?: quiet,
        stores.ramNotes)
    val send = SendFlow(hub)
    private var consumer: Job? = null
    private val activities = physical?.let { Foreground { on -> bt?.setForeground(on) } }

    init {
        require(opener != null || physical != null)
        // Count activities even if start() is called after the first Activity.onStart.
        activities?.let { physical?.registerActivityLifecycleCallbacks(it) }
        // The first value is never a wait, so this also takes back a pause the last process did not live to end.
        physical?.let { app ->
            scope.launch {
                hub.state.map { it is HubState.AwaitingReturn }.distinctUntilChanged().collect { away ->
                    if (away && usb?.lastRecords == true) AttachOpen.pause(app) else AttachOpen.resume(app)
                }
            }
        }
    }

    /** Complete migration before exposing the first endpoint snapshot. A simulated host reports in [plugged] what is attached before the app starts, as the physical ones do here. */
    suspend fun start(plugged: () -> Unit = {}) = lifecycle.withLock {
        if (consumer != null) return@withLock
        if (physical != null) withContext(Dispatchers.IO) {
            DataMigration(physical.filesDir, catalog, channel, stores.ledger).run(physical)
        }
        val queue = snapshots.begin()
        try {
            if (physical != null) withContext(Dispatchers.Main.immediate) {
                silence?.start()
                usb?.start()
                bt?.start()
            }
            plugged()
            snapshots.ready()
            consumer = scope.launch {
                for ((all, devices) in queue) hub.onEndpointsChanged(all, devices)
            }
        } catch (e: Throwable) {
            shutdown()
            throw e
        }
    }

    suspend fun stop() = lifecycle.withLock { shutdown() }

    private suspend fun shutdown() = withContext(NonCancellable) {
        snapshots.end()
        if (physical != null) withContext(Dispatchers.Main.immediate) {
            bt?.stop()
            usb?.stop()
            silence?.stop()
        }
        consumer?.cancelAndJoin()
        consumer = null
        hub.close()
    }

    suspend fun dispose() {
        stop()
        activities?.let { physical?.unregisterActivityLifecycleCallbacks(it) }
        usb?.shutdown()
        scope.cancel()
    }

    /** The simulated host also submits full per-transport snapshots through the same FIFO. */
    fun simulate(kind: TransportKind, rows: List<AttachedEndpoint>) {
        check(physical == null)
        if (kind == TransportKind.USB_HID) usbSnapshot(rows) else snapshots.replace(kind, rows)
    }

    val visibleEntries get() = catalog.entries.filter { entry ->
        ChannelPolicy.allows(entry.stage, channel) && entry.transports.any { ChannelPolicy.allows(it.stage, channel) }
    }
}

internal fun nameDigest(name: String) = MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).toHexString()

private data class Sightings(val endpoints: List<AttachedEndpoint>, val overlay: RuntimeDeviceOverlay?)

/** Don't conflate detach and reattach. Deliver registry changes on the same FIFO as bus events. */
private class Snapshots {
    private var overlay: RuntimeDeviceOverlay? = null

    @Synchronized fun replaceOverlay(next: RuntimeDeviceOverlay) {
        overlay = next
        if (ready) publish()
    }
    private val buses = mutableMapOf<TransportKind, List<AttachedEndpoint>>()
    private var queue: Channel<Sightings>? = null
    private var ready = false

    @Synchronized fun begin() = Channel<Sightings>(Channel.UNLIMITED).also { queue = it }

    @Synchronized fun ready() {
        ready = true
        publish()
    }

    @Synchronized fun replace(kind: TransportKind, rows: List<AttachedEndpoint>) {
        if (queue == null) return
        require(rows.all { it.transport == kind })
        buses[kind] = rows.toList()
        if (ready) publish()
    }

    private fun publish() {
        queue?.trySend(Sightings(TransportKind.entries.flatMap { buses[it].orEmpty() }, overlay))
    }

    @Synchronized fun end() {
        queue?.close()
        queue = null
        buses.clear()
        ready = false
    }
}

private class Foreground(private val changed: (Boolean) -> Unit) : Application.ActivityLifecycleCallbacks {
    private var startedActivities = 0
    override fun onActivityStarted(activity: Activity) {
        if (++startedActivities == 1) changed(true)
    }
    override fun onActivityStopped(activity: Activity) {
        if (--startedActivities == 0) changed(false)
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
