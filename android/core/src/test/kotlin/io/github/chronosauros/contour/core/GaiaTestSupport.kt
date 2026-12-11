package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import kotlin.test.assertEquals

/** `<t> TX|RX|NOTE <text>` lines of a BTProbe session log, kept as `gaia/<name>.txt` under the test resources (only those three kinds of line). */
internal object GaiaFixtures {
    data class Ev(val kind: String, val text: String) {
        /** The frame of a TX or RX line. */
        fun frame(): GaiaFrame = GaiaFramer().feed(bytes(text)).single()
    }

    fun bytes(hex: String): ByteArray = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun load(name: String): List<Ev> = requireNotNull(GaiaFixtures::class.java.getResourceAsStream("/gaia/$name")) { "missing fixture $name" }.use { it.readBytes() }.decodeToString()
        .lines().filter { it.isNotBlank() }.map { line ->
            val parts = line.split(" ", limit = 3)
            Ev(parts[1], parts[2])
        }

    /** The events after the first NOTE that contains [from] up to (not including) the next NOTE that contains [to]; null = to the end. */
    fun between(events: List<Ev>, from: String, to: String? = null): List<Ev> {
        val start = events.indexOfFirst { it.kind == "NOTE" && from in it.text } + 1
        require(start > 0) { "no NOTE with \"$from\"" }
        val end = if (to == null) events.size else events.drop(start).indexOfFirst { it.kind == "NOTE" && to in it.text }.let { if (it < 0) events.size else start + it }
        return events.subList(start, end)
    }

    /** The first RX events up to the first TX (what the unit sent on its own before anything was asked) and so on: just the RX lines of [events]. */
    fun rx(events: List<Ev>) = events.filter { it.kind == "RX" }
}

/** A port that records what the session writes and what it logs, and returns scripted chunks. */
internal abstract class RecordingPort : GaiaPort {
    val sent = mutableListOf<GaiaFrame>()
    val pauses = mutableListOf<Long>()
    val logs = mutableListOf<String>()
    private val sentFramer = GaiaFramer()
    protected val chunks = ArrayDeque<ByteArray>()
    /** Every frame that reached [write], decoded; the whitelist must have passed each of them. */
    protected fun record(bytes: ByteArray): List<GaiaFrame> = sentFramer.feed(bytes).also { sent += it }
    /** Puts bytes in front of the session as if the unit had sent them on its own. */
    fun inject(bytes: ByteArray) { chunks += bytes }
    override fun read(timeoutMs: Long): ByteArray? = chunks.removeFirstOrNull()
    override fun pause(ms: Long) { pauses += ms }
    override fun guard() {}
    override fun log(message: String) { logs += message }
}

/**
 * Replays a recorded session: [write] checks that the frame the session sends is the next TX of the log, then releases the RX frames of the log up to and including the reply to it (what came before
 * that reply in the log is what the unit sent on its own, or late replies of earlier requests, and arrives first). A request with no reply left in the log gets nothing, a timeout.
 * [deliver] says how released frames are cut into chunks.
 */
internal class GaiaReplayPort(events: List<GaiaFixtures.Ev>, private val deliver: (List<ByteArray>) -> List<ByteArray> = { it }) : RecordingPort() {
    private val tx = events.filter { it.kind == "TX" }.map { it.text }
    private val rx = ArrayDeque(events.filter { it.kind == "RX" }.map { it.frame() })
    private var next = 0
    val unconsumedTx: Int get() = tx.size - next
    val unreleasedRx: Int get() = rx.size

    override fun write(bytes: ByteArray) {
        val frame = record(bytes).single()
        assertEquals(tx.getOrNull(next++), frame.hex().replace(" ", ""), "TX #$next of the recording")
        val at = rx.indexOfFirst { replies(frame, it) }
        if (at < 0) return
        val released = (0..at).map { rx.removeFirst().encode() }
        chunks += deliver(released)
    }

    private fun replies(tx: GaiaFrame, rx: GaiaFrame): Boolean {
        if (rx.command != (tx.command or GaiaFrame.REPLY_BIT)) return false
        if (tx.command == GaiaCodec.GET_API_VERSION || tx.command == GaiaCodec.VERSION) return true
        val sub = tx.u(0)
        if (rx.data.size < 2 || rx.u(1) != sub) return false
        if (tx.command == GaiaCodec.WRITE) return rx.data.size == 2
        val key = tx.data.drop(1)
        val size = when (sub) { GaiaCodec.SUB_BAND -> 11; GaiaCodec.SUB_PREAMP -> 5; else -> 3 }
        return rx.data.size == size && rx.data.drop(2).take(key.size) == key
    }
}

/** One band register set as the fake unit holds it. */
internal data class GaiaReg(var gain: Int, var freq: Int, var q: Int, var type: Int)

/**
 * A stateful RETRO NANO: answers every whitelisted request in the format of the recorded replies. [beforeReply] frames go out ahead of each reply (late and unsolicited frames), [chunker] cuts the bytes it
 * sends (split and coalesced reads), [silent] makes a request go unanswered, [status] answers a request with a status other than 0.
 */
internal class GaiaFakeUnit : RecordingPort() {
    var eqOn = true
    var preset = 0xA1
    val bands = Array(3) { Array(10) { n -> GaiaReg(0, FLAT_FREQ[n], 71, 0) } }
    val preamp = IntArray(3)
    var chunker: (ByteArray) -> List<ByteArray> = { listOf(it) }
    var beforeReply: (GaiaFrame) -> List<GaiaFrame> = { emptyList() }
    var silent: (GaiaFrame) -> Boolean = { false }
    var status: (GaiaFrame) -> Int = { 0 }
    /** Changes the unit's own state while a request is handled (a write that lands wrongly). */
    var afterWrite: (GaiaFrame) -> Unit = {}
    /** Requests that arrived while an earlier reply was still unread: 0 when the session keeps one request in flight. */
    var unreadAtWrite = 0

    override fun write(bytes: ByteArray) {
        for (f in record(bytes)) {
            if (chunks.isNotEmpty()) unreadAtWrite++
            if (silent(f)) continue
            val out = beforeReply(f) + reply(f)
            chunks += chunker(out.fold(ByteArray(0)) { a, x -> a + x.encode() })
        }
    }

    private fun d(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun reply(f: GaiaFrame): GaiaFrame {
        val cmd = f.command or GaiaFrame.REPLY_BIT
        if (f.command == GaiaCodec.GET_API_VERSION) return GaiaFrame(cmd, d(0, 1, 2, 5))
        if (f.command == GaiaCodec.VERSION) return GaiaFrame(cmd, d(0, 2, 6, 7))
        val sub = f.u(0)
        val st = status(f)
        if (st != 0) return GaiaFrame(cmd, d(st, sub))
        if (f.command == GaiaCodec.WRITE) {
            when (sub) {
                GaiaCodec.SUB_EQ_SWITCH -> eqOn = f.u(1) == 1
                GaiaCodec.SUB_PRESET -> preset = f.u(1)
                GaiaCodec.SUB_BAND -> bands[f.u(1)][f.u(2)] = GaiaReg((f.u(3) shl 8 or f.u(4)).toShort().toInt(), f.u(5) shl 8 or f.u(6), f.u(7) shl 8 or f.u(8), f.u(9))
                GaiaCodec.SUB_PREAMP -> preamp[f.u(1)] = (f.u(2) shl 8 or f.u(3)).toShort().toInt()
            }
            afterWrite(f)
            return GaiaFrame(cmd, d(0, sub))
        }
        return when (sub) {
            GaiaCodec.SUB_EQ_SWITCH -> GaiaFrame(cmd, d(0, sub, if (eqOn) 1 else 0))
            GaiaCodec.SUB_PRESET -> GaiaFrame(cmd, d(0, sub, preset))
            GaiaCodec.SUB_BAND -> bands[f.u(1)][f.u(2)].let { r -> GaiaFrame(cmd, d(0, sub, f.u(1), f.u(2), r.gain ushr 8, r.gain, r.freq ushr 8, r.freq, r.q ushr 8, r.q, r.type)) }
            else -> preamp[f.u(1)].let { p -> GaiaFrame(cmd, d(0, sub, f.u(1), p ushr 8, p)) }
        }
    }

    companion object {
        val FLAT_FREQ = intArrayOf(32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
    }
}

internal fun hexOf(b: ByteArray) = b.joinToString(" ") { "%02x".format(it.toInt() and 255) }
