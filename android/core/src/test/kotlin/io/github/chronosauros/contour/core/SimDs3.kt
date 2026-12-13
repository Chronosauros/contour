package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FosiCodec
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import java.io.IOException

/**
 * A simulated Fosi Audio DS3 for the tests and the golden: it starts as the unit read on 11.12.2026 (`bench/fosi-ds3-read-20261211.log`: firmware 1.6.10, UAC 2.0, the unit on Jazz with the EQ switch off, three user slots at the
 * factory state) and keeps what it is sent. A request is answered the way the real transport sees it: the unit puts its answer into one mailbox and the session's matcher looks at what the mailbox holds - an answer for another command
 * (a write the unit does not answer when [acks] is false leaves the previous answer there) is no answer and the request times out, as it does on the phone.
 *
 * [stale] makes every request's first GET show the previous mailbox ([request] returns it when the matcher accepts it). [sent] holds the payload of every request in order, [mutations] the ones that change something. [corrupt] makes the unit store one band (slot, band) with a frequency one Hz higher than it was told.
 */
internal class SimDs3(private val acks: Boolean = true, private val corrupt: Pair<Int, Int>? = null, private val stale: Boolean = false, text: String = resource()) : NativePort {
    override val deviceKey = "sim-ds3"
    val sent = ArrayList<ByteArray>()
    val mutations = ArrayList<ByteArray>()
    val pauses = ArrayList<Long>()
    val notes = ArrayList<String>()

    private val bands = HashMap<Pair<Int, Int>, ByteArray>()
    private val slotInfo = HashMap<Int, ByteArray>()
    /** The replies that hold one value, by command (A6, 91, 9C, 94, A1, A3, A5, 81, 97, 98, 9F and the EQ switch 9E): a test patches them. */
    val statics = HashMap<Int, ByteArray>()
    private var activeSlot = 0
    /** The factory presets the unit was or is put on: what `8B FF` answers for them (the unit was on slot 0, Jazz). */
    private val stockInfo = HashMap<Int, ByteArray>()
    private fun payloadOf(cmd: Int, slot: Int) = ByteArray(63).also { it[0] = 0x77; it[1] = cmd.toByte(); it[2] = slot.toByte() }
    private var activeInfo = ByteArray(63)
    private var mailbox = ByteArray(63)

    init {
        val lines = text.lines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
        var i = 0
        while (i < lines.size) {
            require(lines[i].startsWith("TX ") && lines[i + 1].startsWith("RX ")) { "log line ${i + 1}" }
            val tx = parse(lines[i]); val rx = parse(lines[i + 1])
            when (val cmd = tx[1].toInt() and 255) {
                FosiCodec.CMD_BAND_READ -> bands[(tx[2].toInt() and 255) to (tx[3].toInt() and 255)] = rx
                FosiCodec.CMD_SLOT_INFO -> if ((tx[2].toInt() and 255) == FosiCodec.ACTIVE_SLOT) { activeInfo = rx; activeSlot = rx[2].toInt() and 255; stockInfo[activeSlot] = rx } else slotInfo[tx[2].toInt() and 255] = rx
                else -> statics[cmd] = rx
            }
            i += 2
        }
    }

    private fun parse(line: String): ByteArray {
        val b = line.substring(3).trim().split(' ').map { it.toInt(16).toByte() }.toByteArray()
        require(b[0].toInt() == 1)
        return b.copyOfRange(1, b.size).copyOf(63)
    }

    /** The EQ switch as the unit says it. */
    var eqOn: Boolean
        get() = statics.getValue(FosiCodec.CMD_SWITCH_READ)[2].toInt() == 1
        set(v) { statics.getValue(FosiCodec.CMD_SWITCH_READ)[2] = if (v) 1 else 0 }
    fun band(slot: Int, index: Int): ByteArray = bands.getValue(slot to index)
    fun slot(slot: Int): ByteArray = slotInfo.getValue(slot)
    val active: Int get() = activeSlot

    private fun u(p: ByteArray, i: Int) = p[i].toInt() and 255

    private fun process(p: ByteArray) {
        val cmd = u(p, 1)
        val slot = u(p, 2)
        when (cmd) {
            FosiCodec.CMD_BAND_WRITE -> {
                val stored = p.copyOf().also { it[1] = FosiCodec.CMD_BAND_READ.toByte() }
                if (corrupt == slot to u(p, 3)) { val f = java.nio.ByteBuffer.wrap(stored).order(java.nio.ByteOrder.LITTLE_ENDIAN); f.putInt(5, java.lang.Float.floatToRawIntBits(Float.fromBits(f.getInt(5)) + 1f)) }
                bands[slot to u(p, 3)] = stored
                ack(p)
            }
            FosiCodec.CMD_SLOT_WRITE -> { slotInfo[slot] = p.copyOf().also { it[1] = FosiCodec.CMD_SLOT_INFO.toByte() }; ack(p) }
            FosiCodec.CMD_SELECT -> { activeSlot = slot; activeInfo = slotInfo[slot] ?: stockInfo.getOrPut(slot) { payloadOf(0x8B, slot).also { "preset $slot".toByteArray().copyInto(it, 7) } }; statics.getValue(FosiCodec.CMD_SWITCH_READ)[3] = slot.toByte(); ack(p.copyOf().also { it[2] = 0 }) }
            FosiCodec.CMD_SWITCH_WRITE -> { eqOn = slot == 1; ack(p.copyOf().also { it[2] = 0; it[3] = slot.toByte() }) }
            FosiCodec.CMD_FILTER_WRITE -> { statics.getValue(FosiCodec.CMD_FILTER_READ)[2] = slot.toByte(); ack(p) }
            FosiCodec.CMD_GAIN_WRITE -> { statics.getValue(FosiCodec.CMD_GAIN)[2] = slot.toByte(); ack(p) }
            FosiCodec.CMD_VOLUME_WRITE -> { statics.getValue(FosiCodec.CMD_VOLUME)[2] = slot.toByte(); ack(p) }
            FosiCodec.CMD_LED_WRITE -> { statics.getValue(FosiCodec.CMD_LED_READ)[3] = p[3]; ack(p) }
            FosiCodec.CMD_BAND_READ -> mailbox = bands.getValue(slot to u(p, 3))
            FosiCodec.CMD_SLOT_INFO -> mailbox = if (slot == FosiCodec.ACTIVE_SLOT) activeInfo else slotInfo.getValue(slot)
            else -> statics[cmd]?.let { mailbox = it } // a unit that does not answer leaves the previous answer in the mailbox
        }
    }

    /** The unit's answer to a write: an echo of the request (the mailbox keeps the previous answer when the unit does not answer). */
    private fun ack(p: ByteArray) { if (acks) mailbox = p.copyOf() }

    override fun guard() {}
    override fun pause(ms: Long) { pauses += ms }
    override fun log(message: String) { notes += message }
    override fun payloadSize(id: Int, kind: NativeHidReports.Kind): Int = 63
    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) = error("the DS3 session asks for an answer to every frame")
    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
        require(id == 1 && payload.size == 63)
        sent += payload.copyOf()
        if (u(payload, 1) in FosiCodec.MUTATING) mutations += payload.copyOf()
        val before = mailbox
        process(payload)
        // [stale]: the first GET after a request still shows the mailbox as it was; the transport takes the first answer its matcher accepts
        if (stale && matches(before)) return before.copyOf()
        if (!matches(mailbox)) throw IOException("Native request timed out or returned invalid state")
        return mailbox.copyOf()
    }

    companion object {
        fun resource(name: String = "fosi-ds3-read-20261211.log"): String =
            requireNotNull(SimDs3::class.java.getResourceAsStream("/bench/$name")) { name }.use { it.readBytes() }.decodeToString()
        fun descriptor(): ByteArray = resource("fosi-ds3-descriptor.hex").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    }
}
