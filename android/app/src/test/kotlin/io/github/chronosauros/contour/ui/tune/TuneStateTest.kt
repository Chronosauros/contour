package io.github.chronosauros.contour.ui.tune

import io.github.chronosauros.contour.model.Link
import io.github.chronosauros.contour.ui.tune.HoldAction.*
import io.github.chronosauros.contour.ui.tune.TuneButton.*
import kotlin.test.*

class TuneStateTest {
    private val user = TuneTarget(Link.CONNECTED, readOnly = false, slotPicker = true,
        playingSlot = 7, chosenSlot = 7, destinationSlot = 7)
    private val factory = user.copy(playingSlot = null, chosenSlot = null, destinationSlot = null)
    private val custom = factory.copy(slotPicker = false, destinationSlot = 0)
    private val edited = TunePlayback(user, matchesRead = false, chosenMatches = false, busy = false)
    private val playing = edited.copy(matchesRead = true, chosenMatches = true)
    private val ready = SendStatus(verifyingSave = false, sending = false, transferring = false, reading = false,
        scanning = false, hasRead = true, failed = false, viaBluetooth = false, preset = null)
    private val permission = edited.copy(target = custom.copy(link = Link.NEEDS_PERMISSION))
    private val issues = listOf("gain", "bands")

    @Test fun buttonAndTouchBySessionState() {
        data class Case(
            val playback: TunePlayback, val status: SendStatus, val button: TuneButton,
            val touch: HoldAction, val problems: List<String> = emptyList(),
        )
        val preset = ready.copy(preset = "Bank")
        val cases = listOf(
            Case(permission, ready.copy(verifyingSave = true, sending = true), TapToConnect, CONNECT),
            Case(playing, ready.copy(verifyingSave = true), Saving, WAIT),
            Case(edited, ready.copy(sending = true), Saving, WAIT),
            Case(permission, ready.copy(transferring = true), Saving, WAIT),
            Case(permission, ready.copy(transferring = true, reading = true), Reading, WAIT),
            Case(edited, ready.copy(sending = true, transferring = true, reading = true), Saving, WAIT),
            Case(permission, ready.copy(hasRead = false), TapToConnect, CONNECT),
            Case(edited.copy(target = custom.copy(link = Link.NO_DAC)), ready.copy(hasRead = false), NoDac, CONNECT),
            Case(edited.copy(target = factory.copy(readOnly = true)), preset, ReadOnly(issues), REJECT, issues),
            Case(edited.copy(target = factory), preset, ChooseSlot, REJECT),
            Case(edited.copy(target = user.copy(destinationSlot = null)), ready, ChooseSlot, REJECT),
            Case(edited.copy(target = user.copy(chosenSlot = null)), ready, ChooseSlot, REJECT),
            Case(edited.copy(target = custom), preset, Preset("Bank", false), PRESETS, issues),
            Case(edited.copy(target = custom, matchesRead = true), preset, Preset("Bank", true), PRESETS),
            Case(edited, ready.copy(hasRead = false), TapToRead, CONNECT, issues),
            Case(playing, ready.copy(failed = true), Blocked(issues), REJECT, issues),
            Case(playing, ready.copy(failed = true), Failed, HOLD),
            Case(playing, ready, OnDac(viaBluetooth = false), HOLD),
            Case(playing, ready.copy(viaBluetooth = true), OnDac(viaBluetooth = true), HOLD),
            Case(playing.copy(busy = true), ready, Send, REJECT),
            Case(playing.copy(busy = true), ready.copy(scanning = true), Send, REJECT),
            Case(edited, ready, Send, HOLD),
        )
        for (c in cases) {
            val result = tuneButton(c.playback, c.status, c.problems)
            assertEquals(c.button, result, c.toString())
            assertEquals(c.touch, result.touch(c.playback.busy, c.playback.target.link == Link.NEEDS_PERMISSION), c.toString())
        }
    }

    @Test fun readOnlyNeverStartsAHoldEvenWithAnUnsentEditOrFailure() {
        for (p in listOf(playing, edited)) for (s in listOf(ready, ready.copy(failed = true), ready.copy(preset = "Bank"))) {
            val button = tuneButton(p.copy(target = user.copy(readOnly = true)), s, emptyList())
            assertIs<ReadOnly>(button)
            assertEquals(REJECT, button.touch(busy = false, tapToConnect = false))
        }
    }

    @Test fun touchUsesLiveBusyAndPermissionAtFingerDown() {
        assertEquals(REJECT, Send.touch(busy = true, tapToConnect = false))
        assertEquals(REJECT, Failed.touch(busy = true, tapToConnect = false))
        assertEquals(CONNECT, TapToConnect.touch(busy = true, tapToConnect = true))
        assertEquals(PRESETS, Preset("Bank", false).touch(busy = true, tapToConnect = false))
        assertEquals(WAIT, Saving.touch(busy = true, tapToConnect = false))
    }

    @Test fun anEditOrASlotNumberAloneCannotShowOnDac() {
        for (p in listOf(edited, edited.copy(target = user.copy(chosenSlot = 8)), edited.copy(busy = true))) {
            assertFalse(p.onDac)
            assertFalse(p.highlightSlot)
            assertEquals(Send, tuneButton(p, ready, emptyList()))
            assertEquals("EQ", p.title("EQ", "Local", null))
        }
        assertFalse(playing.copy(target = user.copy(link = Link.NO_DAC)).onDac)
    }

    @Test fun markerAndTitleFollowPlaybackEvenWhenTheButtonIsBusy() {
        assertTrue(playing.onDac)
        assertTrue(playing.highlightSlot)
        assertEquals("Local", playing.title("EQ", "Local", "Opened"))
        assertEquals("EQ", playing.title("EQ", null, "Opened"))
        assertEquals("Opened", edited.title("EQ", "Local", "Opened"))
        assertTrue(playing.copy(busy = true).onDac)
        // The EQ is on the DAC, but the button must not say that it is safe to unplug.
        assertEquals(OnDac(viaBluetooth = false, away = true), tuneButton(playing, ready.copy(scanning = true), emptyList()))
    }

    @Test fun aPlayingPresetNeverColoursTheDestinationOrAsksToUnplug() {
        // The pill marks the remembered USER slot while a factory preset with the same curve plays.
        val away = edited.copy(target = user.copy(playingSlot = null, playingPreset = 0), matchesRead = true)
        assertFalse(away.highlightSlot)
        assertTrue(away.onDac)
        assertEquals(Send, tuneButton(away, ready, emptyList()))
        // The pill on the preset itself: no destination, and the curve it shows is highlighted.
        val on = edited.copy(target = factory.copy(playingPreset = 0, chosenSlot = 0),
            matchesRead = true, chosenMatches = true)
        assertTrue(on.highlightSlot)
        assertEquals(ChooseSlot, tuneButton(on, ready, emptyList()))
    }

    @Test fun aReadOnlyDacShowsTheReasonOnlyWhenUac2WouldEndIt() {
        val readOnly = custom.copy(readOnly = true)
        assertFalse(readOnly.showIssue)
        assertTrue(readOnly.copy(needsUac2 = true).showIssue)
        assertFalse(readOnly.copy(needsUac2 = true, link = Link.NO_DAC).showIssue)
    }

    @Test fun publishedPresetCanMatchWithoutAUserSlotAndItsNameAloneIsInsufficient() {
        val bank = edited.copy(target = custom)
        assertFalse(bank.onDac)
        assertTrue(bank.copy(matchesRead = true).onDac)
        assertEquals("Bank", bank.copy(matchesRead = true).title("Bank", null, null))
        assertEquals(Send, tuneButton(bank, ready, emptyList()))
    }

    @Test fun slotMatchRequiresASelectionAndActiveDestinationOrTransfer() {
        val held = edited.copy(chosenMatches = true)
        assertTrue(held.onDac)
        assertFalse(held.copy(target = factory).onDac)
        val pending = held.copy(target = user.copy(playingSlot = null))
        assertTrue(pending.highlightSlot)
        assertFalse(pending.onDac)
        assertTrue(pending.copy(busy = true).onDac)
    }

    @Test fun preflightAndBlockedLineRespectTheSlotPromptAndReadOnly() {
        assertTrue(user.showSlots)
        assertTrue(user.checkIssues)
        assertTrue(user.showIssue)
        assertFalse(factory.checkIssues)
        assertFalse(factory.showIssue)
        assertTrue(factory.copy(readOnly = true).checkIssues)
        assertFalse(factory.copy(readOnly = true).showIssue)
        assertFalse(custom.showSlots)
        assertTrue(custom.checkIssues)
        assertFalse(permission.target.checkIssues)
        assertFalse(permission.target.showSlots)
    }
}
