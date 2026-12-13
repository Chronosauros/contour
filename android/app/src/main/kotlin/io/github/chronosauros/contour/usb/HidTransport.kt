package io.github.chronosauros.contour.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.WalkPlay
import io.github.chronosauros.contour.core.native.FosiCatalog
import io.github.chronosauros.contour.core.native.MoondropGen1Catalog
import io.github.chronosauros.contour.core.native.NativeHidReports
import java.io.IOException

/**
 * The DAC's HID interface, claimed for one operation. Only the HID interface (class 3; interface 3 on the
 * Protocol Micro) is ever claimed - the audio interfaces stay with the kernel. Output reports go through the
 * interrupt OUT endpoint when there is one, else HID SET_REPORT; input reports come from the interrupt IN endpoint.
 * The FiiO KA15 (native FiiO protocol) is opened only after its HID report descriptor proves the report sizes.
 * Blocking: call from the single USB thread only.
 */
class HidTransport private constructor(
    private val connection: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val epIn: UsbEndpoint?,
    private val epOut: UsbEndpoint?,
    private val nativeReports: NativeHidReports.Shape? = null,
    private val nativeReportId: Int? = null,
    private val sessionGuard: () -> Unit = {},
    /**
     * Moondrop gen 1 (DUSK-SP): every request is SET_REPORT(Output) and then, after this many ms, GET_REPORT(Input) on the control pipe; the cable does not answer on its interrupt endpoints, so
     * there is no IN endpoint to read and no OUT endpoint to write. Null = every other DAC.
     */
    private val controlReplyWaitMs: Long? = null,
    /**
     * The kind of report the control-pipe reply is read as: Input for the Moondrop gen-1 cable (GET_REPORT Input, wValue 0x0101), Feature for the Fosi Audio DS3 (GET_REPORT Feature, wValue 0x0301: its answers are in a Feature report
     * mailbox, [controlReplyWaitMs] after the request is sent as an Output report, by the interrupt OUT endpoint when the interface has one).
     */
    private val controlReplyKind: NativeHidReports.Kind = NativeHidReports.Kind.INPUT,
    /**
     * The FiiO Air Link ([io.github.chronosauros.contour.core.native.FiioConfig.replyOnCollectionInputs]): the unit has Output [nativeReportId] and no Input [nativeReportId]; these are the Input reports of that Output's collection
     * (read from the descriptor) a reply may come on, each parsed with its own size. Empty = every other DAC: replies on Input [nativeReportId] only.
     */
    private val replyInputIds: Set<Int> = emptySet(),
) : HidIo {

    companion object {
        const val REPLY_TIMEOUT_MS = 200
        private const val WRITE_TIMEOUT_MS = 1000

        /** First configuration only: usbfs returns every configuration, and the FiiO K13 R2R declares two identical ones. */
        private fun descriptorLength(raw: ByteArray, intf: UsbInterface): Int {
            var i = 0; var matching = false; var configs = 0
            val lengths = ArrayList<Int>()
            while (i < raw.size) {
                require(i + 2 <= raw.size)
                val n = raw[i].toInt() and 255
                require(n >= 2 && i + n <= raw.size) { "Malformed USB descriptors" }
                val type = raw[i + 1].toInt() and 255
                if (type == 2 && ++configs > 1) break
                when (type) {
                    4 -> { require(n >= 9); matching = (raw[i + 2].toInt() and 255) == intf.id &&
                        (raw[i + 3].toInt() and 255) == intf.alternateSetting }
                    0x21 -> if (matching) {
                        require(n >= 6)
                        val count = raw[i + 5].toInt() and 255
                        require(6 + count * 3 <= n)
                        repeat(count) { k ->
                            val o = i + 6 + k * 3
                            if (raw[o].toInt() and 255 == 0x22) lengths +=
                                (raw[o + 1].toInt() and 255) or ((raw[o + 2].toInt() and 255) shl 8)
                        }
                    }
                }
                i += n
            }
            return lengths.singleOrNull()?.takeIf { it in 1..8192 }
                ?: throw IOException("Missing/ambiguous HID report descriptor length")
        }

        /** UsbDevice.getInterface lists the interfaces of every configuration; on the FiiO K13 R2R (two identical
         * configurations) HID interface 3 would appear twice. Single-configuration DACs get the same list as before. */
        private fun firstConfigInterfaces(device: UsbDevice): List<UsbInterface> =
            device.takeIf { it.configurationCount > 0 }?.getConfiguration(0)?.let { c -> (0 until c.interfaceCount).map { c.getInterface(it) } }
                ?: (0 until device.interfaceCount).map { device.getInterface(it) }

        /**
         * The Moondrop FreeDSP Mini's identity, once per open, before anything that can throw (the descriptor proof and the session's own checks): VID, PID, the USB strings, bcdDevice (when the platform gives it) and every
         * interface with its endpoints. Each read is its own try, so a string the platform withholds never stops the others. The serial number is not logged (it is the unit's, and not needed).
         */
        private fun logMiniIdentity(device: UsbDevice) {
            fun read(what: () -> Any?): String = runCatching { what()?.toString() ?: "none" }.getOrElse { "unavailable (${it.javaClass.simpleName})" }
            UsbLog.line("FreeDSP Mini identity: VID 0x%04X, PID 0x%04X, manufacturer \"%s\", product \"%s\", bcdDevice %s, device class %d, %d configuration(s), %d interface(s)".format(
                device.vendorId, device.productId, read { device.manufacturerName }, read { device.productName }, read { device.version }, device.deviceClass, device.configurationCount, device.interfaceCount))
            runCatching {
                firstConfigInterfaces(device).forEach { i ->
                    val eps = (0 until i.endpointCount).joinToString(", ") { k -> i.getEndpoint(k).let { "%s 0x%02x type %d max %d".format(if (it.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT", it.address, it.type, it.maxPacketSize) } }
                    UsbLog.line("FreeDSP Mini interface ${i.id} alt ${i.alternateSetting}: class ${i.interfaceClass}, subclass ${i.interfaceSubclass}, protocol ${i.interfaceProtocol}, ${i.endpointCount} endpoint(s): ${eps.ifEmpty { "none" }}")
                }
            }.onFailure { UsbLog.line("FreeDSP Mini interfaces could not be listed: ${it.message}") }
        }

        /** The report sizes the FreeDSP Mini's HID descriptor declares (report 0x4B Input and Output, with the ID), logged next to the descriptor's hex and before it is judged; a descriptor that does not parse is said so. */
        private fun logMiniReports(interfaceId: Int, descriptor: ByteArray) {
            runCatching { NativeHidReports.inventory(descriptor, undefinedDesktop = true) }
                .onSuccess { reports ->
                    UsbLog.line("FreeDSP Mini HID if $interfaceId reports: " + reports.joinToString("; ") { "0x%02x %s %s (collection %d%s)".format(it.id, it.kind.name.lowercase(), if (it.bytes < 0) "not whole bytes" else "${it.bytes} B with the ID", it.owner, if (it.vendor) ", vendor page" else "") }.ifEmpty { "none" })
                    val size = { kind: NativeHidReports.Kind -> reports.firstOrNull { it.id == WalkPlay.REPORT_ID && it.kind == kind }?.bytes?.takeIf { it >= 0 }?.let { "$it B with the ID" } ?: "absent" }
                    UsbLog.line("FreeDSP Mini HID if $interfaceId report 0x%02x: Input %s, Output %s".format(WalkPlay.REPORT_ID, size(NativeHidReports.Kind.INPUT), size(NativeHidReports.Kind.OUTPUT)))
                }
                .onFailure { UsbLog.line("FreeDSP Mini HID if $interfaceId descriptor does not parse: ${it.message}") }
        }

        fun open(manager: UsbManager, device: UsbDevice, guard: () -> Unit = {}): HidTransport {
            val hids = firstConfigInterfaces(device).filter { it.interfaceClass == UsbConstants.USB_CLASS_HID }
            val target = DeviceIdentity.target(device) ?: throw IOException("Unsupported DAC")
            // The FreeDSP Mini: its identity goes to the log first, before anything below can throw.
            if (target.moondrop?.freedspMini == true) logMiniIdentity(device)
            target.fiio?.let { return openNative(manager, device, hids, target, it.reportId, guard) }
            // Moondrop gen 1 (DUSK-SP): report 1 on the Consumer page, control pipe only; opened through the descriptor that proves its 62-byte report.
            target.gen1?.let { return openNative(manager, device, hids, target, MoondropGen1Catalog.REPORT_ID, guard, gen1 = it) }
            // Fosi Audio DS3: report 1 on the vendor page 0xFF83, Output and Feature of 63 bytes; sent as an Output report, answered by GET_REPORT Feature.
            target.fosi?.let { model ->
                val candidates = if (model.uac1) hids.filter { it.id == model.uac1HidInterface } else hids
                return openNative(manager, device, candidates, target, FosiCatalog.REPORT_ID, guard, fosi = model)
            }
            // Contour 1.6 families (Dawn Pro 2, Allegro Mini, Echo-A): report 0x4B, opened only through the report descriptor that proves its sizes.
            if (target.walkplay == null) return openNative(manager, device, hids, target, WalkPlay.REPORT_ID, guard)
            val p = requireNotNull(target.walkplay)
            val intf = if (p.experimental) {
                val suitable = hids.filter { h -> h.alternateSetting == 0 &&
                    (0 until h.endpointCount).any { i -> h.getEndpoint(i).let { ep ->
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN && ep.maxPacketSize >= WalkPlay.REPORT_SIZE
                    } }
                }
                suitable.singleOrNull() ?: throw IOException("${p.caps.name.removePrefix("CrinEar ")} requires one unambiguous 64-byte HID interrupt IN interface")
            } else hids.firstOrNull { it.id == 3 } ?: hids.firstOrNull()
                ?: throw IOException("no HID interface on ${device.deviceName}")
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT) continue
                if (p.experimental && ep.maxPacketSize < WalkPlay.REPORT_SIZE) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = epIn ?: ep else epOut = epOut ?: ep
            }
            if (epIn == null) throw IOException("HID interface ${intf.id} has no interrupt IN endpoint")
            val connection = manager.openDevice(device) ?: throw IOException("openDevice failed (permission?)")
            if (!connection.claimInterface(intf, true)) {
                connection.close()
                throw IOException("claimInterface(${intf.id}) failed")
            }
            UsbLog.line(
                "open: HID interface ${intf.id}, IN 0x%02x%s".format(
                    epIn.address,
                    if (epOut != null) ", OUT 0x%02x".format(epOut.address) else ", no OUT (SET_REPORT)",
                ),
            )
            return HidTransport(connection, intf, epIn, epOut).also { it.drain() }
        }

        /** FiiO KA15 and the 1.6 families: the one HID interface whose report descriptor declares vendor Input and Output reports
         * [reportId] in the same collection, each at least as big as [target]'s protocol needs ([NativeHidReports.minimumRawBytes]: FiiO 17, Allegro Mini 11, Dawn Pro 2
         * 37 and 38, Echo-A 64); nothing is written before this read-only proof. */
        private fun openNative(manager: UsbManager, device: UsbDevice, hids: List<UsbInterface>, target: DeviceTarget, reportId: Int,
                               guard: () -> Unit, gen1: MoondropGen1Catalog.Model? = null, fosi: FosiCatalog.Model? = null): HidTransport {
            guard()
            data class Target(val intf: UsbInterface, val input: UsbEndpoint?, val output: UsbEndpoint?, val shape: NativeHidReports.Shape, val replies: Set<Int> = emptySet())
            // The FiiO Air Link only: Output [reportId] and no Input [reportId]; the replies come on the Input reports of Output [reportId]'s own collection, read from the descriptor (FiioConfig.replyOnCollectionInputs).
            val collectionReplies = target.fiio?.replyOnCollectionInputs == true
            val connection = manager.openDevice(device) ?: throw IOException("openDevice failed (permission?)")
            val claimed = mutableSetOf<UsbInterface>()
            try {
                val targets = hids.filter { it.alternateSetting == 0 }.mapNotNull { h ->
                    runCatching {
                        guard()
                        // usbfs refuses interface-recipient requests while the kernel HID driver owns it.
                        if (!connection.claimInterface(h, true)) throw IOException("claimInterface failed before descriptor read")
                        claimed += h
                        val length = descriptorLength(connection.rawDescriptors, h)
                        val descriptor = ByteArray(length)
                        val n = connection.controlTransfer(0x81, 0x06, 0x2200, h.id, descriptor, length, WRITE_TIMEOUT_MS)
                        guard()
                        require(n == length) { "Short HID descriptor read ($n of $length)" }
                        UsbLog.line("HID if ${h.id} report descriptor ${UsbLog.hex(descriptor)}")
                        if (target.moondrop?.freedspMini == true) logMiniReports(h.id, descriptor)
                        val eps = (0 until h.endpointCount).map { h.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_INT }
                        // gen 1: report 1 is on the Consumer page and exactly 62 bytes each way (its own rule); every other family: a vendor page and at least the size the protocol needs
                        val shape = if (gen1 != null) NativeHidReports.parseGen1(descriptor) else NativeHidReports.parse(descriptor, undefinedDesktop = true)
                        val replies: Set<Int> = if (gen1 != null) { shape.qualifyGen1(); emptySet() }
                            else if (fosi != null) { shape.qualifyFosi(); emptySet() }
                            else if (collectionReplies) shape.qualifyCollectionReplies(target, reportId).toSet().also { UsbLog.line("HID if ${h.id} output report $reportId; replies on the input reports of its collection: ${it.sorted().joinToString(", ")}") }
                            else { shape.qualify(target, reportId); emptySet() }
                        if (gen1 != null) {
                            UsbLog.line("HID if ${h.id} native output via SET_REPORT control, replies via GET_REPORT control (no interrupt endpoint is used)")
                            return@runCatching Target(h, null, null, shape)
                        }
                        val outSize = shape.rawSize(reportId, NativeHidReports.Kind.OUTPUT)
                        if (fosi != null) {
                            // like the maker's web app: the request goes to the interrupt OUT endpoint when the interface has one, else SET_REPORT; nothing is read from an interrupt endpoint (the answers are Feature reports)
                            val outEp = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.maxPacketSize >= outSize }
                            UsbLog.line("HID if ${h.id} native output via ${if (outEp != null) "interrupt OUT 0x${Integer.toHexString(outEp.address)}" else "SET_REPORT control"}, replies via GET_REPORT Feature (control)")
                            return@runCatching Target(h, null, outEp, shape)
                        }
                        // the biggest reply report decides how much one transfer takes in (the Air Link: Input 8 and 9)
                        val inSize = if (replies.isEmpty()) shape.rawSize(reportId, NativeHidReports.Kind.INPUT) else replies.maxOf { shape.rawSize(it, NativeHidReports.Kind.INPUT) }
                        val ins = eps.filter { it.direction == UsbConstants.USB_DIR_IN }
                        // A report bigger than one packet arrives as several packets of one transfer; receive() asks for the
                        // whole report, so the only IN endpoint still serves it (SnowSky RETRO NANO: report 7 of 66 bytes on a
                        // 64-byte IN endpoint 0x89 and no OUT endpoint, measured on the phone 13.11.2026).
                        val input = ins.filter { it.maxPacketSize >= inSize }.singleOrNull()
                            ?: ins.singleOrNull()?.also {
                                UsbLog.line("HID if ${h.id} input report $inSize bytes over a ${it.maxPacketSize}-byte IN endpoint (multi-packet)")
                            }
                            ?: error("No matching native interrupt IN")
                        // Send like the FiiO web app (WebHID writes to the interrupt OUT endpoint when there is one).
                        val out = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.maxPacketSize >= outSize }
                        UsbLog.line("HID if ${h.id} native output via ${if (out != null) "interrupt OUT 0x${Integer.toHexString(out.address)}" else "SET_REPORT control"}")
                        Target(h, input, out, shape, replies)
                    }.onFailure {
                        if (h in claimed && connection.releaseInterface(h)) claimed.remove(h)
                        UsbLog.line("HID if ${h.id} rejected: ${it.message ?: it.javaClass.simpleName}")
                    }.getOrNull()
                }
                val target = targets.singleOrNull() ?: throw IOException("No unambiguous descriptor-proven native HID interface")
                guard()
                if (!connection.claimInterface(target.intf, true)) throw IOException("claimInterface failed")
                return HidTransport(connection, target.intf, target.input, target.output, target.shape, reportId, guard,
                    controlReplyWaitMs = gen1?.replyWaitMs ?: fosi?.replyWaitMs, controlReplyKind = if (fosi != null) NativeHidReports.Kind.FEATURE else NativeHidReports.Kind.INPUT,
                    replyInputIds = target.replies).also { it.drain() }
            } catch (e: Throwable) {
                claimed.forEach { runCatching { connection.releaseInterface(it) } }
                connection.close(); throw e
            }
        }
    }

    private val inBuf = ByteArray(maxOf(epIn?.maxPacketSize ?: 0, WalkPlay.REPORT_SIZE,
        nativeReports?.let { s -> nativeReportId?.let { id -> s.rawSizes[NativeHidReports.Key(id, NativeHidReports.Kind.INPUT)] } } ?: 0,
        // the Air Link: the biggest of the reply reports (no other DAC has any, so this is 0 and the line above decides)
        nativeReports?.let { s -> replyInputIds.maxOfOrNull { s.rawSizes[NativeHidReports.Key(it, NativeHidReports.Kind.INPUT)] ?: 0 } } ?: 0))

    /** Opened through its HID report descriptor (FiiO, native Moondrop, KT Micro and the read-only Echo-A): the report sizes are proven. */
    override val isNative: Boolean get() = nativeReports != null
    override fun nativePayloadSize(id: Int, kind: NativeHidReports.Kind): Int = requireNotNull(nativeReports).payloadSize(id, kind)
    override fun checkSession() = sessionGuard()

    override fun send(report: ByteArray) {
        UsbLog.tx(report)
        val n = if (epOut != null) {
            connection.bulkTransfer(epOut, report, report.size, WRITE_TIMEOUT_MS)
        } else {
            // SET_REPORT: bmRequestType 0x21, bRequest 0x09, wValue (Output = 2) << 8 | report ID, wIndex = interface
            connection.controlTransfer(0x21, 0x09, (0x02 shl 8) or WalkPlay.REPORT_ID, intf.id, report, report.size, WRITE_TIMEOUT_MS)
        }
        if (n != report.size) throw IOException("output report failed ($n of ${report.size} bytes)")
    }

    /** One input report, or null after [timeoutMs]. */
    override fun receive(timeoutMs: Int): ByteArray? {
        val ep = epIn ?: return null // gen 1: nothing arrives on an interrupt endpoint; the replies are GET_REPORT ([requestNative])
        val n = connection.bulkTransfer(ep, inBuf, inBuf.size, timeoutMs.coerceAtLeast(1))
        if (n <= 0) return null
        val r = inBuf.copyOf(n)
        // Native: a report with our ID must have exactly the descriptor's Input size. The Air Link has no Input report with its Output's ID: there every reply report (replyInputIds) must have its own Input size.
        if (nativeReports != null && replyInputIds.isEmpty() && (r[0].toInt() and 255) == nativeReportId) nativeReports.payload(requireNotNull(nativeReportId), NativeHidReports.Kind.INPUT, r)
        else if (nativeReports != null && (r[0].toInt() and 255) in replyInputIds) nativeReports.payload(r[0].toInt() and 255, NativeHidReports.Kind.INPUT, r)
        return r.also { UsbLog.rx(it) }
    }

    /** Drops input that queued up before this operation (e.g. volume-key reports 0x03). */
    fun drain() {
        var dropped = 0
        while (dropped < 16 && receive(5) != null) dropped++
        if (nativeReports != null && dropped >= 16) throw IOException("Native input queue did not drain; reconnect and read again")
    }

    /** WalkPlay report (64 bytes with the report ID): the reply the family session asked for. Lock-step request: the input queue that built up is
     * dropped, the report goes out once, and the first reply [matches] accepts within 200 ms is returned. A silent DAC throws the message the native
     * ports throw ("Native request timed out ..."): the session (WalkPlaySession) asks again, up to 3 attempts. */
    override fun requestOnce(report: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
        drain()
        send(report)
        val deadline = SystemClock.elapsedRealtime() + REPLY_TIMEOUT_MS
        while (true) {
            checkSession()
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) break
            val r = receive(left.toInt()) ?: break
            if (matches(r)) { checkSession(); return r }
        }
        UsbLog.line("no reply to %02x %02x %02x".format(report[0], report[1], report[2]))
        throw IOException("Native request timed out or returned invalid state")
    }

    /** Native (KA15): one logical payload, padded to the descriptor's report size behind the report ID. */
    override fun sendNative(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
        checkSession()
        require(kind == NativeHidReports.Kind.OUTPUT && id == nativeReportId)
        val wire = requireNotNull(nativeReports).wire(id, kind, payload)
        UsbLog.tx(wire)
        val n = if (epOut != null) connection.bulkTransfer(epOut, wire, wire.size, WRITE_TIMEOUT_MS)
            else connection.controlTransfer(0x21, 0x09, (kind.controlType shl 8) or id, intf.id, wire, wire.size, WRITE_TIMEOUT_MS) // SET_REPORT; gen 1: 0x21 0x09 wValue 0x0201
        checkSession()
        if (n != wire.size && controlReplyKind == NativeHidReports.Kind.FEATURE)
            throw IOException("Short DS3 output report: $n/${wire.size}")
        require(n == wire.size) { "Short native output report: $n/${wire.size}" }
    }

    /** Native request: one outstanding query; stale queued input is dropped first. The reply is the payload
     * after the report ID. A timeout throws "Native request timed out" (NativeSession retries only reads). */
    override fun requestNative(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
        controlReplyWaitMs?.let { return requestControl(id, payload, matches, it) }
        drain()
        sendNative(id, NativeHidReports.Kind.OUTPUT, payload)
        val deadline = SystemClock.elapsedRealtime() + REPLY_TIMEOUT_MS
        while (true) {
            checkSession()
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) break
            val raw = receive(left.toInt()) ?: break
            val got = raw[0].toInt() and 255
            // every DAC: a reply is an Input report [id]; the Air Link has none, its reply is any Input report of Output [id]'s collection, parsed with that report's own size
            if (if (replyInputIds.isEmpty()) got != id else got !in replyInputIds) continue
            val p = requireNotNull(nativeReports).payload(got, NativeHidReports.Kind.INPUT, raw)
            if (matches(p)) { checkSession(); return p }
        }
        throw IOException("Native request timed out or returned invalid state")
    }

    /**
     * Moondrop gen 1 and the Fosi Audio DS3: one request is the Output report [id] (the frame, padded to the descriptor's size; SET_REPORT, or the interrupt OUT endpoint of the DS3 when it has one), a wait of [waitMs], then GET_REPORT of the
     * [controlReplyKind] report [id] (0xA1 0x01, wValue 0x0101 for Input, 0x0301 for Feature), the reply being the
     * report the cable holds. A reply [matches] rejects (the cable has not answered yet, or still shows the previous one) is asked for again every 5 ms until [REPLY_TIMEOUT_MS] after the SET; then the
     * same "Native request timed out" the interrupt transports throw, which the sessions retry for reads only.
     */
    private fun requestControl(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean, waitMs: Long): ByteArray {
        val shape = requireNotNull(nativeReports)
        sendNative(id, NativeHidReports.Kind.OUTPUT, payload)
        val deadline = SystemClock.elapsedRealtime() + REPLY_TIMEOUT_MS
        val size = shape.rawSize(id, controlReplyKind)
        var wait = waitMs
        while (true) {
            checkSession()
            if (wait > 0) Thread.sleep(wait)
            checkSession()
            val raw = ByteArray(size)
            val n = connection.controlTransfer(0xA1, 0x01, (controlReplyKind.controlType shl 8) or id, intf.id, raw, size, REPLY_TIMEOUT_MS)
            if (n == size && (raw[0].toInt() and 255) == id) {
                UsbLog.rx(raw)
                val p = shape.payload(id, controlReplyKind, raw)
                if (matches(p)) { checkSession(); return p }
            }
            if (SystemClock.elapsedRealtime() >= deadline) break
            wait = 5
        }
        UsbLog.line("no reply to %02x %02x %02x %02x".format(id, payload[0], payload[1], payload[3]))
        throw IOException("Native request timed out or returned invalid state")
    }

    /**
     * The low byte of wIndex is the HID interface this transport holds, whatever unit the request is for: usbfs checks that byte only, so the audio interface stays with the system and what plays is not interrupted
     * (AFUL EMBER-01, whose unit does not look at the interface number).
     */
    override fun classRequest(toDevice: Boolean, request: Int, value: Int, entity: Int, data: ByteArray): Int {
        checkSession()
        val type = if (toDevice) 0x21 else 0xA1
        val index = (entity shl 8) or intf.id
        val n = connection.controlTransfer(type, request, value, index, data, data.size, WRITE_TIMEOUT_MS)
        UsbLog.line("control %02x %02x %04x %04x | %s -> %d".format(type, request, value, index, UsbLog.hex(data, data.size), n))
        checkSession()
        return n
    }

    override fun close() {
        runCatching { connection.releaseInterface(intf) }
        connection.close()
        UsbLog.line("close: interface ${intf.id} released")
    }
}
