package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.device.LinkClosedException
import io.github.chronosauros.contour.platform.bt.AndroidRfcommLink
import io.github.chronosauros.contour.platform.bt.OnDemandRfcomm
import java.io.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*

internal class TestSocket {
    val output = ByteArrayOutputStream()
    val closed = CountDownLatch(1)
    val input = PipedInputStream()
    val peer = PipedOutputStream(input)
    val link = AndroidRfcommLink(input, output, {
        closed.countDown()
        peer.close()
        input.close()
    })
}

class AndroidRfcommLinkTest {
    @Test fun android17EofWakesPendingReadAndStaysClosed() = runBlocking {
        val socket = TestSocket()
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<LinkClosedException> { socket.link.read(60_000) }
        }
        socket.peer.close()
        withTimeout(3000) { read.await() }
        assertTrue(socket.link.endedBeforeReply)
        assertFailsWith<LinkClosedException> { socket.link.read(0) }
        assertFailsWith<LinkClosedException> { socket.link.write(byteArrayOf(1)) }
        assertTrue(socket.closed.await(2, TimeUnit.SECONDS))
    }

    @Test fun gaiaBytesSilenceAndEofAfterReply() = runBlocking {
        val socket = TestSocket()
        val command = "ff010001001d000100".hexToByteArray()
        val reply = "ff010001001d800100".hexToByteArray()
        socket.link.use {
            assertNull(it.read(0))
            assertNull(it.read(10))
            it.write(command)
            assertContentEquals(command, socket.output.toByteArray())
            socket.peer.write(reply)
            socket.peer.close()
            assertContentEquals(reply, it.read(3000))
            assertFailsWith<LinkClosedException> { it.read(3000) }
            assertFalse(it.endedBeforeReply)
        }
    }

    @Test fun cancellationReleasesSocketWithoutClaimingRefusal() = runBlocking {
        val socket = TestSocket()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { socket.link.read(60_000) }
        job.cancelAndJoin()
        assertTrue(socket.closed.await(2, TimeUnit.SECONDS))
        assertFalse(socket.link.endedBeforeReply)
    }

    @Test fun cancellationWhileConnectingAbortsRegisteredSocket() = runBlocking {
        val aborted = CompletableDeferred<Unit>()
        val link = OnDemandRfcomm(this, 1000, { register ->
            register { aborted.complete(Unit) }
            awaitCancellation()
        }, { fail("Local cancellation is not a refusal") })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { link.read(0) }
        job.cancelAndJoin()
        assertTrue(aborted.isCompleted)
    }

    @Test fun cancellationAlsoInterruptsBlockedWrite() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val output = object : OutputStream() {
            override fun write(b: Int) {
                started.complete(Unit)
                check(released.await(5, TimeUnit.SECONDS))
            }
        }
        val link = AndroidRfcommLink(object : InputStream() {
            override fun read(): Int { released.await(); return -1 }
        }, output, { released.countDown() })
        val job = launch { link.write(byteArrayOf(1)) }
        withTimeout(3000) { started.await() }
        job.cancelAndJoin()
        assertEquals(0L, released.count)
    }
}
