@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.FiioTestLink
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*

/** The first read leaves out what nobody waits for. Every gesture, sound and unplug goes before the rest. */
class BackgroundReadsTest {
    private val ka15 = "fiio-ka15"
    private val melody = "snowsky-melody"
    private fun user(index: Int) = SlotRef(index, SlotKind.USER)

    /** Stops the DAC at the [at]th request that [on] matches, until [release]. */
    private class Paced(val raw: FiioTestLink, val on: (FiioTestLink, Int) -> Boolean) : ReportLink by raw {
        var gate = CompletableDeferred<Unit>()
        var reached = false
        override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                     matches: (ByteArray) -> Boolean): ByteArray {
            if (on(raw, payload[4].toInt() and 255)) {
                reached = true
                gate.await()
            }
            return raw.request(reportId, payload, timeoutMs, matches)
        }
    }

    private fun FiioTestLink.selects() = writes.filter { it.first == 22 }.map { it.second }
    /** Nothing but slot selections reached the DAC. */
    private fun FiioTestLink.onlySelected() = writes.all { it.first == 22 }
    // The test DAC calls every bank FLAT. Another name would fail the send.
    private suspend fun HubFixture.send(slot: Int) = send.send(curve.copy(name = "FLAT"), user(slot), epoch, true)

    @Test fun theEqIsReadyBeforeTheSettings() = runTest {
        val quiet = MutableStateFlow(false)
        val f = HubFixture(this, quiet = quiet)
        val link = f.fiio()
        val paced = Paced(link) { _, cmd -> cmd == 7 || cmd == 2 }
        f.attach(f.usb(ka15), paced)
        assertTrue(paced.reached)
        assertNull(f.hub.uiState.value.busy)
        assertTrue(f.read.settingsUnread && f.read.settings.isEmpty())
        assertEquals(setOf(7, 8, 9), f.read.slotNames.keys)
        assertTrue(f.hub.uiState.value.capabilities!!.canWrite)
        val revision = f.hub.uiState.value.readRevision
        paced.gate.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.read.settingsUnread)
        assertTrue(f.read.settings.isNotEmpty())
        assertEquals(revision, f.hub.uiState.value.readRevision)
        assertTrue(link.writes.isEmpty())
    }

    @Test fun aSendBetweenTheTwoPartsGoesFirst() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(false))
        val link = f.fiio()
        var settings = 0
        val paced = Paced(link) { _, cmd -> cmd !in setOf(21, 22, 23, 24, 25, 48) && ++settings == 3 }
        f.attach(f.usb(ka15), paced)
        assertTrue(paced.reached)
        val before = f.read
        val sent = async { f.send(7) }
        runCurrent()
        assertFalse(sent.isCompleted)
        paced.gate.complete(Unit)
        advanceUntilIdle()
        assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(sent.await()).verification)
        assertNotEquals(before.fingerprint, f.read.fingerprint)
        assertEquals(user(7), f.slot)
        // The query in progress was the last one before the send. The settings follow after it.
        val eq = setOf(21, 22, 23, 24, 48)
        val firstWrite = link.events.indexOfFirst { it.startsWith("set") }
        assertEquals(3, link.events.take(firstWrite).count { it.substring(4).toInt() !in eq })
    }

    @Test fun aCompletedReadStillMatchesWhatTheScreenCompares() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(false))
        val paced = Paced(f.fiio()) { _, cmd -> cmd == 7 || cmd == 2 }
        f.attach(f.usb(ka15), paced)
        val shown = f.read
        val own = curve.copy(bands = shown.bands, preampDb = shown.preampDb)
        // Not even while the settings are on their way.
        val early = async { f.hub.matches(shown, listOf(own, curve), f.epoch) }
        runCurrent()
        assertTrue(early.isCompleted)
        assertEquals(listOf(true, false), early.await())
        paced.gate.complete(Unit)
        advanceUntilIdle()
        assertNotEquals(shown, f.read)
        assertEquals(listOf(true, false), f.hub.matches(shown, listOf(own, curve), f.epoch))
    }

    @Test fun unknownBanksAreReadInSilenceAndTheDacReturns() = runTest {
        val quiet = MutableStateFlow(false)
        val f = HubFixture(this, quiet = quiet)
        val link = f.fiio()
        f.attach(f.usb(ka15), link)
        advanceUntilIdle()
        assertTrue(link.writes.isEmpty())
        assertEquals(setOf(7), f.hub.uiState.value.slotMemory.keys)
        val playing = f.read
        quiet.value = true
        advanceUntilIdle()
        assertEquals(listOf(8, 9, 7), link.selects())
        assertTrue(link.onlySelected())
        assertSame(playing, f.read)
        assertEquals(setOf(7, 8, 9), f.hub.uiState.value.slotMemory.keys)
        assertEquals(setOf(7, 8, 9), f.ledger.read(ka15, "usb-hid")?.fingerprints?.keys)
        assertNull(f.ledger.read(ka15, "usb-hid")?.visit)
        assertNull(f.hub.uiState.value.failure)

        // Known banks are never visited again, on this connection or the next.
        f.show()
        link.writes.clear()
        f.attach(f.usb(ka15), link)
        advanceUntilIdle()
        assertTrue(link.writes.isEmpty())
        assertEquals(setOf(7, 8, 9), f.hub.uiState.value.slotMemory.keys)
    }

    @Test fun soundEndsTheVisitBetweenTwoExchanges() = runTest {
        val quiet = MutableStateFlow(true)
        val f = HubFixture(this, quiet = quiet)
        val link = f.fiio()
        val paced = Paced(link) { dac, cmd -> dac.active == 8 && cmd == 21 }
        f.attach(f.usb(ka15), paced)
        assertTrue(paced.reached)
        assertEquals(SlotScanState.Reading(8), f.hub.uiState.value.scan)
        assertEquals(7, f.ledger.read(ka15, "usb-hid")?.visit?.returnTo)
        quiet.value = false
        val asked = link.events.size
        paced.gate.complete(Unit)
        runCurrent()
        assertEquals(7, link.active)
        assertEquals(listOf("get 21", "set 22", "get 22"), link.events.drop(asked).take(3))
        assertEquals(setOf(7), f.hub.uiState.value.slotMemory.keys)
        assertIsNot<SlotScanState.Reading>(f.hub.uiState.value.scan)
        quiet.value = true
        advanceUntilIdle()
        assertEquals(listOf(8, 7, 8, 9, 7), link.selects())
        assertEquals(setOf(7, 8, 9), f.hub.uiState.value.slotMemory.keys)
    }

    @Test fun anIdenticalSendDuringAVisitIsNotCalledSafeWhileAway() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(true))
        val link = f.fiio()
        val paced = Paced(link) { dac, cmd -> dac.active == 9 && cmd == 21 }
        f.attach(f.usb(ka15), paced)
        assertTrue(paced.reached)
        val same = curve.copy(bands = f.read.bands, preampDb = f.read.preampDb)
        val sent = async { f.send.send(same, user(7), f.epoch, true) }
        runCurrent()
        assertFalse(sent.isCompleted)
        paced.gate.complete(Unit)
        advanceUntilIdle()
        assertIs<SendResult.SkippedIdentical>(sent.await())
        assertEquals(7, link.active)
        assertTrue(link.onlySelected())
    }

    @Test fun aSendOfWhatTheLastReadHoldsReadsAgainAndStopsOnAnotherSlot() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb(ka15), link)
        val same = curve.copy(bands = f.read.bands, preampDb = f.read.preampDb)
        link.events.clear()
        assertIs<SendResult.SkippedIdentical>(f.send.send(same, user(7), f.epoch, true))
        assertTrue(link.events.isNotEmpty() && link.events.none { it.startsWith("set") }, "${link.events}")
        // Another app moved the DAC to USER2: nobody asked for a write there.
        link.active = 8
        val refused = assertFailsWith<WriteRefusedException> { f.send.send(same, user(7), f.epoch, true) }
        assertEquals(WriteRefusalCode.SLOT_MISMATCH, refused.code)
        assertTrue(link.writes.isEmpty())
        assertEquals(user(8), f.slot)
        assertNull(f.store.read())
    }

    @Test fun aTapOnTheSettingTheDacHoldsReadsTheSettingsAndKeepsTheSlot() = runTest {
        val f = HubFixture(this)
        val link = f.fiio(melody).apply { active = 161 }
        f.attach(f.usb(melody), link)
        val row = f.hub.uiState.value.capabilities!!.settings.first {
            it.writable && !it.quietAudioRequired && !it.spec.reconnectsAfterWrite && f.read.settings[it.spec.id] != null
        }.spec.id
        val shown = f.read.settings.getValue(row)
        // A SnowSky may answer 7 to 9 for a USER bank: a new read of its EQ would lose the number, and with it every setting.
        link.active = 9
        link.events.clear()
        assertIs<SendResult.SkippedIdentical>(f.hub.settings.write(row, shown, f.epoch, true))
        assertTrue(link.events.isNotEmpty() && link.events.none { it.startsWith("set") || it == "get 21" }, "${link.events}")
        assertTrue(link.writes.isEmpty())
        assertEquals(user(161), f.slot)
    }

    @Test fun aTapDuringAVisitWins() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(true))
        val link = f.fiio(melody)
        val paced = Paced(link) { dac, cmd -> dac.active == 161 && cmd == 21 }
        f.attach(f.usb(melody), paced)
        assertTrue(paced.reached)
        val tap = async { f.hub.slots.selectSlot(user(162), f.epoch, true) }
        runCurrent()
        paced.gate.complete(Unit)
        runCurrent()
        assertIs<VerificationResult.Verified>(tap.await())
        assertEquals(user(162), f.slot)
        advanceUntilIdle()
        assertEquals(162, link.active)
        assertEquals(setOf(160, 161, 162), f.hub.uiState.value.slotMemory.keys)
        assertTrue(link.onlySelected())
    }

    @Test fun anUnplugDuringAVisitIsPutRightOnTheNextPlug() = runTest {
        val quiet = MutableStateFlow(true)
        val f = HubFixture(this, quiet = quiet)
        val link = f.fiio()
        val paced = Paced(link) { dac, cmd -> dac.active == 8 && cmd == 21 }
        f.attach(f.usb(ka15), paced)
        assertTrue(paced.reached)
        f.show()
        assertEquals(8, link.active)
        assertIs<SlotScanState.Idle>(f.hub.uiState.value.scan)
        assertTrue(f.hub.uiState.value.slotMemory.isEmpty())
        // Music plays now. The DAC still goes back at once, before anything is shown.
        quiet.value = false
        link.writes.clear()
        f.attach(f.usb(ka15, "again"), link)
        advanceUntilIdle()
        assertEquals(user(7), f.slot)
        assertEquals(listOf(7), link.selects())
        assertTrue(link.onlySelected())
        assertNull(f.ledger.read(ka15, "usb-hid")?.visit)
        f.show()
        link.writes.clear()
        f.attach(f.usb(ka15, "third"), link)
        advanceUntilIdle()
        assertTrue(link.writes.isEmpty())
    }

    @Test fun anotherChoiceAfterTheUnplugStays() = runTest {
        val quiet = MutableStateFlow(true)
        val f = HubFixture(this, quiet = quiet)
        val link = f.fiio()
        val paced = Paced(link) { dac, cmd -> dac.active == 8 && cmd == 21 }
        f.attach(f.usb(ka15), paced)
        f.show()
        quiet.value = false
        link.writes.clear()
        link.active = 0 // Jazz, picked on the DAC itself
        f.attach(f.usb(ka15, "again"), link)
        advanceUntilIdle()
        assertEquals(SlotKind.STOCK, f.slot.kind)
        assertTrue(link.writes.isEmpty())
    }

    @Test fun aFactoryBankIsNeverLeft() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(true))
        val link = f.fiio().apply { active = 0 }
        f.attach(f.usb(ka15), link)
        advanceUntilIdle()
        assertTrue(link.writes.isEmpty())
        assertFalse(f.read.settingsUnread)
    }

    @Test fun anUnnumberedSnowSkyBankIsFoundByItsEq() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(true))
        val link = f.fiio(melody)
        // Three different banks, 161 plays.
        for ((slot, gain) in listOf(160 to 10, 161 to 20, 162 to 30)) {
            link.active = slot
            link.send(7, ReportKind.OUTPUT, byteArrayOf(-86, 10, 0, 0, 21, 8, 0, 0, gain.toByte(), 3, -24, 0, 100, 0, 0, -18))
        }
        link.writes.clear()
        link.active = 161
        f.attach(f.usb(melody), unnumbered(link))
        advanceUntilIdle()
        assertEquals(user(161), f.slot)
        assertFalse(f.read.slotInferred)
        assertEquals(161, link.active)
        assertEquals(setOf(160, 161, 162), f.hub.uiState.value.slotMemory.keys)
        assertTrue(link.onlySelected())
        assertTrue(f.hub.uiState.value.capabilities!!.canWrite)
        assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(f.send(161)).verification)
    }

    /** A cold SnowSky answers the first slot query with 9 instead of its number. */
    private fun unnumbered(link: FiioTestLink) = object : ReportLink by link {
        private var first = true
        override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                     matches: (ByteArray) -> Boolean): ByteArray {
            if (first && payload[4].toInt() == 22) {
                first = false
                return byteArrayOf(-69, 11, 0, 0, 22, 1, 9, 0, -18).also { assertTrue(matches(it)) }
            }
            return link.request(reportId, payload, timeoutMs, matches)
        }
    }

    @Test fun twoEqualBanksOfAKnownDacAreNotSweptAgain() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(true))
        val link = f.fiio(melody) // every bank is flat
        f.attach(f.usb(melody), link)
        advanceUntilIdle()
        assertEquals(setOf(160, 161, 162), f.hub.uiState.value.slotMemory.keys)
        f.show()
        link.writes.clear()
        link.active = 162
        f.attach(f.usb(melody, "again"), unnumbered(link))
        advanceUntilIdle()
        // One look at a bank with the same EQ and the selection that settles on it.
        assertEquals(listOf(160, 160), link.selects())
        assertEquals(user(160), f.slot)
    }

    @Test fun aBankChangedElsewhereIsStillFound() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(true))
        val link = f.fiio(melody)
        f.attach(f.usb(melody), link)
        advanceUntilIdle()
        f.show()
        // FiiO's own app wrote 162 in the meantime.
        link.active = 162
        link.send(7, ReportKind.OUTPUT, byteArrayOf(-86, 10, 0, 0, 21, 8, 0, 0, 40, 3, -24, 0, 100, 0, 0, -18))
        link.writes.clear()
        f.attach(f.usb(melody, "again"), unnumbered(link))
        advanceUntilIdle()
        assertEquals(user(162), f.slot)
        assertEquals(162, link.active)
        assertTrue(link.onlySelected())
    }

    @Test fun aSilentBankIsSkippedWithoutAnyMessage() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(true))
        val link = f.fiio()
        f.attach(f.usb(ka15), object : ReportLink by link {
            override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                         matches: (ByteArray) -> Boolean): ByteArray {
                if (link.active == 8 && payload[4].toInt() == 21) throw LinkTimeoutException("silent")
                return link.request(reportId, payload, timeoutMs, matches)
            }
        })
        advanceUntilIdle()
        assertEquals(7, link.active)
        assertEquals(user(7), f.slot)
        assertNull(f.hub.uiState.value.failure)
        assertNull(f.hub.uiState.value.busy)
        assertEquals(setOf(7), f.hub.uiState.value.slotMemory.keys)
    }

    @Test fun anInterruptedWriteIsComparedWithACompleteRead() = runTest {
        val store = MemoryStore()
        val f = HubFixture(this, store, quiet = MutableStateFlow(false))
        val link = f.fiio()
        f.attach(f.usb(ka15), link)
        advanceUntilIdle()
        PendingWriteJournal(store, f.clock).begin(requireNotNull(f.hub.connection),
            ExpectedState(7, WriteGuard.settingFingerprint("filter", 0)), null, "filter", 0)
        f.show()
        f.attach(f.usb(ka15), link)
        val verdict = f.hub.uiState.value.verification
        assertFalse(f.read.settingsUnread)
        assertNotNull(verdict)
        assertTrue(verdict !is VerificationResult.NotConfirmed || verdict.reason != "Setting unavailable")
    }

    @Test fun withoutAPlaybackSignalNothingChanges() = runTest {
        val f = HubFixture(this)
        val link = f.fiio()
        f.attach(f.usb(ka15), link)
        advanceUntilIdle()
        assertFalse(f.read.settingsUnread)
        assertTrue(link.writes.isEmpty())
        assertTrue(f.hub.uiState.value.slotMemory.isEmpty())
        assertNull(f.ledger.read(ka15, "usb-hid"))
    }

    @Test fun aRememberedBankKnowsItsProfile() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(true))
        f.attach(f.usb(ka15), f.fiio())
        advanceUntilIdle()
        assertIs<VerificationResult.Verified>(assertIs<SendResult.Completed>(f.send(7)).verification)
        f.hub.slots.selectSlot(user(8), f.epoch, true)
        advanceUntilIdle()
        assertEquals(listOf(true, false), f.hub.slots.matchesRemembered(7,
            listOf(curve, curve.copy(preampDb = -5.0)), f.epoch))
        assertEquals(listOf(false), f.hub.slots.matchesRemembered(8, listOf(curve), f.epoch))
        assertEquals(listOf(1000.0 to -3.0), f.hub.uiState.value.slotMemory.getValue(7).bands
            .filter { it.gainDb != 0.0 }.map { it.freqHz to it.gainDb })
    }

    @Test fun bluetoothReadsBanksByNumberWhileMusicPlays() = runTest {
        val f = HubFixture(this, quiet = MutableStateFlow(false))
        val raw = SessionReplayMatrixTest.RetroRegisters()
        var mutations = 0
        val wire = object : PacketLink by raw {
            override suspend fun write(bytes: ByteArray) {
                if (bytes[6] == 4.toByte() && bytes[7] == 0x13.toByte()) mutations++
                raw.write(bytes)
            }
        }
        val endpoint = AttachedEndpoint(PhysicalEndpointId("bt"), TransportKind.BT_RFCOMM, true,
            name = "RETRO NANO", sdpUuid = "00001101-0000-1000-8000-00805f9b34fb")
        f.map(endpoint, DeviceLink.BtRfcomm(wire))
        f.show(endpoint)
        advanceUntilIdle()
        assertEquals(setOf(160, 161, 162), f.hub.uiState.value.slotMemory.keys)
        assertEquals(user(160), f.slot)
        assertEquals(0, mutations)
        assertIsNot<SlotScanState.Reading>(f.hub.uiState.value.scan)
    }
}
