package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.lab.*
import io.github.chronosauros.contour.session.HubState
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.*
import kotlin.test.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy

internal class LabSessionTest : AppSessionFixture() {
    private val micro = LabRequest("read", "crinear-protocol-micro", JsonPrimitive(0), true)
    private val jm12 = LabRequest("read", "jcally-jm12", JsonPrimitive("Custom"), true)

    @Test fun onlyDeclaredUserSlotAndAllowedActions() {
        val record = catalog.record(micro.recordId)
        val spec = record.slots
        for (blocked in listOf(spec.copy(stock = setOf(0)), spec.copy(bypass = setOf(0)), spec.copy(user = setOf(1))))
            assertFails { micro.target(record.copy(slots = blocked)) }
        for (action in listOf("factory_reset", "rename", "volume_increase", "anything"))
            assertFails { micro.copy(action = action, backup = buildJsonObject {}).target(record) }
        assertFails { micro.copy(labSlot = JsonPrimitive(1)).target(record) }
        assertFails { micro.copy(labSlot = JsonPrimitive("stock")).target(record) }
    }

    @Test fun staleEpochCannotWriteEvenToAnIdenticalSimulation() = wiring {
        start("micro")
        val session = LabSession(app, micro, ::nameDigest)
        val snapshot = session.execute(micro)
        val count = sends
        app.simulate(io.github.chronosauros.contour.device.TransportKind.USB_HID, emptyList())
        link!!.attach(app)
        flush()
        assertTrue(app.hub.state.value is HubState.Connected)
        assertFails { session.execute(micro.copy(action = "write", backup = snapshot)) }
        assertEquals(count, sends)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun jm12EqOffRefusesBeforeAnyPreflightTransferAndBlocksWrite() = wiring {
        start("jm12")
        device.settings.writeSetting("eq-switch", 0, confirmed = true) {}
        advanceTimeBy(500)
        flush()
        val session = LabSession(app, jm12, ::nameDigest)
        val original = session.execute(jm12)
        assertEquals(0, device.snapshot?.raw?.settings?.get("eq-switch"))
        val transfers = tx
        val mutations = sends
        val check = jm12.copy(action = "preflight", backup = original)
        val refusal = buildJsonObject { put("error", "EQ OFF") }
        assertEquals(refusal, session.execute(check))
        assertEquals(transfers, tx)
        assertEquals(refusal, session.execute(check.copy(action = "write")))
        assertEquals(mutations, sends)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun factoryDs3PlaybackMatchDoesNotAuthorizeInexactRestore() = wiring {
        start("ds3-uac1")
        device.editor.tapSlot(8)
        flush()
        device.settings.writeSetting("eq-switch", 1, confirmed = true) {}
        advanceTimeBy(500)
        flush()
        val request = LabRequest("read", "fosi-audio-ds3", JsonPrimitive(8), true)
        val session = LabSession(app, request, ::nameDigest)
        val original = session.execute(request)
        val state = assertNotNull(device.snapshot)
        val transfers = tx
        assertTrue(app.hub.matches(state.raw, listOf(assertNotNull(state.importProfile)), device.connectionEpoch).single())
        val result = session.execute(request.copy(action = "preflight", backup = original))
        assertEquals("backup cannot restore exact EQ", result.getValue("error").jsonPrimitive.content)
        assertEquals(transfers, tx)
    }

    private fun send(vararg bands: LabSendBand, preamp: Double? = -6.0) =
        micro.copy(action = "send", eq = LabSendEq(bands.toList(), preamp))

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test fun liveSendGoesThroughTheSessionAndReportsItsVerdict() = wiring {
        start("micro")
        val request = send(LabSendBand(FilterType.PEAK, 1000.0, -3.0, 1.0))
        val session = LabSession(app, request, ::nameDigest)
        val count = sends
        val sent = session.execute(request)
        assertEquals("verified", sent.text("result"), sent.toString())
        assertTrue(sends > count)
        val state = sent.getValue("state").jsonObject
        assertEquals(state, session.execute(micro))
        val again = sends
        assertEquals("identical", session.execute(request).text("result"))
        assertEquals(again, sends)
        val refused = session.execute(send(LabSendBand(FilterType.PEAK, 1000.0, 99.0, 1.0)))
        assertEquals("refused", refused.text("result"), refused.toString())
        assertTrue(refused.getValue("issues").jsonArray.isNotEmpty())
        assertEquals(again, sends)
    }

    @Test fun liveSendEndsTheBackupOfAnEarlierRead() = wiring {
        start("micro")
        val session = LabSession(app, micro, ::nameDigest)
        val original = session.execute(micro)
        session.execute(send(LabSendBand(FilterType.PEAK, 500.0, -2.0, 1.0)))
        val count = sends
        assertFails { session.execute(micro.copy(action = "write", backup = original)) }
        assertEquals(count, sends)
    }

    @Test fun liveSettingsAreTheDacPageRows() = wiring {
        start("jm12")
        val list = jm12.copy(action = "settings")
        val session = LabSession(app, list, ::nameDigest)
        suspend fun row(id: String) = session.execute(list).getValue("rows").jsonArray.map { it.jsonObject }
            .single { it.text("id") == id }
        val before = row("eq-switch")
        assertEquals("true", before.text("writable"), before.toString())
        val off = list.copy(action = "setting", id = "eq-switch", value = 0, confirmed = true)
        val count = sends
        assertEquals("refused", session.execute(off.copy(value = 7)).text("result"))
        assertEquals("refused", session.execute(off.copy(id = "nothing")).text("result"))
        assertEquals(count, sends)
        val written = session.execute(off)
        assertEquals("verified", written.text("result"), written.toString())
        assertEquals("0", written.text("readBack"))
        assertEquals("0", row("eq-switch").text("value"))
    }

    private fun JsonObject.playing() = getValue("playing").let { it as? JsonObject }?.let { it.getValue("index").jsonPrimitive.int to it.text("kind") }
    private fun JsonObject.flag(key: String) = get(key)?.jsonPrimitive?.booleanOrNull == true
    private fun JsonObject.bands() = getValue("eq").jsonObject.getValue("bands").jsonArray
    private fun JsonObject.row(id: String) = getValue("rows").jsonArray.map { it.jsonObject }.single { it.text("id") == id }
    /** Selections, EQ writes and saves of a FiiO frame, by command. */
    private fun commands(frames: List<ByteArray>, vararg command: Int) = frames.count { it[0] == 0xAA.toByte() && it[4].toInt() in command }

    /** After a cold plug these DACs say 9 for the slot, and 9 again after every read of their bands. */
    @Test fun aSnowSkyThatDoesNotSayItsSlotIsReadThenFoundThenWritten() {
        for ((name, id) in listOf("melody-cold" to "snowsky-melody", "tinya-cold" to "snowsky-tiny-a", "jiezi-cold" to "fiio-jiezi")) wiring {
            val frames = mutableListOf<ByteArray>()
            onRequest = { frames += it }
            val quiet = MutableStateFlow(false)
            start(name, quiet = quiet)
            val slots = catalog.record(id).slots.user.sorted()
            fun ask(action: String, slot: Int = slots[0]) = LabRequest(action, id, JsonPrimitive(slot), true)
            val session = LabSession(app, ask("look"), ::nameDigest, quiet = quiet)

            val cold = session.execute(ask("look"))
            assertTrue(cold.flag("slotUnknown") && cold.playing() == null, "$name $cold")
            assertEquals(10, cold.bands().size)
            assertTrue(cold.row("volume").flag("needsSlot") && !cold.row("volume").flag("writable"))
            assertFalse(cold.row("volume-steps").flag("needsSlot") && id == "fiio-jiezi")
            for (action in listOf("settings", "send", "setting")) {
                val refused = session.execute(ask(action).copy(eq = LabSendEq(emptyList(), 0.0), id = "volume", value = 20))
                assertTrue(refused.text("result") == "refused" && refused.flag("slotUnknown"), "$name $action $refused")
            }
            assertEquals(0, commands(frames, 0x16, 0x15, 0x17, 0x18, 0x19), name)

            val found = session.execute(ask("find"))
            assertEquals("verified", found.text("result"), "$name $found")
            assertTrue(found.playing() == slots[0] to "USER" && found.flag("sameEq"))
            assertFalse(quiet.value)
            assertEquals(0, commands(frames, 0x15, 0x17, 0x18, 0x19), name)

            // Another slot, two sends and a setting: each action reads the bands first, so the DAC says 9 before every one of them.
            val moved = session.execute(ask("select", slots[1]))
            assertTrue(moved.text("result") == "verified" && moved.playing() == slots[1] to "USER" && !moved.flag("sameEq"), "$name $moved")
            // The last one twice: the read before a repeated send does not name the slot either, and that is not another slot.
            for (gain in listOf(-3.0, -5.0, -5.0)) {
                val sent = session.execute(ask("send", slots[1]).copy(eq = LabSendEq(listOf(LabSendBand(FilterType.PEAK, 1000.0, gain, 1.0)), -2.0)))
                assertEquals("verified", sent.text("result"), "$name $sent")
            }
            val set = session.execute(ask("setting", slots[1]).copy(id = "volume", value = 21))
            assertTrue(set.text("result") == "verified" && set.text("readBack") == "21", "$name $set")
            val after = session.execute(ask("look"))
            assertTrue(after.playing() == slots[1] to "USER" && !after.flag("slotUnknown"), "$name $after")
            assertEquals(-5.0, after.bands()[0].jsonObject.getValue("gainDb").jsonPrimitive.double)
            val page = session.execute(ask("settings", slots[1])).row("volume")
            assertTrue(page.flag("writable") && page.text("value") == "21", "$name $page")
            // The wrong slot is refused with the one that plays, and nothing goes to it.
            val writes = commands(frames, 0x15, 0x19)
            val other = session.execute(ask("send", slots[0]).copy(eq = LabSendEq(emptyList(), 0.0)))
            assertEquals("refused" to "${slots[1]}", other.text("result") to other.text("activeSlot"))
            assertEquals(writes, commands(frames, 0x15, 0x19))
            assertEquals(cold.bands(), session.execute(ask("select", slots[0])).let { session.execute(ask("look")).bands() }, name)

            // Plugged in again, the slot is known by the EQ this host last read in it, and stays known after the next read.
            app.simulate(io.github.chronosauros.contour.device.TransportKind.USB_HID, emptyList())
            link!!.attach(app)
            flush()
            repeat(2) { assertEquals(slots[0] to "USER", session.execute(ask("look")).playing(), "$name $it") }
        }
    }

    /** These cables wake on their preset 1. The Custom EQ is chosen in RAM: no band, no commit. */
    @Test fun aMoondropCableOnItsPresetIsPutOnTheCustomEq() {
        for (id in listOf("moondrop-dusk", "moondrop-may")) wiring {
            val frames = mutableListOf<ByteArray>()
            onRequest = { frames += it }
            start(id)
            val look = LabRequest("look", id, JsonPrimitive(0), true)
            val session = LabSession(app, look, ::nameDigest)
            val woke = session.execute(look)
            assertTrue(woke.playing() == 1 to "STOCK" && !woke.flag("slotUnknown") && woke.bands().isEmpty(), "$woke")
            val eq = LabSendEq(listOf(LabSendBand(FilterType.PEAK, 1000.0, -3.0, 1.0)))
            val refused = session.execute(look.copy(action = "send", eq = eq))
            assertEquals("refused" to "1", refused.text("result") to refused.text("activeSlot"))
            val custom = session.execute(look.copy(action = "select"))
            assertTrue(custom.text("result") == "verified" && custom.playing() == 0 to "USER", "$custom")
            assertEquals(1 to "STOCK", custom.getValue("from").jsonObject.let { it.getValue("index").jsonPrimitive.int to it.text("kind") })
            assertEquals(9, session.execute(look).bands().size)
            // 0xdc writes a band or commits. One 0x5a with flag 0 selected the slot.
            assertEquals(0, frames.count { it[3] == 0xdc.toByte() })
            assertEquals(1, frames.count { it[3] == 0x5a.toByte() && it[4].toInt() == 0 })
        }
    }

    @Test fun aDacWithoutSlotsRefusesTheSelection() = wiring {
        start("micro")
        val request = micro.copy(action = "select")
        val session = LabSession(app, request, ::nameDigest)
        val count = tx
        assertEquals("refused", session.execute(request).text("result"))
        assertEquals("refused", session.execute(request.copy(action = "find")).text("result"))
        assertEquals(0 to "USER", session.execute(request.copy(action = "look")).playing())
        assertTrue(sends == 0 && tx > count)
    }

    @Test fun steppedTonesFollowOneAnotherAtTheAskedPeak() {
        val rate = 48_000
        val n = 65_536
        val k = listOf(137, 1365, 13653)
        val x = steps(rate, n, k, -20.0, 250)
        assertEquals(3 * 12_000, x.size)
        k.forEachIndexed { i, bin ->
            val part = x.copyOfRange(i * 12_000, (i + 1) * 12_000)
            assertTrue(part.first() == 0f && abs(part.last()) < 1e-3)
            // the steady middle is the asked sine, sample by sample
            for (t in 480 until 11_520) assertEquals(0.1 * sin(2 * PI * bin * t / n), part[t].toDouble(), 1e-6)
        }
    }

    @Test fun testSignalHasTheAskedPeakAndOnlyTheAskedTones() {
        val n = 4096
        val x = multitone(n, listOf(3, 17, 200), -24.0)
        assertEquals(10.0.pow(-24.0 / 20), x.maxOf { abs(it) }.toDouble(), 1e-6)
        fun bin(k: Int) = hypot(x.indices.sumOf { x[it] * cos(2 * PI * k * it / n) },
            x.indices.sumOf { x[it] * sin(2 * PI * k * it / n) }) * 2 / n
        assertEquals(bin(3), bin(200), 1e-6)
        assertTrue(bin(4) < 1e-6 && bin(3) > 0.01)
    }

    @Test fun verifiedMicro() = roundTrip(micro, "micro", false)
    @Test fun verifiedJm12WithTwoReboots() = roundTrip(jm12, "jm12", true)

    /** As on the phone: the settings are read in the background after the first read. The bank needs a PEAK, so a send comes first. */
    @Test fun verifiedKa15WithBackgroundReads() = roundTrip(LabRequest("read", "fiio-ka15", JsonPrimitive(7), true), "ka15", false,
        MutableStateFlow(false), LabSendEq(listOf(LabSendBand(FilterType.PEAK, 1000.0, -3.0, 1.0)), -2.0))

    private fun roundTrip(request: LabRequest, simulation: String, reboots: Boolean, quiet: MutableStateFlow<Boolean>? = null,
                          eq: LabSendEq? = null) = wiring {
        start(simulation, quiet = quiet)
        val session = LabSession(app, request, ::nameDigest, quiet = quiet)
        eq?.let { assertEquals("verified", session.execute(request.copy(action = "send", eq = it)).text("result")) }
        val original = session.execute(request)
        assertEquals(original.toString(), session.execute(request).toString())
        val bytes = Base64.getDecoder().decode(original.getValue("stateBase64").jsonPrimitive.content)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(),
            original.getValue("sha256").jsonPrimitive.content)
        assertEquals(original - "stateBase64" - "sha256", Json.parseToJsonElement(bytes.decodeToString()).jsonObject)
        val write = request.copy(action = "write", backup = original)
        val restore = write.copy(action = "restore")
        val count = sends
        assertFails { session.execute(write.copy(recordId = "other")) }
        assertFails { session.execute(write.copy(labSlot = JsonPrimitive(2))) }
        assertFails { session.execute(restore) }
        assertFails { session.execute(write.copy(backup = JsonObject(original - "sha256"))) }
        assertEquals(count, sends)
        // Host JSON may reorder fields. Exercise the exact request codec on both mutations.
        fun wire(value: LabRequest) = Json.decodeFromString<LabRequest>(Json.encodeToString(value))
        val transfers = tx
        assertEquals(original, session.execute(wire(write.copy(action = "preflight"))))
        assertEquals(transfers, tx)
        val changed = session.execute(wire(write))
        assertNotEquals(original["sha256"], changed["sha256"])
        assertTrue(tx > transfers)
        assertFails { session.execute(write) }
        assertFails { session.execute(restore.copy(backup = changed)) }
        assertEquals(original, session.execute(wire(restore)))
        assertEquals(original, session.execute(request))
        assertEquals(if (reboots) 3 else 1, opens)
        assertTrue(app.hub.state.value is HubState.Connected)
    }
}
