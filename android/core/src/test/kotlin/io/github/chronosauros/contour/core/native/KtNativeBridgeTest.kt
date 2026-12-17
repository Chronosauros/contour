package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.*
import java.io.IOException
import kotlin.test.*

class KtNativeBridgeTest {
    private class Port : NativePort {
        override val deviceKey = "unit"
        val events = mutableListOf<String>()
        var fail: (Int, Int) -> Unit = { _, _ -> }
        override fun guard() {
            check(events.lastOrNull() != "save") { "Guard after SAVE" }
            events += "guard"
        }
        override fun pause(ms: Long) { events += "pause:$ms" }
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
            assertEquals(KtMicroCodec.SAVE, payload[4].toInt())
            events += "save"
        }
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            events += "request"
            val op = payload[4].toInt()
            val reg = payload[0].toInt()
            fail(reg, op)
            val reply = payload.copyOf()
            if (op == 0x57 || op == 0x43) reply[6] = 3
            else if (reg == 0x3b) reply[6] = 13
            assertTrue(matches(reply))
            return reply
        }
    }

    private val port = Port()
    private val session = KtMicroSession(KtFixtures.models.first(), port)

    @Test fun timeoutAndDisconnectReturnTheOriginalIoFailures() {
        for (error in listOf(IOException("Native request timed out or returned invalid state"), IOException("detached"))) {
            port.fail = { _, _ -> throw error }
            assertSame(error, assertFailsWith<IOException> { session.read() })
        }
    }

    @Test fun missingAckReportsRegisterAndRetainsCauseWithoutRetry() {
        val timeout = IOException("Native request timed out")
        port.fail = { _, op -> if (op == 0x57) throw timeout }
        val error = assertFailsWith<IOException> { session.writeSwitch(false, true) }
        assertSame(timeout, error.cause)
        assertEquals("KT write acknowledgement missing at 0x24; send stopped", error.message)
        assertEquals(15, port.events.count { it == "request" })
        assertFalse("save" in port.events)
    }

    @Test fun guardRequestsAndPauseButNeverCheckAfterDepartingSave() {
        val flow = KtMicroResetFlow(session.model)
        flow.begin(session.captureForReset(true, 10))
        session.factoryClear(flow.confirm(true))
        assertEquals(listOf("guard", "pause:3000", "guard"), port.events.takeLast(3))
        val outcome = session.writeSwitch(false, true)
        assertTrue(outcome.pending && !outcome.verified)
        assertEquals(listOf("guard", "save"), port.events.takeLast(2))
        port.events.forEachIndexed { index, event ->
            if (event == "request") {
                assertEquals("guard", port.events[index - 1])
                assertEquals("guard", port.events[index + 1])
            }
        }
    }
}
