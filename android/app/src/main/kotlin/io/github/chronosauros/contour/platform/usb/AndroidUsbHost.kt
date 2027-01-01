package io.github.chronosauros.contour.platform.usb

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.QuietMusic
import io.github.chronosauros.contour.usb.DeviceIdentity
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class AndroidUsbHost(
    private val context: Context,
    private val devicesForSession: () -> RuntimeDeviceOverlay,
    private val digest: (String) -> String,
    private val publish: (List<AttachedEndpoint>) -> Unit,
) : LinkOpener {
    private val manager by lazy { context.getSystemService(UsbManager::class.java) }
    private val permission = "${context.packageName}.SESSION_USB_PERMISSION"
    var onPermissionDenied: ((PhysicalEndpointId) -> Unit)? = null
    private class Seen(val device: UsbDevice, val endpoint: AttachedEndpoint, val since: Long)
    @Volatile private var devices = emptyList<Seen>()
    private var running = false
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "contour-usb") }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running) return
            val removed = if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED)
                IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) else null
            // Preserve a physical absence even if a quick replug is already in deviceList.
            if (removed != null && devices.any { it.device.deviceName == removed.deviceName }) {
                devices = devices.filterNot { it.device.deviceName == removed.deviceName }
                publish(devices.map { it.endpoint })
            }
            refresh()
            if (intent.action == permission) {
                val id = intent.getStringExtra("endpoint") ?: return
                val endpoint = devices.singleOrNull { it.endpoint.id.raw == id }?.endpoint ?: return
                if (!endpoint.permitted) onPermissionDenied?.invoke(endpoint.id)
            }
        }
    }

    fun start() {
        if (running) return
        val filter = IntentFilter(permission).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        running = true
        refresh()
    }

    fun stop() {
        if (!running) return
        running = false
        devices = emptyList()
        context.unregisterReceiver(receiver)
        publish(emptyList())
    }

    fun shutdown() = executor.shutdown()

    fun refresh() {
        if (!running) return
        devices = manager.deviceList.values.sortedBy { it.deviceName }.map { device ->
            val old = devices.singleOrNull { it.device.deviceName == device.deviceName &&
                it.device.vendorId == device.vendorId && it.device.productId == device.productId }
            val permitted = manager.hasPermission(device)
            val serial = if (permitted) runCatching { device.serialNumber }.getOrNull()
                ?.takeUnless { it.isBlank() } else null
            val endpoint = AttachedEndpoint(old?.endpoint?.id ?: PhysicalEndpointId(UUID.randomUUID().toString()),
                TransportKind.USB_HID, permitted, device.vendorId, device.productId,
                runCatching { device.productName }.getOrNull(), serial, localUnitKey = serial?.let { digest("usb:$it") },
                uac2Audio = DeviceIdentity.audioProtocols(DeviceIdentity.interfacesOf(device)).let {
                    it.isNotEmpty() && it.all { p -> p == 0x20 }
                })
            Seen(device, endpoint, old?.since ?: SystemClock.elapsedRealtime())
        }
        publish(devices.map { it.endpoint })
    }

    /** How long this enumeration has been on the bus, null once it has left. */
    fun ageMs(endpoint: AttachedEndpoint) = devices.singleOrNull { it.endpoint == endpoint }?.let { SystemClock.elapsedRealtime() - it.since }

    fun requestPermission(endpoint: AttachedEndpoint) {
        val device = devices.singleOrNull { it.endpoint == endpoint }?.device ?: return
        if (manager.hasPermission(device)) return refresh()
        // The result is only a wake-up. Recheck the OS grant instead of trusting extras.
        val intent = Intent(permission).setPackage(context.packageName).putExtra("endpoint", endpoint.id.raw)
        manager.requestPermission(device, PendingIntent.getBroadcast(context, device.deviceId, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT))
    }

    private class OpenDevice(val device: UsbDevice, val endpoint: AttachedEndpoint, val usbMode: String?)
    @Volatile private var opened: OpenDevice? = null
    /** The DAC opened last has a microphone. Kept after it left USB. */
    @Volatile internal var lastRecords = false
        private set
    internal val usbMode get() = opened?.usbMode
    internal val currentDevice get() = opened?.device
    internal val endpoints get() = devices.map { it.endpoint }
    /** The local unit key, "" for a DAC without a USB serial number, null when Android does not let the app read it. */
    internal fun unitKey(device: UsbDevice): String? {
        if (!manager.hasPermission(device)) return null
        val serial = runCatching { device.serialNumber.orEmpty() }.getOrNull() ?: return null
        return if (serial.isBlank()) "" else digest("usb:$serial")
    }
    internal fun unitKey(vid: Int, pid: Int, name: String) = devices.singleOrNull {
        it.endpoint.vid == vid && it.endpoint.pid == pid && it.endpoint.productName == name
    }?.let { unitKey(it.device) }

    private val quiet = Mutex()

    suspend fun <T : Any> quietWrite(level: Float? = null, action: suspend () -> T): T? = quiet.withLock {
        val handle = opened ?: return null
        QuietMusic(context).during(handle.device, level) {
            if (handle !== opened || devices.none { it.endpoint == handle.endpoint })
                throw LinkClosedException("Quiet write target changed")
            action()
        }
    }

    override suspend fun open(endpoint: AttachedEndpoint): OpenedLink {
        val item = devices.singleOrNull { it.endpoint == endpoint && endpoint.permitted }
            ?: throw LinkClosedException("USB device unavailable")
        val overlay = devicesForSession()
        val resolution = overlay.resolveUsb(endpoint)
        if (resolution is UsbResolution.Ambiguous) throw LinkClosedException("Ambiguous USB identity")
        val match = resolution as? UsbResolution.Matched
        val device = match?.let { overlay.bind(it.entry.id, it.readOnly) }
        if (device?.record?.family == FamilyId.FOSI) delay(1500 - (SystemClock.elapsedRealtime() - item.since))
        val hid = AndroidHidLink.open(executor, context, manager, item.device, device,
            match != null && match.usbId in match.route.altIds) {
            devices.any { it.endpoint == endpoint } && manager.hasPermission(item.device)
        }
        val handle = OpenDevice(item.device, endpoint, hid.usbMode)
        opened = handle
        lastRecords = DeviceIdentity.records(DeviceIdentity.interfacesOf(item.device))
        return object : OpenedLink {
            override val link = hid.link
            override fun onOperationFinished() = hid.onOperationFinished()
            override fun close() {
                if (opened === handle) opened = null
                hid.close()
            }
        }
    }
}
