package io.github.chronosauros.contour.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.native.FiioBluetooth
import io.github.chronosauros.contour.usb.DacHandle
import io.github.chronosauros.contour.usb.UsbLog
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The SnowSky RETRO NANO as a DAC Contour controls over Bluetooth (GAIA over RFCOMM, [io.github.chronosauros.contour.core.native.FiioGaiaSession]): finding it, the permission, and the one control channel.
 *
 * Offered only when [DeviceTarget.bluetooth] is set (the tester switch of :core, [io.github.chronosauros.contour.core.native.RetroNanoBluetooth]), the phone has API 31+ and the installed package
 * REQUESTS BLUETOOTH_CONNECT (the main manifest since 1.9.9, before that only the Beta and review manifests): a build without the permission never touches a Bluetooth API. Found WITHOUT the permission: an audio output of type
 * A2DP whose product name is the record's `bluetooth.name` ([outputPresent], also watched by an [AudioDeviceCallback]). The permission is needed only to open the channel ([connect]).
 *
 * The channel is open only around an operation (owner, 11.12.2026: "Tak, na krótko"): every operation opens it if it is closed ([ensureConnected]) and asks for the close when it ends ([releaseSoon]);
 * the close comes [IDLE_CLOSE_MS] after the last operation, so the connect read and the slot scan, or a send and its read-back, share one channel. Going to the background closes it at once. Why
 * short: the RETRO NANO refuses control (every later channel ends 16 ms after it opens, from Contour and FiiO Control alike) once the phone's Bluetooth goes off while a GAIA channel is open, until the
 * unit is switched off (run 2026-12-11-snowsky-retro-nano-bt-snoop); a closed channel there was safe. [onPresence] is told (main thread) when the unit's A2DP output appears or disappears; [onLost]
 * when an open channel fails or ends.
 *
 * States of a connection: ABSENT (no A2DP output, or Bluetooth not offered: the controller says NO DAC) -> PRESENT (output there, permission missing: TAP TO CONNECT; or `down` after a failure: TAP TO CONNECT)
 * -> READY (output there, permission granted: CONNECTED; the channel is opened by the next operation, [ensureConnected]) -> OPEN (socket up while operations run, and [IDLE_CLOSE_MS] after the last)
 * -> back to READY when it is closed, to PRESENT-down on an IOException, and to ABSENT when the output goes. A channel the unit ended before its first byte ([BtGaiaPort.endedBeforeReply]) is PRESENT-
 * [refused]: TAP TO CONNECT with the line that says to switch the unit off for a minute; opening the app does not try again, a tap does, and the output going away (the unit switched off) clears it.
 */
class BtDac(private val context: Context, private val scope: CoroutineScope, private val onPresence: () -> Unit, private val onLost: () -> Unit) {
    private val record: FiioBluetooth? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) DeviceTarget.RETRO_NANO.bluetooth else null
    private val audio = context.getSystemService(AudioManager::class.java)

    /** Bluetooth control is offered by this build on this phone: the switch is on and the installed package requests BLUETOOTH_CONNECT. */
    val offered: Boolean = record != null && requestsConnectPermission()

    /** Contour is on screen (ON_START to ON_STOP): the control channel may be held. */
    @Volatile var foreground = false
        private set

    /** One operation on the channel at a time ([BtClient]); locked also means an operation is still running. */
    val lock = Mutex()

    @Volatile private var port: BtGaiaPort? = null
    private var portKey: String? = null
    private var connecting: BluetoothSocket? = null
    @Volatile private var stopped = false
    /** A failed channel: TAP TO CONNECT until a tap, the unit appearing again or the next ON_START (not while [refused]). */
    @Volatile private var down = false
    /** The unit ended the last channel before any reply ([BtGaiaPort.endedBeforeReply]): it refuses control until it is switched off. Cleared by a tap ([retry]) or the output going away. */
    @Volatile var refused = false
        private set
    /** The close [releaseSoon] asked for, cancelled by the next operation ([ensureConnected]). */
    @Volatile private var idleClose: Job? = null
    private var present: String? = null

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = check()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = check()
        private fun check() {
            val now = outputKey()
            if (stopped || now == present) return
            if (present != null) {
                closeNow("output gone")
                refused = false
                // A direct A -> B change must also clear the controller's snapshot of A.
                if (now != null && !present.orEmpty().startsWith(PENDING)) {
                    down = true
                    onPresence()
                }
            }
            present = now
            UsbLog.line("bt: ${record?.name} A2DP output ${if (now != null) "appeared" else "gone"}")
            if (now != null) down = false
            onPresence()
        }
    }

    private fun requestsConnectPermission(): Boolean = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
            else @Suppress("DEPRECATION") pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.contains(Manifest.permission.BLUETOOTH_CONNECT) == true
    }.getOrDefault(false)

    fun start() {
        if (!offered) return
        present = outputKey()
        audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun stop() {
        synchronized(this) {
            if (!offered || stopped) return
            stopped = true
            foreground = false
            idleClose?.cancel()
            closeNow("stopped")
        }
        runCatching { audio.unregisterAudioDeviceCallback(callback) }
    }

    /** The unit is an A2DP output right now (no permission needed). */
    fun outputPresent(): Boolean = outputKey() != null

    /** Prefer the A2DP address. If Android hides it or no bond matches it, the name must identify a single bond. */
    @SuppressLint("MissingPermission") // checked first: hasPermission()
    private fun outputKey(): String? {
        val name = record?.name ?: return null
        val out = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).singleOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it.productName?.toString() == name
        } ?: return null
        if (!hasPermission()) return "$PENDING${out.id}"
        val address = out.address.orEmpty().uppercase().takeIf {
            BluetoothAdapter.checkBluetoothAddress(it) && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00"
        }
        return runCatching {
            val bonded = context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices ?: return null
            val device = bonded.singleOrNull { it.address.equals(address, ignoreCase = true) && it.name == name }
                ?: bonded.singleOrNull { it.name == name } ?: return null
            "bt:${device.address.uppercase()}"
        }.getOrNull()
    }

    internal fun current(key: String) = !stopped && !key.startsWith(PENDING) && outputKey() == key

    /** The handle the controller works on while the unit is there and Contour wants it (on screen, or an operation still running), else null. */
    fun handle(): DacHandle? {
        val r = record ?: return null
        if (!offered || stopped || !(foreground || lock.isLocked)) return null
        val key = outputKey() ?: return null
        if (present.orEmpty().startsWith(PENDING)) present = key // permission granted
        if (present != key) return null
        return DacHandle(null, DeviceTarget.RETRO_NANO_BT, key, bluetooth = r)
    }

    /** BLUETOOTH_CONNECT is granted and the last channel did not fail: the pill says CONNECTED instead of TAP TO CONNECT. */
    fun permitted(): Boolean = hasPermission() && !down

    fun hasPermission(): Boolean = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** ON_START / ON_STOP. Going to the background releases the channel once the operation in progress (a send) is done. */
    fun setForeground(on: Boolean) {
        if (!offered || foreground == on) return
        foreground = on
        UsbLog.line("bt: ${if (on) "foreground" else "background, releasing the control channel"}")
        // a unit that refused control is not knocked on by every return to the app (whether tries prolong it is not known): a tap tries again
        if (on) { if (!refused) down = false } else scope.launch { lock.withLock { closeNow("background") }; onPresence() }
    }

    /** A tap on TAP TO CONNECT: try again, also after a refusal. */
    fun retry() { down = false; refused = false }

    /** The channel failed ([why]): closed, and the pill goes back to TAP TO CONNECT; [byUnit] = the unit ended it before any reply ([refused]). */
    fun lost(why: String, byUnit: Boolean = false) {
        closeNow(why)
        down = true
        if (byUnit) refused = true
        UsbLog.line("bt: connection lost: $why${if (byUnit) " (the unit ended the channel before any reply: refused)" else ""}")
        onLost()
    }

    /** An operation ended (the caller holds [lock]): the channel is closed [IDLE_CLOSE_MS] later unless another operation starts first. */
    fun releaseSoon() {
        idleClose?.cancel()
        if (port == null) return
        idleClose = scope.launch {
            delay(IDLE_CLOSE_MS)
            lock.withLock { closeNow("idle") }
        }
    }

    @Synchronized
    fun closeNow(why: String) {
        connecting?.let { runCatching { it.close() } }
        connecting = null
        val p = port ?: return
        port = null
        portKey = null
        UsbLog.line("bt: close ($why), held ${SystemClock.elapsedRealtime() - p.openedAt} ms")
        p.close()
    }

    /**
     * The open channel, or a new one: the bonded device identified by [key], an RFCOMM socket by the record's service UUID, `connect()` (blocking: the caller is the Bluetooth thread). The unit moves its
     * control channel between RFCOMM 1 and 2 after every close while its cached SDP record still says 1, so a failed connect is tried again twice, 3 s apart. [guard] is the session guard of the operation.
     */
    @SuppressLint("MissingPermission") // checked first: hasPermission()
    fun ensureConnected(key: String, guard: () -> Unit): BtGaiaPort {
        idleClose?.cancel()
        fun checkOutput() {
            if (!current(key)) throw IOException("DAC SESSION CHANGED; reconnect and retry")
        }
        checkOutput()
        synchronized(this) {
            port?.takeIf { it.isOpen && portKey == key }?.let { return it }
            closeNow("stale")
        }
        val r = requireNotNull(record)
        if (!hasPermission()) throw IOException("Bluetooth permission not granted")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw IOException("No Bluetooth adapter")
        val device = adapter.bondedDevices.singleOrNull { "bt:${it.address}".equals(key, ignoreCase = true) && it.name == r.name }
            ?: throw IOException("${r.name} is not paired")
        var last: IOException? = null
        for (attempt in 1..CONNECT_ATTEMPTS) {
            guard()
            if (attempt > 1) checkOutput()
            val socket = device.createRfcommSocketToServiceRecord(UUID.fromString(r.sdpUuid))
            try {
                synchronized(this) {
                    if (stopped) throw IOException("Bluetooth stopped")
                    connecting = socket
                }
                UsbLog.line("bt: connect ${r.name} (attempt $attempt of $CONNECT_ATTEMPTS)")
                socket.connect()
                guard()
                checkOutput()
                synchronized(this) {
                    if (stopped || connecting !== socket) throw IOException("Bluetooth channel closed")
                    UsbLog.line("bt: connected ${r.name}")
                    val opened = BtGaiaPort(socket)
                    connecting = null
                    portKey = key
                    port = opened
                    return opened
                }
            } catch (e: Exception) {
                val cancelled = synchronized(this) {
                    if (connecting !== socket) true else { connecting = null; false }
                }
                runCatching { socket.close() }
                if (e !is IOException || cancelled || !current(key)) throw e
                last = e
                UsbLog.line("bt: connect failed: ${e.message}")
                if (attempt < CONNECT_ATTEMPTS) { Thread.sleep(RETRY_GAP_MS); guard() }
            }
        }
        throw IOException("Bluetooth connect failed: ${last?.message}")
    }

    private companion object {
        const val PENDING = "bt:output:"
        const val CONNECT_ATTEMPTS = 3
        const val RETRY_GAP_MS = 3000L
        /** How long the channel stays open after the last operation: long enough for the next step of the same action (the scan after the connect read: about 1 ms), short of the 1-2 s the owner allowed. */
        const val IDLE_CLOSE_MS = 1000L
    }
}
