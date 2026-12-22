package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.NativeIntegrationTest.FakePort
import kotlin.test.*

class Gen1NativeBridgeTest {
    @Test fun departingCommitUsesOnlyTheAdapterDelayAfterItsAck() {
        val port = object : FakePort() {
            override fun payloadSize(id: Int, kind: NativeHidReports.Kind) = 61
            override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) = error("Expected request")
            override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
                guard()
                val reply = payload.copyOf()
                reply[4] = (reply[4].toInt() or 0x80).toByte()
                if (payload[3] == 0xdd.toByte()) payload.copyInto(reply, 13, 9, 13)
                return finishedRequest(reply, matches)
            }
        }
        assertFalse(NativePortReportLink(port).capabilities.supportsGetInputReport)
        port.detachAfterRequest = 66
        val delays = mutableListOf<Long>()
        val session = MoondropGen1Session(Gen1Fixtures.duskSp, port) { delays += it }
        assertTrue(session.write(emptyList(), explicitHold = true).pending)
        assertFalse(port.live)
        assertEquals(66, port.requests)
        assertEquals(List(55) { "pause:6" }, port.events)
        assertEquals(listOf(10L), delays)
    }
}
