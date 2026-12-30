package io.github.chronosauros.contour.platform.usb

import android.content.Context
import android.hardware.usb.*
import android.hardware.usb.UsbConstants.*
import android.os.SystemClock
import io.github.chronosauros.contour.core.native.NativeHidReports.Kind
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.blockingIo
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.UsbAudioKeepAlive
import java.util.concurrent.Executor
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** A single enumeration. Cancellation can race with openDevice, claim or a blocking read. */
private class UsbLease(private val current: () -> Boolean) {
    @Volatile private var closed = false
    private val cleanup = ArrayDeque<() -> Unit>()
    private var releaseHid: (() -> Boolean)? = null

    fun check() {
        if (closed || !current()) throw LinkClosedException("USB enumeration retired")
    }

    @Synchronized
    fun own(release: () -> Unit) {
        if (closed) {
            runCatching(release)
            throw LinkClosedException("USB closed during open")
        }
        cleanup.addFirst(release)
    }

    @Synchronized
    fun claim(usb: UsbDeviceConnection, hid: UsbInterface) {
        check()
        if (releaseHid != null) return
        if (!usb.claimInterface(hid, true)) throw LinkClosedException("Cannot claim HID")
        releaseHid = { usb.releaseInterface(hid) }
    }

    @Synchronized
    fun yieldHid() {
        val release = releaseHid ?: return
        if (runCatching(release).getOrDefault(false)) releaseHid = null
        else close() // Ownership is uncertain. Never continue a write on this handle.
    }

    @Synchronized
    fun close() {
        closed = true
        releaseHid?.let { runCatching(it) }
        releaseHid = null
        while (cleanup.isNotEmpty()) runCatching(cleanup.removeFirst())
    }
}

/** Start at most one silent stream per operation, on the same worker as HID. */
private class AudioLease(private val start: () -> UsbAudioKeepAlive?) {
    private var attempted = false
    private var stream: UsbAudioKeepAlive? = null

    fun ensureStarted() {
        if (attempted) return
        attempted = true
        stream = start()
    }

    fun release() {
        val track = stream
        stream = null
        attempted = false
        if (track != null) runCatching { track.close() }
    }
}

private class Port(
    val hid: UsbInterface,
    val layout: HidLayout,
    val input: UsbEndpoint?,
    val output: UsbEndpoint?,
)

private fun UsbInterface.interrupts(direction: Int) = (0 until endpointCount).map { getEndpoint(it) }
    .filter { it.type == USB_ENDPOINT_XFER_INT && it.direction == direction }

internal class AndroidHidLink private constructor(
    private val executor: Executor,
    private val lease: UsbLease,
    private val connection: UsbDeviceConnection,
    private val port: Port,
    private val audio: AudioLease?,
    private val shareHid: Boolean,
    val usbMode: String?,
) : ReportLink, OpenedLink {
    private val layout = port.layout
    private val buffer = ByteArray(maxOf(64, layout.input, port.input?.maxPacketSize ?: 0))
    override val capabilities = layout.capabilities
    @Volatile override var heldUpMs = 0L
        private set
    override val link = DeviceLink.UsbHid(this)
    override fun onOperationFinished() {
        // FIFO order puts release before the next operation even on a rapid tap.
        if (audio != null || shareHid) executor.execute {
            if (shareHid) lease.yieldHid()
            audio?.release()
        }
    }

    override fun close() = lease.close()

    private suspend fun <T> io(action: () -> T) = try {
        executor.blockingIo(::close) {
            lease.check()
            audio?.ensureStarted()
            if (shareHid) lease.claim(connection, port.hid)
            lease.check()
            action()
        }
    } catch (e: CancellationException) {
        close()
        throw LinkClosedException("USB operation cancelled")
    }

    override suspend fun pause(ms: Int) {
        try {
            lease.check()
            delay(ms.toLong())
            lease.check()
        } catch (_: CancellationException) {
            close()
            throw LinkClosedException("USB pause cancelled")
        }
    }

    private fun transmit(id: Int, kind: ReportKind, payload: ByteArray) {
        require(id == layout.id && kind == ReportKind.OUTPUT)
        val wire = layout.shape.wire(id, Kind.OUTPUT, payload)
        lease.check()
        val from = SystemClock.elapsedRealtime()
        val n = port.output?.let { connection.bulkTransfer(it, wire, wire.size, layout.outputWaitMs) }
            ?: connection.controlTransfer(0x21, 9, 0x0200 or id, port.hid.id, wire, wire.size, layout.outputWaitMs)
        val took = SystemClock.elapsedRealtime() - from
        if (took > HELD_UP_MS) heldUpMs += took
        if (n != wire.size) throw LinkClosedException("Short HID output")
        // A terminal SAVE can retire this enumeration inside the transfer.
    }

    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) =
        io { transmit(reportId, kind, payload) }

    private fun receive(timeoutMs: Int): ByteArray? {
        val ep = port.input ?: return null
        lease.check()
        val n = connection.bulkTransfer(ep, buffer, buffer.size, timeoutMs.coerceAtLeast(1))
        lease.check()
        if (n <= 0) return null
        val id = buffer[0].toInt() and 255
        if (!layout.fixed && id in layout.inputs && n != layout.shape.rawSize(id, Kind.INPUT))
            throw LinkClosedException("Short HID input")
        return buffer.copyOf(n)
    }

    private fun drain() {
        // The FiiO Air Link sends 8 Bluetooth status reports each time a stream opens or ends, and they wait here for the next operation.
        repeat(128) { if (receive(5) == null) return }
        if (!layout.fixed) throw LinkClosedException("HID queue did not drain")
    }

    private fun get(id: Int, kind: Kind): ByteArray? {
        require(id == layout.id && kind != Kind.OUTPUT)
        val raw = ByteArray(layout.shape.rawSize(id, kind))
        lease.check()
        val n = connection.controlTransfer(0xa1, 1, (kind.controlType shl 8) or id,
            port.hid.id, raw, raw.size, 200)
        lease.check()
        return if (n == raw.size && raw[0].toInt() and 255 == id)
            layout.shape.payload(id, kind, raw) else null
    }

    override suspend fun getReport(reportId: Int, kind: ReportKind) =
        io { get(reportId, Kind.valueOf(kind.name)) }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                 matches: (ByteArray) -> Boolean): ByteArray = io {
        if (layout.control == null) drain()
        transmit(reportId, ReportKind.OUTPUT, payload)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var wait = layout.waitMs
        while (true) {
            val reply = if (layout.control != null) {
                Thread.sleep(wait.toLong())
                wait = 5
                get(reportId, layout.control)
            } else {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) break
                val raw = receive(left.toInt())
                if (raw == null) {
                    // A failed transfer returns at once: a DAC that sets its codec up again sends packets longer than its endpoint declares. That is not silence, and to
                    // give up here sends the caller's next question within a millisecond. The answer may still come, so the rest of the time is waited out.
                    if (SystemClock.elapsedRealtime() >= deadline) break
                    Thread.sleep(FAILED_TRANSFER_MS)
                    lease.check()
                    continue
                }
                val got = raw[0].toInt() and 255
                if (got !in layout.inputs) continue
                raw.copyOfRange(1, raw.size)
            }
            if (reply != null && matches(reply)) return@io reply
            if (SystemClock.elapsedRealtime() >= deadline) break
        }
        throw LinkTimeoutException("No matching HID reply")
    }

    override suspend fun classRequest(req: ClassRequest) = io {
        req.frame()
        val index = (req.index and 0xff00) or port.hid.id
        lease.check()
        connection.controlTransfer(req.requestType, req.request, req.value, index, req.data, req.length, 1000)
    }

    companion object {
        /** Between a transfer that failed before its time was up and the next one. */
        private const val FAILED_TRANSFER_MS = 5L
        /** An output report takes a few ms, up to 90 on a C1. From here on the unit was busy with something else. */
        private const val HELD_UP_MS = 200L

        suspend fun open(
            executor: Executor, context: Context, manager: UsbManager, device: UsbDevice,
            bound: BoundDevice?, alternate: Boolean, current: () -> Boolean,
        ): AndroidHidLink {
            val lease = UsbLease(current)
            try {
                return executor.blockingIo(lease::close) {
                    lease.check()
                    val hints = bound?.let(Families::hidHints) ?: Families.HidHints()
                    val audio = if (hints.audioStream) AudioLease { UsbAudioKeepAlive.start(context, device) } else null
                    if (audio != null) {
                        lease.own { executor.execute { audio.release() } }
                        audio.ensureStarted()
                    }
                    lease.check()
                    val usb = manager.openDevice(device) ?: throw LinkClosedException("USB open failed")
                    lease.own(usb::close)
                    val record = bound?.record
                    val required = if (alternate && record?.family == FamilyId.FOSI)
                        record.driver.getValue("uac1").jsonObject.getValue("hidInterface").jsonPrimitive.int else null
                    val config = if (device.configurationCount > 0) device.getConfiguration(0) else null
                    val hids = (0 until (config?.interfaceCount ?: device.interfaceCount))
                        .map { config?.getInterface(it) ?: device.getInterface(it) }
                        .filter { it.interfaceClass == USB_CLASS_HID && (required == null || it.id == required) }
                    // The OS already holds these bytes. Fixed HID routes must also work without them.
                    val raw = try { usb.rawDescriptors } catch (_: RuntimeException) { null }
                    val port = if (hints.fixedWalkPlay) {
                        fixed(hids, record?.reportId() ?: throw LinkClosedException("Missing HID record"),
                            hints.strictInterrupt)
                    } else {
                        hids.filter { it.alternateSetting == 0 }.mapNotNull { hid ->
                            descriptorPort(lease, usb, raw ?: return@mapNotNull null, hid, record, hints.collectionInputs)
                        }.singleOrNull() ?: throw LinkClosedException("No unique descriptor-proven HID interface")
                    }
                    lease.claim(usb, port.hid)
                    // The Micro's remote (0x03) and PEQ (0x4B) share one HID interface.
                    // Let Android rebind its input driver between complete operations.
                    val shareHid = record?.id == "crinear-protocol-micro"
                    val mode = raw?.let { UacDescriptor.parse(it)?.version }
                    AndroidHidLink(executor, lease, usb, port, audio, shareHid, mode).also { it.drain() }
                }
            } catch (failure: Throwable) {
                lease.close()
                if (failure is CancellationException) throw LinkClosedException("USB open cancelled")
                if (failure is LinkClosedException || failure !is Exception) throw failure
                throw LinkClosedException("USB open failed", failure)
            }
        }

        private fun fixed(hids: List<UsbInterface>, id: Int, strict: Boolean): Port {
            fun UsbInterface.endpoint(direction: Int) = interrupts(direction)
                .firstOrNull { !strict || it.maxPacketSize >= 64 }
            val hid = (if (strict) hids.singleOrNull { it.alternateSetting == 0 && it.endpoint(USB_DIR_IN) != null }
                else hids.firstOrNull { it.id == 3 } ?: hids.firstOrNull())
                ?: throw LinkClosedException("Missing or ambiguous HID interface")
            val input = hid.endpoint(USB_DIR_IN) ?: throw LinkClosedException("Missing HID input")
            return Port(hid, HidLayout.walkPlay(id), input, hid.endpoint(USB_DIR_OUT))
        }

        private fun descriptorPort(lease: UsbLease, usb: UsbDeviceConnection, raw: ByteArray, hid: UsbInterface,
                                   record: DeviceRecord?, collectionInputs: Boolean): Port? {
            lease.check()
            if (!usb.claimInterface(hid, true)) return null
            return try {
                val size = HidLayout.descriptorLength(raw, hid.id, hid.alternateSetting)
                val bytes = ByteArray(size)
                lease.check()
                require(usb.controlTransfer(0x81, 6, 0x2200, hid.id, bytes, size, 1000) == size)
                val layout = HidLayout.parse(bytes, record, collectionInputs)
                if (layout.control == Kind.INPUT) return Port(hid, layout, null, null)
                val output = hid.interrupts(USB_DIR_OUT).firstOrNull { it.maxPacketSize >= layout.output }
                if (layout.control == Kind.FEATURE) return Port(hid, layout, null, output)
                val inputs = hid.interrupts(USB_DIR_IN)
                // RETRO NANO can transfer a 66-byte report in multiple 64-byte packets.
                val input = inputs.filter { it.maxPacketSize >= layout.input }.singleOrNull()
                    ?: inputs.singleOrNull() ?: return null
                Port(hid, layout, input, output)
            } catch (e: LinkClosedException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                usb.releaseInterface(hid)
            }
        }
    }
}
