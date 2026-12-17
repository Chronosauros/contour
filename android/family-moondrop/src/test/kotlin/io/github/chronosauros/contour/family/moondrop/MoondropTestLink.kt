package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.device.*
import kotlin.test.*

/** Synthetic register bank. Ignore Dawn SELECT as the observed firmware on bank 9 does. */
internal class MoondropTestLink(val device: MoondropBoundDevice, var index: Int) : ReportLink {
    override val capabilities = LinkCapabilities(false, false) { id, kind ->
        if (id == 0x4b && kind != ReportKind.FEATURE) 63 else null
    }
    val writes = mutableListOf<String>()
    val events = mutableListOf<String>()
    val pauses = mutableListOf<Int>()
    var raw = -512
    var silent: Int? = null
    var corruptAt: Int? = null
    var saved = false
    val rows = List(8) { i ->
        MoondropCodec.bandPayload(MoondropCodec.neutralBand(i), 7).copyOf(63)
    }
    override suspend fun pause(ms: Int) { pauses += ms }
    override suspend fun getReport(reportId: Int, kind: ReportKind) = error("No GET_REPORT")
    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        assertEquals(ReportKind.OUTPUT, kind)
        assertEquals(0x4b, reportId)
        writes += payload.toHexString()
        events += payload.toHexString(0, 2)
        when (payload[1].toInt()) {
            9 -> payload.copyInto(rows[payload[4].toInt()])
            0x23 -> raw = (payload[3].toInt() and 255) or (payload[4].toInt() shl 8)
            1 -> saved = true
            3 -> assertEquals("010302ccff", writes.last())
            0x0f -> assertEquals("010f0107", writes.last())
            4, 10 -> Unit
            else -> fail("Unexpected mutation")
        }
    }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
        matches: (ByteArray) -> Boolean): ByteArray {
        events += payload.toHexString(0, 2)
        assertEquals(200, timeoutMs)
        assertEquals(0x4b, reportId)
        val answer = when (payload[1].toInt()) {
            0x0f -> byteArrayOf(0x80.toByte(), 15, 0, index.toByte())
            0x0c -> "800c03302e37".hexToByteArray()
            3 -> "800302ccff".hexToByteArray()
            0x23 -> byteArrayOf(0x80.toByte(), 35, 2, raw.toByte(), (raw shr 8).toByte())
            9 -> {
                val i = payload[4].toInt()
                if (i == silent) throw LinkTimeoutException("Lost band")
                rows[i].copyOf().also {
                    it[0] = 0x80.toByte()
                    it[2] = if (device.freedspMini) 3 else 24
                    it[35] = index.toByte()
                    if (saved && corruptAt == i) it[12]++
                }
            }
            else -> fail("Unexpected query")
        }.copyOf(63)
        assertTrue(matches(answer))
        return answer
    }
    fun guard() = WriteGuard(MoondropFamilyDriver, device, DeviceLink.UsbHid(this), 1, device.unit,
        device.record.transports.single(), "android")
}
