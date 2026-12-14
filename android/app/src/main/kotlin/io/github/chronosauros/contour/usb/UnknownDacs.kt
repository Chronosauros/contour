package io.github.chronosauros.contour.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import io.github.chronosauros.contour.ContourApplication
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.AddedDacs
import io.github.chronosauros.contour.core.native.UnknownTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One endpoint as Android lists it: [address] is the raw endpoint address (direction bit included), [type] a `USB_ENDPOINT_XFER_*`. */
data class UsbEndpointInfo(val address: Int, val type: Int, val inbound: Boolean, val maxPacket: Int)

/** One interface (an alternate setting is an entry of its own, as Android lists them). */
data class UsbInterfaceInfo(val id: Int, val alt: Int, val cls: Int, val sub: Int, val pro: Int, val endpoints: List<UsbEndpointInfo>)

/** What a USB audio device that Contour does not know can say about its EQ channel, see [UnknownDac.eqControl]. */
enum class EqControl { HID_REPORTS, HID, BUTTONS_ONLY, NO_HID }

/**
 * A USB audio device that Contour does not support, as far as Android tells without the USB permission: ids, names, version, interfaces and endpoints. Never the serial number (that call
 * asks for the permission, and the device is never opened here). [key] tells two devices on the bus apart (the device path).
 */
data class UnknownDac(
    val key: String,
    val vid: Int,
    val pid: Int,
    /** `UsbDevice.getProductName()`, exact. */
    val name: String?,
    /** `UsbDevice.getManufacturerName()`, exact. */
    val maker: String?,
    /** `UsbDevice.getVersion()` (the bcdDevice as Android writes it). */
    val version: String?,
    val interfaces: List<UsbInterfaceInfo>,
) {
    fun rejection(context: Context) = (context.applicationContext as ContourApplication).rejectedDevices
        .find(vid, pid, name, AddedDacs.list())

    private val hid get() = interfaces.filter { it.cls == UsbConstants.USB_CLASS_HID }
    private val interruptEndpoints get() = hid.flatMap { it.endpoints }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_INT }

    /** The largest interrupt packet of a HID interface, 0 without one. */
    val largestReport: Int get() = interruptEndpoints.maxOfOrNull { it.maxPacket } ?: 0

    /**
     * A likely EQ DAC (not a plain adapter): a HID interface with an interrupt OUT endpoint, or an interrupt IN endpoint of at least [EQ_REPORT_MIN] bytes. A HID interface with only small
     * input packets is the volume and play keys of an adapter.
     */
    val likelyEq: Boolean get() = interruptEndpoints.any { !it.inbound || it.maxPacket >= EQ_REPORT_MIN }

    val eqControl: EqControl get() = when {
        hid.isEmpty() -> EqControl.NO_HID
        interruptEndpoints.isEmpty() -> EqControl.HID
        likelyEq -> EqControl.HID_REPORTS
        else -> EqControl.BUTTONS_ONLY
    }

    companion object {
        const val EQ_REPORT_MIN = 16
        /** Interface class of a DFU (firmware update) device: application specific. */
        private const val CLASS_DFU = 0xFE

        /** The device as a report subject, or null when it is not a USB audio device Contour is unaware of (a supported DAC, no Audio interface, a DFU device). */
        fun of(device: UsbDevice, includeSupported: Boolean = false): UnknownDac? {
            // a TEST DAC (added after a passed TEST EQ) is a DAC of the app: no card, in the review hook too
            val known = DeviceIdentity.target(device)
            if (known != null && (!includeSupported || known.isTest)) return null
            // review hook `simulate unknown-real`: a supported DAC may be shown as unknown, but never the FreeDSP Mini - its EQ index and global gain reads are documented as never sent, and the unknown-device read sends
            // the Moondrop frames of the page's contract (`80 0F`, `80 03`); a supported DAC must never reach that path
            if (includeSupported && io.github.chronosauros.contour.core.DeviceTarget.findRecordUnfiltered(device.vendorId, device.productId, device.productName)?.moondrop?.freedspMini == true) return null
            // the first configuration, as HidTransport reads it: a device with two identical configurations would list every interface twice
            val listed = DeviceIdentity.interfacesOf(device)
            val interfaces = listed.map { i ->
                UsbInterfaceInfo(
                    i.id, i.alternateSetting, i.interfaceClass, i.interfaceSubclass, i.interfaceProtocol,
                    (0 until i.endpointCount).map { i.getEndpoint(it) }.map { e ->
                        UsbEndpointInfo(e.address, e.type, e.direction == UsbConstants.USB_DIR_IN, e.maxPacketSize)
                    },
                )
            }
            if (interfaces.none { it.cls == UsbConstants.USB_CLASS_AUDIO } || interfaces.any { it.cls == CLASS_DFU }) return null
            return UnknownDac(device.deviceName, device.vendorId, device.productId, device.productName, device.manufacturerName, device.version, interfaces)
        }
    }
}

/**
 * The USB audio devices on the bus that Contour does not support, kept apart from the DAC link ([DeviceController] is untouched): it lists `UsbManager.deviceList` and follows the attach and detach
 * broadcasts itself. Nothing is opened, claimed or written. [devices] is what the Library's NEW DAC pill and card read. The review builds can show a simulated list ([simulate]).
 */
class UnknownDacs(private val context: Context) {
    private val manager = context.getSystemService(UsbManager::class.java)
    private val notices = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var supported = emptySet<String>()

    var devices by mutableStateOf<List<UnknownDac>>(emptyList())
        private set

    /** Review hook only (`--es simulate keyx|plain`, [UnknownDacSimulation]): while set, the real bus is left alone. */
    private var simulated: List<UnknownDac>? = null

    /**
     * Review hook only ([UnknownDacSimulation.realAsUnknown]): the real USB DAC that is attached counts as an unknown device, so the flow and the real [ChipCheck] can be tried on a unit at hand.
     * The pill and the card then show for it whatever the DAC link says.
     */
    var realAsUnknown by mutableStateOf(false)
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val gone = if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE))?.deviceName
            } else null
            if (gone != null) DacChecks.detached(gone)
            refresh(except = gone)
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        // a FiiO Air Link left to the report path ([AirLinkFallback]) appears here (and goes again at its detach) without waiting for a broadcast
        AirLinkFallback.onChange = { refresh() }
        refresh()
    }

    fun stop() {
        AirLinkFallback.onChange = null
        notices.cancel()
        runCatching { context.unregisterReceiver(receiver) }
    }

    /** Lists the bus again; [except] is a device path that has just been detached and may still be listed. */
    fun refresh(except: String? = null) {
        val next = simulated ?: runCatching {
            val live = manager.deviceList.values.filter { it.deviceName != except }
            val unknown = live.mapNotNull { UnknownDac.of(it, realAsUnknown) }
            checkSupported(live.filter { d -> unknown.none { it.key == d.deviceName } && AddedDacs.supportedByRecord(d.vendorId, d.productId, d.productName) })
            unknown
        }.getOrDefault(emptyList())
        next.filterNot { it in devices }.forEach { DacChecks.loadBackup(context, it) }
        if (next != devices) devices = next
    }

    /** A catalog update can retire an ADD card while its TEST EQ backup is still owed. Warn once per attachment, without opening a restore path. */
    private fun checkSupported(live: List<UsbDevice>) {
        val previous = supported
        supported = live.map { it.deviceName }.toSet()
        for (d in live) {
            val path = d.deviceName
            if (path in previous) continue
            notices.launch {
                val state = withContext(Dispatchers.IO) {
                    UnknownTest.backupState(FileBackupStore(context), UnknownTest.keyOf(d.vendorId, d.productId, d.productName))
                }
                if (state == UnknownTest.BackupState.Missing || path !in supported) return@launch
                if (state is UnknownTest.BackupState.Valid && state.saved.name != d.productName.orEmpty()) return@launch
                Toast.makeText(context, R.string.add_not_back, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Review hook only: [list] is the simulated bus, null = the real one again. */
    fun simulate(list: List<UnknownDac>?) {
        simulated = list
        refresh()
    }

    /** Review hook only: [on] = the real supported DAC counts as unknown (see [realAsUnknown]). */
    fun treatRealAsUnknown(on: Boolean) {
        realAsUnknown = on
        refresh()
    }

    /** The device the pill and the sheet open: a likely EQ DAC before a plain adapter. */
    val primary: UnknownDac? get() = devices.firstOrNull { it.likelyEq } ?: devices.firstOrNull()
}
