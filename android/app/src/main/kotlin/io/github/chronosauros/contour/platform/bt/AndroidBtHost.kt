package io.github.chronosauros.contour.platform.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.blockingIo
import io.github.chronosauros.contour.session.*
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.*

internal class BtOutput(val id: Int, val name: String, val address: String?)
internal interface BtRadio {
    fun start(changed: () -> Unit)
    fun stop()
    fun outputs(): List<BtOutput>
    fun needsPermission(): Boolean
    suspend fun connect(output: BtOutput, uuid: UUID, current: () -> Boolean,
                        register: (() -> Unit) -> Unit): AndroidRfcommLink
}

internal class AndroidBtHost(
    catalog: DeviceCatalog,
    private val channel: ReleaseChannel,
    private val scope: CoroutineScope,
    private val radio: BtRadio,
    private val digest: (String) -> String,
    private val publish: (List<AttachedEndpoint>) -> Unit,
) : LinkOpener {
    private val resolver = DeviceResolver(catalog)
    private class Seen(val output: BtOutput, val endpoint: AttachedEndpoint, val idleMs: Int, val name: String)
    private var started = false
    private var foreground = false
    @Volatile private var seen = emptyList<Seen>()
    private val refused = mutableMapOf<Int, String>()
    private val refusal = MutableStateFlow<String?>(null)
    val refusedDeviceName = refusal.asStateFlow()
    private var usbPresent = false
    private var active: OnDemandRfcomm? = null
    private var owner: Seen? = null

    fun start() {
        if (started) return
        started = true
        radio.start(::refresh)
        refresh()
    }

    fun stop() {
        if (!started) return
        started = false
        radio.stop()
        refresh()
    }

    fun setForeground(value: Boolean) {
        if (value == foreground) return
        foreground = value
        if (started) refresh()
    }

    /** Called by the activity only for a tap, and refresh() again after a permission result. */
    fun requestPermission(endpoint: AttachedEndpoint, launch: (String) -> Unit) {
        if (seen.none { it.endpoint == endpoint }) return
        if (radio.needsPermission()) launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    @Synchronized
    fun usbChanged(present: Boolean) {
        usbPresent = present
        if (present && refused.isNotEmpty()) retry()
    }

    @Synchronized
    fun retry() {
        refused.clear()
        refresh(fresh = true)
    }

    @Synchronized
    fun refresh(fresh: Boolean = false) {
        val outputs = if (started && foreground) radio.outputs() else emptyList()
        if (!started) refused.clear()
        if (started && foreground) refused.keys.retainAll(outputs.map { it.id }.toSet())
        refusal.value = refused.values.firstOrNull()
        seen = outputs.sortedBy { it.id }.mapNotNull { output ->
            if (output.id in refused) return@mapNotNull null
            val match = resolver.resolveBluetooth(output.name, null, channel) as? BtResolution.Matched
                ?: return@mapNotNull null
            val uuid = match.entry.bluetoothSdpUuid ?: return@mapNotNull null
            val idle = match.route.idleCloseMs?.takeIf { it > 0 } ?: return@mapNotNull null
            if (!fresh) seen.singleOrNull { it.output.id == output.id && it.output.name == output.name &&
                it.output.address == output.address }?.let { return@mapNotNull it }
            val key = output.address?.let { digest("bt:$it") }
            Seen(output, AttachedEndpoint(PhysicalEndpointId(UUID.randomUUID().toString()),
                TransportKind.BT_RFCOMM, key != null, name = output.name, sdpUuid = uuid,
                localUnitKey = key), idle, match.entry.name)
        }
        if (owner !in seen) {
            active?.close()
            active = null
            owner = null
        }
        publish(seen.map { it.endpoint })
    }

    override suspend fun open(endpoint: AttachedEndpoint): OpenedLink = synchronized(this) {
        val item = seen.singleOrNull { it.endpoint == endpoint && endpoint.permitted }
            ?: throw LinkClosedException("Bluetooth output unavailable")
        active?.close()
        owner = item
        OnDemandRfcomm(scope, item.idleMs, { register ->
            radio.connect(item.output, UUID.fromString(endpoint.sdpUuid), { item in seen }, register)
        }, {
            // The socket may call us while holding its lock. Refresh outside that lock.
            scope.launch { recordRefusal(item) }
        }).also { active = it }
    }

    @Synchronized
    private fun recordRefusal(item: Seen) {
        if (usbPresent || item !== owner || item !in seen) return
        refused[item.output.id] = item.name
        refresh()
    }
}

/** Only an A2DP name is inspected before permission. Never include a bond or OS error in logs. */
@SuppressLint("MissingPermission")
internal class SystemBtRadio(private val context: Context) : BtRadio {
    private val audio by lazy { context.getSystemService(AudioManager::class.java) }
    private val offered by lazy {
        Build.VERSION.SDK_INT >= 31 && runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            Manifest.permission.BLUETOOTH_CONNECT in info.requestedPermissions.orEmpty()
        }.getOrDefault(false)
    }
    private var listener: AudioDeviceCallback? = null

    override fun needsPermission() = offered &&
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED

    override fun start(changed: () -> Unit) {
        if (!offered) return
        listener = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(devices: Array<out AudioDeviceInfo>) = changed()
            override fun onAudioDevicesRemoved(devices: Array<out AudioDeviceInfo>) = changed()
        }.also { audio.registerAudioDeviceCallback(it, Handler(Looper.getMainLooper())) }
    }

    override fun stop() {
        listener?.let { audio.unregisterAudioDeviceCallback(it) }
        listener = null
    }

    private fun bonds() = context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()

    override fun outputs(): List<BtOutput> {
        if (!offered) return emptyList()
        return runCatching {
            val permitted = !needsPermission()
            val bonded = if (permitted) bonds() else emptySet()
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { out ->
                if (out.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return@mapNotNull null
                val name = out.productName?.toString() ?: return@mapNotNull null
                if (!permitted) return@mapNotNull BtOutput(out.id, name, null)
                val candidates = bonded.filter { it.name == name }
                val address = out.address.orEmpty().uppercase()
                val bond = candidates.singleOrNull { it.address == address } ?: candidates.singleOrNull()
                    ?: return@mapNotNull null
                BtOutput(out.id, name, bond.address)
            }
        }.getOrDefault(emptyList())
    }

    override suspend fun connect(output: BtOutput, uuid: UUID, current: () -> Boolean,
                                 register: (() -> Unit) -> Unit): AndroidRfcommLink {
        // Cached SDP can point to the previous channel. Retry only connect, never a frame.
        repeat(3) { attempt ->
            if (attempt > 0) delay(3000)
            if (!current() || needsPermission()) throw LinkClosedException("Bluetooth output changed")
            val socket = withContext(Dispatchers.IO) {
                val device = bonds().singleOrNull { it.address == output.address && it.name == output.name }
                    ?: throw LinkClosedException("Bluetooth bond unavailable")
                device.createRfcommSocketToServiceRecord(uuid).also { s ->
                    register { runCatching { s.close() } }
                }
            }
            val close = { runCatching { socket.close() }; Unit }
            try {
                Dispatchers.IO.asExecutor().blockingIo(close) {
                    if (!current()) throw LinkClosedException("Bluetooth output changed")
                    socket.connect()
                }
                if (!current()) throw LinkClosedException("Bluetooth output changed")
                return AndroidRfcommLink(socket.inputStream, socket.outputStream, close, current)
            } catch (_: IOException) {
                close()
            } catch (e: Exception) {
                close()
                throw e
            }
        }
        throw LinkClosedException("Bluetooth connection failed")
    }
}
