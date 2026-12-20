@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.session.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

internal class AppSessionWiringTest : AppSessionFixture() {
    @Test fun interruptedSendNeedsANewReadAndClearsOnVerification() = wiring {
        start("micro")
        val profile = model.create(listOf(Band("peak", FilterType.PEAK, 450.0, -2.0, 1.0)), -2.0)
        beforeSend = {
            app.simulate(TransportKind.USB_HID, emptyList())
            awaitCancellation()
        }
        device.sender.send(profile)
        flush()
        assertNull(device.snapshot)
        assertNotNull(device.interruptedSend)
        assertFalse(device.interruptedReadAgain)
        device.sender.send(profile)
        assertEquals(UiText.res(R.string.reason_no_dac), device.sender.failure)
        beforeSend = {}
        link!!.attach(app)
        flush()
        assertNotNull(device.snapshot)
        assertNotNull(device.interruptedSend)
        assertTrue(device.interruptedReadAgain)
        device.sender.send(profile)
        advanceTimeBy(301)
        flush()
        assertIs<VerificationResult.Verified>(device.state.verification)
        assertNull(device.interruptedSend)
        assertFalse(device.interruptedReadAgain)
    }

    @Test fun equalReadInSameEpochStillCountsOnlyAfterRead() = wiring {
        start("micro")
        val epoch = device.connectionEpoch
        device.interrupted(UiText.res(R.string.failure_generic), device.state.readRevision)
        device.present()
        assertFalse(device.interruptedReadAgain)
        device.read()
        flush()
        assertEquals(epoch, device.connectionEpoch)
        assertTrue(device.interruptedReadAgain)
        device.dismissInterruptedSend()
        assertNull(device.interruptedSend)
        assertFalse(device.interruptedReadAgain)
    }

    @Test fun firstReadSendAndRamExitShareTheProcessSession() = wiring {
        start("micro", loaded = false)
        val epoch = assertNotNull(device.connected).epoch
        model.load()
        flush()
        val p = assertNotNull(model.current)
        assertTrue(device.sender.isOnDac(p), "initial read ${p.name}, ${device.error}")
        assertTrue(p.id in device.sender.onDacIds)
        val before = tx
        val b = p.bands.first()
        model.setBand(0, b.copy(gainDb = if (b.gainDb == -2.0) -1.0 else -2.0))
        flush()
        val edited = assertNotNull(model.current)
        assertFalse(device.sender.isOnDac(edited))
        assertEquals(before, tx)
        device.sender.send(edited)
        flush()
        advanceTimeBy(301)
        flush()
        assertEquals(epoch, device.connectionEpoch)
        assertIs<VerificationResult.Verified>(device.state.verification, "error ${device.state.failure} busy ${device.busy}")
        assertTrue(tx > before)
        assertTrue(device.sender.isOnDac(edited))
        assertTrue(p.id in device.sender.onDacIds)
        assertEquals(p.id, model.lastSentId)
        assertTrue(device.sender.canAb(edited))
        device.sender.toggleAb(edited)
        flush()
        assertTrue(device.sender.bypassed)
        assertIs<VerificationResult.UnverifiedTempRam>(device.state.verification)
        device.sender.leaveAb()
        flush()
        assertEquals(AbState.Idle, device.state.ab)
        assertNull(device.sender.abRestoreFailure)
        device.sender.toggleAb(edited)
        device.sender.onStop()
        flush()
        assertEquals(AbState.Idle, device.state.ab)
        assertNull(device.sender.abRestoreFailure)
        assertNull(app.stores.journal.read())
    }

    @Test fun slotAndSettingsRebootVerifyOnce() = wiring {
        start("ds3")
        val first = assertNotNull(device.connected)
        val slot = device.pickerSlots.first()
        device.editor.tapSlot(slot, first.epoch - 1)
        flush()
        assertEquals(0, sends)
        device.editor.tapSlot(slot, first.epoch)
        flush()
        assertEquals(slot, device.playingSlot, "select ${device.error}")
        assertTrue(device.localNames)
        val profile = model.create(listOf(Band("peak", FilterType.PEAK, 450.0, -2.0, 1.0)), -2.0, name = "Bass")
        device.sender.send(profile)
        flush()
        advanceTimeBy(301)
        flush()
        assertTrue(device.sender.isOnDac(profile), "error ${device.sender.failure}")
        assertEquals("Bass", device.slotName(slot))
        assertEquals("Bass", app.stores.ledger.read(first.unit.recordId, first.unit.routeId)?.names?.get(slot))
        val count = sends
        var result: SettingWriteOutcome? = null
        device.settings.writeSetting("usb-mode", 1, confirmed = true) { result = it }
        advanceTimeBy(299)
        assertEquals(count, sends)
        advanceTimeBy(2)
        flush()
        assertIs<HubState.AwaitingReturn>(device.state.hub)
        val after = sends
        assertTrue(after > count)
        assertNotNull(app.stores.journal.read())
        advanceTimeBy(150)
        flush()
        assertTrue(device.connectionEpoch > first.epoch)
        assertEquals(SettingWriteOutcome.Verified, result)
        assertEquals(1, device.settings.values["usb-mode"]?.value)
        assertEquals(after, sends)
        assertNull(app.stores.journal.read())
    }

    @Test fun permissionAndAmbiguousDoNotOpenOrTransmit() = wiring {
        start(null)
        val id = catalog.record("crinear-protocol-micro").transports.single().usb!!
        val a = AttachedEndpoint(PhysicalEndpointId("a"), TransportKind.USB_HID, false,
            id.vid, id.pid, id.productName)
        app.simulate(a.transport, listOf(a))
        flush()
        assertIs<HubState.NeedsPermission>(device.state.hub)
        var requested: AttachedEndpoint? = null
        device.onPermission = { requested = it }
        device.connect()
        assertEquals(a, requested)
        val yes = a.copy(permitted = true)
        app.simulate(a.transport, listOf(yes, yes.copy(id = PhysicalEndpointId("b"))))
        flush()
        assertIs<HubState.Ambiguous>(device.state.hub)
        device.connect()
        assertTrue(device.picking)
        assertNull(device.destinationSlot())
        device.sender.send(assertNotNull(model.current))
        flush()
        assertEquals(0, opens)
        assertEquals(0, tx)
    }

    @Test fun onlyConfirmedResetStepsMutateAndRestore() = wiring {
        start("melody")
        val epoch = device.connectionEpoch
        assertTrue(device.reset.enabled)
        device.reset.ask()
        assertEquals(ResetUi.Confirm, device.reset.ui)
        device.reset.confirm()
        flush()
        assertEquals(ResetUi.Captured, device.reset.ui)
        assertIs<ResetState.Captured>(device.state.reset)
        assertNotNull(app.stores.backups.read(device.record!!.id))
        assertEquals(epoch, device.connectionEpoch)
        device.reset.confirm()
        flush()
        assertEquals(ResetUi.Running(ResetUi.Step.REPLUG), device.reset.ui)
        advanceTimeBy(121)
        flush()
        assertEquals(ResetUi.Running(ResetUi.Step.REPLUG), device.reset.ui)
        device.reset.replug(assertNotNull(device.reset.returned))
        flush()
        assertIs<ResetUi.Result>(device.reset.ui)
        assertTrue(device.connectionEpoch > epoch)
        device.reset.restore()
        flush()
        assertIs<ResetUi.Restored>(device.reset.ui)
        assertIs<ResetState.Restored>(device.state.reset)
    }

    @Test fun partialRestoreNeverClaimsSuccess() = wiring {
        start("ka15")
        device.reset.ask()
        device.reset.confirm()
        flush()
        device.reset.confirm()
        flush()
        advanceTimeBy(121)
        flush()
        assertEquals(ResetUi.Running(ResetUi.Step.REPLUG), device.reset.ui)
        device.reset.replug(assertNotNull(device.reset.returned))
        flush()
        assertIs<ResetUi.Result>(device.reset.ui)
        // USB AUDIO is writable. The final switch must be confirmed on a new connection.
        noReturn = true
        device.reset.restore()
        flush()
        val wait = assertIs<HubState.AwaitingReturn>(device.state.hub)
        advanceTimeBy(wait.departure.withinMs.toLong())
        flush()
        val restored = assertIs<ResetUi.Restored>(device.reset.ui)
        assertFalse(restored.ok)
        assertTrue(restored.lines.last().startsWith("USB AUDIO: NOT restored: "))
        assertIs<ResetState.Invalidated>(device.state.reset)
        assertNotNull(link).attach(app)
        flush()
        assertEquals(restored, device.reset.ui)
        // The partial report stays visible, but the session cannot confirm the backup.
        assertIs<ResetState.Invalidated>(device.state.reset)
        assertNotNull(device.snapshot)
    }

    @Test fun publishedFirmwarePresetOpensWithoutTreatingItAsASendTarget() = wiring {
        start("dusk")
        val p = assertNotNull(model.current)
        assertNotNull(device.sender.presetFoot(p))
        assertTrue(device.snapshot!!.raw.bands.isEmpty())
        assertEquals(listOf(1400.0, 5400.0, 14000.0), p.bands.map { it.freqHz })
        assertEquals("DUSK-Default", p.name)
        assertTrue(device.sender.isOnDac(p))
        assertNull(device.playingSlot)
        val index = assertNotNull(device.destinationSlot())
        val changed = model.create(listOf(Band("peak", FilterType.PEAK, 1000.0, -3.0, 1.0)), null)
        assertNull(device.sender.presetFoot(changed))
        device.sender.send(changed)
        flush()
        advanceTimeBy(400)
        flush()
        assertIs<VerificationResult.Verified>(device.state.verification, "failure ${device.error} ${device.sender.failure}")
        assertEquals(index, device.playingSlot)
        assertTrue(device.sender.isOnDac(changed))
    }

    @Test fun nameEchoAndReadbackReachTheSlotRow() = wiring {
        start("ka15")
        val slot = assertNotNull(device.playingSlot)
        assertTrue(device.canRenameSlot(slot))
        device.renameSlot(slot, "TONE")
        flush()
        assertIs<VerificationResult.Verified>(device.state.verification, "error ${device.state.failure} busy ${device.busy}")
        assertEquals("TONE", device.slotName(slot))
    }

    @Test fun volumeTrimCoalescesBeforeResendingTheVerifiedProfile() = wiring {
        start("micro")
        val source = assertNotNull(model.current)
        val before = assertNotNull(device.snapshot)
        var dropped = false
        var result: SettingWriteOutcome? = null
        device.settings.writeSetting("max-volume", -6, onDropped = { dropped = true }) { fail() }
        flush()
        val cut = if (before.trim == -3) -2 else -3
        device.settings.writeSetting("max-volume", cut) { result = it }
        advanceTimeBy(299)
        assertEquals(before.trim, device.trims.of(before.target))
        assertTrue(dropped)
        advanceTimeBy(2)
        flush()
        assertEquals(SettingWriteOutcome.Verified, result)
        assertEquals(cut, device.trims.of(before.target))
        assertTrue(device.sender.isOnDac(source))
        assertEquals(source, model.current)
    }

    @Test fun simplifiedReceiptMatchesOnlyTheOriginalCurve() = wiring {
        start("micro")
        val n = device.caps!!.bandCount
        val profile = model.create(List(n + 2) {
            Band("b$it", FilterType.PEAK, 200.0 + it * 300, -1.5, 1.0)
        }, -2.0)
        device.sender.send(profile)
        flush()
        advanceTimeBy(301)
        flush()
        assertTrue(device.sender.isOnDac(profile), "failure ${device.sender.failure}")
        assertTrue(assertNotNull(device.sender.simplifiedOnDac(profile)).bands.size <= n)
        assertEquals(n + 2, model.current!!.bands.size)
        val before = tx
        model.setBand(0, profile.bands.first().copy(gainDb = 1.0))
        flush()
        assertFalse(device.sender.isOnDac(model.current!!))
        assertNull(device.sender.simplifiedOnDac(model.current!!))
        assertEquals(before, tx)
    }

    @Test fun activePassFilterBlocksRamComparison() = wiring {
        start("micro")
        val p = model.create(listOf(Band("pass", FilterType.HIGH_PASS, 100.0, 0.0, 0.7)), -2.0)
        device.sender.send(p)
        flush()
        advanceTimeBy(301)
        flush()
        assertTrue(device.sender.isOnDac(p), "failure ${device.sender.failure}")
        assertFalse(device.sender.canAb(p))
        val before = tx
        device.sender.toggleAb(p)
        flush()
        assertEquals(before, tx)
        assertEquals(AbState.Idle, device.state.ab)
    }

    @Test fun queuedVolumeCannotFollowAnotherEnumeration() = wiring {
        start("micro")
        val epoch = device.connectionEpoch
        val before = sends
        device.settings.writeSetting("max-volume", -7) { assertNull(it) }
        flush()
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
        link!!.attach(app)
        flush()
        assertTrue(device.connectionEpoch > epoch)
        advanceTimeBy(301)
        flush()
        assertEquals(before, sends)
        assertFalse(device.settings.pending)
    }

    @Test fun testerWatchNeedsAnObservedReplugAfterVerification() = wiring {
        start("octave")
        assertTrue(device.requiresWatch)
        val p = model.create(listOf(Band("peak", FilterType.PEAK, 900.0, -2.0, 1.0)), -2.0)
        device.sender.send(p)
        flush()
        advanceTimeBy(300)
        flush()
        assertEquals(TesterWatchState.AwaitingReplugCheck(false), device.state.testerWatch)
        app.simulate(TransportKind.USB_HID, emptyList())
        flush()
        assertEquals(TesterWatchState.AwaitingReplugCheck(true), device.state.testerWatch)
        link!!.attach(app)
        flush()
        assertEquals(TesterWatchState.ConfirmedAfterReplug, device.state.testerWatch)
    }

    @Test fun simulatedCatalogEndpointsReachTheRealHub() = wiring {
        val failed = mutableListOf<String>()
        for (name in listOf("micro", "max", "trn", "ka15", "k13", "melody", "tinya", "dawn",
                "freedsp", "allegro", "ad1pro", "airlink", "dusk", "may", "echo", "ember", "ds3-uac1")) {
            start(name)
            if (device.snapshot == null) failed += "$name ${device.state.hub} ${device.state.failure}"
            app.dispose()
        }
        assertEquals(emptyList(), failed)
    }
}
