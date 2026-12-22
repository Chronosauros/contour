package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.device.*

/** One deadline covers every fragment and unsolicited packet following a request. */
internal class GaiaPortPacketLink(private val port: GaiaPort, private val nowMs: () -> Long) : PacketLink {
    override val maxPacket = GaiaFrame.HEADER + GaiaFrame.MAX_DATA
    private var started = 0L

    override suspend fun write(bytes: ByteArray) {
        port.write(bytes)
        started = nowMs()
    }

    override suspend fun read(timeoutMs: Int): ByteArray? {
        if (timeoutMs == 0) return port.read(0)
        val remaining = timeoutMs - (nowMs() - started)
        return if (remaining <= 0) null else port.read(remaining)
    }

    override suspend fun pause(ms: Int) = port.pause(ms.toLong())
}
