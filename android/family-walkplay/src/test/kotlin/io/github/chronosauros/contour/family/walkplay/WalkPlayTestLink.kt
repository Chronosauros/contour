package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire
import kotlin.test.*

internal class WalkPlayTestLink(val d: WalkPlayBoundDevice) : ReportLink {
    override val capabilities = LinkCapabilities(false, true)
    val route = d.record.transports.single()
    fun guard(platform: String = "android") =
        WriteGuard(WalkPlayFamilyDriver, d, DeviceLink.UsbHid(this), 1, d.unit, route, platform)
    fun token(fp: String) = ActionToken(1, d.unit, d.record.slots.user.singleOrNull(), fp)
    val sent = mutableListOf<ByteArray>()
    val pauses = mutableListOf<Int>()
    var gain = 0
    var filter = 1
    var missing = 0
    var drop = -1
    // The TP35 Pro stands on its Custom EQ, tag 0. It is never written on another one.
    private val bank = d.model.flat.map { Wire.bandWriteReport(it, if (d.record.id == "epz-tp35-pro") 0 else 1).copyOfRange(1, 64) }.toMutableList()
    private val volume = Array(2) { ByteArray(2) }
    override suspend fun classRequest(req: ClassRequest): Int {
        val channel = volume[req.value - 0x201]
        if (req.input) channel.copyInto(req.data) else req.data.copyInto(channel)
        return 2
    }
    override suspend fun getReport(reportId: Int, kind: ReportKind) = error("No GET_REPORT")
    override suspend fun pause(ms: Int) { pauses.add(ms) }
    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        assertEquals(75, reportId)
        assertEquals(ReportKind.OUTPUT, kind)
        sent.add(payload)
        val cmd = payload[1].toInt() and 255
        if (drop == cmd) { drop = -1; return }
        when (cmd) {
            9 -> bank[payload[4].toInt()] = payload
            3 -> gain = payload[4].toInt()
            17 -> filter = payload[3].toInt()
        }
    }
    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                 matches: (ByteArray) -> Boolean): ByteArray {
        val cmd = payload[1].toInt() and 255
        fun reply(vararg args: Int) = Wire.report(128, cmd, *args).copyOfRange(1, 64)
        val result = when (cmd) {
            12 -> reply(0, 48, 46, 49)
            3 -> reply(2, 0, gain)
            9 -> {
                val index = payload[4].toInt()
                if (index == 2 && missing > 0) { missing--; throw LinkTimeoutException("band") }
                bank[index].copyOf().also { it[0] = 128.toByte(); it[2] = 0 }
            }
            17 -> reply(1, filter)
            22 -> reply(4, payload[3].toInt(), 0, 0)
            else -> reply(2, 0, 0)
        }
        assertTrue(matches(result), "command $cmd")
        return result
    }
}
