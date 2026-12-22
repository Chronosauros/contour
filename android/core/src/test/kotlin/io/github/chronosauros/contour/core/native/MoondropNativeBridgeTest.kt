package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import kotlin.test.*

/** Only a native reply timeout is retryable. Preserve the actual detach exception. */
class MoondropNativeBridgeTest {
    private class Port : NativePort {
        override val deviceKey = "test"
        override fun payloadSize(id: Int, kind: NativeHidReports.Kind) = 63
        override fun guard() = Unit
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) = error("Unexpected mutation")
        val gaps = mutableListOf<Long>()
        override fun pause(ms: Long) { gaps += ms }
        val requests = mutableListOf<String>()
        val detached = java.io.IOException("Detached")
        var detach = false

        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            requests += payload.toHexString()
            if (detach) throw detached
            throw java.io.IOException("Native request timed out")
        }
    }

    @Test fun firmwareRetriesOnlyNativeTimeouts() {
        val port = Port()
        val session = MoondropSession(MoonFixtures.dawnPro2, port)
        assertFailsWith<java.io.IOException> { session.readFirmware() }
        assertEquals(List(8) { "800c" }, port.requests)
        assertEquals(List(7) { 400L }, port.gaps)
        port.detach = true
        assertSame(port.detached, assertFailsWith<java.io.IOException> { session.readFirmware() })
        assertEquals(9, port.requests.size)
        assertEquals(7, port.gaps.size)
    }

    @Test fun miniDetachIsNeverTreatedAsAnUnansweredBand() {
        val port = Port().also { it.detach = true }
        val session = MoondropSession(MoonFixtures.freedspMini, port)
        assertSame(port.detached, assertFailsWith<java.io.IOException> { session.readMini() })
        assertEquals(listOf("800c0100"), port.requests)
        assertTrue(port.gaps.isEmpty())
    }
}
