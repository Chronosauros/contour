package io.github.chronosauros.contour.usb.sim

import io.github.chronosauros.contour.core.native.NativeHidReports.Kind
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.device.*
import java.io.IOException

/** Only the fake register bank is synchronous. Real drivers and guards see a ReportLink. */
internal class SimIo(private val dac: NativePort, private val checkOpen: () -> Unit) : ReportLink {
    override val capabilities = LinkCapabilities(true, true) { id, kind ->
        if (dac is SimFiio) 63 else dac.payloadSize(id, Kind.valueOf(kind.name))
    }

    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        checkOpen()
        dac.send(reportId, Kind.valueOf(kind.name), payload)
    }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                 matches: (ByteArray) -> Boolean): ByteArray {
        checkOpen()
        return try { dac.request(reportId, payload, matches) }
        catch (e: IOException) { throw LinkTimeoutException("No simulated reply", e) }
    }

    override suspend fun getReport(reportId: Int, kind: ReportKind): ByteArray? = null
    override suspend fun classRequest(req: ClassRequest): Int {
        checkOpen()
        return dac.classRequest(!req.input, req.request, req.value, req.index ushr 8, req.data)
    }
    override suspend fun pause(ms: Int) {
        checkOpen()
        // The C1 simulator keeps its own time: a boot and late switches end only as the driver waits.
        if (dac is SimC1) dac.pause(ms.toLong())
    }
}
