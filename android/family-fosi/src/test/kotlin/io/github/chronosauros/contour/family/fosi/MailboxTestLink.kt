package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.device.*
import kotlin.test.*

/** In-memory mailbox for faults and the eight-band bank. Hardware replay lives in bench. */
internal class FosiTestLink(val mode: Int = 0) : ReportLink {
    private fun u(p: ByteArray, i: Int) = p[i].toInt() and 255
    private fun ByteArray.putInt(i: Int, value: Int) {
        for (n in 0..3) this[i + n] = (value ushr (8 * n)).toByte()
    }

    override var capabilities = LinkCapabilities(false, false) { id, kind ->
        if (id == 1 && kind != ReportKind.INPUT) 63 else null
    }
    val commands = mutableListOf<Int>()
    val pauses = mutableListOf<Int>()
    var defaultName = ""
    var active = 7
    var stale: Int? = null
    var eq = 0
    var up: Int? = 0
    var rate = 48000
    var format = 0
    var firmwarePatch = 10
    var ledState = 0
    var timeouts = 0
    var silentWrite = false
    var selectStatus = 0
    var onLeave: () -> Unit = {}
    var onBand: () -> Unit = {}
    private val slots = mutableMapOf<Int, ByteArray>()
    private val bands = mutableMapOf<Pair<Int, Int>, ByteArray>()

    fun hold(band: FosiCodec.RawBand) {
        bands[band.slot to band.index] = FosiCodec.bandWritePayload(band).apply { this[1] = 0x8e.toByte() }
    }

    override suspend fun pause(ms: Int) { pauses += ms }
    override suspend fun getReport(reportId: Int, kind: ReportKind): ByteArray = error("Unexpected GET")
    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        assertEquals(1, reportId)
        assertEquals(ReportKind.OUTPUT, kind)
        commands += u(payload, 1)
        onLeave()
    }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
        assertEquals(1, reportId)
        assertEquals(200, timeoutMs)
        val cmd = u(payload, 1)
        val arg = u(payload, 2)
        val index = u(payload, 3)
        commands += cmd
        if (timeouts > 0) {
            timeouts--
            throw LinkTimeoutException("Silence")
        }
        fun reply(vararg args: Int) = FosiCodec.payload(cmd, *args)
        val response = when (cmd) {
            0xa6 -> reply(1, 6, firmwarePatch)
            0x91 -> reply(10, 7)
            0x9e -> reply(eq, active)
            0x8b -> {
                val slot = if (arg == 255) (stale ?: active).also { stale = null } else arg
                slots[slot] ?: reply(slot).also { defaultName.encodeToByteArray().copyInto(it, 7) }
            }
            0x8e -> {
                require(index < if (mode == 1 || arg < 7) 8 else 32)
                bands[arg to index] ?: reply(arg, index)
            }
            0x9c -> reply(mode)
            0x81 -> reply(up ?: throw LinkTimeoutException("No upsampling reply"))
            0x9f -> reply().also { it.putInt(2, rate); it[6] = format.toByte() }
            0xa5 -> reply(0).also { require(mode == 1) }
            0x98 -> reply(0, 0, 0, 0, ledState)
            0x94, 0xa1, 0xa3, 0x97 -> reply(0)
            0x8d -> payload.also {
                bands[arg to index] = it.copyOf().apply { this[1] = 0x8e.toByte() }
                onBand()
            }
            0x8c -> payload.also { slots[arg] = it.copyOf().apply { this[1] = 0x8b.toByte() } }
            0x92 -> reply(selectStatus).also { active = arg }
            0x80 -> reply().also { up = arg }
            0x9d -> reply().also { eq = arg }
            else -> error("Unexpected DS3 command $cmd")
        }
        if (silentWrite && cmd in FosiCodec.MUTATING) throw LinkTimeoutException("Missing ACK")
        assertTrue(matches(response))
        return response
    }
}
