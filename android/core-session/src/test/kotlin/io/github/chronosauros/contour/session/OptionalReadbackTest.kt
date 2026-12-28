package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropTestLink
import kotlin.test.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class OptionalReadbackTest {
    private class Silent(private val raw: ReportLink, val omit: (ByteArray) -> Boolean) : ReportLink by raw {
        var missed = 0
        override suspend fun request(
            reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
        ): ByteArray {
            if (omit(payload)) {
                missed++
                throw LinkTimeoutException("No reply to this query")
            }
            return raw.request(reportId, payload, timeoutMs, matches)
        }
    }

    private fun verified(result: VerificationResult?) = assertIs<VerificationResult.Verified>(result).state
    private fun silent(result: VerificationResult?) {
        assertEquals(NotConfirmedKind.SILENT, assertIs<VerificationResult.NotConfirmed>(result).kind)
    }

    // Reopen the same register double twice, once in the live hub and once from
    // the serialized intent captured before the first TX. Neither read can write.
    private suspend fun TestScope.returns(
        f: HubFixture, e: AttachedEndpoint, link: ReportLink, ticket: SendResult.AwaitingReturn,
        check: (VerificationResult?) -> Unit,
    ) {
        val disk = MemoryStore().apply { json = assertNotNull(f.store.json) }
        f.show()
        val back = e.copy(id = PhysicalEndpointId("return"))
        f.attach(back, link)
        check(ticket.awaitVerification())
        assertNull(f.store.read())
        f.hub.close()
        val cold = HubFixture(this, disk)
        cold.attach(back, link)
        check(cold.connected.reconciled)
        assertNull(disk.read())
        cold.hub.close()
    }

    @Test fun pj3WithoutChannelFlagsConfirmsEqAfterSaveAndRestart() = runTest { pj3WithoutFlags(false) }
    @Test fun pj3WithoutChannelFlagsConfirmsSwitchAfterSaveAndRestart() = runTest { pj3WithoutFlags(true) }

    private suspend fun TestScope.pj3WithoutFlags(setting: Boolean) {
        // The switch alone is untried on a PJ3, so only a review build writes it.
        val f = HubFixture(this, channel = if (setting) ReleaseChannel.REVIEW else ReleaseChannel.BETA)
        val e = f.usb("jcally-pj3")
        val link = pj3().apply { silentFlags = true }
        f.attach(e, link)
        val ticket = if (setting) f.setting("eq-switch", 0) else f.save()
        link.disconnected = false
        returns(f, e, link, ticket) {
            val state = verified(it)
            if (setting) assertEquals(0, state.settings["eq-switch"])
            else assertEquals(ticket.departure.expected.fingerprint, state.fingerprint)
        }
        assertEquals(1, link.tx.count { it.second == 0x53 })
        assertTrue(link.tx.count { it.first == 1 } >= 3)
    }

    @Test fun jm12NeverAnswersEitherOptionalRegister() = runTest {
        val f = HubFixture(this)
        val e = f.usb("jcally-jm12")
        val raw = KtTestLink().apply {
            silentFlags = true
            regs[0x66] = ByteArray(4) // Both possible gain channels must be zero without flags.
        }
        val link = Silent(raw) { it[0].toInt() == 0x3b }
        f.attach(e, link)
        val ticket = f.save()
        raw.disconnected = false
        returns(f, e, link, ticket) { verified(it) }
        assertEquals(3, link.missed)
    }

    @Test fun jm12MissingFlagsCannotHideBehindAnAnsweredGainRead() = runTest {
        val f = HubFixture(this)
        val e = f.usb("jcally-jm12")
        val link = KtTestLink()
        f.attach(e, link)
        val ticket = f.save()
        link.disconnected = false
        link.silentFlags = true
        returns(f, e, link, ticket, ::silent)
    }

    @Test fun ja11WithoutFirmwareConfirmsEqAfterSaveAndRestart() = runTest { ja11WithoutFirmware(false) }
    @Test fun ja11WithoutFirmwareConfirmsMicAfterReturnAndRestart() = runTest { ja11WithoutFirmware(true) }

    private suspend fun TestScope.ja11WithoutFirmware(setting: Boolean) {
        val f = HubFixture(this)
        val e = f.usb("fiio-ja11")
        val raw = f.fiio("fiio-ja11")
        val link = Silent(raw) { it[4].toInt() == 0x0b }
        f.attach(e, link)
        val ticket = if (setting) f.setting("mic") else f.save()
        returns(f, e, link, ticket) {
            val state = verified(it)
            if (setting) assertEquals(1, state.settings["mic"])
            else assertEquals(ticket.departure.expected.fingerprint, state.fingerprint)
        }
        assertEquals(3, link.missed)
        assertEquals(1, raw.writes.count { it.first == if (setting) 0x12 else 0x19 })
    }

    @Test fun ja11MissingRateIsSilentEvenWhenFirmwareStillAnswers() = runTest {
        val f = HubFixture(this)
        val e = f.usb("fiio-ja11")
        val raw = f.fiio("fiio-ja11")
        f.attach(e, raw)
        val ticket = f.save()
        returns(f, e, Silent(raw) { it[4].toInt() == 9 }, ticket, ::silent)
    }

    @Test fun ja11SilentTargetIsRequiredEvenIfNeverReadable() = runTest {
        val f = HubFixture(this)
        val e = f.usb("fiio-ja11")
        val link = Silent(f.fiio("fiio-ja11")) { it[0] == 0xbb.toByte() && it[4].toInt() == 0x12 }
        f.attach(e, link)
        returns(f, e, link, f.setting("mic"), ::silent)
    }

    @Test fun ka15WithoutFirmwareConfirmsUacAfterReturnAndRestart() = runTest {
        val f = HubFixture(this)
        val link = Silent(f.fiio()) { it[4].toInt() == 0x0b }
        f.attach(f.usb("fiio-ka15"), link)
        returns(f, f.usb("fiio-ka15", alternate = true), link, f.setting()) {
            assertEquals(1, verified(it).settings["uac"])
        }
        assertEquals(3, link.missed)
    }

    @Test fun ds3WithoutSampleFormatConfirmsEqAndColdRead() = runTest { ds3(false) }
    @Test fun ds3WithoutGameEffectConfirmsEqAndColdRead() = runTest { ds3(true) }

    private suspend fun TestScope.ds3(alternate: Boolean) {
        val f = HubFixture(this)
        val e = f.usb("fosi-audio-ds3", alternate = alternate)
        val disk = MemoryStore()
        val raw = FosiTestLink(if (alternate) 1 else 0).apply {
            onBand = { disk.json = assertNotNull(f.store.json) }
        }
        val cmd = if (alternate) 0xa5 else 0x9f
        val link = Silent(raw) { it[1].toInt() and 255 == cmd }
        f.attach(e, link)
        val initial = link.missed
        assertTrue(initial > 0)
        val result = assertIs<SendResult.Completed>(f.send.send(curve, f.slot, f.epoch, true))
        val expected = verified(result.verification).fingerprint
        assertTrue(link.missed > initial)
        f.hub.close()
        val cold = HubFixture(this, disk)
        val writes = raw.commands.count { it == 0x8d }
        cold.attach(e, link)
        assertEquals(expected, verified(cold.connected.reconciled).fingerprint)
        assertEquals(writes, raw.commands.count { it == 0x8d })
        assertNull(disk.read())
        cold.hub.close()
    }

    @Test fun ds3WithoutDacPageExtrasConfirmsSettingAndModeChange() = runTest {
        val f = HubFixture(this)
        val id = "fosi-audio-ds3"
        fun link(mode: Int) = Silent(FosiTestLink(mode)) { it[1].toInt() and 255 in setOf(0x97, 0x98, 0x9f, 0xa5) }
        f.attach(f.usb(id), link(0))
        val result = assertIs<SendResult.Completed>(f.send.writeSetting("eq-switch", 1, f.epoch, true))
        assertEquals(1, verified(result.verification).settings["eq-switch"])
        returns(f, f.usb(id, alternate = true), link(1), f.setting("usb-mode")) {
            assertEquals(1, verified(it).settings["usb-mode"])
        }
    }

    @Test fun ds3MissingLedIsSilentEvenWhenOtherPageFieldsStillAnswer() = runTest {
        val f = HubFixture(this)
        val raw = FosiTestLink()
        val link = Silent(raw) { it[1] == 0x97.toByte() && raw.eq != 0 }
        f.attach(f.usb("fosi-audio-ds3"), link)
        silent(assertIs<SendResult.Completed>(f.send.writeSetting("eq-switch", 1, f.epoch, true)).verification)
        f.hub.close()
    }

    @Test fun walkPlayWithoutMicConfirmsTheActualEqAndSettingReads() = runTest {
        val f = HubFixture(this)
        val id = "tanchjim-space-ii"
        val link = Silent(f.walk(id)) { it[1].toInt() == 2 }
        f.attach(f.usb(id), link)
        assertTrue(link.missed > 0)
        verified(assertIs<SendResult.Completed>(f.send.send(curve, f.slot, f.epoch, true)).verification)
        val setting = f.send.writeSetting("dac-filter", 3, f.epoch, true)
        assertEquals(3, verified(assertIs<SendResult.Completed>(setting).verification).settings["dac-filter"])
        f.hub.close()
    }

    @Test fun legacyIntentWithoutOptionalHistoryStillChecksTheTargetOnce() = runTest {
        val f = HubFixture(this)
        val e = f.usb("fiio-ja11")
        val raw = f.fiio("fiio-ja11")
        f.attach(e, raw)
        f.setting("mic")
        // Encode exactly the old schema, with no prior reply evidence.
        val saved = Json.parseToJsonElement(assertNotNull(f.store.json)).jsonObject
        val legacy = JsonObject(saved - "answeredOptional").toString()
        f.hub.close()
        for (command in listOf(0x0b, 0x12)) {
            val store = MemoryStore().apply { json = legacy }
            assertFalse("answeredOptional" in assertNotNull(store.json))
            val cold = HubFixture(this, store)
            cold.attach(e, Silent(raw) { it[4].toInt() == command })
            if (command == 0x0b) assertEquals(1, verified(cold.connected.reconciled).settings["mic"])
            else silent(cold.connected.reconciled)
            assertNull(store.read())
            cold.hub.close()
        }
        assertEquals(listOf(0x12 to 1), raw.writes)
    }

    @Test fun requiredSlotReadAfterSettingRebootIsSilent() = runTest {
        val f = HubFixture(this)
        val raw = f.fiio("fiio-ja11")
        val e = f.usb("fiio-ja11")
        f.attach(e, raw)
        val ticket = f.setting("mic")
        val disk = MemoryStore().apply { json = assertNotNull(f.store.json) }
        val link = Silent(raw) { it[4].toInt() == 0x16 }
        f.show()
        f.attach(e, link)
        silent(ticket.awaitVerification())
        silent(f.hub.uiState.value.verification)
        assertNull(f.store.read())
        f.hub.close()

        val cold = HubFixture(this, disk)
        cold.attach(e, link)
        assertIs<HubState.Error>(cold.state)
        silent(cold.hub.uiState.value.verification)
        assertNull(disk.read())
        assertEquals(listOf(0x12 to 1), raw.writes)
        cold.hub.close()
    }

    @Test fun silentRequiredReadAfterInPlaceWriteClearsTheOldState() = runTest {
        val f = HubFixture(this)
        val raw = f.walk()
        f.attach(f.usb("crinear-protocol-micro"), Silent(raw) { raw.sent.isNotEmpty() })
        val result = assertIs<SendResult.Completed>(f.send.send(curve, f.slot, f.epoch, true))
        silent(result.verification)
        assertEquals(result.verification, f.hub.uiState.value.verification)
        assertNull(f.connected.dacState)
        assertNull(f.store.read())
        assertEquals(1, raw.sent.count { it[1].toInt() == 1 })
        f.hub.close()
    }

    @Test fun miniFirmwareMayBeUnsupportedButCannotDisappearAfterSave() = runTest {
        for (always in listOf(true, false)) {
            val f = HubFixture(this)
            val id = "moondrop-freedsp-mini"
            val raw = MoondropTestLink(f.catalog.bind(id, ReleaseChannel.BETA) as MoondropBoundDevice, 7)
            val link = Silent(raw) { it[1].toInt() == 0x0c && (always || raw.saved) }
            f.attach(f.usb(id), link)
            val result = assertIs<SendResult.Completed>(f.send.send(curve, f.slot, f.epoch, true))
            assertTrue(raw.saved && link.missed > 0)
            if (always) verified(result.verification) else silent(result.verification)
            f.hub.close()
        }
    }

    @Test fun dawnPreGainIsPartOfTheWrittenEqEvenIfItNeverAnswered() = runTest {
        val f = HubFixture(this)
        val id = "moondrop-dawn-pro-2"
        val raw = MoondropTestLink(f.catalog.bind(id, ReleaseChannel.BETA) as MoondropBoundDevice, 7)
        val link = Silent(raw) { it[1].toInt() == 0x23 }
        f.attach(f.usb(id), link)
        silent(assertIs<SendResult.Completed>(f.send.send(curve, f.slot, f.epoch, true)).verification)
        f.hub.close()
    }
}
