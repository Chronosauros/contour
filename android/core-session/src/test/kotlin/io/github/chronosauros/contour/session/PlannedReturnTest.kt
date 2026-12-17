@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec
import io.github.chronosauros.contour.family.moondropgen1.Gen1TestLink
import kotlin.test.*
import kotlinx.coroutines.test.*

class PlannedReturnTest {
    @Test fun ka15DetachAndReturnInsideFirstSetAndBackAgain() = runTest {
        val f = HubFixture(this)
        val primary = f.usb("fiio-ka15").copy(serial = "local-only")
        val alternate = f.usb("fiio-ka15", "second", true).copy(serial = primary.serial)
        val link = f.fiio()
        assertEquals(0x2972 to 0x104, primary.vid to primary.pid)
        assertEquals(0x2972 to 0x103, alternate.vid to alternate.pid)
        f.map(alternate, DeviceLink.UsbHid(link))
        f.attach(primary, object : ReportLink by link {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                if (payload.first() != 0xaa.toByte()) return link.request(reportId, payload, timeoutMs, matches)
                assertTrue(link.writes.isEmpty())
                assertIs<HubState.AwaitingReturn>(f.state)
                val entry = assertNotNull(f.store.read())
                assertEquals(PendingKind.SETTING, entry.kind)
                assertEquals("uac", entry.settingId)
                assertEquals(1, entry.settingValue)
                assertFalse(f.store.json!!.contains("local-only"))
                val reply = link.request(reportId, payload, timeoutMs, matches)
                // Both observations beat the driver's return from send().
                f.hub.onEndpointsChanged(emptyList())
                f.hub.onEndpointsChanged(listOf(alternate))
                assertEquals(1, f.opens.size)
                return reply
            }
        })
        val epoch = f.epoch
        val ticket = f.setting()
        assertIs<VerificationResult.Verified>(ticket.awaitVerification())
        assertEquals(epoch + 1, f.epoch)
        assertEquals(1, f.read.settings["uac"])
        assertEquals(listOf(primary.id), f.closes)
        assertNull(f.store.read())
        val back = f.setting(value = 0)
        f.show()
        assertIs<HubState.AwaitingReturn>(f.state)
        f.attach(primary, link)
        assertIs<VerificationResult.Verified>(back.awaitVerification())
        assertEquals(epoch + 2, f.epoch)
        assertEquals(listOf(32 to 1, 32 to 0), link.writes)
    }

    @Test fun ds3Rebinds32And8BandBanksInBothDirections() = runTest {
        val f = HubFixture(this)
        val main = f.usb("fosi-audio-ds3")
        val alt = f.usb("fosi-audio-ds3", "game", true)
        assertEquals(0x152a to 0x889b, main.vid to main.pid)
        assertEquals(0x20b1 to 0x80d5, alt.vid to alt.pid)
        val links = listOf(FosiTestLink(), FosiTestLink(1))
        f.attach(main, links[0])
        val first = f.epoch
        for (mode in listOf(1, 0)) {
            val previous = links[1 - mode]
            previous.onLeave = { assertIs<HubState.AwaitingReturn>(f.state) }
            val ticket = f.setting("usb-mode", mode)
            assertEquals(0x9b, previous.commands.last())
            f.show()
            assertNotNull(f.store.read())
            val next = links[mode]
            next.commands.clear()
            f.attach(if (mode == 1) alt else main, next)
            assertIs<VerificationResult.Verified>(ticket.awaitVerification())
            assertEquals(first + (2 - mode), f.epoch)
            assertEquals(mode, f.read.settings["usb-mode"])
            assertEquals(if (mode == 1) "usb-hid-uac1" else "usb-hid", f.read.unit.routeId)
            assertEquals(if (mode == 1) 8 else 32, next.commands.count { it == 0x8e })
            assertFalse(f.read.readOnly)
            assertNull(f.store.read())
        }
    }

    @Test fun ja11MicMustReadTheNewValueAfterPermission() = runTest {
        val f = HubFixture(this)
        val endpoint = f.usb("fiio-ja11")
        val link = f.fiio("fiio-ja11")
        f.attach(endpoint, link)
        val epoch = f.epoch
        val ticket = f.setting("mic")
        f.show()
        val denied = endpoint.copy(permitted = false)
        f.show(denied)
        assertEquals(denied, assertIs<HubState.AwaitingReturn>(f.state).needsPermission)
        assertEquals(1, f.opens.size)
        f.show(endpoint)
        assertIs<VerificationResult.Verified>(ticket.awaitVerification())
        assertEquals(epoch + 1, f.epoch)
        assertEquals(listOf(18 to 1), link.writes)
    }

    @Test fun ja11SaveVerifiesOrReportsRegisterDrift() = runTest {
        for (mismatch in listOf(false, true)) {
            val f = HubFixture(this)
            val link = f.fiio("fiio-ja11")
            val original = f.usb("fiio-ja11")
            f.attach(original, link)
            val start = f.epoch
            val ticket = f.save()
            assertEquals(25, link.writes.last().first)
            assertIs<HubState.AwaitingReturn>(f.state)
            f.show()
            link.drift = if (mismatch) 2 else 1 // The FiiO verifier knows the one-step Q tolerance.
            f.show(original)
            assertOutcome(f, ticket, start, mismatch)
            assertEquals(1, link.writes.count { it.first == 25 })
        }
    }

    @Test fun jm12Save53ComparesFreshRegisters() = runTest { ktSave("jcally-jm12") }
    @Test fun betaPj3Save53ComparesFreshRegisters() = runTest { ktSave("jcally-pj3") }

    private suspend fun TestScope.ktSave(id: String) {
        for (mismatch in listOf(false, true)) {
            val f = HubFixture(this)
            val link = if (id == "jcally-pj3") pj3() else KtTestLink()
            val original = f.usb(id)
            f.attach(original, link)
            val start = f.epoch
            link.beforeSave = {
                val wait = assertIs<HubState.AwaitingReturn>(f.state)
                assertEquals(wait.departure.expected.fingerprint, f.store.read()?.expectedFingerprint)
            }
            val ticket = f.save()
            assertTrue(link.disconnected)
            assertNotNull(f.store.read())
            f.show()
            link.disconnected = false
            if (mismatch) {
                val index = if (id == "jcally-pj3") 0x35 else 0x26
                link.regs.getValue(index)[0] = 1
            }
            val end = link.tx.size
            f.attach(f.usb(id, "return"), link)
            assertOutcome(f, ticket, start, mismatch)
            assertEquals(1, link.tx.count { it.second == 0x53 })
            assertTrue(link.tx.drop(end).all { it.second == 0x52 })
        }
    }

    @Test fun duskGuardSelectsCustomBeforeReadingAndNeverRepeatsCommit() = runTest {
        for (mismatch in listOf(false, true)) {
            val f = HubFixture(this)
            val link = Gen1TestLink().apply { if (mismatch) dropBand = 1 }
            val original = f.usb("moondrop-dusk")
            f.attach(original, link)
            val start = f.epoch
            link.beforeCommit = { assertIs<HubState.AwaitingReturn>(f.state) }
            val ticket = f.save(SlotRef(0, SlotKind.USER))
            assertTrue(link.committed)
            assertEquals(1, link.active)
            f.show()
            val after = link.tx.size
            f.show(original)
            assertOutcome(f, ticket, start, mismatch)
            assertEquals(0, link.active)
            assertEquals(0x5a, link.tx[after][3].toInt())
            assertEquals(1, link.tx.count(Gen1Codec::isRestartingCommit))
            assertEquals(11, link.tx.size - after)
        }
    }

    private suspend fun assertOutcome(f: HubFixture, ticket: SendResult.AwaitingReturn, epoch: Long, mismatch: Boolean) {
        val result = ticket.awaitVerification()
        if (mismatch) assertIs<VerificationResult.Mismatch>(result) else assertIs<VerificationResult.Verified>(result)
        assertEquals(epoch + 1, f.epoch)
        assertEquals(result.readBack(), f.read)
        assertNull(f.store.read())
    }
}
