package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.device.*
import kotlin.test.*

/** Stateful register double. No real clock and no ACK standing in for a read. */
internal class FiioTestLink(val d: FiioBoundDevice) : ReportLink {
    private val config = d.config
    override val capabilities = LinkCapabilities(false, false)
    var active = config.userSlots.min()
    var refuse: Int? = null
    /** The Air Link: off = it stores an EQ and plays none. */
    var eqOn = true
    var drift = 0
    var filterDelay = 0
    /** The K13 R2R: how long after a switch the preamp query still answers for the slot before it. */
    var preampLagMs = 0
    private var before = active
    private var sinceSwitch = Int.MAX_VALUE / 2
    val pauses = mutableListOf<Int>()
    val writes = mutableListOf<Pair<Int, Int>>()
    val events = mutableListOf<String>()
    private val bands = mutableMapOf<Pair<Int, Int>, List<Int>>()
    private val preamps = mutableMapOf<Int, List<Int>>()
    private val values = mutableMapOf<Int, List<Int>>()

    fun guard(epoch: Long = 1) = WriteGuard(FiioFamilyDriver, d, DeviceLink.UsbHid(this),
        epoch, d.unit, d.usb, "android", d.usbId, registerDeparture = { events += "departure" })
    fun token(fp: String, slot: Int = active) = ActionToken(1, d.unit, slot, fp)
    override suspend fun pause(ms: Int) { pauses += ms; sinceSwitch += ms }
    fun preamp(slot: Int, tenths: Int) { preamps[slot] = listOf((tenths shr 8) and 255, tenths and 255) }
    override suspend fun getReport(reportId: Int, kind: ReportKind) = error("Unexpected GET_REPORT")
    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        assertEquals(config.reportId, reportId)
        assertEquals(ReportKind.OUTPUT, kind)
        val frame = payload.map { it.toInt() and 255 }
        val cmd = frame[4]
        val data = frame.subList(6, frame.size - 2)
        events += "set $cmd"
        writes += cmd to data.first()
        when (cmd) {
            21 -> bands[active to data[0]] = data
            22 -> if (data[0] != refuse) { before = active; active = data[0]; sinceSwitch = 0 }
            23 -> preamps[active] = data
            24, 25 -> Unit
            26 -> { check(config.eqSwitch); eqOn = data[0] == 1 }
            33 -> { bands.clear(); preamps.clear(); values.clear() }
            else -> values[cmd] = data
        }
    }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
        assertEquals(config.reportId, reportId)
        val cmd = payload[4].toInt() and 255
        if (payload.first() == 170.toByte()) {
            send(reportId, ReportKind.OUTPUT, payload)
            return when (cmd) {
                25 -> byteArrayOf(0, -18, 0, 0, 0)
                33 -> throw LinkTimeoutException("No reset ACK")
                else -> payload
            }.also { assertTrue(matches(it)) }
        }
        events += "get $cmd"
        val index = payload[6].toInt() and 255
        val data = when (cmd) {
            21 -> bands[active to index]?.toMutableList()?.apply { this[6] += drift }
                ?: listOf(index, 0, 0, 0, 100, 0, 100, 0)
            22 -> listOf(active)
            23 -> preamps[if (sinceSwitch < preampLagMs) before else active] ?: listOf(0, 0)
            24 -> listOf(config.maxFilters)
            26 -> { check(config.eqSwitch); listOf(if (eqOn) 1 else 0) }
            48 -> listOf(index, 70, 76, 65, 84, 0, 0, 0, 0, 0)
            7 -> values[cmd] ?: listOf(0, 0)
            11 -> listOf(1, 0, 0)
            else -> if (cmd == 3 && filterDelay-- > 0) listOf(0) else values[cmd]
                ?: listOf(config.settings.firstOrNull { it.writeCommand == cmd }?.let { maxOf(it.min, it.wireBase) } ?: 0) // a byte the row can read
        }
        val len = if (cmd == 48) config.nameLength + 1 else data.size
        val reply = listOf(187, 11, 0, 0, cmd, len) + data + listOf(0, 238)
        return reply.map { it.toByte() }.toByteArray().also { assertTrue(matches(it), "cmd $cmd") }
    }
}
