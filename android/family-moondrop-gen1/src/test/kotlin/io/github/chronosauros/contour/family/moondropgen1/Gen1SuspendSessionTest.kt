package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.device.LinkTimeoutException
import kotlin.test.*

class Gen1SuspendSessionTest {
    private val dusk = loadDevice()
    private val bands = listOf(edge)
    private val planned = Gen1Codec.plan(dusk, bands)

    @Test fun descriptorRequiresBothKindsEvenWhenIdSizeMatches() = runSync {
        for (size in listOf(null, 60, 62)) {
            for (link in listOf(Gen1TestLink(input = size), Gen1TestLink(output = size))) {
                val session = Gen1SuspendSession(dusk, link)
                assertFailsWith<IllegalArgumentException> { session.proveDescriptor() }
                assertFailsWith<IllegalArgumentException> { session.read() }
                assertFailsWith<IllegalArgumentException> { session.write(bands, true) }
                assertFailsWith<IllegalArgumentException> { session.selectPreset(0, true) }
                assertFailsWith<IllegalArgumentException> { session.verifyAfterReturn(planned) }
                assertTrue(link.tx.isEmpty())
            }
        }
        Gen1SuspendSession(dusk, Gen1TestLink()).proveDescriptor()
    }

    @Test fun noGetInputOrReadOnlyMayMeansZeroMutatingTraffic() = runSync {
        val readOnlyMay = loadDevice("moondrop-may").readOnlyCopy()
        for ((model, link) in listOf(dusk to Gen1TestLink(getInput = false), readOnlyMay to Gen1TestLink())) {
            val session = Gen1SuspendSession(model, link)
            assertFailsWith<IllegalStateException> { session.write(bands, true) }
            assertFailsWith<IllegalStateException> { session.selectPreset(1, true) }
            assertFailsWith<IllegalStateException> { session.verifyAfterReturn(planned) }
            assertFailsWith<IllegalStateException> { session.writeAndVerify(bands, true) }
            assertTrue(link.tx.isEmpty())
            assertTrue(link.pauses.isEmpty())
        }
    }

    @Test fun endpointAndPreflightBeforeTraffic() = runSync {
        assertTrue(Gen1Codec.acceptsQ(dusk, 51 / 256.0))
        assertFalse(Gen1Codec.acceptsQ(dusk, 50 / 256.0))
        assertEquals(51, planned.first().meta.qRaw)
        assertEquals(-4, Gen1Codec.meta(edge.copy(gainDb = -3.5)).gainDb)
        val link = Gen1TestLink()
        val session = Gen1SuspendSession(dusk, link)
        assertFailsWith<IllegalArgumentException> { session.write(bands, false) }
        assertFailsWith<IllegalArgumentException> { session.write(listOf(edge.copy(q = 50 / 256.0)), true) }
        assertFailsWith<IllegalArgumentException> { session.write(listOf(edge.copy(q = 10.0)), true) }
        assertFailsWith<IllegalArgumentException> { session.selectPreset(1, false) }
        assertFailsWith<IllegalArgumentException> { session.selectPreset(6, true) }
        assertFailsWith<IllegalArgumentException> { session.verifyAfterReturn(emptyList()) }
        assertTrue(link.tx.isEmpty())
    }

    @Test fun retriesOnlyReadsAtMostEightTimes() = runSync {
        val link = Gen1TestLink().apply { lostReads = 8 }
        val session = Gen1SuspendSession(dusk, link)
        assertFailsWith<LinkTimeoutException> { session.write(bands, true) }
        assertEquals(8, link.tx.size)
        assertTrue(link.tx.all { it.contentEquals(Gen1Codec.presetQuery().payload) })
        assertEquals(List(7) { 400 }, link.pauses)
        link.loseMutation = true
        assertFailsWith<LinkTimeoutException> { session.write(bands, true) }
        assertEquals(8 + 10 + 1, link.tx.size)
        assertEquals(7, link.pauses.size)
    }

    @Test fun selectIsVolatileAndCorrelatesTheRead() = runSync {
        val link = Gen1TestLink().apply { lostReads = 1 }
        val session = Gen1SuspendSession(dusk, link)
        assertEquals(5, session.selectPreset(5, true))
        assertEquals(listOf(12, 400), link.pauses)
        assertEquals(3, link.tx.size)
        assertFalse(link.committed)
    }

    @Test fun pendingUntilCustomAndAllLabelsMatchOnReturn() = runSync {
        val link = Gen1TestLink()
        val sender = Gen1SuspendSession(dusk, link, guard = { assertFalse(link.committed) })
        val sent = sender.write(bands, true)
        assertTrue(sent.pending)
        assertFalse(sent.verified)
        assertNull(sent.readback)
        assertEquals(66, link.tx.size)
        assertEquals(List(55) { 6 } + 10, link.pauses)
        val result = Gen1SuspendSession(dusk, link).verifyAfterReturn(assertNotNull(sender.lastPlanned))
        assertTrue(result.verified)
        assertEquals(77, link.tx.size)
        assertEquals(12, link.pauses.last())
        assertEquals(1, link.tx.count(Gen1Codec::isRestartingCommit))
    }

    @Test fun commitAckCannotHideDroppedMetadataOrFailedRamSelection() = runSync {
        for (link in listOf(Gen1TestLink().apply { dropBand = 1 }, Gen1TestLink().apply { ignoreSelect = true })) {
            val result = Gen1SuspendSession(dusk, link).writeAndVerify(bands, true)
            assertFalse(result.verified)
            assertFalse(result.pending)
            assertContains(assertNotNull(result.reason), if (link.ignoreSelect) "preset 1" else "band 1")
            assertEquals(77, link.tx.size)
        }
    }
}
