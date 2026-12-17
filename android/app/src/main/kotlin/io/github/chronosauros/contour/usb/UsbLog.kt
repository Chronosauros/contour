package io.github.chronosauros.contour.usb

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Every TX/RX report as hex: Logcat tag [TAG] plus an in-memory ring buffer of the last [CAPACITY] lines. */
object UsbLog {
    const val TAG = "ContourUsb"
    private const val CAPACITY = 500
    private val t0 = System.nanoTime()
    internal var logcat: (String) -> Unit = {}
    private val ring = ArrayDeque<String>(CAPACITY)
    // Signal changes cheaply. Only a snapshot request or a live collector copies the ring.
    private val revision = MutableStateFlow(0L)
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    val lines: StateFlow<List<String>> = object : StateFlow<List<String>> {
        override val value: List<String> get() = synchronized(ring) { ring.toList() }
        override val replayCache: List<List<String>> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<List<String>>): Nothing =
            revision.collect { collector.emit(value) }
    }

    fun hex(b: ByteArray, n: Int = b.size): String = buildString(n * 3) {
        for (i in 0 until n) {
            if (i > 0) append(' ')
            val v = b[i].toInt() and 0xFF
            append(Character.forDigit(v shr 4, 16)).append(Character.forDigit(v and 0xF, 16))
        }
    }

    fun tx(report: ByteArray) = line("TX ${hex(report)}")
    fun rx(report: ByteArray) = line("RX ${hex(report)}")

    fun line(text: String) {
        logcat(text)
        val stamped = "%8.1f %s".format((System.nanoTime() - t0) / 1_000_000.0, text)
        synchronized(ring) {
            if (ring.size == CAPACITY) ring.removeFirst()
            ring.addLast(stamped)
            revision.value++
        }
    }
}
