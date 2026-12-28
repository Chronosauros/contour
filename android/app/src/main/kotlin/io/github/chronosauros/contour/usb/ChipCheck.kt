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
import io.github.chronosauros.contour.core.native.FiioUserSlots
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume

/** What the CHECK of the ADD sheet found. */
sealed interface ChipResult {
    /** The person refused the USB permission: nothing was read. */
    data object Refused : ChipResult
    /** Nothing could be read at all (the device is gone, it could not be opened). */
    data object Failed : ChipResult
    data object CheckMicAccess : ChipResult
    /** [restoreOwed]: an earlier test left a backup that could not be put back now; nothing else is done to the DAC until it is. */
    data class Done(val outcome: UnknownProbe.Outcome, val restoreOwed: Boolean = false) : ChipResult {
        internal var readPath: String? = null
    }
}

/** What the write test of the ADD sheet ended in. */
sealed interface TestRun {
    data object Refused : TestRun
    data object Failed : TestRun
    data class Done(val outcome: UnknownTest.Outcome, val fresh: UnknownProbe.Outcome) : TestRun
}

/**
 * The ADD sheet asks for the USB permission of that device, reads the HID report descriptor of each of its HID interfaces (standard GET_DESCRIPTOR)
 * and, only when the descriptor and the VID match a row of [UnknownProbe.TABLE], reads the whole EQ of the device ([UnknownRead]: firmware, active slot, preamp and every band, with the read frames of that
 * family only, each at most [UnknownProbe.MAX_ATTEMPTS] attempts of [UnknownProbe.REPLY_TIMEOUT_MS]) - [run] - or runs the write test of [UnknownTest] on it ([test], only on the tap of the sheet, one band, RAM only).
 * It claims only HID interfaces (never an audio interface) and releases them afterwards. It shares nothing with the hub: its own permission action, its own connection. Every frame it sends comes
 * from a [UnknownProbe.Plan] (the read allow-list, or the write table while the test runs) and passes [UnknownProbe.Plan.gate] once more just before it goes out.
 * Re-resolve the exact enumeration after permission and serialize with any explicit hub probe.
 * A supported or ambiguous identity cannot enter this path, even from a review sheet.
 */
class ChipCheck(private val context: Context) {
    private val manager = context.getSystemService(UsbManager::class.java)

    /** A device opened and its HID interfaces claimed: [plan] null = no row matched (no vendor frame is sent), [claimed] the interfaces the check holds. */
    private class Opened(val device: UsbDevice, val connection: UsbDeviceConnection, val hids: List<UnknownProbe.Hid>, val plan: UnknownProbe.Plan?, val claimed: List<UsbInterface>)

    private sealed interface Access<out T> {
        data object Refused : Access<Nothing>
        data object Failed : Access<Nothing>
        data object CheckMicAccess : Access<Nothing>
        data class Ok<T>(val value: T) : Access<T>
    }

    /** The permission, the HID lock, the connection and the claim; [work] runs on the IO dispatcher with them (null = the device has no HID interface to use, or a DFU one). */
    private suspend fun <T> access(dac: UnknownDac, exact: Boolean = false, work: (Opened?) -> T): Access<T> {
        if (dac.passiveOnly) return Access.Failed
        val device = runCatching { findDevice(dac, exact) }.getOrNull()
        if (device == null || !DeviceIdentity.unknown(context, device)) { log("device ${dac.key} is not on the bus"); return Access.Failed }
        log("start %04X:%04X".format(device.vendorId, device.productId))
        if (manager.hasPermission(device)) log("permission: already granted")
        else {
            val granted = askPermission(device)
            log("permission: " + if (granted) "granted" else "refused")
            if (!granted) return Access.Refused
        }
        val lock = DeviceIdentity.probeLock
        val owner = Any()
        try {
            if (withTimeoutOrNull(HID_LOCK_WAIT_MS) { lock.lock(owner); true } != true) return Access.Failed
            return withContext(Dispatchers.IO) {
                log("hid lock taken")
                runCatching {
                    val live = findDevice(dac, true)
                    when {
                        live == null || live.deviceId != device.deviceId || !DeviceIdentity.unknown(context, live) -> Access.Failed
                        manager.hasPermission(live) -> open(live, work)
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasAudioInput(live) -> Access.CheckMicAccess
                        else -> Access.Failed
                    }
                }.getOrElse { log("failed: ${it.message}"); Access.Failed }
            }
        } finally { if (lock.holdsLock(owner)) lock.unlock(owner) }
    }

    /**
     * The read. [store]: when an earlier test left a backup of this DAC (VID, PID, USB name), it is put back FIRST, before anything else ([UnknownTest.restorePending]); when that cannot be confirmed
     * the result says [ChipResult.Done.restoreOwed].
     */
    suspend fun run(dac: UnknownDac, store: UnknownTest.BackupStore? = null): ChipResult {
        // Only a backup from a previous test can reopen a rejected identity, and only for the restore.
        if (dac.rejection(context) != null && (store == null || !hasBackup(dac, store))) return ChipResult.Refused
        // review builds: a simulated device answers the way the table says, with no USB involved
        if (dac.key.startsWith("simulated:")) return UnknownDacSimulation.probe(dac)?.let { ChipResult.Done(it, restoreOwed = dac.key.endsWith("-owed")) } ?: ChipResult.Failed
        return when (val a = access(dac) { o -> readOn(o, dac, store) }) {
            Access.Refused -> ChipResult.Refused
            Access.Failed, Access.CheckMicAccess -> when {
                store != null && hasBackup(dac, store) -> ChipResult.Done(UnknownProbe.Outcome(emptyList(), null, null), restoreOwed = true)
                a == Access.CheckMicAccess -> ChipResult.CheckMicAccess
                else -> ChipResult.Failed
            }
            is Access.Ok -> a.value
        }
    }

    private fun hasBackup(dac: UnknownDac, store: UnknownTest.BackupStore): Boolean =
        if (dac.key.startsWith("simulated:")) dac.key.endsWith("-owed")
        else UnknownTest.backupState(store, UnknownTest.keyOf(dac.vid, dac.pid, dac.name)) != UnknownTest.BackupState.Missing

    private fun readOn(o: Opened?, dac: UnknownDac, store: UnknownTest.BackupStore?): ChipResult {
        var owed = store != null && hasBackup(dac, store)
        if (o == null) return ChipResult.Done(UnknownProbe.Outcome(emptyList(), null, null), owed)
        val plan = o.plan ?: return ChipResult.Done(UnknownProbe.Outcome(o.hids, null, null), owed)
        val intf = o.claimed.firstOrNull { it.id == plan.interfaceId } ?: return ChipResult.Done(UnknownProbe.Outcome(o.hids, plan, null), owed)
        return withStream(plan, o.device) {
            if (store != null && owed) {
                val ok = UnknownTest.restorePending(plan, HidProbePort(o.connection, intf, plan), store, dac.name, o.device.productId)
                log("pending restore: " + if (ok) "done" else "NOT confirmed")
                owed = !ok
            }
            // a SnowSky row (Tiny B): the slot query is stale on a USER slot, so the read leaves the slot out and says so; the test finds it. Input an earlier session left is dropped first (FiioMelodyExchange).
            val snowsky = plan.family == UnknownProbe.Family.FIIO && FiioUserSlots.find(dac.name)?.snowsky == true
            val read = if (owed || dac.rejection(context) != null) null else HidProbePort(o.connection, intf, plan).let { port -> if (snowsky) port.settle(400L); UnknownRead.read(plan, port, snowsky) }.also { r ->
                log("read: ${plan.family.label}, answered=${r.answered}, ${r.bands.size} bands, complete=${r.complete}, ${r.frames.size} frames" + r.notes.joinToString("") { "; $it" })
            }
            ChipResult.Done(UnknownProbe.Outcome(o.hids, plan, read), owed).also { it.readPath = o.device.deviceName }
        }
    }

    /**
     * The write test of [UnknownTest] on [dac]: only the tap of the ADD sheet calls this (it makes the [UnknownTest.Consent]). [store] keeps the backup between the first write and the confirmed restore;
     * [onStep] reports the steps as they happen. Runs to its end (restore included) whatever the sheet does meanwhile: the caller keeps it off the composition.
     */
    suspend fun test(consent: UnknownTest.Consent, dac: UnknownDac, store: UnknownTest.BackupStore, onStep: (UnknownTest.Step) -> Unit): TestRun {
        if (dac.rejection(context) != null) return TestRun.Refused
        return when (val a = access(dac, exact = true) { o ->
            val plan = o?.plan
            val intf = plan?.let { p -> o.claimed.firstOrNull { it.id == p.interfaceId } }
            if (o == null || plan == null || intf == null || !DacChecks.stillRead(dac)) null
            else {
                val port = TestPort(HidProbePort(o.connection, intf, plan))
                val result = withStream(plan, o.device) { UnknownTest.run(consent, plan, port, store, dac.name, o.device.productId, onStep) }
                if (result.comparison.isNotEmpty()) {
                    val nonce = java.util.UUID.randomUUID().toString().replace("-", "")
                    val host = (context.applicationContext as? io.github.chronosauros.contour.ContourApplication)?.container?.usb
                    result.attempt = nonce
                    val key = host?.unitKey(o.device)
                    result.unitTag = DeviceReport.tag(nonce, key)
                    result.noSerial = key == ""
                }
                val snow = plan.family == UnknownProbe.Family.FIIO && FiioUserSlots.find(dac.name)?.snowsky == true
                val read = runCatching { port.initialRead(plan, snow) }.getOrNull()?.takeIf { !result.passed || it.complete }
                TestRun.Done(result, UnknownProbe.Outcome(o.hids, plan, read))
            }
        }) {
            Access.Refused -> TestRun.Refused
            Access.Failed, Access.CheckMicAccess -> TestRun.Failed
            is Access.Ok -> a.value ?: TestRun.Failed
        }
    }

    /** UnknownTest keeps the pre-test read local. Decode its first exchanges with the same reader, entirely in memory. */
    private class TestPort(private val port: ProbePort) : ProbePort by port {
        private val exchanges = ArrayDeque<Pair<ByteArray, ByteArray?>>()

        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? =
            port.exchange(wire, timeoutMs, match).also { exchanges.addLast(wire to it) }

        fun initialRead(plan: UnknownProbe.Plan, snow: Boolean): UnknownRead.Result? {
            if (exchanges.isEmpty()) return null
            return UnknownRead.read(plan, object : ProbePort {
                override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                    val (sent, reply) = exchanges.removeFirst()
                    check(wire.contentEquals(sent))
                    return reply?.also { check(match(it)) }
                }
                override fun pause(ms: Long) {}
            }, snow)
        }
    }

    /** A fresh READ can follow a replug. TEST EQ must use the exact attachment that READ found. */
    private fun findDevice(dac: UnknownDac, exact: Boolean): UsbDevice? {
        val all = manager.deviceList.values
        val same = all.filter { it.vendorId == dac.vid && it.productId == dac.pid && it.productName == dac.name }
        val device = same.firstOrNull { it.deviceName == dac.key } ?: if (exact) null else same.singleOrNull()
        // Both resolutions, before permission and again under the HID lock, must exclude every FE interface.
        return device?.takeUnless { it.dfuInterfaces().any() }
    }

    /** The review build logs every step under ContourUsb; a release logs nothing of the check but what [UsbLog] always keeps. */
    private fun log(text: String) { if (Proven.channel == BuildChannel.PERF) UsbLog.line("chip check: $text") }

    // Android can deny access even after Allow. Exclude playback interfaces with an IN feedback endpoint.
    private fun hasAudioInput(device: UsbDevice): Boolean = DeviceIdentity.interfacesOf(device).any { intf ->
        intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO && intf.interfaceSubclass == AUDIO_STREAMING &&
            intf.endpointCount > 0 && (0 until intf.endpointCount).all { i ->
                val ep = intf.getEndpoint(i)
                ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC && ep.direction == UsbConstants.USB_DIR_IN
            }
    }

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

    private fun <T> open(device: UsbDevice, work: (Opened?) -> T): Access<T> {
        val all = DeviceIdentity.interfacesOf(device)
        val dfu = all.any { it.interfaceClass == UnknownProbe.CLASS_DFU }
        // only HID interfaces are ever claimed, one entry per interface (the alternate setting 0)
        val hidInterfaces = all.filter { it.interfaceClass == UsbConstants.USB_CLASS_HID && it.alternateSetting == 0 }.distinctBy { it.id }
        if (dfu || hidInterfaces.isEmpty()) return Access.Ok(work(null))
        val connection = manager.openDevice(device)
        if (connection == null) { log("openDevice failed"); return Access.Failed }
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
            if (hids.isEmpty()) return Access.Failed
            val plan = UnknownProbe.plan(device.vendorId, hids, dfu, device.productId,
                productName = device.productName, audioProtocols = DeviceIdentity.audioProtocols(all))
            log("${hids.size} descriptor(s), " + (plan?.let { "row ${it.family.label}, interface ${it.interfaceId}" } ?: "no row: no frame is sent"))
            return Access.Ok(work(Opened(device, connection, hids, plan, claimed)))
        } finally {
            claimed.forEach { runCatching { connection.releaseInterface(it) }; log("released HID interface ${it.id}") }
            connection.close()
            log("connection closed")
        }
    }

    /**
     * Runs [block] with the FiiO audio keep-alive where the family needs it: the KA15 answers HID only while a USB audio stream runs, which is why the USB host keeps a silent track on it for a HID session
     * ([UsbAudioKeepAlive]); the gate of the FiiO family cannot tell that unit from another, so the same silent track runs here, for the read or the test only. No audio interface is claimed over HID.
     */
    private fun <R> withStream(plan: UnknownProbe.Plan, device: UsbDevice, block: () -> R): R {
        val stream = if (plan.family == UnknownProbe.Family.FIIO) UsbAudioKeepAlive.start(context, device) else null
        try { return block() } finally { stream?.close() }
    }

    /**
     * One report out and one in on the claimed HID interface: the transport of [UnknownRead] (which does the attempts). The bytes are validated against the allow-list once more just before they leave;
     * a reply is an input report of the row's report ID that [match] accepts, anything else that arrives meanwhile is dropped.
     */
    private inner class HidProbePort(private val connection: UsbDeviceConnection, private val intf: UsbInterface, private val plan: UnknownProbe.Plan) : ProbePort {
        private val eps = (0 until intf.endpointCount).map { intf.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_INT }
        private val epIn = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
        private val epOut = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.maxPacketSize >= plan.outputRawBytes }
        private val buffer = ByteArray(maxOf(plan.inputRawBytes, epIn?.maxPacketSize ?: 0))

        /** The bytes after the report ID of an input report [raw] when it is of the row's report and [match] takes them. */
        private fun reply(raw: ByteArray, match: (ByteArray) -> Boolean): ByteArray? =
            if (raw.size >= 2 && (raw[0].toInt() and 255) == plan.row.reportId) raw.copyOfRange(1, raw.size).takeIf(match) else null

        /** Drops what arrives until the input has been quiet for [quietMs] (at most one second): the SnowSky exchange rules' recovery of a new connection. */
        override fun settle(quietMs: Long) {
            val ep = epIn ?: return
            val deadline = SystemClock.elapsedRealtime() + 1000L
            var quietSince = SystemClock.elapsedRealtime()
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (now - quietSince >= quietMs || now >= deadline) return
                val n = connection.bulkTransfer(ep, buffer, buffer.size, minOf(50L, quietMs - (now - quietSince)).toInt().coerceAtLeast(1))
                if (n > 0) { log("input dropped while settling"); quietSince = SystemClock.elapsedRealtime() }
            }
        }

        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            // the allow-list once more, on the very bytes that leave: a read frame of the row, or - only while the write test runs - a frame of the write table
            plan.gate(wire)
            log("${plan.family.label} TX " + UsbLog.hex(wire) + if (plan.row.controlPipe) " (control pipe)" else if (epOut != null) " (interrupt OUT 0x%02x)".format(epOut.address) else " (SET_REPORT)")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            if (plan.row.controlPipe) {
                // gen 1 and CAPE: SET_REPORT(Output), then GET_REPORT(Input) on the control pipe; no interrupt endpoint is used
                val sent = connection.controlTransfer(0x21, 0x09, (OUTPUT shl 8) or plan.row.reportId, intf.id, wire, wire.size, CONTROL_TIMEOUT_MS)
                log("SET_REPORT sent $sent of ${wire.size} bytes")
                if (sent == wire.size) {
                    var wait = GEN1_FIRST_WAIT_MS
                    while (true) {
                        Thread.sleep(wait)
                        val raw = ByteArray(plan.inputRawBytes)
                        val n = connection.controlTransfer(0xA1, 0x01, (INPUT shl 8) or plan.row.reportId, intf.id, raw, raw.size, timeoutMs)
                        if (n == raw.size) reply(raw, match)?.let { log("RX " + UsbLog.hex(raw)); return it }
                        if (SystemClock.elapsedRealtime() >= deadline) break
                        wait = 5
                    }
                } else throw IOException("SET_REPORT sent $sent of ${wire.size} bytes")
            } else if (epIn != null) {
                drain(connection, epIn, buffer)
                val sent = if (epOut != null) connection.bulkTransfer(epOut, wire, wire.size, CONTROL_TIMEOUT_MS)
                    else connection.controlTransfer(0x21, 0x09, (OUTPUT shl 8) or plan.row.reportId, intf.id, wire, wire.size, CONTROL_TIMEOUT_MS)
                log("sent $sent of ${wire.size} bytes")
                if (sent == wire.size) {
                    while (true) {
                        val left = deadline - SystemClock.elapsedRealtime()
                        if (left <= 0) break
                        val n = connection.bulkTransfer(epIn, buffer, buffer.size, left.toInt())
                        if (n <= 0) break
                        val raw = buffer.copyOf(n)
                        reply(raw, match)?.let { log("RX " + UsbLog.hex(raw)); return it }
                        log("input report that is not the reply, ignored: " + UsbLog.hex(raw))
                    }
                } else throw IOException("HID output sent $sent of ${wire.size} bytes")
            }
            log("no answer (timeout)")
            return null
        }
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
        const val AUDIO_STREAMING = 2
        const val CONTROL_TIMEOUT_MS = 1000
        const val GEN1_FIRST_WAIT_MS = 20L
        /** Maximum wait for a competing probe. */
        const val HID_LOCK_WAIT_MS = 10_000L
        const val INPUT = 1
        const val OUTPUT = 2
    }
}
