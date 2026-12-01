package io.github.chronosauros.contour.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.native.UnknownProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** What the CHECK of REPORT THIS DAC found. */
sealed interface ChipResult {
    /** The person refused the USB permission: nothing was read, the row stays "Not checked". */
    data object Refused : ChipResult
    /** Nothing could be read at all (the device is gone, it could not be opened): the row stays "Not checked". */
    data object Failed : ChipResult
    data class Done(val outcome: UnknownProbe.Outcome) : ChipResult
}

/**
 * The read-only chip check of a USB audio device Contour does not support (stage 2 of the report flow): asks for the USB permission of that device, reads the HID report descriptor of each of
 * its HID interfaces (standard GET_DESCRIPTOR) and, only when the descriptor and the VID match a row of [UnknownProbe.TABLE], sends the ONE read frame of that row (at most
 * [UnknownProbe.MAX_ATTEMPTS] attempts of [UnknownProbe.REPLY_TIMEOUT_MS]). It never writes, claims only HID interfaces (never an audio interface) and releases them afterwards. It shares nothing
 * with [DeviceController]: its own permission action, its own connection. Every frame it sends comes from a [UnknownProbe.Plan] and passes [UnknownProbe.validate] once more just before it goes out.
 * It takes the app-wide HID lock ([DacClient.withHidLock]) for the whole exchange, so it never claims an interface while a DAC session of the app has it (a unit that Contour also drives, review hook
 * `simulate unknown-real`); when the lock stays busy for [HID_LOCK_WAIT_MS] it gives up ([ChipResult.Failed], the row stays "Not checked"). In the review build every step is logged under ContourUsb.
 */
class ChipCheck(private val context: Context) {
    private val manager = context.getSystemService(UsbManager::class.java)

    suspend fun run(dac: UnknownDac): ChipResult {
        // review builds: a simulated device answers the way the table says, with no USB involved
        if (dac.key.startsWith("simulated:")) return UnknownDacSimulation.probe(dac)?.let { ChipResult.Done(it) } ?: ChipResult.Failed
        val device = runCatching { manager.deviceList.values.firstOrNull { it.deviceName == dac.key } }.getOrNull()
        if (device == null) { log("device ${dac.key} is not on the bus"); return ChipResult.Failed }
        log("start %04X:%04X".format(device.vendorId, device.productId))
        if (manager.hasPermission(device)) log("permission: already granted")
        else {
            val granted = askPermission(device)
            log("permission: " + if (granted) "granted" else "refused")
            if (!granted) return ChipResult.Refused
        }
        val result = DacClient.withHidLock(HID_LOCK_WAIT_MS) {
            log("hid lock taken")
            withContext(Dispatchers.IO) { runCatching { probe(device) }.getOrElse { log("failed: ${it.message}"); ChipResult.Failed } }
        }
        if (result == null) log("hid lock busy for $HID_LOCK_WAIT_MS ms: not checked")
        return result ?: ChipResult.Failed
    }

    /** The review build logs every step under ContourUsb; a release logs nothing of the check but what [UsbLog] always keeps. */
    private fun log(text: String) { if (Proven.channel == BuildChannel.PERF) UsbLog.line("chip check: $text") }

    /** The system permission dialog of this device; true when granted. */
    private suspend fun askPermission(device: UsbDevice): Boolean = suspendCancellableCoroutine { cont ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                runCatching { context.unregisterReceiver(this) }
                if (cont.isActive) cont.resume(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        cont.invokeOnCancellation { runCatching { context.unregisterReceiver(receiver) } }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        manager.requestPermission(device, PendingIntent.getBroadcast(context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), flags))
    }

    private fun interfacesOf(device: UsbDevice): List<UsbInterface> =
        device.takeIf { it.configurationCount > 0 }?.getConfiguration(0)?.let { c -> (0 until c.interfaceCount).map { c.getInterface(it) } }
            ?: (0 until device.interfaceCount).map { device.getInterface(it) }

    private fun probe(device: UsbDevice): ChipResult {
        val all = interfacesOf(device)
        val dfu = all.any { it.interfaceClass == UnknownProbe.CLASS_DFU }
        // only HID interfaces are ever claimed, one entry per interface (the alternate setting 0)
        val hidInterfaces = all.filter { it.interfaceClass == UsbConstants.USB_CLASS_HID && it.alternateSetting == 0 }.distinctBy { it.id }
        if (dfu || hidInterfaces.isEmpty()) return ChipResult.Done(UnknownProbe.Outcome(emptyList(), null, null))
        val connection = manager.openDevice(device)
        if (connection == null) { log("openDevice failed"); return ChipResult.Failed }
        val claimed = ArrayList<UsbInterface>()
        try {
            val hids = ArrayList<UnknownProbe.Hid>()
            for (h in hidInterfaces) {
                // usbfs refuses an interface-recipient request while the kernel's HID driver owns the interface (as HidTransport does)
                if (!connection.claimInterface(h, true)) { log("claim of HID interface ${h.id} failed"); continue }
                claimed += h
                log("claimed HID interface ${h.id}")
                val length = descriptorLength(connection.rawDescriptors, h)
                if (length == null) { log("HID interface ${h.id}: no usable descriptor length"); continue }
                val d = ByteArray(length)
                val n = connection.controlTransfer(0x81, 0x06, 0x2200, h.id, d, length, CONTROL_TIMEOUT_MS)
                log("HID interface ${h.id}: report descriptor $n of $length bytes")
                if (n == length) hids += UnknownProbe.Hid(h.id, d)
            }
            if (hids.isEmpty()) return ChipResult.Failed
            val plan = UnknownProbe.plan(device.vendorId, hids, dfu)
            log("${hids.size} descriptor(s), " + (plan?.let { "row ${it.family.label}, interface ${it.interfaceId}" } ?: "no row: no frame is sent"))
            val rx = plan?.let { p -> claimed.firstOrNull { it.id == p.interfaceId }?.let { exchange(connection, it, p) } }
            return ChipResult.Done(UnknownProbe.Outcome(hids, plan, rx))
        } finally {
            claimed.forEach { runCatching { connection.releaseInterface(it) }; log("released HID interface ${it.id}") }
            connection.close()
            log("connection closed")
        }
    }

    /** The one frame of [plan], at most [UnknownProbe.MAX_ATTEMPTS] times; the reply, or null for no answer (silence and errors are results). */
    private fun exchange(connection: UsbDeviceConnection, intf: UsbInterface, plan: UnknownProbe.Plan): ByteArray? {
        val eps = (0 until intf.endpointCount).map { intf.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_INT }
        val epIn = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
        val epOut = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.maxPacketSize >= plan.wire.size }
        val buffer = ByteArray(maxOf(plan.inputRawBytes, epIn?.maxPacketSize ?: 0))
        repeat(UnknownProbe.MAX_ATTEMPTS) { attempt ->
            // the allow-list once more, on the very bytes that leave: the row's frame and nothing else
            UnknownProbe.validate(plan.row, plan.wire)
            log("${plan.family.label} TX " + UsbLog.hex(plan.wire) + " (attempt ${attempt + 1} of ${UnknownProbe.MAX_ATTEMPTS}" + if (plan.row.controlPipe) ", control pipe)" else if (epOut != null) ", interrupt OUT 0x%02x)".format(epOut.address) else ", SET_REPORT)")
            val deadline = SystemClock.elapsedRealtime() + UnknownProbe.REPLY_TIMEOUT_MS
            if (plan.row.controlPipe) {
                // gen 1: SET_REPORT(Output), then GET_REPORT(Input) on the control pipe; no interrupt endpoint is used
                val sent = connection.controlTransfer(0x21, 0x09, (OUTPUT shl 8) or plan.row.reportId, intf.id, plan.wire, plan.wire.size, CONTROL_TIMEOUT_MS)
                log("SET_REPORT sent $sent of ${plan.wire.size} bytes")
                if (sent == plan.wire.size) {
                    var wait = GEN1_FIRST_WAIT_MS
                    while (true) {
                        Thread.sleep(wait)
                        val raw = ByteArray(plan.inputRawBytes)
                        val n = connection.controlTransfer(0xA1, 0x01, (INPUT shl 8) or plan.row.reportId, intf.id, raw, raw.size, UnknownProbe.REPLY_TIMEOUT_MS)
                        if (n == raw.size && plan.isReply(raw)) return raw.also { log("RX " + UsbLog.hex(it)) }
                        if (SystemClock.elapsedRealtime() >= deadline) break
                        wait = 5
                    }
                }
            } else if (epIn != null) {
                drain(connection, epIn, buffer)
                val sent = if (epOut != null) connection.bulkTransfer(epOut, plan.wire, plan.wire.size, CONTROL_TIMEOUT_MS)
                    else connection.controlTransfer(0x21, 0x09, (OUTPUT shl 8) or plan.row.reportId, intf.id, plan.wire, plan.wire.size, CONTROL_TIMEOUT_MS)
                log("sent $sent of ${plan.wire.size} bytes")
                if (sent == plan.wire.size) {
                    while (true) {
                        val left = deadline - SystemClock.elapsedRealtime()
                        if (left <= 0) break
                        val n = connection.bulkTransfer(epIn, buffer, buffer.size, left.toInt())
                        if (n <= 0) break
                        val raw = buffer.copyOf(n)
                        if (plan.isReply(raw)) return raw.also { log("RX " + UsbLog.hex(it)) }
                        log("input report that is not the reply, ignored: " + UsbLog.hex(raw))
                    }
                }
            }
        }
        log("no answer (timeout)")
        return null
    }

    /** Drops input that queued up before the request (volume-key reports). */
    private fun drain(connection: UsbDeviceConnection, epIn: UsbEndpoint, buffer: ByteArray) {
        var dropped = 0
        while (dropped < 16 && connection.bulkTransfer(epIn, buffer, buffer.size, 5) > 0) dropped++
    }

    /** The length of the report descriptor the first configuration declares for [intf] (HID descriptor 0x21, class descriptor type 0x22), or null. */
    private fun descriptorLength(raw: ByteArray, intf: UsbInterface): Int? {
        var i = 0; var matching = false; var configs = 0
        val lengths = ArrayList<Int>()
        while (i + 2 <= raw.size) {
            val n = raw[i].toInt() and 255
            if (n < 2 || i + n > raw.size) return null
            val type = raw[i + 1].toInt() and 255
            if (type == 2 && ++configs > 1) break
            when (type) {
                4 -> { if (n < 9) return null; matching = (raw[i + 2].toInt() and 255) == intf.id && (raw[i + 3].toInt() and 255) == intf.alternateSetting }
                0x21 -> if (matching) {
                    if (n < 6) return null
                    val count = raw[i + 5].toInt() and 255
                    if (6 + count * 3 > n) return null
                    repeat(count) { k ->
                        val o = i + 6 + k * 3
                        if (raw[o].toInt() and 255 == 0x22) lengths += (raw[o + 1].toInt() and 255) or ((raw[o + 2].toInt() and 255) shl 8)
                    }
                }
            }
            i += n
        }
        return lengths.singleOrNull()?.takeIf { it in 1..1024 }
    }

    private companion object {
        const val ACTION_PERMISSION = "io.github.chronosauros.contour.USB_CHIP_CHECK_PERMISSION"
        const val CONTROL_TIMEOUT_MS = 1000
        const val GEN1_FIRST_WAIT_MS = 20L
        /** How long CHECK waits for a DAC session of the app to let go of the HID lock. */
        const val HID_LOCK_WAIT_MS = 10_000L
        const val INPUT = 1
        const val OUTPUT = 2
    }
}
