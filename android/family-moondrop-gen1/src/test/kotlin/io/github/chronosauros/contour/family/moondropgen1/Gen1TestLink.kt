package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.device.*
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.*

internal fun runSync(block: suspend () -> Unit) {
    var done: Result<Unit>? = null
    block.startCoroutine(object : Continuation<Unit> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) { done = result }
    })
    checkNotNull(done).getOrThrow()
}

internal fun loadDevice(id: String = "moondrop-dusk"): Gen1BoundDevice {
    val json = requireNotNull(MoondropGen1FamilyDriver.javaClass.getResource("/$id.json")).readText()
    return MoondropGen1FamilyDriver.bind(RecordV2Loader.load(json, id))
}

internal fun Gen1BoundDevice.readOnlyCopy(): Gen1BoundDevice {
    val route = record.transports.single().copy(readOnly = true)
    return MoondropGen1FamilyDriver.bind(record.copy(transports = listOf(route)))
}

internal val edge = Band("edge", FilterType.HIGH_SHELF, 20.0, 12.0, 0.2)

/** In-memory unit for fault injection only. The real wire captures run in :bench. */
internal class Gen1TestLink(
    input: Int? = 61,
    output: Int? = 61,
    getInput: Boolean = true,
) : ReportLink {
    override val capabilities = LinkCapabilities(getInput, false, mapOf(1 to 61)) { id, kind ->
        if (id != 1) null else when (kind) {
            ReportKind.INPUT -> input
            ReportKind.OUTPUT -> output
            ReportKind.FEATURE -> null
        }
    }
    val tx = mutableListOf<ByteArray>()
    val pauses = mutableListOf<Int>()
    var active = 1
    var lostReads = 0
    var loseMutation = false
    var ignoreSelect = false
    var dropBand = 0
    var committed = false
    var beforeCommit: () -> Unit = {}
    private val metadata = List(9) { i ->
        Gen1Codec.payload(0xdd, 0x81, 5, i + 1, (i + 1) * 500, 256, 0, 0)
    }

    override suspend fun request(
        reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
    ): ByteArray {
        assertEquals(1, reportId)
        assertEquals(61, payload.size)
        assertEquals(200, timeoutMs)
        tx += payload.copyOf()
        val cmd = payload[3].toInt() and 255
        val read = payload[4].toInt() == 1
        if (read && lostReads-- > 0 || !read && loseMutation) throw LinkTimeoutException("silent")
        val code = Gen1Codec.dword(payload, 10)
        val index = Gen1Codec.dword(payload, 14)
        val reply = when {
            cmd == 0x5a && read -> Gen1Codec.payload(cmd, 0x81, cmd, active)
            cmd == 0xdd && read -> metadata[code - 1]
            else -> {
                when {
                    cmd == 0x5a -> if (!ignoreSelect) active = index
                    code == 0 -> if (index != dropBand) payload.copyInto(metadata[index - 1], 17, 17, 33)
                    code == 255 -> {
                        beforeCommit()
                        committed = true
                        active = 1
                    }
                }
                payload.copyOf().also { it[4] = 0x80.toByte() }
            }
        }
        assertTrue(matches(reply))
        return reply.copyOf()
    }

    override suspend fun pause(ms: Int) { pauses += ms }
    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) = error("No send")
    override suspend fun getReport(reportId: Int, kind: ReportKind) = error("Use request")
}
