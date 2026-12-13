package io.github.chronosauros.contour.bt

import android.os.SystemClock
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.native.FiioGaiaSession
import io.github.chronosauros.contour.core.native.NativeState
import io.github.chronosauros.contour.usb.DacHandle
import io.github.chronosauros.contour.usb.DacSnapshot
import io.github.chronosauros.contour.usb.UsbLog
import io.github.chronosauros.contour.usb.WriteResult
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What [io.github.chronosauros.contour.usb.DacClient] does for a Bluetooth unit ([DacHandle.bluetooth]): the same results (a [DacSnapshot], a [WriteResult]) the USB path gives, from a
 * [FiioGaiaSession] on the control channel [BtDac] opens for it. One operation at a time ([BtDac.lock]), on a thread of its own (a connect and a reply wait block it); the channel is closed shortly after
 * the operation ([BtDac.releaseSoon]). An IOException ends the connection ([BtDac.lost]): the pill goes back to TAP TO CONNECT and the next tap opens a new channel; a refusal (IllegalArgumentException)
 * does not.
 * [guardFor] is the controller's session guard: it throws once the connection the operation started on has ended.
 */
class BtClient(private val dac: BtDac, private val guardFor: (DacHandle) -> (() -> Unit)) {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "contour-bt") }
    private val bt = executor.asCoroutineDispatcher()

    fun shutdown() {
        dac.stop()
        executor.shutdown()
    }

    private suspend fun <T> session(device: DacHandle, block: (FiioGaiaSession) -> T): T = dac.lock.withLock {
        withContext(bt) {
            val guard = guardFor(device)
            if (!dac.foreground) throw IOException("DAC SESSION CHANGED; reconnect and retry") // went to the background while this waited
            guard()
            var port: BtGaiaPort? = null
            try {
                port = dac.ensureConnected(device.key, guard)
                port.guardFn = guard
                block(FiioGaiaSession(device.target, port)).also { dac.releaseSoon() }
            } catch (e: IOException) {
                // read before lost() closes the port: a channel the unit ended before its first byte is the refusal, not a plain failure
                if (dac.current(device.key)) dac.lost(e.message ?: e.javaClass.simpleName, byUnit = port?.endedBeforeReply == true)
                throw e
            } catch (e: Exception) {
                dac.releaseSoon() // a refusal of the session (IllegalArgumentException) or a cancel: the channel is fine, closed as after any operation
                throw e
            }
        }
    }

    private fun snapshot(device: DacHandle, state: NativeState, ms: Long) =
        DacSnapshot("native", state.slot, emptyList(), null, ms, protocol = null, nativeState = state, target = device.target)

    /** The connect read: EQ switch, preset, and the bands and preamp of the USER slot that plays ([FiioGaiaSession.read]). */
    suspend fun read(device: DacHandle): DacSnapshot = session(device) { s ->
        val start = SystemClock.elapsedRealtime()
        val state = s.read()
        val ms = SystemClock.elapsedRealtime() - start
        UsbLog.line("read: ${device.target.caps.name} (Bluetooth), slot ${state.slot}, preamp ${state.preamp} dB, $ms ms")
        snapshot(device, state, ms)
    }

    /** A USER slot read without selecting it ([FiioGaiaSession.readSlot]). */
    suspend fun readSlot(device: DacHandle, slot: Int): DacSnapshot = session(device) { s ->
        val start = SystemClock.elapsedRealtime()
        UsbLog.line("bt read: slot $slot")
        val state = s.readSlot(slot)
        UsbLog.line("read: ${device.target.caps.name} (Bluetooth), slot ${state.slot}, preamp ${state.preamp} dB")
        snapshot(device, state, SystemClock.elapsedRealtime() - start)
    }

    /** The unit plays USER [slot] ([FiioGaiaSession.selectSlot]); returns the slot it reports. */
    suspend fun selectSlot(device: DacHandle, slot: Int): Int = session(device) { s ->
        val start = SystemClock.elapsedRealtime()
        val confirmed = s.selectSlot(slot)
        UsbLog.line("switch: slot $slot confirmed $confirmed (Bluetooth), ${SystemClock.elapsedRealtime() - start} ms")
        confirmed
    }

    /** HOLD TO SEND: [FiioGaiaSession.write], the same plan and read-back as the USB path; [onProgress] 0..1. */
    suspend fun write(device: DacHandle, profile: Profile, targetSlot: Int?, onProgress: ((Float) -> Unit)?): WriteResult {
        device.target.issues(profile).takeIf { it.isNotEmpty() }?.let { throw IOException(it.joinToString("; ")) }
        return session(device) { s ->
            val start = SystemClock.elapsedRealtime()
            UsbLog.line("native write (Bluetooth): target slot ${targetSlot ?: device.target.destinationSlot}")
            val r = s.write(profile, explicitHold = true, targetSlot = targetSlot, onProgress = onProgress?.let { report -> { done, total -> report(done.toFloat() / total) } })
            r.reason?.let { UsbLog.line("native write: ${if (r.verified) "VERIFIED, note" else "NOT VERIFIED"}: $it") }
            if (r.reason == null) UsbLog.line("native write: VERIFIED")
            WriteResult(r.verified, listOfNotNull(r.reason), SystemClock.elapsedRealtime() - start, 0, snapshot(device, requireNotNull(r.readback), 0))
        }
    }
}
