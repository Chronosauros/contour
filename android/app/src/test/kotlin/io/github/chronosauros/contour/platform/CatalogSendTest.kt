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
