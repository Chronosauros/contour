package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.device.*
import kotlin.test.*

internal class KtTestLink : ReportLink {
    override val capabilities = LinkCapabilities(false, false)
    val regs = mutableMapOf(0x24 to byteArrayOf(2, 0, 0, 0), 0x3b to byteArrayOf(13, 0, 0, 0),
        0x01 to byteArrayOf(0, 2, 0, 0), 0x66 to byteArrayOf(0, 2, 0, 0))
    val tx = mutableListOf<Pair<Int, Int>>()
    val pauses = mutableListOf<Int>()
    var changeEnable = false
    var silentFlags = false
    var silentWrite = false
    var ack: Byte = 3
    var disconnected = false
    var beforeSave: () -> Unit = {}

    override suspend fun pause(ms: Int) { pauses += ms }
    override suspend fun getReport(reportId: Int, kind: ReportKind) = error("Unexpected GET")
    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        assertFalse(disconnected)
        assertEquals(ReportKind.OUTPUT, kind)
        assertEquals(0x4b, reportId)
        assertContentEquals(byteArrayOf(0, 0, 0, 0, 0x53, 0, 0, 0, 0, 0), payload)
        beforeSave()
        tx += 0 to 0x53
        disconnected = true
    }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
        assertFalse(disconnected)
        assertEquals(0x4b, reportId)
        assertEquals(200, timeoutMs)
        val reg = payload[0].toInt()
        val op = payload[4].toInt()
        tx += reg to op
        val data = when (op) {
            0x52 -> {
                if (reg == 1 && silentFlags) throw LinkTimeoutException("flags")
                if (reg == 0x24 && changeEnable && tx.size > 1) byteArrayOf(3, 0, 0, 0)
                else regs[reg] ?: ByteArray(4)
            }
            0x57 -> {
                assertNotEquals(0x66, reg)
                if (silentWrite) throw LinkTimeoutException("ack")
                regs[reg] = payload.copyOfRange(6, 10)
                byteArrayOf(ack, 0, 0, 0)
            }
            0x43 -> byteArrayOf(3, 0, 0, 0)
            else -> error("Unknown operation")
        }
        assertFalse(matches(ByteArray(10)))
        return (payload.copyOf(6) + data).also { assertTrue(matches(it)) }
    }
}
