@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.ui.tune.*
import kotlin.test.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy

/**
 * Guard of the release promise: every DAC in the catalogue takes an EQ, the whole way through the app. Plug in, read, open a
 * profile, HOLD TO SEND, write, read back, ON DAC. For each model and each USB identity.
 *
 * 1.9.12 (6e5ac102, release channel) let all of these profiles through on all 29 DACs. [blockedIn1912] has its only refusals.
 * A DAC that ends READ ONLY, or a button that says HOLD TO SEND and then fails, is a regression here.
 */
internal class CatalogSendTest : AppSessionFixture() {
    private fun peak(hz: Double, db: Double, q: Double) = Band("p$hz", FilterType.PEAK, hz, db, q)
    private val cuts = listOf(peak(200.0, -3.0, 1.0), peak(3000.0, -2.0, 1.5))
    private val boosts = listOf(peak(60.0, 5.0, 0.7), peak(900.0, -2.0, 1.0), peak(5054.0, 4.0, 3.45))
    private val shelves = listOf(Band("low", FilterType.LOW_SHELF, 105.0, 5.0, 0.7), peak(3000.0, 4.0, 1.5),
        Band("high", FilterType.HIGH_SHELF, 9500.0, 3.0, 0.7))

    /** AUTO, a preamp set by hand and an AutoEQ import with its Preamp line. */
    private val profiles = listOf(cuts to null, cuts to -3.0, boosts to null, boosts to -6.0, boosts to 0.0,
        shelves to null, shelves to -6.0)

    /** The TP65's preamp is never written, so 1.9.12 asked for 0 dB there. The shelves with AUTO go out since 24.12.2026: the bass boost as a high shelf cut, which needs no preamp. */
    private fun blockedIn1912(id: String, bands: List<Band>, preamp: Double?) =
        id == "epz-tp65" && (preamp ?: if (bands === boosts) -1.0 else 0.0) != 0.0

    private fun button(p: Profile) = tuneButton(tunePlayback(p, device, device.sender),
        sendStatus(p, device, device.sender), device.sendIssues(p))

    /** The channel people get. A record still in the Beta is sent to there. */
    private fun TestScope.plugIn(name: String) {
        channel = if (catalog.record(name.removeSuffix("-alt")).stage == Stage.STABLE) ReleaseChannel.RELEASE else ReleaseChannel.BETA
        Proven.releaseChannel = channel
        start(name)
    }

    // Keep every band register from a verified send. Change only the bytes an older host or
    // an interrupted send could have left, including on the read immediately before writing.
    private fun TestScope.repair(id: String, db: Double, change: (ByteArray) -> Unit) {
        plugIn(id)
        val p = model.create(listOf(peak(1000.0, 0.0, 1.0)), db)
        fun send() {
            device.sender.send(p)
            advanceTimeBy(5000)
            flush()
            assertIs<TuneButton.OnDac>(button(p))
            assertTrue(device.sender.isOnDac(p))
        }
        flush()
        send()
        val original = assertNotNull(device.snapshot)
        assertEquals(p.id, device.profiles.link(original))
        val before = sends
        onReply = { if (sends == before) change(it) }
        device.read()
        flush()
        val old = assertNotNull(device.snapshot)
        assertEquals(original.bands, old.bands)
        assertNotEquals(original.fingerprint, old.fingerprint)
        assertNull(old.raw.legacyProfileLink)
        assertNull(device.profiles.link(old))
        assertFalse(device.sender.isOnDac(p))
        assertIs<TuneButton.Send>(button(p))
        send()
        assertTrue(sends > before)
        val repaired = sends
        device.read()
        flush()
        val back = assertNotNull(device.snapshot)
        assertEquals(original.fingerprint, back.fingerprint)
        assertEquals(db, back.raw.preampDb)
        assertTrue(device.sender.isOnDac(p))
        send()
        assertEquals(repaired, sends)
    }

    @Test fun tp35RewritesZeroTrimOnce() = wiring {
        repair("epz-tp35-pro", 0.0) { if (it[1].toInt() == 3) it[4] = 0 }
    }

    @Test fun tp35RewritesPositiveTrimOnce() = wiring {
        repair("epz-tp35-pro", 0.0) { if (it[1].toInt() == 3) it[4] = 4 }
    }

    @Test fun octaveReplacesHalfDbOfTrimWithOneDbOfOffsetOnce() = wiring {
        repair("nicehck-octave", -1.0) {
            if (it[1].toInt() == 3) it[4] = -1
            if (it[1].toInt() == 9) it[34] = 0
        }
    }

    @Test fun octaveClearsInterruptedMuteOnce() = wiring {
        repair("nicehck-octave", -1.0) { if (it[1].toInt() == 3) it[4] = -80 }
    }

    @Test fun octaveChecksOffsetsBeforeTheLastBand() = wiring {
        repair("nicehck-octave", -1.0) { if (it[1].toInt() == 9 && it[4].toInt() == 4) it[34] = 0 }
    }

    @Test fun octaveChecksEveryCustomTag() = wiring {
        repair("nicehck-octave", -1.0) { if (it[1].toInt() == 9 && it[4].toInt() == 4) it[35] = 1 }
    }

    @Test fun octaveChecksAnOffsetAboveTheDisplayedCeiling() = wiring {
        repair("nicehck-octave", 0.0) { if (it[1].toInt() == 9) it[34] = 1 }
    }

    private fun TestScope.checkOtherEq(tag: Int) {
        onReply = { if (it[1].toInt() == 9) it[35] = tag.toByte() }
        plugIn("epz-tp35-pro")
        assertNotNull(device.snapshot)
        val p = model.create(cuts, -3.0)
        flush()
        device.sender.send(p)
        advanceTimeBy(5000)
        flush()
        assertEquals(0, sends)
        assertFalse(device.sender.isOnDac(p))
        assertEquals(io.github.chronosauros.contour.ui.UiText.Res(
            io.github.chronosauros.contour.R.string.core_issue_tp35_other_eq), device.sender.failure)
    }

    @Test fun tp35RefusesSlotOne() = wiring { checkOtherEq(1) }
    @Test fun tp35RefusesSlot106() = wiring { checkOtherEq(106) }

    @Test fun octaveImportsEarlierTrimAtPlayedLevel() = wiring {
        // Flat bands, as on a legacy write without the Octave's automatic 5 dB cut.
        // At full USB volume, measured trim -7 is -4.5 dB, and -6 is -3.5 dB.
        var trim = -7
        onReply = {
            if (it[1].toInt() == 3) it[4] = trim.toByte()
            if (it[1].toInt() == 9) {
                it[31] = 0
                it[32] = 0
                it[34] = 0
            }
        }
        plugIn("nicehck-octave")
        fun checkImport(db: Double) {
            val read = assertNotNull(device.snapshot)
            val imported = assertNotNull(read.importProfile)
            assertEquals(read.bands, imported.bands)
            assertEquals(db, imported.preampDb)
            assertFalse(read.raw.canMatchProfile)
            assertEquals(0, sends)
        }
        checkImport(-4.5)
        trim = -6
        device.read()
        flush()
        checkImport(-3.5)
        trim = -80
        device.read()
        flush()
        assertNull(assertNotNull(device.snapshot).importProfile)
    }

    private suspend fun TestScope.check(id: String, name: String): List<String> {
        plugIn(name)
        assertNotNull(device.snapshot, "$name: no first read, ${device.state.hub}")
        // The DS3 is found on a factory preset. A person picks a Custom slot first.
        if (device.destinationSlot() == null && device.slotPicker) device.editor.tapSlot(device.protocol.record.slots.user.min())
        flush()
        val failed = profiles.mapNotNull { (bands, preamp) ->
            val p = model.create(bands, preamp)
            flush()
            val before = button(p)
            if (blockedIn1912(id, bands, preamp)) {
                return@mapNotNull if (before is TuneButton.Blocked) null else "$name: $before, 1.9.12 refused"
            }
            if (before is TuneButton.Send) {
                device.sender.send(p)
                advanceTimeBy(5000)
                flush()
            }
            // The same frames again (a DAC without a preamp) are ON DAC before the hold. DUSK-SP and MAY name the bank there.
            val after = button(p)
            val held = after is TuneButton.OnDac || after is TuneButton.Preset && after.onDac
            if (held && device.sender.isOnDac(p)) null
            else "$name, ${bands.first().type} ${bands.first().gainDb} dB, preamp $preamp: $before -> $after, ${device.error ?: "no error"}"
        }
        app.dispose()
        return failed
    }

    @Test fun everyDacTakesEveryProfileThat1912Sent() = wiring {
        val ids = catalog.entries.map { it.id }
        val failed = ids.flatMap { check(it, it) }
        println("${ids.size} DACs, ${ids.size * profiles.size} sends, ${failed.size} failed")
        assertEquals(emptyList(), failed)
    }

    @Test fun otherUsbIdentitiesTakeThemToo() = wiring {
        val alternates = catalog.entries.map { it.id }.filter { id ->
            catalog.record(id).transports.single { it.kind == TransportKind.USB_HID }.altIds.any { !it.readOnly }
        }
        // Read only in UAC 1.0 until its writes are confirmed there. The only model 1.9.12 sent to and 2.0 does not.
        val held = "snowsky-melody"
        assertEquals(setOf("fiio-ka15", "fosi-audio-ds3", "snowsky-tiny-a", held), alternates.toSet())
        assertEquals(emptyList(), (alternates - held).flatMap { check(it, "$it-alt") })
        plugIn("$held-alt")
        assertIs<TuneButton.ReadOnly>(button(model.create(cuts, null)))
    }
}
