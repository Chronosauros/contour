package io.github.chronosauros.contour.platform.bt

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.blockingIo
import io.github.chronosauros.contour.session.OpenedLink
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** One physical socket. An EOF closes the queue with a cause, after any already received bytes. */
internal class AndroidRfcommLink(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeSocket: () -> Unit,
    private val current: () -> Boolean = { true },
) : PacketLink, AutoCloseable {
    private val queue = Channel<ByteArray>(128)
    private val closed = AtomicBoolean()
    @Volatile private var received = false
    @Volatile var endedBeforeReply = false
        private set
    override val maxPacket = 1024

    init {
        Thread({
            val buffer = ByteArray(maxPacket)
            try {
                while (!closed.get()) {
                    val count = input.read(buffer)
                    if (count < 0) break // Android 17 can signal EOF without throwing IOException.
                    if (count > 0) {
                        received = true
                        if (!queue.trySend(buffer.copyOf(count)).isSuccess) break
                    }
                }
            } catch (_: Exception) {
                // A local close also wakes the reader. Only the first termination counts.
            } finally {
                finish(remote = true)
            }
        }, "contour-bt-read").apply { isDaemon = true; start() }
    }

    private fun finish(remote: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        endedBeforeReply = remote && !received
        queue.close(LinkClosedException("RFCOMM channel ended"))
        runCatching(closeSocket)
    }

    override fun close() = finish(remote = false)

    private fun checkCurrent() {
        if (!current()) {
            close()
            throw LinkClosedException("Bluetooth output changed")
        }
    }

    override suspend fun write(bytes: ByteArray) {
        try {
            Dispatchers.IO.asExecutor().blockingIo(::close) {
                checkCurrent()
                if (closed.get()) throw LinkClosedException("RFCOMM closed")
                output.write(bytes)
                output.flush()
            }
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (_: Exception) {
            finish(remote = true)
            throw LinkClosedException("RFCOMM write failed")
        }
    }

    override suspend fun read(timeoutMs: Int): ByteArray? = cancellable {
        val result = if (timeoutMs <= 0) queue.tryReceive()
            else withTimeoutOrNull(timeoutMs.toLong()) { queue.receiveCatching() }
        result?.exceptionOrNull()?.let { throw it }
        result?.getOrNull() ?: if (closed.get()) throw LinkClosedException("RFCOMM closed") else null
    }

    override suspend fun pause(ms: Int) = cancellable {
        delay(ms.toLong())
        if (closed.get()) throw LinkClosedException("RFCOMM closed")
    }

    private suspend fun <T> cancellable(action: suspend () -> T): T = try {
        currentCoroutineContext().ensureActive()
        checkCurrent()
        action().also { checkCurrent() }
    } catch (e: CancellationException) {
        close()
        throw e
    }
}

/** DeviceHub keeps this logical link for one enumeration. Only an idle close allows
 * another socket on it. Never replay a failed request on a freshly connected socket. */
internal class OnDemandRfcomm(
    private val scope: CoroutineScope,
    private val idleMs: Int,
    private val connect: suspend (register: (() -> Unit) -> Unit) -> AndroidRfcommLink,
    private val refused: () -> Unit,
) : PacketLink, OpenedLink {
    override val link = DeviceLink.BtRfcomm(this)
    override val maxPacket = 1024
    private var socket: AndroidRfcommLink? = null
    private var abort: (() -> Unit)? = null
    private var idle: Job? = null
    private var closed = false

    private fun ensureOpen() {
        if (closed) throw LinkClosedException("Bluetooth session ended")
    }

    @Synchronized
    override fun close() {
        closed = true
        idle?.cancel()
        abort?.invoke()
        abort = null
        socket?.close()
        socket = null
    }

    private suspend fun acquire(): AndroidRfcommLink {
        synchronized(this) {
            ensureOpen()
            idle?.cancel()
            socket?.let { return it }
        }
        val opened = connect { cancel ->
            synchronized(this) {
                if (closed) cancel() else abort = cancel
                ensureOpen()
            }
        }
        synchronized(this) {
            abort = null
            if (closed) opened.close()
            ensureOpen()
            socket = opened
        }
        return opened
    }

    @Synchronized
    override fun onOperationFinished() {
        val channel = socket ?: return
        idle?.cancel()
        idle = scope.launch {
            delay(idleMs.toLong())
            synchronized(this@OnDemandRfcomm) {
                if (isActive && socket === channel) {
                    if (channel.endedBeforeReply) {
                        refused()
                        closed = true
                    }
                    channel.close()
                    socket = null
                }
            }
        }
    }

    private suspend fun <T> useSocket(action: suspend (AndroidRfcommLink) -> T): T {
        try {
            val result = action(acquire())
            synchronized(this) { ensureOpen() }
            return result
        } catch (e: Exception) {
            if (synchronized(this) { socket?.endedBeforeReply == true }) refused()
            close()
            throw e
        }
    }

    override suspend fun write(bytes: ByteArray) = useSocket { it.write(bytes) }
    override suspend fun read(timeoutMs: Int) = useSocket { it.read(timeoutMs) }
    override suspend fun pause(ms: Int) = useSocket { it.pause(ms) }
}
