package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.lab.*
import io.github.chronosauros.contour.session.HubState
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.*
import kotlinx.serialization.json.*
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

    @Test fun verifiedMicro() = roundTrip(micro, "micro", false)
    @Test fun verifiedJm12WithTwoReboots() = roundTrip(jm12, "jm12", true)

    private fun roundTrip(request: LabRequest, simulation: String, reboots: Boolean) = wiring {
        start(simulation)
        val session = LabSession(app, request, ::nameDigest)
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
        assertTrue(sends > count)
        assertFails { session.execute(write) }
        assertFails { session.execute(restore.copy(backup = changed)) }
        assertEquals(original, session.execute(wire(restore)))
        assertEquals(original, session.execute(request))
        assertEquals(if (reboots) 3 else 1, opens)
        assertTrue(app.hub.state.value is HubState.Connected)
    }
}
