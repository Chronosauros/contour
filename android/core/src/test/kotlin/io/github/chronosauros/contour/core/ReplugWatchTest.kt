package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.ReplugWatch
import io.github.chronosauros.contour.core.native.FiioAirLink
import io.github.chronosauros.contour.core.native.KtMicroCatalog
import io.github.chronosauros.contour.core.native.MoondropGen1Catalog
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.withReplugResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The replug test (TestWatch, 1.9.4): what the comparison after the unplug is made with ([ReplugWatch]) and which DACs are under test ([DeviceTarget.underTest]).
 */
class ReplugWatchTest {
    @Test fun `a second send before the unplug replaces the reference, so a kept EQ is not reported lost`() {
        val w = ReplugWatch()
        assertTrue(w.onVerifiedSend("eq A", "key 1"))
        assertTrue(w.onVerifiedSend("eq B", "key 1"))
        assertEquals("eq B", w.reference)
        assertTrue(w.onDetached(sending = false))
        // the DAC comes back holding what the LAST send wrote: kept
        assertEquals(true, w.onConnectRead { ref -> ref == "eq B" })
        // the first send's EQ would have been a false EQ LOST
        val old = ReplugWatch()
        old.onVerifiedSend("eq A", "key 1")
        old.onDetached(false)
        assertEquals(false, old.onConnectRead { ref -> ref == "eq B" })
    }

    @Test fun `the verdict keeps the read after the unplug, and only a new send starts the test again`() {
        val w = ReplugWatch()
        w.onVerifiedSend("eq A", "key 1")
        assertFalse(w.unplugSeen)
        assertTrue(w.onDetached(false))
        assertTrue(w.unplugSeen)
        assertEquals(true, w.onConnectRead(read = { "after A" to null }, matches = { it == "eq A" }))
        assertEquals("after A", w.after, "what the DAC held after the unplug is kept with the verdict (up to 1.9.6-test4 it was dropped, GitHub #49)")
        assertNull(w.afterNote)
        // no second verdict without a new send and a new unplug
        assertNull(w.onConnectRead(read = { "after X" to null }, matches = { false }))
        assertFalse(w.onDetached(false))
        assertEquals("after A", w.after)
        // a read Contour cannot open: no EQ is kept, the reason is
        val r = ReplugWatch()
        r.onVerifiedSend("eq A", "key 1"); r.onDetached(false)
        assertEquals(false, r.onConnectRead(read = { null to "not an EQ Contour can open (band # type)" }, matches = { false }))
        assertNull(r.after)
        assertEquals("not an EQ Contour can open (band # type)", r.afterNote)
        // a send after the verdict (TestWatch allows it while the result is not reported with its reads) starts the test again: a fresh reference, no verdict, no read
        assertTrue(w.onVerifiedSend("eq C", "key 3"))
        assertEquals("eq C", w.reference)
        assertNull(w.verdict); assertNull(w.after); assertFalse(w.unplugSeen)
        assertTrue(w.onDetached(false))
        assertEquals(false, w.onConnectRead(read = { "after D" to null }, matches = { it == "eq A" }))
        assertEquals("after D", w.after)
    }

    @Test fun `no verdict without an unplug the app saw, and the DAC's own SAVE restart during a send is not one`() {
        val w = ReplugWatch()
        assertNull(w.onConnectRead { true })
        assertFalse(w.onDetached(false), "nothing sent yet: nothing to see")
        w.onVerifiedSend("eq A", "key 1")
        // a process that died and started again with the DAC plugged in: the key is still set, nothing is claimed
        assertNull(w.onConnectRead { false })
        // the second send of a KT Micro or a Moondrop cable ends at SAVE and the DAC leaves the bus while the send runs: not the owner's unplug
        assertFalse(w.onDetached(sending = true))
        assertFalse(w.unplugSeen)
        assertNull(w.onConnectRead { false }, "the read after the SAVE restart makes no verdict")
        assertTrue(w.onVerifiedSend("eq B", "key 2"))
        assertTrue(w.onDetached(sending = false))
        assertEquals(true, w.onConnectRead { it == "eq B" })
    }

    @Test fun `a verified send whose read-back cannot be an EQ drops the reference`() {
        val w = ReplugWatch()
        w.onVerifiedSend("eq A", "key 1")
        w.onUnusableSend()
        assertNull(w.reference)
        assertFalse(w.onDetached(false))
        assertNull(w.onConnectRead { true })
    }

    @Test fun `the DACs under test are the added ones and the known ones a tester switch has opened, nothing else`() {
        val added = AddedDac(AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x4343, "KEYX", 8)
        assertTrue(assertNotNull(DeviceTarget.forAdded(added)).underTest)
        // confirmed by a unit: never under test, whatever the other switches say
        assertFalse(DeviceTarget.FREEDSP_MINI.underTest)
        assertFalse(DeviceTarget.EPZ_TP65.underTest)
        assertFalse(DeviceTarget.KIWI_EARS_AD1.underTest)
        assertFalse(DeviceTarget.MOONDROP_CHU_II_DSP.underTest)
        assertFalse(DeviceTarget.SPACE_2.underTest)
        // confirmed by an owner's unit since 1.9.6-test4 (issue 12): the AD1 Pro writes in every build and asks nothing of its owner
        assertFalse(DeviceTarget.KIWI_EARS_AD1_PRO?.underTest ?: false)
        // the records on a template: supported, not under test - the Octave only while its shelf switch is on
        assertFalse(DeviceTarget.HI_MAX.isUnderTest(octaveShelf = true))
        assertFalse(DeviceTarget.NICEHCK_OCTAVE.isUnderTest(octaveShelf = false))
        assertTrue(DeviceTarget.NICEHCK_OCTAVE.isUnderTest(octaveShelf = true))
        assertEquals(AddedDacs.OCTAVE_SHELF_TESTER, DeviceTarget.NICEHCK_OCTAVE.underTest)
        // the records a tester switch holds open follow the switch (every switch is false in a release: then none is under test)
        assertEquals(MoondropGen1Catalog.MAY_TESTER_WRITE, DeviceTarget.MOONDROP_MAY.underTest)
        assertFalse(DeviceTarget.MOONDROP_DUSK.underTest)
        // confirmed by an owner's unit since 1.9.6-test7 (issue 56): the Air Link writes in every build and asks nothing of its owner
        assertFalse(DeviceTarget.FIIO_AIR_LINK?.underTest ?: false)
    }

    @Test fun `a report without a write test gets a skipped verify, so the result of the replug has a place in the format`() {
        val usb = UnknownReport.Usb(0x3302, 0x39C3, "Octave", null, "1.00", "HID", emptyList())
        val env = UnknownReport.Env("Google Pixel 9 Pro", "16", 36, "1.9.4", "beta")
        val payload = UnknownReport.payload(usb, env).toString()
        assertNull(Json.parseToJsonElement(payload).jsonObject["verify"], "a known DAC's report has no write test")
        for (kept in listOf(true, false)) {
            val v = requireNotNull(withReplugResult(payload, kept)).getValue("verify").jsonObject
            assertEquals("skipped", v.getValue("status").jsonPrimitive.content)
            assertEquals("true", v.getValue("replugTested").jsonPrimitive.content)
            assertEquals(kept.toString(), v.getValue("persistedAfterReplug").jsonPrimitive.content)
        }
    }
}
