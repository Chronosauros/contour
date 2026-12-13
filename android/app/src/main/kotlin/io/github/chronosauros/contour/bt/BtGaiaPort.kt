package io.github.chronosauros.contour.bt

import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import io.github.chronosauros.contour.core.native.GaiaPort
import io.github.chronosauros.contour.usb.UsbLog
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The [GaiaPort] of an open RFCOMM socket. A reader thread moves what arrives into a queue, so [read] can time out (a blocking socket read cannot); [write] is write plus flush. A link that
 * fails ends in [failure]: the next [read], [write] or [guard] throws it, which is how a session learns the unit went away. Every GAIA TX and RX line the session logs goes to [UsbLog]
 * (logcat tag [UsbLog.TAG]), next to the HID frames of a USB DAC.
 */
class BtGaiaPort(private val socket: BluetoothSocket) : GaiaPort, Closeable {
    private val input = socket.inputStream
    private val output = socket.outputStream
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var closing = false
    /** Why the link ended, or null while it is up. */
    @Volatile var failure: IOException? = null
        private set
    /** The session guard of the operation in progress (the controller's: throws once the connection it started on is gone). */
    @Volatile var guardFn: () -> Unit = {}
    /** The unit has sent at least one byte on this channel. A channel it ends before that is the RETRO NANO refusing control ([endedBeforeReply]). */
    @Volatile var received = false
        private set
    /** When `connect()` returned (elapsedRealtime), for the "held" time of the close line. */
    val openedAt: Long = SystemClock.elapsedRealtime()

    // The queue is unbounded, so offer() never blocks and never throws; put() threw InterruptedException on close and took the app down (phone run 07.12.2026). The reader must never
    // throw: closing the socket ends its blocking read with an IOException, which is the normal way out.
    private val reader = Thread({
        val buffer = ByteArray(1024)
        try {
            while (true) {
                val n = input.read(buffer)
                if (n < 0) throw IOException("Bluetooth channel closed by the unit")
                if (n > 0) { received = true; queue.offer(buffer.copyOf(n)) }
            }
        } catch (e: Throwable) {
            if (!closing) { failure = e as? IOException ?: IOException(e); UsbLog.line("bt: link ended: ${e.message}") }
        } finally {
            queue.offer(END)
        }
    }, "contour-bt-read").apply { isDaemon = true; start() }

    val isOpen: Boolean get() = !closing && failure == null

    /**
     * The unit accepted the channel and ended it before sending a single byte, and Contour did not close it: the RETRO NANO refuses control. Seen on 11.12.2026 (run
     * 2026-12-11-snowsky-retro-nano-bt-snoop) after the phone's Bluetooth went off while a GAIA channel was open, from Contour and from FiiO Control alike: the unit answers every later connect
     * with a DISC 16 ms after it, until it is switched off.
     */
    val endedBeforeReply: Boolean get() = !closing && failure != null && !received

    override fun write(bytes: ByteArray) {
        failure?.let { throw it }
        try { output.write(bytes); output.flush() } catch (e: IOException) { failure = failure ?: e; throw e }
    }

    override fun read(timeoutMs: Long): ByteArray? {
        val chunk = if (timeoutMs <= 0) queue.poll() else queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        if (chunk === END) {
            queue.offer(END) // every later read says the same
            throw failure ?: IOException("Bluetooth channel closed")
        }
        return chunk
    }

    override fun pause(ms: Long) { guard(); Thread.sleep(ms); guard() }

    override fun guard() {
        guardFn()
        failure?.let { throw it }
    }

    override fun log(message: String) = UsbLog.line(message)

    override fun close() {
        if (closing) return
        closing = true
        runCatching { socket.close() } // ends the reader's blocking read; no interrupt (see the reader)
    }

    private companion object {
        /** Put in the queue when the reader ends. */
        val END = ByteArray(0)
    }
}
