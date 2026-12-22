package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.NativeIntegrationTest.FakePort
import io.github.chronosauros.contour.device.*
import kotlin.test.*

class WalkPlayNativeBridgeTest {
    @Test fun uacIsOptInAndPreservesTheNativeException() {
        var failure: java.io.IOException? = null
        val port = object : FakePort() {
            override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) = error("HID")
            override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray = error("HID")
            override fun classRequest(toDevice: Boolean, request: Int, value: Int, entity: Int, data: ByteArray): Int {
                assertEquals(10, entity)
                assertEquals(1, request)
                assertEquals(0x202, value)
                failure?.let { throw it }
                if (toDevice) assertEquals("80fe", data.toHexString()) else "80fe".hexToByteArray().copyInto(data)
                return 2
            }
        }
        val get = ClassRequest(0xa1, 1, 0x202, 0xa00, 2)
        assertEquals(CLASS_REQUEST_UNSUPPORTED, runNative { NativePortReportLink(port).classRequest(get) })
        assertEquals("0000", get.data.toHexString())
        val link = NativePortReportLink(port, { false }, controlInput = false, supportsUacClassRequest = true)
        assertEquals(2, runNative { link.classRequest(get) })
        assertEquals(2, runNative { link.classRequest(get.copy(requestType = 0x21)) })
        for (msg in listOf("Native request timed out", "Device removed")) {
            failure = java.io.IOException(msg)
            runNative {
                val mapped = assertFailsWith<RuntimeException> { link.classRequest(get) }
                if (msg.startsWith("Native")) assertIs<LinkTimeoutException>(mapped) else assertIs<LinkClosedException>(mapped)
                assertSame(failure, mapped.cause)
            }
            assertSame(failure, assertFailsWith<java.io.IOException> { runNative { link.classRequest(get) } })
        }
    }
}
